package com.inspection.demo.phone

import com.inspection.demo.protocol.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.io.ByteArrayOutputStream
import java.net.Socket
import kotlin.concurrent.thread
import java.nio.file.Files
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** Ephemeral HTTPS fixture. Uses the JDK trust manager and an IP SAN for the loopback listener. */
class InspectionHttpsLoopbackTest {
    private val examples = generateSequence(File(".").absoluteFile) { it.parentFile }
        .map { File(it, "protocol") }.first { File(it, "task-dispatch.example.json").isFile }
    private fun raw(name: String) = File(examples, "$name.example.json").readText()
    private fun completion(name: String) =
        ProtocolCodec.payload(ProtocolCodec.decode(raw(name)), StepCompletePayload::class.java) as StepCompletePayload

    @Test fun untrustedCertificateStopsBothClientsBeforeAnyHttpRequest() = runBlocking {
        val directory = Files.createTempDirectory("inspection-untrusted-").toFile()
        val ssl = context(directory)
        val server = ssl.serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val requests = AtomicInteger()
        val connections = AtomicInteger()
        val listener = thread(isDaemon = true) {
            while (!server.isClosed) {
                val peer = runCatching { server.accept() }.getOrNull() ?: break
                peer.use {
                    connections.incrementAndGet()
                    it.soTimeout = 4000
                    if (runCatching { it.getInputStream().read() }.getOrDefault(-1) >= 0) requests.incrementAndGet()
                }
            }
        }
        try {
            val root = "https://127.0.0.1:${server.localPort}/api/inspection"
            val api = EmployeeApi(root)
            val response = runCatching { api.signIn("local-test", "00000000") }.exceptionOrNull()
            assertTrue(response is javax.net.ssl.SSLException)
            assertTrue(InspectionServerClient.nextTask("$root/reports", UUID.randomUUID().toString()).isFailure)
        } finally {
            server.close()
            listener.join(5000)
            directory.deleteRecursively()
        }
        assertTrue(connections.get() >= 2)
        assertEquals(0, requests.get())
    }

    @Test fun verifiedHttpsArchivesRealFixtureExactlyOnceAcrossRetries() = runBlocking {
        val directory = Files.createTempDirectory("inspection-https-").toFile()
        val previous = HttpsURLConnection.getDefaultSSLSocketFactory()
        val ssl = context(directory)
        val server = ssl.serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        var listener: Thread? = null
        try {
            val endpoint = "https://127.0.0.1:${server.localPort}/api/inspection/reports"
            val token = UUID.randomUUID().toString()
            val rawTask = raw("task-dispatch")
            val task = TaskDispatchFileParser.parse(rawTask).getOrThrow()
            val id = task.taskId
            val photo = ProtocolCodec.payload(ProtocolCodec.decode(raw("photo-upload")), PhotoUploadPayload::class.java) as PhotoUploadPayload
            val steps = listOf(completion("step-asset"), completion("step-complete"), completion("step-review"))
            val report = InspectionReportBuilder.build(id, task.payload, steps.associateBy { it.expectedStepId },
                mapOf(photo.photoId to photo), "2026-12-18T03:05:00+08:00")
            val snapshot = InspectionReportCodec.encode(report)
            val entry = InspectionSyncEntry(id, id, snapshot, 1L,
                serverBinding = ReportOrigin.binding(checkNotNull(ReportOrigin.issuer(endpoint)), id, snapshot))
            val original = File(examples, photo.fileName).readBytes()
            localPhoto(directory, id, photo.photoId, photo.sha256!!, photo.mimeType).writeBytes(original)
            val acknowledged = AtomicBoolean()
            val archived = AtomicBoolean()
            val photoRequests = AtomicInteger()
            val reports = mutableSetOf<String>()
            listener = thread(isDaemon = true) {
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    socket.use { exchange ->
                        val (route, headers, bytes) = readRequest(exchange)
                        var body = byteArrayOf()
                        val status = if (headers["authorization"] != "Bearer $token") 401
                        else when (route) {
                            "GET tasks/next" -> {
                                if (!archived.get()) body = rawTask.toByteArray()
                                200
                            }
                            "POST tasks/$id/ack" -> { acknowledged.set(true); 200 }
                            "POST reports" -> {
                                val wire = bytes.decodeToString()
                                if (!acknowledged.get() || headers["idempotency-key"] != id ||
                                    "requestId" in wire || "abnormalStepCount" in wire || "958" !in wire) 422
                                else { reports.add(wire); 200 }
                            }
                            "PUT reports/$id/photos/${photo.photoId}" -> when {
                                reports.size != 1 || !bytes.contentEquals(original) -> 409
                                photoRequests.incrementAndGet() == 1 -> 503
                                else -> 200
                            }
                            "POST reports/$id/finalize" -> if (photoRequests.get() < 2) 409 else { archived.set(true); 200 }
                            else -> 404
                        }
                        exchange.getOutputStream().use { stream ->
                            stream.write("HTTP/1.1 $status MOCK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            stream.write(body)
                        }
                    }
                }
            }
            HttpsURLConnection.setDefaultSSLSocketFactory(ssl.socketFactory)
            assertTrue(InspectionServerClient.nextTask(endpoint, "wrong").isFailure)
            val incoming = InspectionServerClient.nextTask(endpoint, token).getOrThrow()!!
            assertEquals(task, TaskDispatchFileParser.parse(incoming).getOrThrow())
            assertEquals(ReportUploadResult.Success, InspectionServerClient.acknowledgeTask(endpoint, token, id))
            assertEquals(ReportUploadResult.Retry("HTTP 503"), InspectionServerClient.uploadBundle(endpoint, token, entry, directory))
            assertFalse(archived.get())
            repeat(2) {
                assertEquals(ReportUploadResult.Success, InspectionServerClient.uploadBundle(endpoint, token, entry, directory))
            }
            assertTrue(archived.get())
            assertEquals(1, reports.size)
            assertEquals(3, photoRequests.get())
            assertNull(InspectionServerClient.nextTask(endpoint, token).getOrThrow())
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(previous)
            server.close()
            listener?.join(2_000)
            directory.deleteRecursively()
        }
    }

    internal fun readRequest(socket: Socket): Triple<String, Map<String, String>, ByteArray> {
        socket.soTimeout = 5_000
        val input = socket.getInputStream()
        val header = ByteArrayOutputStream()
        var lastFour = 0
        while (lastFour != 0x0d0a0d0a) {
            val next = input.read()
            check(next >= 0 && header.size() < 16 * 1024)
            header.write(next)
            lastFour = (lastFour shl 8) or next
        }
        val lines = header.toString("ISO-8859-1").split("\r\n")
        val (method, path) = lines.first().split(' ')
        val headers = lines.drop(1).filter { ':' in it }.associate {
            it.substringBefore(':').lowercase() to it.substringAfter(':').trim()
        }
        val length = headers["content-length"]?.toInt() ?: 0
        require(length in 0..65536)
        val body = ByteArray(length)
        java.io.DataInputStream(input).readFully(body)
        return Triple(method + " " + path.removePrefix("/api/inspection/"), headers, body)
    }

    internal fun context(directory: File): SSLContext {
        val file = File(directory, "fixture.p12")
        val password = UUID.randomUUID().toString()
        val keytool = File(System.getProperty("java.home"), "bin/keytool")
        val process = ProcessBuilder(
            keytool.absolutePath, "-genkeypair", "-alias", "fixture", "-storetype", "PKCS12",
            "-keystore", file.absolutePath, "-storepass:env", "LOCAL_TEST_PASSWORD", "-keyalg", "EC",
            "-dname", "CN=localhost", "-ext", "SAN=ip:127.0.0.1", "-validity", "1", "-noprompt",
        ).apply { environment()["LOCAL_TEST_PASSWORD"] = password }.start()
        check(process.waitFor() == 0)
        val store = KeyStore.getInstance("PKCS12")
        file.inputStream().use { store.load(it, password.toCharArray()) }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password.toCharArray()) }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, trust.trustManagers, null) }
    }
}
