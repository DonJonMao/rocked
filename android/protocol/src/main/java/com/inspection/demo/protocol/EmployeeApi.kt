package com.inspection.demo.protocol

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import javax.net.ssl.HttpsURLConnection

/** An operator can only open work bound to this issuing service, terminal and employee.
 * No credentials in intents, task snapshots, URLs, logs, or the generated APK. */
class EmployeeSession(
    val service: String,
    val deviceId: String,
    val employeeId: String,
    val name: String,
    internal val token: String,
    val expiresAt: String,
) {
    fun remainingMillis(): Long =
        (ProtocolCodec.instantMillis(expiresAt) - System.currentTimeMillis()).coerceIn(0, 28_800_000L)

    /** The optional Android relay uses the existing, resumable Room uploader. */
    fun tokenForReports(endpoint: String): String {
        require(endpoint == "$service/reports")
        return token
    }

    val scope: String get() = PhotoIntegrity.sha256("$service\n$deviceId\n$employeeId".toByteArray())
}

class ServiceProblem(val status: Int) : IOException("HTTP $status")

data class Assignment(val taskId: String, val payload: TaskDispatchPayload)
data class EmployeeReceipt(
    val status: String,
    val returnPending: Boolean,
    val reason: String?,
    val completed: Int,
    val requestedReason: String? = null,
)

interface EmployeeService {
    fun next(session: EmployeeSession): Assignment?
    fun status(session: EmployeeSession, task: String): EmployeeReceipt
    fun acknowledge(session: EmployeeSession, task: String)
    fun progress(session: EmployeeSession, task: String, n: Int, lastStepId: String): EmployeeReceipt
    fun requestReturn(session: EmployeeSession, task: String, reason: String): EmployeeReceipt
    fun archive(session: EmployeeSession, report: InspectionReport, file: (PhotoUploadPayload) -> File)
}

/** Blocking calls for a background executor. HTTPS restrictions also apply to test builds. */
class EmployeeApi(val service: String, private val active: () -> Boolean = { true }) : EmployeeService {
    private val gson = Gson()
    init {
        val uri = URI(service)
        require(uri.scheme == "https" && !uri.host.isNullOrEmpty() && uri.rawUserInfo == null &&
            uri.rawQuery == null && uri.rawFragment == null && uri.rawPath == "/api/inspection" &&
            uri.port in -1..65535 && uri.port != 0) { "员工服务需要 HTTPS 地址及 /api/inspection 路径" }
    }

    private fun id(raw: String) = raw.also { require(TaskGuard.identifier.matches(it)) }
    private fun JsonObject.string(key: String): String = getAsJsonPrimitive(key).also { require(it.isString) }.asString
    private fun JsonObject.optional(key: String): String? = if (!has(key) || get(key).isJsonNull) null else string(key)
    private fun json(value: Any) = gson.toJson(value).toByteArray()

    private fun call(
        session: EmployeeSession?, method: String, path: String, body: ByteArray? = null,
        mime: String = "application/json", reportId: String? = null, emptyOk: Boolean = false,
    ): String {
        require(session == null || session.service == service)
        if (!active()) throw ServiceProblem(401)
        val connection = URL(service + path).openConnection() as HttpsURLConnection
        return try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.requestMethod = method
            connection.connectTimeout = 8_000
            connection.readTimeout = 20_000
            connection.setRequestProperty("Accept", "application/json")
            if (session != null) connection.setRequestProperty("Authorization", "Bearer " + session.token)
            if (reportId != null) connection.setRequestProperty("Idempotency-Key", reportId)
            if (body != null || method == "POST") {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", mime)
                connection.setFixedLengthStreamingMode(body?.size ?: 0)
                connection.outputStream.use { if (body != null) it.write(body) }
            }
            val status = connection.responseCode
            if (status == 204 && emptyOk) return ""
            if (status !in 200..299) throw ServiceProblem(status)
            require(connection.contentType?.substringBefore(';') == "application/json")
            val output = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    require(output.size() + n <= 2 * 1024 * 1024) { "回复过大" }
                    output.write(buffer, 0, n)
                }
            }
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(output.toByteArray())).toString().also {
                require(it.isNotBlank())
            }
        } finally {
            connection.disconnect()
        }
    }

    fun signIn(terminal: String, code: String): EmployeeSession {
        require(code.matches(Regex("[0-9]{8}")))
        val response = JsonParser.parseString(call(null, "POST", "/sessions",
            json(mapOf("deviceId" to id(terminal), "code" to code)))).asJsonObject
        require(response.string("deviceId") == terminal)
        val token = response.string("token")
        require(token.matches(Regex("emp_[A-Za-z0-9_-]{43}")))
        val expiry = response.string("expiresAt")
        ProtocolCodec.checkInstant(expiry)
        return EmployeeSession(service, terminal, id(response.string("employeeId")), response.string("employeeName"), token, expiry)
    }

    fun checkSession(session: EmployeeSession) {
        val user = JsonParser.parseString(call(session, "GET", "/sessions/me")).asJsonObject
        if (user.string("employeeId") != session.employeeId || user.string("deviceId") != session.deviceId)
            throw ServiceProblem(401)
    }

    fun logout(session: EmployeeSession) {
        call(session, "POST", "/sessions/logout")
    }

    override fun next(session: EmployeeSession): Assignment? {
        val raw = call(session, "GET", "/tasks/next", emptyOk = true)
        if (raw.isEmpty()) return null
        val envelope = ProtocolCodec.decode(raw)
        require(TaskGuard.validateDispatchEnvelope(envelope).isEmpty() && envelope.deviceId == session.deviceId)
        val payload = ProtocolCodec.payload(envelope, TaskDispatchPayload::class.java) as TaskDispatchPayload
        require(payload.assignee.id == session.employeeId && payload.demo != true &&
            TaskGuard.validateDispatch(payload).isEmpty() && payload.steps.all { payload.minPhotosFor(it) <= 30 })
        return Assignment(id(requireNotNull(envelope.taskId)), payload)
    }

    override fun acknowledge(session: EmployeeSession, task: String) {
        val ack = JsonParser.parseString(call(session, "POST", "/tasks/${id(task)}/ack")).asJsonObject
        require(ack.getAsJsonPrimitive("accepted").let { it.isBoolean && it.asBoolean })
    }

    private fun receipt(raw: String, task: String): EmployeeReceipt {
        val r = JsonParser.parseString(raw).asJsonObject
        require(r.string("id") == task)
        val status = r.string("status")
        require(status in setOf("queued", "received", "returned", "completed"))
        val pending = r.optional("return_requested_at") != null && r.optional("return_rejected_at") == null &&
            status in setOf("queued", "received")
        val reason = if (status == "returned") r.string("return_reason") else r.optional("rejection_reason")
        return EmployeeReceipt(status, pending, reason, r.get("completed_steps").asInt, r.optional("requested_reason"))
    }

    override fun status(session: EmployeeSession, task: String) =
        receipt(call(session, "GET", "/tasks/${id(task)}/status"), task)

    override fun progress(session: EmployeeSession, task: String, n: Int, lastStepId: String) =
        receipt(call(session, "POST", "/tasks/${id(task)}/progress",
            json(mapOf("completedSteps" to n, "lastStepId" to lastStepId))), task)

    override fun requestReturn(session: EmployeeSession, task: String, reason: String): EmployeeReceipt {
        require(reason.isNotBlank() && reason.length <= 200)
        return receipt(call(session, "POST", "/tasks/${id(task)}/return-request", json(mapOf("reason" to reason))), task)
    }

    private fun verified(file: File, photo: PhotoUploadPayload): ByteArray {
        require(photo.sizeBytes in 1..PhotoIntegrity.maxBytes && file.isFile && file.length() == photo.sizeBytes)
        val bytes = ByteArray(photo.sizeBytes.toInt())
        DataInputStream(file.inputStream()).use {
            it.readFully(bytes)
            require(it.read() == -1)
        }
        require(PhotoIntegrity.sha256(bytes).equals(photo.sha256, ignoreCase = true))
        return bytes
    }

    /** Only invoke with an immutable report created by this session's scoped task store. */
    override fun archive(session: EmployeeSession, report: InspectionReport, file: (PhotoUploadPayload) -> File) {
        require(report.status == "completed" && report.assignee.id == session.employeeId)
        val task = id(report.taskId)
        val photos = report.steps.flatMap { step ->
            step.photos.onEach { require(it.stepId == step.step.id && it.mimeType in setOf("image/jpeg", "image/png", "image/webp")) }
        }
        // Preflight, then re-read and verify the exact bytes immediately before each PUT.
        photos.forEach { verified(file(it), it) }
        val posted = JsonParser.parseString(call(session, "POST", "/reports",
            InspectionReportCodec.encodeForUpload(report).toByteArray(), reportId = task)).asJsonObject
        require(posted.string("task_id") == task && posted.string("state") in setOf("awaiting_photos", "complete"))
        for (photo in photos) {
            val value = call(session, "PUT", "/reports/$task/photos/${id(photo.photoId)}",
                verified(file(photo), photo), photo.mimeType)
            val stored = JsonParser.parseString(value).asJsonObject
            require(stored.string("photoId") == photo.photoId && stored.string("sha256").equals(photo.sha256, true))
        }
        val final = JsonParser.parseString(call(session, "POST", "/reports/$task/finalize")).asJsonObject
        require(final.string("task_id") == task && final.string("state") == "complete" &&
            final.getAsJsonArray("missingPhotoIds").size() == 0)
    }
}
