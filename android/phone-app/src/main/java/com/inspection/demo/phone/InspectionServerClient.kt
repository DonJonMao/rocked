package com.inspection.demo.phone

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.inspection.demo.protocol.PhotoIntegrity
import com.inspection.demo.protocol.InspectionSyncEntry
import com.inspection.demo.protocol.ReportSyncPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Only Room can supply a binding. Neither the wire task nor a legacy JSON queue can provide one.
 * This digest ties a frozen local report to its issuing URL, not to a replaceable bearer token.
 * It is an integrity check within the private store, not a server signature.
 */
internal object ReportOrigin {
    fun issuer(endpoint: String): String? {
        if (ReportSyncPolicy.endpointError(endpoint) != null) return null
        val uri = runCatching { java.net.URI(endpoint) }.getOrNull() ?: return null
        if (uri.host.isNullOrBlank() || uri.rawUserInfo != null || uri.rawQuery != null ||
            uri.rawFragment != null || !uri.rawPath.endsWith("/reports")) return null
        return PhotoIntegrity.sha256(endpoint.toByteArray())
    }

    fun binding(issuer: String, taskId: String, report: String): String =
        PhotoIntegrity.sha256("$issuer\n$taskId\n$report".toByteArray())

    fun matches(entry: InspectionSyncEntry, endpoint: String): Boolean {
        val saved = entry.serverBinding ?: return false
        val issuer = issuer(endpoint) ?: return false
        return entry.reportId == entry.taskId && saved == binding(issuer, entry.taskId, entry.reportJson)
    }

    // The test-only cleartext call path is restricted to a literal loopback IP.
    fun testLoopback(url: URL) = url.protocol == "http" && url.host == "127.0.0.1" &&
        url.userInfo == null && url.query == null && url.ref == null
}

/** Server mode: keep evidence queued until JSON, every photo and final receipt succeed. */
internal object InspectionServerClient {
    private val safeId = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
    private const val MAX_PHOTO_BYTES = 10L * 1024 * 1024

    private fun reportEndpoint(endpoint: String, enforceHttps: Boolean): String {
        val url = URL(endpoint)
        require(if (enforceHttps) ReportOrigin.issuer(endpoint) != null else ReportOrigin.testLoopback(url)) {
            "请核对 HTTPS 报告地址"
        }
        require(url.path.endsWith("/reports") && url.query == null && url.ref == null) {
            "服务器同步地址必须以 /api/inspection/reports 结尾且不带查询参数"
        }
        return endpoint
    }

    suspend fun uploadBundle(
        endpoint: String,
        token: String,
        entry: InspectionSyncEntry,
        photoDirectory: File,
        enforceHttps: Boolean = true,
    ): ReportUploadResult = withContext(Dispatchers.IO) {
        val base = runCatching { reportEndpoint(endpoint, enforceHttps) }.getOrElse {
            return@withContext ReportUploadResult.PermanentFailure(it.message.orEmpty())
        }
        if (enforceHttps && (!ReportOrigin.matches(entry, base) || token.isBlank())) {
            return@withContext ReportUploadResult.PermanentFailure("本地记录未获此服务的回传授权")
        }
        val report = runCatching { JsonParser.parseString(entry.reportJson).asJsonObject }.getOrElse {
            return@withContext ReportUploadResult.PermanentFailure("本地报告 JSON 无法解析")
        }
        if (!safeId.matches(entry.taskId) || entry.reportId != entry.taskId || report.get("taskId")?.asString != entry.taskId) {
            return@withContext ReportUploadResult.PermanentFailure("本地报告任务编号不一致")
        }
        val photos = runCatching {
            report.getAsJsonArray("steps").flatMap { step ->
                step.asJsonObject.getAsJsonArray("photos").map { it.asJsonObject }
            }.map { photo ->
                val id = photo.get("photoId").asString
                require(safeId.matches(id)) { "照片编号无效" }
                val mime = photo.get("mimeType").asString
                require(mime in setOf("image/jpeg", "image/png", "image/webp"))
                val file = localPhoto(photoDirectory, entry.taskId, id, photo.get("sha256").asString, mime).canonicalFile
                require(file.parentFile == photoDirectory.canonicalFile) { "照片路径无效" }
                require(file.isFile && file.length() in 1..MAX_PHOTO_BYTES) { "照片文件缺失或超过大小限制：$id" }
                require(file.length() == photo.get("sizeBytes").asLong) { "照片大小不一致：$id" }
                val digest = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    val bytes = ByteArray(8192)
                    while (true) {
                        val count = input.read(bytes)
                        if (count < 0) break
                        digest.update(bytes, 0, count)
                    }
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                require(hash.equals(photo.get("sha256").asString, ignoreCase = true)) { "照片 SHA-256 不一致：$id" }
                Triple(id, mime, file)
            }
        }.getOrElse { return@withContext ReportUploadResult.PermanentFailure(it.message ?: "本地照片元数据无效") }
        val metadata = ReportUploadHttpClient.upload(base, token, entry, enforceHttps)
        if (metadata !is ReportUploadResult.Success) return@withContext metadata
        for ((id, mime, file) in photos) {
            val result = request("$base/${entry.taskId}/photos/$id", token, "PUT", mime, file)
            if (result.first !is ReportUploadResult.Success) return@withContext result.first
        }
        request("$base/${entry.taskId}/finalize", token, "POST").first
    }

    suspend fun nextTask(endpoint: String, token: String, enforceHttps: Boolean = true): Result<String?> = withContext(Dispatchers.IO) {
        runCatching {
            val base = reportEndpoint(endpoint, enforceHttps).removeSuffix("/reports")
            val (result, body) = request("$base/tasks/next", token, "GET")
            check(result is ReportUploadResult.Success) { failureReason(result) }
            body.takeIf(String::isNotBlank)
        }
    }

    suspend fun acknowledgeTask(endpoint: String, token: String, taskId: String, enforceHttps: Boolean = true): ReportUploadResult = withContext(Dispatchers.IO) {
        runCatching {
            require(safeId.matches(taskId)) { "任务编号无效" }
            val base = reportEndpoint(endpoint, enforceHttps).removeSuffix("/reports")
            request("$base/tasks/$taskId/ack", token, "POST").first
        }.getOrElse { ReportUploadResult.Retry(it.message.orEmpty()) }
    }

    private fun failureReason(result: ReportUploadResult) = when (result) {
        ReportUploadResult.Success -> ""
        is ReportUploadResult.Retry -> result.reason
        is ReportUploadResult.PermanentFailure -> result.reason
    }

    private fun request(url: String, token: String, method: String, mime: String? = null, file: File? = null): Pair<ReportUploadResult, String> = runCatching {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10_000
            readTimeout = 30_000
            instanceFollowRedirects = false
            if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer $token")
            if (file != null) {
                doOutput = true
                setRequestProperty("Content-Type", mime)
                setFixedLengthStreamingMode(file.length())
            } else if (method == "POST") {
                doOutput = true
                setFixedLengthStreamingMode(0)
            }
        }
        try {
            if (file != null) connection.outputStream.use { output -> file.inputStream().use { it.copyTo(output) } }
            else if (method == "POST") connection.outputStream.close()
            val status = connection.responseCode
            val body = if (method == "GET" && status in 200..299)
                connection.inputStream?.use(TaskDispatchFileParser::read).orEmpty() else ""
            val result = when (ReportSyncPolicy.classifyHttpStatus(status)) {
                ReportSyncPolicy.Disposition.SUCCESS -> ReportUploadResult.Success
                ReportSyncPolicy.Disposition.RETRY -> ReportUploadResult.Retry("HTTP $status")
                ReportSyncPolicy.Disposition.REJECT -> ReportUploadResult.PermanentFailure("HTTP $status")
            }
            result to body
        } finally { connection.disconnect() }
    }.getOrElse { ReportUploadResult.Retry("网络请求失败") to "" }

}

/** Derive a local filename from the complete evidence identity. Legacy files are read-only. */
internal fun localPhoto(
    directory: File, task: String, id: String, sha: String, mime: String, legacy: Boolean = true,
): File {
    val key = PhotoIntegrity.sha256(
        Gson().toJson(listOf(task, id, sha.lowercase())).toByteArray(),
    )
    val file = File(directory, "evidence-$key.bin")
    check(file.canonicalFile.parentFile == directory.canonicalFile)
    if (!legacy || file.exists()) return file
    val extension = when (mime) {
        "image/png" -> "png"
        "image/webp" -> "webp"
        else -> "jpg"
    }
    return directory.listFiles()?.singleOrNull {
        it.name == "$id.$extension" && it.canonicalFile.parentFile == directory.canonicalFile
    } ?: file
}
