package com.inspection.demo.glass

import android.graphics.Bitmap
import android.os.Looper
import com.inspection.demo.protocol.PhotoUploadPayload
import com.rokid.security.glass3.open.sdk.GlassSdk
import com.rokid.security.glass3.sdk.base.data.media.CameraShareConfigV2
import com.rokid.security.system.server.media.ICameraPhotoCallback
import com.rokid.security.system.server.media.IMediaServer
import com.rokid.security.system.server.media.MediaCapabilityProbe
import java.io.File
import java.lang.reflect.Proxy
import java.time.Duration
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

/** Simulate only the service and its capability bit. The SDK option builder and dispatcher are real. */
@Implements(value = GlassSdk::class, isInAndroidSdk = false)
class MediaServiceStub {
    companion object {
        var service: IMediaServer? = null
        @JvmStatic @Implementation fun getGlassMediaService() = service
    }
}

@Implements(value = MediaCapabilityProbe::class, isInAndroidSdk = false)
class PhotoCapabilities {
    companion object {
        var bits = 0
        @JvmStatic @Implementation fun read(service: IMediaServer): Int {
            check(service === MediaServiceStub.service)
            return bits
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [MediaServiceStub::class, PhotoCapabilities::class],
    instrumentedPackages = ["com.rokid.security.glass3.open.sdk", "com.rokid.security.system.server.media"])
@ConscryptMode(ConscryptMode.Mode.OFF)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class CameraDiagnosticsTest {
    private val files get() = RuntimeEnvironment.getApplication().filesDir
    private val loop get() = shadowOf(Looper.getMainLooper())
    private val device by lazy { GlassPhotoCapture(files, RokidCamera) }
    private val logs = mutableListOf<Pair<PhotoUploadPayload?, String?>>()
    private var calls = 0
    private var behavior: (File, ICameraPhotoCallback) -> Unit = { _, _ -> }
    private var config: CameraShareConfigV2? = null
    private var reuse: Boolean? = null
    private var quality: Int? = null

    @Before fun setup() {
        PhotoCapabilities.bits = 4
        MediaServiceStub.service = Proxy.newProxyInstance(IMediaServer::class.java.classLoader,
            arrayOf(IMediaServer::class.java)) { _, method, args ->
            check(method.name == "takePhotoWithOptions") { method.name }
            calls++
            config = args[0] as CameraShareConfigV2
            reuse = args[1] as Boolean
            quality = args[3] as Int
            behavior(File(args[2] as String), args[4] as ICameraPhotoCallback)
        } as IMediaServer
    }

    @After fun stop() {
        device.close()
        MediaServiceStub.service = null
    }

    private fun capture(expect: String? = null, timeout: Boolean = false) {
        val request = Capture("task", "step", uuid())
        val prev = logs.size
        device.takeDetailed(request) { photo, problem -> logs.add(photo to problem?.message) }
        if (timeout) loop.idleFor(Duration.ofSeconds(31))
        for (iteration in 1..300) {
            Thread.sleep(10)
            loop.idle()
            if (logs.size > prev) break
        }
        assertEquals(prev + 1, logs.size)
        val (meta, message) = logs.last()
        val file = File(files, "photos/photo-${request.token}.jpg")
        if (expect != null) {
            assertTrue("Expected $expect, got $message", message?.contains(expect) == true)
            assertFalse(message!!.contains("secret"))
            assertFalse(message.contains(files.path))
            assertNull(meta)
            assertFalse(file.exists())
        } else {
            assertNull(message, message)
            assertEquals("step", meta!!.stepId)
            assertEquals("photo-${request.token}", meta.photoId)
            assertEquals(24, meta.width)
            assertEquals(16, meta.height)
            assertTrue(file.isFile)
        }
    }

    @Test fun refusesNoPhotoCapabilityAndMissingServiceBeforeTakingAShot() {
        PhotoCapabilities.bits = 3 // share and recording, no photo bit
        capture("V2")
        MediaServiceStub.service = null
        capture("服务")
        assertEquals(0, calls)
    }

    @Test fun vendorCodeIsRetainedWithoutPathOrVendorTextAndNoRetry() {
        behavior = { file, cb ->
            cb.onError(-467, "secret ${file.path}")
            cb.onPhoto(file.path, 24, 16, null)
        }
        capture("-467")
        val diagnostic = org.robolectric.shadows.ShadowLog.getLogsForTag("InspectionCamera").last().msg
        assertTrue(diagnostic.contains("-467"))
        assertFalse(diagnostic.contains("secret") || diagnostic.contains(files.path))
        loop.idleFor(Duration.ofMinutes(1))
        assertEquals(1, calls)
        assertEquals(1, logs.size)
        behavior = { _, _ -> throw SecurityException("secret") }
        capture("授权")
        behavior = { _, _ -> }
        capture("超时", timeout = true)
    }

    @Test fun validatesPathBytesAndCallbackDimensionsAndPreservesActualOutput() {
        fun jpeg(file: File) {
            val image = Bitmap.createBitmap(24, 16, Bitmap.Config.ARGB_8888)
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            image.recycle()
        }
        behavior = { file, cb -> cb.onPhoto(file.path + "-secret", 24, 16, null) }
        capture("路径")
        behavior = { file, cb -> file.writeText("secret"); cb.onPhoto(file.path, 24, 16, null) }
        capture("校验")
        behavior = { file, cb -> jpeg(file); cb.onPhoto(file.path, 16, 24, null) }
        capture("校验")
        behavior = { file, cb -> jpeg(file); cb.onPhoto(file.path, 24, 16, null) }
        capture()
        assertEquals(4, calls)
        assertEquals(1280, config!!.previewWidth)
        assertEquals(720, config!!.previewHeight)
        assertEquals(24, config!!.previewTargetFps)
        assertEquals(1f, config!!.zoom.zoomRatio)
        assertEquals(false, reuse)
        assertEquals(90, quality)
    }

    @Test fun cancelledAfterRenameButBeforeMainThreadDeliveryDiscardsTheUnownedFile() {
        val request = Capture("task", "step", uuid())
        val file = File(files, "photos/photo-${request.token}.jpg")
        var delivered = false
        val camera = GlassPhotoCapture(files) { output, done ->
            File("../../protocol/photo-0001.png").copyTo(output)
            done(true)
        }
        try {
            camera.take(request) { delivered = true }
            // Leave the main looper paused until the worker has enqueued delivery.
            val worker = GlassPhotoCapture::class.java.getDeclaredField("worker").apply { isAccessible = true }
                .get(camera) as java.util.concurrent.ExecutorService
            repeat(2) { worker.submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS) }
            assertTrue(file.isFile)
            camera.cancel()
            loop.idle()
            assertFalse(delivered)
            assertFalse("Unclaimed evidence must not survive cancellation", file.exists())
        } finally {
            camera.close()
        }
    }
}
