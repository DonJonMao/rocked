package com.inspection.demo.glass

import android.os.Handler
import android.os.Looper
import com.inspection.demo.protocol.EvidenceArchive
import com.inspection.demo.protocol.PhotoUploadPayload
import com.rokid.security.glass3.open.sdk.GlassSdk
import com.rokid.security.glass3.open.sdk.camera.CameraMediaOptions
import com.rokid.security.glass3.sdk.base.data.media.CameraShareConfigV2
import com.rokid.security.glass3.sdk.base.data.media.CameraZoomConfig
import com.rokid.security.glass3.sdk.base.data.media.CameraZoomState
import com.rokid.security.system.server.message.callback.IResultCallback
import com.rokid.security.system.server.message.file.listener.FileReceiveListener
import com.rokid.security.system.server.media.ICameraPhotoCallback
import com.rokid.security.system.server.wifip2p.callback.IResultCallback as P2pResultCallback
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal fun interface Camera {
    fun take(output: File, callback: (Boolean) -> Unit)
}

internal object RokidCamera : Camera {
    override fun take(output: File, callback: (Boolean) -> Unit) {
        check(GlassSdk.getGlassMediaService() != null)
        val config = CameraShareConfigV2(previewWidth = 1280, previewHeight = 720,
            previewTargetFps = 15, zoom = CameraZoomConfig.explicit(1f))
        CameraMediaOptions.takePhoto(config, false, output.absolutePath, 90, object : ICameraPhotoCallback.Stub() {
            override fun onPhoto(path: String?, width: Int, height: Int, state: CameraZoomState?) =
                callback(path == null || path == output.absolutePath)
            override fun onError(code: Int, reason: String?) = callback(false)
        })
    }
}

internal data class Capture(val taskId: String, val stepId: String, val token: String) {
    fun matches(job: Job?) = job?.id == taskId && job.current?.id == stepId && job.capture == token && job.editable
}

/** Only the V2 per-call callback is used. Never start or retry a camera silently. */
internal class GlassPhotoCapture(private val files: File, private val camera: Camera) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var owner: Capture? = null

    fun take(request: Capture, result: (PhotoUploadPayload?) -> Unit) {
        if (owner != null) return
        owner = request
        val name = "photo-${request.token}.jpg"
        val temp = File(files, "staging/$name")
        val done = AtomicBoolean()
        val timeout = Runnable {
            if (owner == request) {
                owner = null
                worker.execute { temp.delete() }
                result(null)
            }
        }
        main.postDelayed(timeout, 30_000)
        fun complete(success: Boolean) {
            if (!done.compareAndSet(false, true)) return
            if (owner != request) {
                temp.delete()
                return
            }
            runCatching {
                worker.execute {
                    val meta = runCatching {
                        check(success && owner == request)
                        val verified = EvidenceArchive.describe(temp, "photo-${request.token}", request.stepId)
                        val target = File(files, "photos/$name")
                        target.parentFile?.mkdirs()
                        temp.syncFile()
                        check(owner == request && !target.exists() && temp.renameTo(target))
                        verified
                    }.getOrNull()
                    temp.delete()
                    main.post {
                        if (owner == request) {
                            owner = null
                            main.removeCallbacks(timeout)
                            result(meta)
                        } else if (meta != null) File(files, "photos/$name").delete()
                    }
                }
            }
        }
        worker.execute {
            runCatching {
                temp.parentFile?.mkdirs()
                if (owner == request) camera.take(temp, ::complete)
            }.onFailure { complete(false) }
        }
    }

    private fun File.syncFile() = java.io.FileOutputStream(this, true).use { it.fd.sync() }

    fun cancel() {
        val request = owner
        owner = null
        main.removeCallbacksAndMessages(null)
        if (request != null) worker.execute { File(files, "staging/photo-${request.token}.jpg").delete() }
    }

    fun close() {
        cancel()
        worker.shutdown()
    }
}

internal enum class Route { P2P, BLUETOOTH, STREAM }

/** A callback is a channel outcome only. A photo stays queued until the phone commits and ACKs it. */
internal class PhotoRelay(
    private val transfer: (Route, File, PhotoUploadPayload, () -> Boolean, (Boolean) -> Unit) -> Unit = ::rokidTransfer,
    private val status: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val active = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val worker = Executors.newSingleThreadExecutor()
    private val retries = mutableMapOf<String, Int>()
    private var closed = false

    fun send(file: File, meta: PhotoUploadPayload, metadata: () -> Unit, manual: Boolean = false) {
        if (closed) return
        val id = meta.photoId
        if (manual) { active.remove(id); retries.remove(id) }
        if (active.containsKey(id)) return
        val attempt = retries.getOrDefault(id, 0)
        if (attempt >= 3) {
            status("照片待手机确认，请手动重发")
            return
        }
        retries[id] = attempt + 1
        val binding = uuid()
        active[id] = binding
        worker.execute {
            val valid = runCatching { EvidenceArchive.verify(file, meta) }.isSuccess
            main.post {
                if (active[id] != binding) return@post
                if (!valid) {
                    active.remove(id)
                    status("照片损坏，请重拍")
                    return@post
                }
                metadata()
                // A 1 MiB Binder budget is shared by all transactions in the process.
                val routes = Route.values().filter { it != Route.STREAM || meta.sizeBytes <= 256 * 1024L }
                fun route(index: Int) {
                    if (active[id] != binding) return
                    val delivered = AtomicBoolean()
                    fun outcome(sent: Boolean) {
                        if (!delivered.compareAndSet(false, true)) return
                        main.post relay@{
                            if (active[id] != binding) return@relay
                            if (!sent && index + 1 < routes.size) {
                                route(index + 1)
                            } else {
                                status(if (sent) "照片待手机校验" else "通道不可用，原图保留")
                                main.postDelayed({
                                    if (active[id] == binding) {
                                        active.remove(id)
                                        send(file, meta, metadata)
                                    }
                                }, 8_000L shl attempt)
                            }
                        }
                    }
                    main.postDelayed({ outcome(false) }, 15_000)
                    val validRoute = { active[id] == binding && !delivered.get() }
                    worker.execute {
                        runCatching {
                            if (validRoute()) transfer(routes[index], file, meta, validRoute, ::outcome)
                        }.onFailure { outcome(false) }
                    }
                }
                route(0)
            }
        }
    }

    fun stop(id: String) {
        active.remove(id)
        retries.remove(id)
    }

    fun close() {
        closed = true
        active.clear()
        worker.shutdownNow()
        main.removeCallbacksAndMessages(null)
    }
}

private fun rokidTransfer(route: Route, file: File, meta: PhotoUploadPayload, valid: () -> Boolean, outcome: (Boolean) -> Unit) {
    val service = checkNotNull(GlassSdk.getGlassMessageService())
    val callback = object : IResultCallback.Stub() {
        override fun onSuccess(result: Boolean) {
            if (!result || route == Route.STREAM) outcome(result)
        }
        override fun onFailed(code: Int, message: String?) = outcome(false)
    }
    val listener = object : FileReceiveListener.Stub() {
        override fun onStart() = Unit
        override fun onProgressChanged(progress: Float) = Unit
        override fun onComplete(filePath: String) = outcome(true)
        override fun onFail() = outcome(false)
        override fun onCancel() = outcome(false)
    }
    when (route) {
        Route.STREAM -> {
            require(file.length() <= 256 * 1024L)
            val data = file.inputStream().use(EvidenceArchive::readLimited)
            require(data.size <= 256 * 1024)
            if (!valid()) return
            service.sendStreamData("inspection-photo:${meta.photoId}", data, "SecurityPhone", callback)
        }
        Route.BLUETOOTH -> {
            check(GlassSdk.getClassicBluetoothService()?.isConnect() == true)
            if (!valid()) return
            checkNotNull(service.getGlassBtFileOperater()).sendFile("", file.path, listener, callback)
        }
        Route.P2P -> checkNotNull(GlassSdk.getP2PGoService()).isConnect(object : P2pResultCallback.Stub() {
            private val once = AtomicBoolean()
            override fun onResult(connected: Boolean) {
                if (!once.compareAndSet(false, true) || !valid()) return
                runCatching {
                    check(connected)
                    checkNotNull(service.getGlassFileOperater()).sendFile("", file.path, listener, callback)
                }.onFailure { outcome(false) }
            }
        })
    }
}
