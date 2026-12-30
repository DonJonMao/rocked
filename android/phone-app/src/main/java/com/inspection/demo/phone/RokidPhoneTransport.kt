package com.inspection.demo.phone

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.annotation.SuppressLint
import com.inspection.demo.protocol.DeviceHeartbeatPayload
import com.inspection.demo.protocol.ProtocolCodec
import com.inspection.demo.protocol.ProtocolEnvelope
import com.inspection.demo.protocol.ProtocolCommandIds
import com.inspection.demo.protocol.PhotoAckPayload
import com.inspection.demo.protocol.PhotoIntegrity
import com.inspection.demo.protocol.PhotoUploadPayload
import com.inspection.demo.protocol.StepAckPayload
import com.inspection.demo.protocol.StepCompletePayload
import com.inspection.demo.protocol.TaskAckPayload
import com.inspection.demo.protocol.TaskCompletePayload
import com.inspection.demo.protocol.TaskDispatchPayload
import com.rokid.security.phone.sdk.api.PSecuritySDK
import com.rokid.security.phone.sdk.api.bluetooth.classic.listener.IClassicBTClientListener
import com.rokid.security.phone.sdk.api.msg.listener.IMessageListener
import com.rokid.security.phone.sdk.api.msg.listener.FileReceiveV2Listener
import com.rokid.security.phone.sdk.api.wifip2p.listener.IWifiP2PClientListener
import com.rokid.security.phone.sdk.base.data.EngineParam
import com.rokid.security.phone.sdk.base.data.EnvType
import com.rokid.security.phone.sdk.base.data.NetServiceType
import com.rokid.security.phone.sdk.base.data.UserAuthInfo
import java.io.File
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

class RokidPhoneTransport(context: Context, private val store: PhoneTaskStore) {
    var onStatus: (String) -> Unit = {}
    var onMessage: suspend (ProtocolEnvelope) -> Unit = {}
    var onHeartbeat: (String, DeviceHeartbeatPayload) -> Unit = { _, _ -> }
    var onLinkReady: () -> Unit = {}
    var onDisconnected: () -> Unit = {}
    var onCandidates: (List<String>, (Int) -> Unit) -> Unit = { _, _ -> }
    var selectedTarget: String? = null
        private set

    private val main = Handler(Looper.getMainLooper())
    private val devices = linkedMapOf<BluetoothDevice, String>()
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val incoming = Channel<suspend () -> Unit>(8)
    private val rokidClientId = BuildConfig.ROKID_CLIENT_ID.trim().ifBlank { "InspectionGlass" }
    private val inbox = PhonePhotoInbox(context, store, { task, photo, result ->
        post {
            sendPhotoAck(task, photo, result)
            onStatus(if (result.accepted) "照片已在手机验证保存" else result.reason.orEmpty())
        }
    }, { message -> post { onStatus(message) } })

    @Volatile private var released = false
    private var scanning = false
    private var listenersRegistered = false
    private var initializationInFlight = false
    private var connecting = false
    @Volatile private var generation = 0
    private var p2pAttempt = 0
    private var p2pConnecting = false
    private var p2pConnected = false
    @Volatile private var control = false

    init {
        worker.launch {
            for (job in incoming) {
                try { job() }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { post { onStatus("消息格式、证据或存储异常，未确认，请重试") } }
            }
        }
    }

    private fun post(action: () -> Unit) {
        if (!released) main.post { if (!released) action() }
    }

    private fun receive(job: suspend () -> Unit) {
        val session = generation
        if (!released && control && !incoming.trySend { if (session == generation && control) job() }.isSuccess) post { onStatus("接收忙，未确认，请重试") }
    }

    private fun bluetoothReady(): Boolean = runCatching {
        PSecuritySDK.getClassicBlueToothClientService()?.isMessageChanelConnect() == true
    }.getOrDefault(false)

    fun canSend() = !released && selectedTarget != null && control && (bluetoothReady() || p2pConnected)

    private fun lostLink(reason: String) {
        control = false
        connecting = false
        p2pConnected = false
        p2pConnecting = false
        selectedTarget = null
        p2pAttempt++
        generation++
        onDisconnected()
        onStatus(reason)
    }

    private val classicListener = object : IClassicBTClientListener {
        override fun onDeviceFound(device: BluetoothDevice) = post {
            if (scanning) {
                @SuppressLint("MissingPermission")
                val label = runCatching {
                    val name = device.name.orEmpty().take(48).ifBlank { "未命名设备" }
                    val suffix = device.address.replace(":", "").takeLast(6)
                    "$name · 尾号 $suffix"
                }.getOrNull()
                if (label != null) devices[device] = label
            }
        }
        override fun onScanFinished() = post { finishScan() }
        override fun onConnect(success: Boolean) = post {
            if (!success && (connecting || control)) lostLink("蓝牙连接中断，请重新扫描并确认目标")
        }
        override fun onConnectionRejected(reason: String, code: Int) = post {
            if (connecting || control) lostLink("蓝牙连接被拒绝（错误码 $code），请检查授权")
        }
    }

    private val p2pListener = object : IWifiP2PClientListener {
        override fun onWifiP2pEnabled(enabled: Boolean) = post {
            if (!enabled) {
                p2pConnected = false
                p2pConnecting = false
                p2pAttempt++
                onStatus("P2P 未启用，请检查 Wi-Fi 和附近设备权限")
            }
        }
    }

    private val messageListener = object : IMessageListener {
        override fun onP2PTextMessage(msg: String, clientId: String) = text(msg)
        override fun onClassicBTTextMessage(msg: String, clientId: String) = text(msg)
        private fun text(msg: String) = receive {
            require(msg.length <= TaskDispatchFileParser.MAX_BYTES)
            val envelope = ProtocolCodec.decode(msg)
            when (envelope.type) {
                "photo.upload" -> {
                    val photo = ProtocolCodec.payload(envelope, PhotoUploadPayload::class.java) as PhotoUploadPayload
                    require(envelope.commandId == ProtocolCommandIds.photoUpload(photo.photoId))
                    inbox.metadata(checkNotNull(envelope.taskId), photo)
                }
                "device.heartbeat" -> {
                    val heartbeat = ProtocolCodec.payload(envelope, DeviceHeartbeatPayload::class.java) as DeviceHeartbeatPayload
                    post { onHeartbeat(envelope.deviceId.orEmpty(), heartbeat) }
                }
                else -> onMessage(envelope)
            }
        }

        override fun onBTStreamDataReceived(tag: String, data: ByteArray, clientId: String) {
            if (released || data.size.toLong() !in 1..PhotoIntegrity.maxBytes) return
            val copy = data.copyOf()
            receive { inbox.stream(tag, copy) }
        }
    }

    private val fileReceiveListener = object : FileReceiveV2Listener {
        override fun onStart(filePath: String) = post { onStatus("开始接收照片") }
        override fun onProgressChanged(filePath: String, progress: Float) = Unit
        override fun onComplete(filePath: String) = receive { inbox.file(File(filePath)) }
        override fun onFail() = post { onStatus("照片文件接收失败，请重试") }
        override fun onCancel(filePath: String) = post { onStatus("照片接收已取消") }
    }

    fun initialize(onReady: (Boolean) -> Unit) {
        if (released || initializationInFlight) return
        if (BuildConfig.ROKID_APP_ID.isBlank() || BuildConfig.ROKID_APP_SECRET.isBlank()) {
            onStatus("未配置企业 AK/SK，请使用获授权的双端私有构建")
            onReady(false)
            return
        }
        initializationInFlight = true
        val attempt = ++generation
        fun finish(error: String? = null) {
            if (released || attempt != generation || !initializationInFlight) return
            initializationInFlight = false
            if (error != null) onStatus(error)
            onReady(error == null && registerListeners())
        }
        main.postDelayed({ finish("SDK 初始化超时，请检查服务和授权后重试") }, 20_000L)
        runCatching {
            val service = PSecuritySDK.getMobileEngineService()
            if (service.isInit()) return finish()
            val params = EngineParam(
                clientIds = arrayListOf("SecurityPhone", rokidClientId),
                userAuthInfo = UserAuthInfo(BuildConfig.ROKID_APP_ID, BuildConfig.ROKID_APP_SECRET),
                envType = EnvType.Companion.PUBLIC,
                banServiceList = arrayListOf(NetServiceType.TranslateService),
            )
            service.initSDK(params) { result ->
                post {
                    if (result.isSuccess && result.getOrNull() == true) finish()
                    else finish("Rokid SDK 初始化失败，错误码 ${result.exceptionOrNull()?.code ?: "false"}，请检查企业授权")
                }
            }
        }.onFailure { finish("SDK 初始化异常，请检查应用签名及企业配置") }
    }

    private fun registerListeners(): Boolean {
        if (released) return false
        if (listenersRegistered) return true
        val messageService = PSecuritySDK.getMessageService() ?: run {
            onStatus("Rokid 消息服务尚未就绪，请稍后重试初始化")
            return false
        }
        return runCatching {
            PSecuritySDK.getClassicBlueToothClientService()?.addClientListener(classicListener)
            PSecuritySDK.getWifiP2PClientService()?.addWifiP2PClientListener(p2pListener)
            messageService.addMessageListener(messageListener)
            messageService.getFileOperater().addFileReceiveV2Listener(fileReceiveListener)
            messageService.getBtFileOperater().addFileReceiveV2Listener(fileReceiveListener)
            listenersRegistered = true
            onStatus("SDK 已就绪；请先连接 Glass3")
            true
        }.onFailure {
            // A partially registered listener set must not make the next
            // initialization attempt register duplicates or crash the UI.
            listenersRegistered = false
            runCatching { PSecuritySDK.getClassicBlueToothClientService()?.removeClientListener(classicListener) }
            runCatching { PSecuritySDK.getWifiP2PClientService()?.removeWifiP2PClientListener(p2pListener) }
            runCatching { messageService.removeMessageListener(messageListener) }
            runCatching { messageService.getFileOperater().removeFileReceiveV2Listener(fileReceiveListener) }
            runCatching { messageService.getBtFileOperater().removeFileReceiveV2Listener(fileReceiveListener) }
            onStatus("Rokid 消息监听注册失败；请重新初始化")
        }.getOrDefault(false)
    }

    private fun sentAt() = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", java.util.Locale.US).format(java.util.Date())

    fun sendDispatch(payload: TaskDispatchPayload, taskId: String) {
        val dispatch = ProtocolCodec.dispatch(taskId, payload, sentAt())
        if (BuildConfig.EMPLOYEE_RELAY) {
            val employee = SyncSession.worker() ?: return
            if (employee.scope != store.scope || employee.employeeId != payload.assignee.id) return
        }
        sendControl(dispatch.copy(deviceId = store.companionId ?: dispatch.deviceId)) {
            onStatus("任务待眼镜确认")
        }
    }

    internal suspend fun requestOriginal(taskId: String, photo: PhotoUploadPayload) {
        // Establish the original binding before a retransmitted stream can arrive.
        if (!inbox.metadata(taskId, photo)) return
        sendPhotoAck(taskId, PhotoAckPayload(photo.photoId, accepted = false,
            reason = "手机原图缺失，请重传", retryable = true, requestOriginal = true))
    }

    private fun sendPhotoAck(taskId: String, photo: PhotoUploadPayload, result: PhoneTaskStore.CompletionResult) =
        sendPhotoAck(taskId, PhotoAckPayload(photo.photoId, result.accepted, result.reason, result.retryable))

    private fun sendPhotoAck(taskId: String, ack: PhotoAckPayload) {
        val envelope = ProtocolEnvelope(
            type = "photo.ack",
            commandId = ProtocolCommandIds.photoAck(ack.photoId, ack.accepted),
            taskId = taskId,
            sentAt = sentAt(),
            payload = ProtocolCodec.json(ack),
        )
        sendControl(envelope)
    }

    fun sendStepAck(
        taskId: String,
        payload: StepCompletePayload,
        accepted: Boolean = true,
        reason: String? = null,
        onSent: () -> Unit = {},
    ) {
        val envelope = ProtocolEnvelope(
            type = "step.ack",
            commandId = ProtocolCommandIds.stepAck(taskId, payload.expectedStepId, payload.revision, accepted),
            taskId = taskId,
            sentAt = sentAt(),
            payload = ProtocolCodec.json(StepAckPayload(payload.expectedStepId, payload.revision, accepted, reason, payload.requestId)),
        )
        sendControl(envelope, onSent)
    }

    fun sendTaskReturn(taskId: String, reason: String = "手机已退单，原记录保留", replacementTaskId: String? = null) {
        val envelope = ProtocolEnvelope(
            type = "task.return", commandId = ProtocolCommandIds.taskReturn(taskId), taskId = taskId,
            sentAt = sentAt(),
            payload = ProtocolCodec.json(TaskAckPayload(accepted = true, reason = reason, replacementTaskId = replacementTaskId)),
        )
        sendControl(envelope)
    }

    fun sendTaskComplete(taskId: String) {
        val envelope = ProtocolEnvelope(
            type = "task.complete",
            commandId = ProtocolCommandIds.taskComplete(taskId),
            taskId = taskId,
            sentAt = sentAt(),
            payload = ProtocolCodec.json(TaskCompletePayload(accepted = true)),
        )
        sendControl(envelope)
    }

    private fun sendControl(envelope: ProtocolEnvelope, onSent: () -> Unit = {}) {
        if (released) return
        val label = envelope.type
        val clientId = rokidClientId
        val message = ProtocolCodec.encode(envelope)
        if (!canSend()) return onStatus("$label 待发送，请重新确认目标并连接蓝牙")
        val service = PSecuritySDK.getMessageService() ?: return onStatus("$label 未发送，消息服务不可用")
        val sent = bluetoothReady() && runCatching { service.sendTextMessageByClassicBT(message, clientId) }.isSuccess
        if (sent) return onSent()
        if (p2pConnected && runCatching { service.sendTextMessageByP2P(message, clientId) }.isSuccess) return onSent()
        onStatus("$label 未发送，请检查控制通道后重试")
    }

    fun scan() {
        if (released || scanning || connecting) return
        val service = PSecuritySDK.getClassicBlueToothClientService() ?: return onStatus("蓝牙服务不可用")
        lostLink("正在扫描，完成后请选择目标眼镜")
        runCatching {
            // Never inherit a previously connected device just because its service is present.
            if (service.isConnected()) service.disconnect()
            PSecuritySDK.getWifiP2PClientService()?.disconnect()
            devices.clear()
            scanning = true
            val attempt = generation
            service.startScan(10_000L)
            main.postDelayed({ if (attempt == generation) finishScan() }, 12_000L)
        }.onFailure {
            scanning = false
            onStatus("无法扫描，请检查蓝牙开关和附近设备权限")
        }
    }

    private fun finishScan() {
        if (!scanning || released) return
        scanning = false
        runCatching { PSecuritySDK.getClassicBlueToothClientService()?.stopScan() }
        val targets = devices.entries.toList()
        if (targets.isEmpty()) return onStatus("未发现设备，请让眼镜进入配对状态后重扫")
        val session = generation
        onStatus("请选择目标眼镜，核对名称与地址尾号")
        onCandidates(targets.map { it.value }) { index ->
            if (!released && generation == session && !connecting) {
                targets.getOrNull(index)?.let { connect(it.key, it.value) }
            }
        }
    }

    private fun connect(device: BluetoothDevice, label: String) {
        val service = PSecuritySDK.getClassicBlueToothClientService() ?: return onStatus("蓝牙服务不可用")
        val attempt = ++generation
        connecting = true
        onStatus("正在连接所选眼镜")
        main.postDelayed({
            if (attempt == generation && connecting) lostLink("蓝牙控制通道连接超时，请重新扫描")
        }, 20_000L)
        fun awaitControl() {
            if (released || generation != attempt || !connecting) return
            if (!bluetoothReady()) {
                main.postDelayed({ awaitControl() }, 500)
                return
            }
            control = true
            connecting = false
            selectedTarget = label
            onStatus("蓝牙控制通道已连接，等待眼镜业务响应")
            onLinkReady()
            receive { inbox.resume() }
            connectP2p()
            fun checkLink() {
                if (released || generation != attempt) return
                if (!bluetoothReady() && !p2pConnected) return lostLink("蓝牙已断开，请重新选择目标")
                main.postDelayed({ checkLink() }, 5_000)
            }
            checkLink()
        }
        runCatching {
            service.connectToServer(device) { success ->
                post {
                    if (attempt == generation && connecting) {
                        if (success) awaitControl() else lostLink("蓝牙连接失败，请检查眼镜授权和配对状态")
                    }
                }
            }
        }.onFailure { lostLink("蓝牙连接异常，请检查权限后重试") }
    }

    fun connectP2p() {
        if (released || p2pConnecting) return
        if (!control || !bluetoothReady()) return onStatus("请先连接所选眼镜的蓝牙控制通道")
        val service = PSecuritySDK.getWifiP2PClientService() ?: return onStatus("P2P 服务不可用，蓝牙控制仍可用")
        val attempt = ++p2pAttempt
        p2pConnecting = true
        fun finish(success: Boolean, error: String = "P2P 连接失败，请检查 Wi-Fi、热点及授权后重试") {
            if (released || attempt != p2pAttempt || !p2pConnecting) return
            p2pConnecting = false
            p2pConnected = success
            val message = PSecuritySDK.getMessageService()
            val file = runCatching {
                (success && message?.getFileOperater() != null) ||
                    (PSecuritySDK.getClassicBlueToothClientService()?.isFileChanelConnect() == true &&
                        message?.getBtFileOperater() != null)
            }.getOrDefault(false)
            onStatus((if (success) "P2P 已连接" else error) + (if (file) "，文件通道就绪" else "，文件通道待确认"))
        }
        main.postDelayed({ finish(false, "P2P 超时，蓝牙控制可独立工作，请手动重试") }, 20_000)
        runCatching {
            service.isConnect { connected ->
                post {
                    if (attempt != p2pAttempt || !p2pConnecting) return@post
                    if (connected) finish(true)
                    else {
                        onStatus("蓝牙控制已连接，正在建立 P2P")
                        runCatching { service.sendConnectP2pRequest { result -> post { finish(result) } } }
                            .onFailure { finish(false) }
                    }
                }
            }
        }.onFailure { finish(false) }
    }

    fun release() {
        released = true
        main.removeCallbacksAndMessages(null)
        incoming.close()
        worker.cancel()
        if (!listenersRegistered && !initializationInFlight) return
        runCatching { PSecuritySDK.getClassicBlueToothClientService()?.stopScan() }
        runCatching { PSecuritySDK.getWifiP2PClientService()?.disconnect() }
        runCatching { PSecuritySDK.getClassicBlueToothClientService()?.removeClientListener(classicListener) }
        runCatching { PSecuritySDK.getWifiP2PClientService()?.removeWifiP2PClientListener(p2pListener) }
        runCatching { PSecuritySDK.getMessageService()?.removeMessageListener(messageListener) }
        runCatching { PSecuritySDK.getMessageService()?.getFileOperater()?.removeFileReceiveV2Listener(fileReceiveListener) }
        runCatching { PSecuritySDK.getMessageService()?.getBtFileOperater()?.removeFileReceiveV2Listener(fileReceiveListener) }
        runCatching { PSecuritySDK.getMobileEngineService().destroy() }
    }
}
