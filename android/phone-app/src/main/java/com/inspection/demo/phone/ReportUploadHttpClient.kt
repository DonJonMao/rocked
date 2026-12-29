package com.inspection.demo.phone

import com.google.gson.Gson
import com.inspection.demo.protocol.InspectionReport
import com.inspection.demo.protocol.InspectionReportCodec
import com.inspection.demo.protocol.InspectionSyncEntry
import com.inspection.demo.protocol.ReportSyncPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/** Result of one report HTTP attempt, kept independent from WorkManager. */
internal sealed interface ReportUploadResult {
    data object Success : ReportUploadResult
    data class Retry(val reason: String) : ReportUploadResult
    data class PermanentFailure(val reason: String, val httpStatus: Int? = null) : ReportUploadResult
}

/**
 * Performs the concrete POST used by the WorkManager worker.
 *
 * Endpoint validation remains enabled in production. The opt-out exists only
 * for the device-free loopback test, which uses a plain local HTTP server to
 * verify request headers, body and status handling without a certificate.
 */
internal object ReportUploadHttpClient {
    suspend fun upload(
        endpoint: String,
        token: String,
        entry: InspectionSyncEntry,
        enforceHttps: Boolean = true,
    ): ReportUploadResult = withContext(Dispatchers.IO) {
        if (enforceHttps) {
            ReportSyncPolicy.endpointError(endpoint)?.let {
                return@withContext ReportUploadResult.PermanentFailure(it)
            }
        }
        val parsedUrl = runCatching { URL(endpoint) }.getOrElse { error ->
            return@withContext ReportUploadResult.PermanentFailure(error.message ?: "报告上传地址无效")
        }
        val permitted = if (enforceHttps) token.isNotBlank() && ReportOrigin.matches(entry, endpoint)
            else ReportOrigin.testLoopback(parsedUrl)
        if (!permitted) return@withContext ReportUploadResult.PermanentFailure("报告未获此服务的回传授权")
        // Transform only the authenticated local snapshot. A stripped v1 body can
        // never prove which service issued the task, even if taskId happens to match.
        val wireJson = if (!enforceHttps) entry.reportJson else runCatching {
            val snapshot = Gson().fromJson(entry.reportJson, InspectionReport::class.java)
            require(snapshot.status == "completed" && snapshot.taskId == entry.taskId &&
                snapshot.mode == "phone" && snapshot.recheckOf == null)
            InspectionReportCodec.encodeForUpload(snapshot)
        }.getOrElse { return@withContext ReportUploadResult.PermanentFailure("本地报告字段不完整") }
        runCatching {
            val connection = (parsedUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 20_000
                doOutput = true
                instanceFollowRedirects = false
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Idempotency-Key", entry.reportId)
                if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer $token")
            }
            try {
                connection.outputStream.use { output ->
                    output.write(wireJson.toByteArray(StandardCharsets.UTF_8))
                }
                val status = connection.responseCode
                // The endpoint contract is status-only. Never buffer, log or retain remote bodies.
                when (ReportSyncPolicy.classifyHttpStatus(status)) {
                    ReportSyncPolicy.Disposition.SUCCESS -> ReportUploadResult.Success
                    ReportSyncPolicy.Disposition.RETRY -> ReportUploadResult.Retry("HTTP $status")
                    ReportSyncPolicy.Disposition.REJECT -> {
                        val message = if (status in 300..399) {
                            "报告上传不允许 HTTP 重定向"
                        } else {
                            "HTTP $status"
                        }
                        ReportUploadResult.PermanentFailure(message, status)
                    }
                }
            } finally {
                connection.disconnect()
            }
        }.getOrElse { ReportUploadResult.Retry("网络请求失败") }
    }
}
