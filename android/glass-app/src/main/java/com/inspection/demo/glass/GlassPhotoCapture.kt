package com.inspection.demo.glass

import android.os.Handler
import android.os.Looper
import com.inspection.demo.protocol.EvidenceArchive
import com.inspection.demo.protocol.PhotoUploadPayload
import com.rokid.security.glass3.open.sdk.GlassSdk
import com.rokid.security.glass3.open.sdk.camera.CameraMediaOptions
import com.rokid.security.glass3.open.sdk.camera.CameraZoomSession
import com.rokid.security.glass3.sdk.base.data.media.CameraShareError
import com.rokid.security.glass3.sdk.base.data.media.CameraShareConfigV2
import com.rokid.security.glass3.sdk.base.data.media.CameraZoomConfig
import com.rokid.security.glass3.sdk.base.data.media.CameraZoomState
import com.rokid.security.system.server.message.callback.IResultCallback
import com.rokid.security.system.server.message.file.listener.FileReceiveListener
import com.rokid.security.system.server.media.ICameraPhotoCallback
import com.rokid.security.system.server.media.MediaCapabilityProbe
import com.rokid.security.system.server.wifip2p.callback.IResultCallback as P2pResultCallback
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal enum class CaptureError(val hint: String) {
    PERMISSION("相机未获授权，请核对权限和企业授权"),
    SERVICE("媒体服务不可用，请核对系统和连接"),
    CAPABILITY("设备未提供 V2 拍照，请核对系统和 OTA"),
    SDK("厂商拍照失败，请核对设备状态后重拍"),
    TIMEOUT("拍照超时，请检查相机占用后手动重拍"),
    PATH("回调路径不符，未关联照片，请重拍"),
    UNREADABLE("照片文件不可读，请核对媒体服务的私有目录写入权限"),
    INVALID("照片校验失败，请重拍并核对图像"),
    STORAGE("保存照片失败，请检查存储空间后重拍"),
}

internal sealed interface CameraResult
internal data class CaptureProblem(val error: CaptureError, val code: Int? = null) : CameraResult {
    val message get() = error.hint + (code?.let { "（错误码 $it）" } ?: "")
}
internal data class Exposure(val width: Int, val height: Int) : CameraResult
private data object FileReady : CameraResult

internal fun interface Camera {
    fun take(output: File, callback: (Boolean) -> Unit)

    /** A simple injected file source does not report dimensions. Always inspect the actual bytes. */
    fun capture(output: File, callback: (CameraResult) -> Unit) {
        take(output) { callback(if (it) FileReady else CaptureProblem(CaptureError.SDK)) }
    }
}

internal object RokidCamera : Camera {
    override fun take(output: File, callback: (Boolean) -> Unit) =
        capture(output) { callback(it is Exposure) }

    override fun capture(output: File, callback: (CameraResult) -> Unit) {
        val service = GlassSdk.getGlassMediaService()
            ?: return callback(CaptureProblem(CaptureError.SERVICE))
        if (MediaCapabilityProbe.read(service) and CameraZoomSession.CAPABILITY_PHOTO == 0) {
            return callback(CaptureProblem(CaptureError.CAPABILITY))
        }
        // Official V2 photo preset. Preview-only resolutions are not a list of JPEG output sizes.
        val config = CameraShareConfigV2(previewWidth = 1280, previewHeight = 720,
            previewTargetFps = 24, zoom = CameraZoomConfig.explicit(1f))
        CameraMediaOptions.takePhoto(config, false, output.absolutePath, 90, object : ICameraPhotoCallback.Stub() {
            override fun onPhoto(path: String?, width: Int, height: Int, state: CameraZoomState?) {
                callback(if (path != null && path != output.absolutePath) CaptureProblem(CaptureError.PATH)
                    else Exposure(width, height))
            }

            override fun onError(code: Int, reason: String?) {
                // The free-form vendor text can contain paths or device identifiers.
                val error = when (code) {
                    CameraShareError.SERVICE_UNAVAILABLE -> CaptureError.SERVICE
                    CameraShareError.CAMERA_START_TIMEOUT -> CaptureError.TIMEOUT
                    else -> CaptureError.SDK
                }
                callback(CaptureProblem(error, code))
            }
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
    private var timeout: Runnable? = null

    fun take(request: Capture, result: (PhotoUploadPayload?) -> Unit) =
        takeDetailed(request) { photo, _ -> result(photo) }

    fun takeDetailed(request: Capture, result: (PhotoUploadPayload?, CaptureProblem?) -> Unit) {
        if (owner != null) return
        owner = request
        val name = "photo-${request.token}.jpg"
        val temp = File(files, "staging/$name")
        val target = File(files, "photos/$name")
        val done = AtomicBoolean()
        fun deliver(photo: PhotoUploadPayload?, problem: CaptureProblem?) {
            if (owner !== request) {
                if (photo != null) target.delete()
                return
            }
            owner = null
            timeout?.let { main.removeCallbacks(it) }
            timeout = null
            if (problem != null) android.util.Log.w("InspectionCamera",
                "capture=${problem.error} code=${problem.code ?: "none"}")
            result(photo, problem)
        }
        timeout = Runnable {
            if (owner === request) {
                worker.execute { temp.delete() }
                deliver(null, CaptureProblem(CaptureError.TIMEOUT))
            }
        }.also { main.postDelayed(it, 30_000) }

        fun complete(response: CameraResult) {
            if (!done.compareAndSet(false, true)) return
            if (owner !== request) {
                temp.delete()
                return
            }
            try {
                worker.execute {
                    var failure = response as? CaptureProblem
                    val photo = try {
                        if (failure == null && owner === request) {
                            store(temp, target, request, response as? Exposure)
                        } else null
                    } catch (_: FileNotFoundException) {
                        failure = CaptureProblem(CaptureError.UNREADABLE)
                        null
                    } catch (_: IOException) {
                        failure = CaptureProblem(CaptureError.STORAGE)
                        null
                    } catch (_: Exception) {
                        failure = CaptureProblem(CaptureError.INVALID)
                        null
                    } finally {
                        temp.delete()
                    }
                    main.post { deliver(photo, failure) }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                // The Activity closed while the callback was returning.
                temp.delete()
            }
        }
        worker.execute {
            if (owner !== request) return@execute
            val staging = checkNotNull(temp.parentFile)
            if ((!staging.isDirectory && !staging.mkdirs()) || temp.exists()) {
                complete(CaptureProblem(CaptureError.STORAGE))
                return@execute
            }
            try {
                camera.capture(temp, ::complete)
            } catch (error: Throwable) {
                val category = when (error) {
                    is SecurityException -> CaptureError.PERMISSION
                    is UnsupportedOperationException, is LinkageError -> CaptureError.CAPABILITY
                    is IllegalStateException, is android.os.RemoteException -> CaptureError.SERVICE
                    is Exception -> CaptureError.SDK
                    else -> throw error
                }
                complete(CaptureProblem(category))
            }
        }
    }

    private fun store(temp: File, target: File, request: Capture, exposure: Exposure?): PhotoUploadPayload {
        if (!temp.isFile || !temp.canRead() || java.nio.file.Files.isSymbolicLink(temp.toPath())) {
            throw FileNotFoundException()
        }
        val meta = EvidenceArchive.describe(temp, "photo-${request.token}", request.stepId)
        if (exposure != null) {
            require(meta.mimeType == "image/jpeg" && meta.width == exposure.width && meta.height == exposure.height)
        }
        target.parentFile?.mkdirs()
        java.io.FileOutputStream(temp, true).use { it.fd.sync() }
        if (owner !== request || target.exists() || !temp.renameTo(target)) throw IOException()
        // Refuse a file changed by a late producer between initial validation and rename.
        try {
            EvidenceArchive.verify(target, meta)
        } catch (e: Exception) {
            target.delete()
            throw e
        }
        return meta
    }

    fun cancel() {
        val request = owner
        owner = null
        // Do not remove queued delivery callbacks. They discard any just-renamed stale photo.
        timeout?.let { main.removeCallbacks(it) }
        timeout = null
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
                    status("原图缺失或损坏，请核对任务记录")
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
