package com.inspection.demo.phone

import com.inspection.demo.protocol.InspectionSyncEntry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections

class InspectionServerClientTest {
    private lateinit var server: ServerSocket
    private var serverThread: Thread? = null
    @Volatile private var running = false
    private lateinit var directory: File
    private lateinit var endpoint: String
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    private val bytes = byteArrayOf(1, 2, 3, 4)
    @Volatile private var receipt = """{"id":"task-1","status":"returned","returned_by":"admin","returned_at":"2026-12-23T10:15:30Z","return_reason":"设备停用"}"""
    @Volatile private var returnBody = ""
    private var failurePath = ""
    private var failureStatus = 500
    private var receivedPhoto: ByteArray? = null
    @Volatile private var onReport: () -> Unit = {}

    @Before fun setUp() {
        requests.clear()
        directory = Files.createTempDirectory("inspection-client-").toFile()
        File(directory, "photo-1.png").writeBytes(bytes)
        server = ServerSocket(0, 8, InetSocketAddress("127.0.0.1", 0).address)
        running = true
        serverThread = Thread {
            while (running) runCatching { server.accept().use(::handle) }
        }.apply { isDaemon = true; start() }
        endpoint = "http://127.0.0.1:${server.localPort}/api/inspection/reports"
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 5000
        val input = socket.getInputStream()
        val headerBytes = ByteArrayOutputStream()
        var lastFour = 0
        while (lastFour != 0x0d0a0d0a) {
            val value = input.read()
            if (value < 0) return
            headerBytes.write(value)
            lastFour = (lastFour shl 8) or value
            require(headerBytes.size() < 16 * 1024)
        }
        val lines = headerBytes.toString("ISO-8859-1").split("\r\n")
        val first = lines.first().split(' ')
        val method = first[0]
        val path = first[1]
        val headers = lines.drop(1).filter { it.contains(':') }.associate {
            it.substringBefore(':').lowercase() to it.substringAfter(':').trim()
        }
        val length = headers["content-length"]?.toInt() ?: 0
        val bodyBytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(bodyBytes, offset, length - offset)
            if (count < 0) break
            offset += count
        }
        requests.add("$method $path")
        if (method == "PUT") receivedPhoto = bodyBytes
        if (path == "/api/inspection/reports") onReport()
        val validAuth = headers["authorization"] == "Bearer device-token"
        val validKey = path != "/api/inspection/reports" || headers["idempotency-key"] == "task-1"
        val status = if (!validAuth || !validKey) 401 else if (path == failurePath) failureStatus else 200
        if (path.endsWith("/return")) returnBody = String(bodyBytes, Charsets.UTF_8)
        val body = if (path.endsWith("/status") || path.endsWith("/return")) receipt
            else if (path.endsWith("/tasks/next")) "{\"type\":\"task.dispatch\"}" else "{}"
        val bytes = body.toByteArray()
        socket.getOutputStream().apply {
            write("HTTP/1.1 $status\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(bytes)
            flush()
        }
    }

    @After fun tearDown() {
        running = false
        server.close()
        serverThread?.join(1000)
        directory.deleteRecursively()
    }

    private fun entry(): InspectionSyncEntry {
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return InspectionSyncEntry("task-1", "task-1", """{"taskId":"task-1","steps":[{"photos":[{"photoId":"photo-1","mimeType":"image/png","sizeBytes":4,"sha256":"$sha"}]}]}""", 1)
    }

    private suspend fun upload() = InspectionServerClient.uploadBundle(endpoint, "device-token", entry(), directory, enforceHttps = false)

    @Test fun completesOnlyAfterPhotoAndFinalReceipt() = runBlocking {
        assertTrue(upload() is ReportUploadResult.Success)
        assertEquals(listOf("POST /api/inspection/reports", "PUT /api/inspection/reports/task-1/photos/photo-1", "POST /api/inspection/reports/task-1/finalize"), requests.toList())
        assertArrayEquals(bytes, receivedPhoto)
    }

    @Test fun interruptedPhotoRetriesWithoutPrematureFinalization() = runBlocking {
        failurePath = "/api/inspection/reports/task-1/photos/photo-1"
        assertTrue(upload() is ReportUploadResult.Retry)
        assertEquals(2, requests.size)
        failurePath = ""
        assertTrue(upload() is ReportUploadResult.Success)
        assertEquals(1, requests.count { it.endsWith("/finalize") })
    }

    @Test fun rejectedMetadataAndFinalizationAreNotMarkedSuccessful() = runBlocking {
        failurePath = "/api/inspection/reports"
        failureStatus = 401
        assertTrue(upload() is ReportUploadResult.PermanentFailure)
        assertEquals(1, requests.size)
        failurePath = "/api/inspection/reports/task-1/finalize"
        failureStatus = 503
        assertTrue(upload() is ReportUploadResult.Retry)
    }

    @Test fun corruptedOrMissingLocalPhotoStopsBeforeNetwork() = runBlocking {
        File(directory, "photo-1.png").writeBytes(byteArrayOf(4, 3, 2, 1))
        assertTrue(upload() is ReportUploadResult.PermanentFailure)
        File(directory, "photo-1.png").delete()
        assertTrue(upload() is ReportUploadResult.PermanentFailure)
        assertTrue(requests.isEmpty())
    }

    @Test fun replacingPhotoAfterMetadataMustNeverUploadUnverifiedBytes() = runBlocking {
        // Replace with same-length bytes during the network round trip, after the preflight hash.
        val original = File(directory, "photo-1.png")
        onReport = { original.writeBytes(byteArrayOf(4, 3, 2, 1)) }
        val result = upload()
        assertNull("Unverified bytes reached the server", receivedPhoto)
        assertEquals(listOf("POST /api/inspection/reports"), requests.toList())
        assertTrue(result is ReportUploadResult.PermanentFailure)
    }

    @Test fun productionRequiresHttpsAndDoesNotFollowRedirects() = runBlocking {
        assertTrue(InspectionServerClient.uploadBundle(endpoint, "device-token", entry(), directory) is ReportUploadResult.PermanentFailure)
        assertTrue(requests.isEmpty())
        failurePath = "/api/inspection/reports/task-1/photos/photo-1"
        failureStatus = 302
        assertTrue(upload() is ReportUploadResult.PermanentFailure)
        assertEquals(2, requests.size)
    }

    @Test fun returnRequiresConfirmedReceiptForThisTask() = runBlocking {
        suspend fun call(reason: String? = null) =
            InspectionServerClient.taskStatus(endpoint, "device-token", "task-1", reason, enforceHttps = false)
        val reply = call("设备错误").getOrThrow()
        assertEquals("returned", reply.status)
        assertEquals(ServerReturn("task-1", "设备停用", "admin", "2026-12-23T10:15:30Z"), reply.returned)
        assertEquals("""{"reason":"设备错误"}""", returnBody)
        assertEquals("returned", call().getOrThrow().status)
        assertEquals(listOf("POST /api/inspection/tasks/task-1/return", "GET /api/inspection/tasks/task-1/status"), requests.toList())
        val valid = receipt
        receipt = valid.replace("task-1", "another")
        assertTrue(call("重试").isFailure)
        receipt = valid.replace("2026-12-23T10:15:30Z", "yesterday")
        assertTrue(call().isFailure)
        receipt = """{"id":"task-1","status":"returned"}"""
        assertTrue(call("重试").isFailure)
        receipt = """{"id":"task-1","status":"received"}"""
        assertTrue(call("重试").isFailure)
        assertEquals("received", call().getOrThrow().status)
        failurePath = "/api/inspection/tasks/task-1/return"
        failureStatus = 409
        assertTrue(call("重试").isFailure)
        assertTrue(InspectionServerClient.taskStatus(endpoint, "device-token", "task-1", "不可明文").isFailure)
    }

    @Test fun taskFetchAndAckUseSameAuthenticatedApi() = runBlocking {
        val fetched = InspectionServerClient.nextTask(endpoint, "device-token", enforceHttps = false)
        assertTrue(fetched.isSuccess)
        assertTrue(fetched.getOrThrow()!!.contains("task.dispatch"))
        assertTrue(InspectionServerClient.acknowledgeTask(endpoint, "device-token", "task-1", enforceHttps = false) is ReportUploadResult.Success)
        assertEquals(listOf("GET /api/inspection/tasks/next", "POST /api/inspection/tasks/task-1/ack"), requests.toList())
    }
}
