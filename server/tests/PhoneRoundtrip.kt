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
    val token = checkNotNull(System.getenv("TEMP_DEVICE"))
    val catalog = Building4Catalog(File("seed/building4-catalog.json").bufferedReader())
    val dir = File("simulated-evidence")
    val gson = Gson()
    while (true) {
        val raw = readlnOrNull() ?: break
        val sample = gson.fromJson(raw, InspectionReport::class.java)
        val actual = checkNotNull(InspectionServerClient.nextTask(endpoint, token).getOrThrow())
        val (id, task) = TaskDispatchFileParser.parse(actual).getOrThrow()
        check(id == sample.taskId)
        val errors = catalog.validateImportedTask(task)
        check(errors.isEmpty()) { "$id: $errors" }
        check(InspectionServerClient.acknowledgeTask(endpoint, token, id) == ReportUploadResult.Success)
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
}
