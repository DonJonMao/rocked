import com.google.gson.Gson
import com.inspection.demo.phone.*
import com.inspection.demo.protocol.*
import java.io.File
import kotlinx.coroutines.runBlocking
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** Separate test JVM. Pin only the disposable certificate and keep hostname validation on. */
private fun trustLoopback() {
    val certificate = File("test.crt").inputStream().use {
        CertificateFactory.getInstance("X.509").generateCertificate(it)
    }
    val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null)
        setCertificateEntry("loopback", certificate)
    }
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
    HttpsURLConnection.setDefaultSSLSocketFactory(SSLContext.getInstance("TLS").apply {
        init(null, trust.trustManagers, null)
    }.socketFactory)
}

fun main() = runBlocking {
    val port = readln().toInt()
    check(port in 1024..65535 && port != 8443 && port != 15432)
    trustLoopback()
    val endpoint = "https://127.0.0.1:$port/api/inspection/reports"
    val legacyToken = checkNotNull(System.getenv("DEVICE_TOKEN"))
    check(System.getenv("GLASS_TEST_ORIGIN") == "https://127.0.0.1:$port")
    val suite = org.junit.runner.JUnitCore.runClasses(InspectionServerLiveTest::class.java)
    check(suite.runCount == 1 && suite.ignoreCount == 0 && suite.wasSuccessful()) {
        "Optional uploader test failed: " + suite.failures.map { it.exception.javaClass.simpleName }
    }
    println("uploader-ok")
    System.out.flush()
    val employeeApi = EmployeeApi(endpoint.removeSuffix("/reports"))
    val session = employeeApi.signIn("lab-glasses", readln())
    val relay = employeeApi.signIn("lab-phone", readln())
    for (worker in listOf(session, relay)) {
        check(worker.employeeId == "temp-worker")
        employeeApi.checkSession(worker)
    }
    val catalog = Building4Catalog(File("seed/building4-catalog.json").bufferedReader())
    val dir = File("simulated-evidence")
    val gson = Gson()
    while (true) {
        val raw = readlnOrNull() ?: break
        val sample = gson.fromJson(raw, InspectionReport::class.java)
        val direct = sample.taskId.startsWith("direct-")
        val relayed = sample.taskId.startsWith("relay-")
        val worker = if (direct) session else relay
        val token = if (relayed) relay.tokenForReports(endpoint) else legacyToken
        val (id, task) = if (direct || relayed) {
            val item = checkNotNull(employeeApi.next(worker))
            item.taskId to item.payload
        } else {
            val rawTask = checkNotNull(InspectionServerClient.nextTask(endpoint, token).getOrThrow())
            val parsed = TaskDispatchFileParser.parse(rawTask).getOrThrow()
            parsed.taskId to parsed.payload
        }
        check(id == sample.taskId)
        val errors = catalog.validateImportedTask(task)
        check(errors.isEmpty()) { "$id: $errors" }
        if (direct) employeeApi.acknowledge(session, id)
        else check(InspectionServerClient.acknowledgeTask(endpoint, token, id) == ReportUploadResult.Success)
        val completed = linkedMapOf<String, StepCompletePayload>()
        val photos = linkedMapOf<String, PhotoUploadPayload>()
        for (row in sample.steps) {
            val done = checkNotNull(row.completion).copy(requestId = "phone-" + completed.size, completedAt = sample.generatedAt)
            for (photo in row.photos) {
                check(TaskGuard.validatePhotoMetadata(task, photo, completed.keys, photos).isEmpty())
                val path = localPhoto(dir, id, photo.photoId, checkNotNull(photo.sha256), photo.mimeType, legacy = false)
                val fixture = File(dir, photo.fileName).canonicalFile
                check(fixture.parentFile == dir.canonicalFile)
                fixture.copyTo(path, overwrite = true)
                photos[photo.photoId] = photo
            }
            val stepErrors = TaskGuard.validateStepCompletion(task, done, completed.keys, photos)
            check(stepErrors.isEmpty()) { "$id: ${done.expectedStepId}: $stepErrors" }
            completed[done.expectedStepId] = done
        }
        val report = InspectionReportBuilder.build(id, task, completed, photos, sample.generatedAt)
        check(report.status == "completed")
        if (direct) {
            val last = task.steps.last().id
            val receipt = employeeApi.progress(session, id, task.steps.size, last)
            check(receipt.status == "received" && receipt.completed == task.steps.size)
            repeat(if (photos.isEmpty()) 1 else 2) {
                employeeApi.archive(session, report) { File(dir, it.fileName) }
            }
            check(employeeApi.status(session, id).status == "completed")
            check(employeeApi.next(session) == null)
            println(id)
            System.out.flush()
            continue
        }
        if (relayed) {
            val receipt = employeeApi.progress(relay, id, 1, task.steps.first().id)
            check(receipt.status == "received" && receipt.completed == 1)
        }
        val json = InspectionReportCodec.encode(report)
        val entry = InspectionSyncEntry(id, id, json, 1,
            serverBinding = ReportOrigin.binding(checkNotNull(ReportOrigin.issuer(endpoint)), id, json))
        if (id == "isolated-0") {
            // These variants would be valid requests on the wire. Local provenance must stop them first.
            for (blocked in listOf(entry.copy(serverBinding = null), entry.copy(reportJson = json + " "))) {
                val result = InspectionServerClient.uploadBundle(endpoint, token, blocked, dir)
                check(result is ReportUploadResult.PermanentFailure && "回传授权" in result.reason)
            }
        }
        repeat(if (photos.isEmpty()) 1 else 2) {
            val result = InspectionServerClient.uploadBundle(endpoint, token, entry, dir)
            check(result is ReportUploadResult.Success) { "$id: $result" }
        }
        check(InspectionServerClient.nextTask(endpoint, token).getOrThrow() == null)
        println(id)
        System.out.flush()
    }
    employeeApi.logout(relay)
    check((runCatching { employeeApi.checkSession(relay) }.exceptionOrNull() as ServiceProblem).status == 401)
    employeeApi.logout(session)
    check((runCatching { employeeApi.next(session) }.exceptionOrNull() as ServiceProblem).status == 401)
}
