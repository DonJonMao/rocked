package com.inspection.demo.glass

import android.content.Context
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import com.inspection.demo.protocol.DeviceHeartbeatPayload
import com.inspection.demo.protocol.ProtocolCodec
import com.inspection.demo.protocol.ProtocolEnvelope
import com.inspection.demo.protocol.PhotoAckPayload
import com.inspection.demo.protocol.ProtocolCommandIds
import com.inspection.demo.protocol.PhotoUploadPayload
import com.inspection.demo.protocol.TaskAckPayload
import com.inspection.demo.protocol.StepAckPayload
import com.inspection.demo.protocol.StepCompletePayload
import com.inspection.demo.protocol.StepDraftPayload
import com.inspection.demo.protocol.TaskCompletePayload
import com.rokid.security.glass3.open.sdk.GlassSdk
import com.rokid.security.glass3.open.sdk.client.IServiceConnectionCallback
import com.rokid.security.system.server.IClientCallback
import com.rokid.security.system.server.message.listener.IMessageListener
import com.rokid.security.system.server.wifip2p.callback.IResultCallback as P2pResultCallback

class RokidGlassTransport(private val context: Context) {
    companion object {
        private const val DEFAULT_CLIENT_ID = "InspectionGlass"
        private const val HEARTBEAT_INTERVAL_MS = 30_000L
    }

    var onStatus: (String) -> Unit = {}
    var onTaskReturn: (String, String) -> Unit = { _, _ -> }
    var onDispatch: (ProtocolEnvelope) -> Unit = {}
    var onStepAck: (String, StepAckPayload) -> Unit = { _, _ -> }
    var onPhotoAck: (String, PhotoAckPayload) -> Unit = { _, _ -> }
    var onTaskComplete: (String, TaskCompletePayload) -> Unit = { _, _ -> }
    private var wantsDispatch = false
    private var binding = false
    private var whenBound: (() -> Unit)? = null
    private val sessionId = "glass-" + uuid()
    var onReady: () -> Unit = {}

    private val main = Handler(Looper.getMainLooper())
    private val rokidClientId = BuildConfig.ROKID_CLIENT_ID.trim().ifBlank { DEFAULT_CLIENT_ID }
    @Volatile private var listenersRegistered = false
    @Volatile private var registrationInFlight = false
    @Volatile private var clientReady = false
    @Volatile private var readyNotified = false
    @Volatile private var released = false
    private var retries = 0
    private val registrationTimeout = Runnable {
        if (!released && listenersRegistered && !clientReady) {
            runCatching { GlassSdk.getGlassMessageService()?.removeMessageListener(messageListener) }
            listenersRegistered = false
            scheduleRegistrationRetry("手机消息服务未就绪")
        }
    }
    private val retryRegistration = Runnable {
        if (!released) bind()
    }
    private val heartbeat = object : Runnable {
        override fun run() {
            if (released || !clientReady) return
            sendHeartbeat()
            main.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    private fun scheduleRegistrationRetry(reason: String) {
        if (released) return
        main.removeCallbacks(retryRegistration)
        onStatus(reason)
        if (retries < 4) main.postDelayed(retryRegistration, 2_000L shl retries++)
        else onStatus("注册失败，请检查企业系统后重连")
    }
    private val clientCallback = object : IClientCallback.Stub() {
        override fun onReady() {
            main.post {
                if (released) return@post
                clientReady = true
                onStatus("眼镜 SDK client 已就绪")
                if (!listenersRegistered) register()
                else notifyReady()
            }
        }
    }
    private val messageListener = object : IMessageListener.Stub() {
        override fun onTextMessage(msg: String) {
            runCatching { ProtocolCodec.decode(msg) }
                .onSuccess { envelope -> main.post { handleInboundEnvelope(envelope) } }
                .onFailure { error ->
                    main.post {
                        if (!released) onStatus("收到无效巡检消息：${error.message.orEmpty()}")
                    }
                }
        }
        override fun onAudioStream(buffer: ByteArray) = Unit
        override fun onStreamDataReceived(tag: String, data: ByteArray) = Unit
    }

    /** Keep malformed payloads and application callback failures inside the SDK boundary. */
    private fun handleInboundEnvelope(envelope: ProtocolEnvelope) {
        if (released) return
        runCatching {
            when (envelope.type) {
                "task.dispatch" -> onDispatch(envelope)
                "task.return" -> {
                    val ack = ProtocolCodec.payload(envelope, TaskAckPayload::class.java) as TaskAckPayload
                    onTaskReturn(checkNotNull(envelope.taskId), checkNotNull(ack.reason))
                }
                // The immutable pending request in the atomic task record is the replay
                // boundary. Command IDs alone cannot identify two different rejections.
                "step.ack" -> onStepAck(checkNotNull(envelope.taskId),
                    ProtocolCodec.payload(envelope, StepAckPayload::class.java) as StepAckPayload)
                "photo.ack" -> onPhotoAck(checkNotNull(envelope.taskId),
                    ProtocolCodec.payload(envelope, PhotoAckPayload::class.java) as PhotoAckPayload)
                "task.complete" -> onTaskComplete(checkNotNull(envelope.taskId),
                    ProtocolCodec.payload(envelope, TaskCompletePayload::class.java) as TaskCompletePayload)
            }
        }.onFailure { if (!released) onStatus("无效回执，保留原记录") }
    }

    fun initialize() {
        retries = 0
        main.removeCallbacks(retryRegistration)
        wantsDispatch = true
        // Manual reconnect can follow a phone-side Bluetooth interruption with
        // no service disconnect. Replay the same state even if already bound.
        readyNotified = false
        if (listenersRegistered && clientReady && runCatching { GlassSdk.isReady() }.getOrDefault(false)) {
            notifyReady()
        } else bind()
    }

    fun cameraService(action: () -> Unit) {
        whenBound = action
        bind()
    }

    private fun bound() {
        if (released) return
        binding = false
        whenBound?.also { whenBound = null }?.invoke()
        if (wantsDispatch) register()
    }

    private fun disconnected() {
        if (released) return
        binding = false
        main.removeCallbacks(heartbeat)
        listenersRegistered = false
        registrationInFlight = false
        clientReady = false
        readyNotified = false
        if (wantsDispatch) scheduleRegistrationRetry("眼镜 SDK 断开，重试绑定")
    }

    private fun bind() {
        if (released) return
        runCatching {
            if (GlassSdk.isReady()) { bound(); return }
            if (binding) return
            binding = true
            GlassSdk.bindSecurityService(context, object : IServiceConnectionCallback {
                override fun onServiceConnected() { main.post { bound() } }
                override fun onServiceDisconnected() { main.post { disconnected() } }
                override fun onBindingDied() { main.post { disconnected() } }
            })
            main.postDelayed({
                if (binding && !released) {
                    binding = false
                    onStatus("企业 SDK 未就绪，请核对系统与服务")
                }
            }, 8_000L)
        }.onFailure {
            binding = false
            onStatus("企业 SDK 不可用，请检查系统版本")
        }
    }

    private fun register() {
        if (released || listenersRegistered || registrationInFlight) return
        val messageService = runCatching { GlassSdk.getGlassMessageService() }.getOrNull() ?: run {
            scheduleRegistrationRetry("眼镜消息服务尚未就绪，等待 SDK 回调重试")
            return
        }
        registrationInFlight = true
        runCatching {
            GlassSdk.registerClient(rokidClientId, clientCallback)
            messageService.setMessageListener(messageListener)
            listenersRegistered = true
            main.removeCallbacks(registrationTimeout)
            main.postDelayed(registrationTimeout, 10_000)
            onStatus("眼镜消息监听已注册，等待 SDK client 就绪")
            // registerClient is asynchronous. If the callback was delivered
            // synchronously, the posted callback will see listenersRegistered;
            // otherwise notifyReady is called by clientCallback.onReady().
            notifyReady()
        }.onFailure {
            if (!released) {
                // Registration can fail after the message listener has been
                // attached. Remove it before retrying, otherwise every
                // reconnect may deliver the same payload multiple times.
                runCatching { messageService.removeMessageListener(messageListener) }
                listenersRegistered = false
                scheduleRegistrationRetry("眼镜消息监听注册失败：${it.message.orEmpty()}；正在重试")
            }
        }
        registrationInFlight = false
    }

    private fun notifyReady() {
        if (released || !listenersRegistered || !clientReady || readyNotified) return
        readyNotified = true
        retries = 0
        main.removeCallbacks(registrationTimeout)
        onStatus("眼镜端已就绪，等待任务")
        main.removeCallbacks(heartbeat)
        main.post(heartbeat)
        onReady()
    }

    /** Periodically expose real device liveness; this is not a task ACK. */
    private fun sendHeartbeat() {
        val deviceId = sessionId
        val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val battery = batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ?.takeIf { it in 0..100 }
        if (battery == null) {
            // BatteryManager returns Integer.MIN_VALUE when the property is not
            // supported. Never turn an unknown reading into 0%, because the
            // phone UI would present that as a real low-battery warning. Keep
            // the next scheduled heartbeat as the retry point.
            onStatus("无法读取眼镜电量，本次心跳已跳过")
            return
        }
        val appVersion = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty().ifBlank { "unknown" }
        val envelope = ProtocolEnvelope(
            type = "device.heartbeat",
            sentAt = now(),
            deviceId = deviceId,
            payload = ProtocolCodec.json(DeviceHeartbeatPayload(appVersion, "ready", battery)),
        )
        sendControlEnvelope(envelope, "SecurityPhone", "device.heartbeat")
    }

    fun sendTaskAck(taskId: String, accepted: Boolean = true, reason: String? = null, retryable: Boolean = false) {
        send("task.ack", taskId, ProtocolCommandIds.taskAck(taskId, accepted), TaskAckPayload(accepted, reason, retryable))
    }

    fun sendMetadata(taskId: String, photo: PhotoUploadPayload) {
        send("photo.upload", taskId, ProtocolCommandIds.photoUpload(photo.photoId), photo)
    }

    fun sendTaskStart(taskId: String) {
        send("task.start", taskId, ProtocolCommandIds.taskStart(taskId), mapOf("accepted" to true))
    }

    fun sendTaskPause(taskId: String) {
        send("task.pause", taskId, ProtocolCommandIds.taskPause(taskId), mapOf("accepted" to true))
    }

    fun sendTaskResume(taskId: String) {
        send("task.resume", taskId, ProtocolCommandIds.taskResume(taskId), mapOf("accepted" to true))
    }

    fun sendStepComplete(taskId: String, payload: StepCompletePayload) {
        send("step.complete", taskId, ProtocolCommandIds.stepComplete(taskId, payload.expectedStepId, payload.revision), payload)
    }

    fun sendStepDraft(taskId: String, payload: StepDraftPayload) {
        // Drafts are best-effort and may be emitted repeatedly as the user
        // leaves/re-enters the Activity. They never advance the step.
        send("step.draft", taskId, "draft-$taskId-${payload.expectedStepId}-${payload.revision}-${System.currentTimeMillis()}", payload)
    }

    private fun send(type: String, taskId: String, commandId: String, payload: Any) {
        if (released) return
        val envelope = ProtocolEnvelope(
            type = type,
            commandId = commandId,
            taskId = taskId,
            sentAt = now(),
            payload = ProtocolCodec.json(payload),
        )
        sendControlEnvelope(envelope, "SecurityPhone", type)
    }

    private fun sendControlEnvelope(envelope: ProtocolEnvelope, clientId: String, label: String) {
        if (released) return
        val service = runCatching { GlassSdk.getGlassMessageService() }.getOrNull() ?: run {
            onStatus("$label 未发送：消息服务不可用")
            return
        }
        val message = ProtocolCodec.encode(envelope)
        val classicReady = runCatching {
            GlassSdk.getClassicBluetoothService()?.isConnect() == true
        }.getOrDefault(false)
        if (classicReady) {
            runCatching {
                service.sendTextMessageByClassicBTWithClient(message, clientId)
            }.onSuccess {
                if (!released && label != "device.heartbeat") onStatus("已交蓝牙，等业务回执")
            }.onFailure { error ->
                if (!released) onStatus("$label 发送失败：${error.message.orEmpty()}")
            }
            return
        }
        val p2p = runCatching { GlassSdk.getP2PGoService() }.getOrNull() ?: run {
            onStatus("$label 未发送：蓝牙和 P2P 消息通道均未连接")
            return
        }
        val answered = java.util.concurrent.atomic.AtomicBoolean()
        main.postDelayed({
            if (!released && answered.compareAndSet(false, true)) onStatus("P2P 状态查询超时")
        }, 8_000)
        runCatching {
            p2p.isConnect(object : P2pResultCallback.Stub() {
                override fun onResult(connected: Boolean) {
                    if (released || !answered.compareAndSet(false, true)) return
                    if (!connected) {
                        onStatus("$label 未发送：蓝牙和 P2P 消息通道均未连接")
                        return
                    }
                    runCatching {
                        service.sendTextMessageByP2PWithClient(message, clientId)
                    }.onSuccess {
                        if (!released && label != "device.heartbeat") onStatus("已交 P2P，等业务回执")
                    }.onFailure { error ->
                        if (!released) onStatus("$label P2P 发送失败：${error.message.orEmpty()}")
                    }
                }
            })
        }.onFailure { error ->
            if (!released) onStatus("$label P2P 状态查询失败：${error.message.orEmpty()}")
        }
    }

    fun release() {
        released = true
        main.removeCallbacks(heartbeat)
        main.removeCallbacksAndMessages(null)
        if (listenersRegistered) {
            runCatching { GlassSdk.getGlassMessageService()?.removeMessageListener(messageListener) }
        }
        listenersRegistered = false
        registrationInFlight = false
        clientReady = false
        readyNotified = false
        runCatching {
            if (GlassSdk.isReady() || binding) GlassSdk.release()
        }
    }

}
