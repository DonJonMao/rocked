package com.inspection.demo.phone

import com.google.gson.JsonParser
import com.inspection.demo.protocol.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Optional end-to-end check against the real HTTPS server, never enabled by default. */
class InspectionServerLiveTest {
    @Test fun actualKotlinCodecAndUploaderArchiveServerIssuedTask() = runBlocking {
        assumeTrue(System.getenv("ROCKED_LIVE_TEST") == "true")
        val origin = if (System.getenv("GLASS_TEST_DISPOSABLE") == "yes")
            checkNotNull(System.getenv("GLASS_TEST_ORIGIN")).also {
                require(it.matches(Regex("https://127[.]0[.]0[.]1:[0-9]{4,5}")) && !it.endsWith(":8443"))
            } else "https://127.0.0.1:8443"
        val endpoint = "$origin/api/inspection/reports"
        val token = checkNotNull(System.getenv("DEVICE_TOKEN"))
        val directory = File(".client-test-cache/live")
        val reference = JsonParser.parseString(File(directory, "reference-report.json").readText()).asJsonObject
        val raw = InspectionServerClient.nextTask(endpoint, token).getOrThrow()!!
        val task = TaskDispatchFileParser.parse(raw).getOrThrow()
        assertEquals(reference.get("taskId").asString, task.taskId)
        assertTrue(task.taskId.startsWith("commissioning-kotlin-"))
        assertTrue(InspectionServerClient.acknowledgeTask(endpoint, token, task.taskId) is ReportUploadResult.Success)
        val completions = linkedMapOf<String, StepCompletePayload>()
        val photos = linkedMapOf<String, PhotoUploadPayload>()
        reference.getAsJsonArray("steps").forEach { element ->
            val item = element.asJsonObject
            val envelope = ProtocolEnvelope(type = "step.complete", sentAt = "2026-11-17T00:00:00+08:00", payload = item.getAsJsonObject("completion"))
            val completion = ProtocolCodec.payload(envelope, StepCompletePayload::class.java) as StepCompletePayload
            completions[completion.expectedStepId] = completion
            item.getAsJsonArray("photos").forEach { photoJson ->
                val photo = ProtocolCodec.payload(envelope.copy(type = "photo.upload", payload = photoJson.asJsonObject), PhotoUploadPayload::class.java) as PhotoUploadPayload
                photos[photo.photoId] = photo
            }
        }
        val report = InspectionReportBuilder.build(task.taskId, task.payload, completions, photos, reference.get("generatedAt").asString)
        val json = InspectionReportCodec.encode(report)
        val entry = InspectionSyncEntry(task.taskId, task.taskId, json, 1,
            serverBinding = ReportOrigin.binding(checkNotNull(ReportOrigin.issuer(endpoint)), task.taskId, json))
        val result = InspectionServerClient.uploadBundle(endpoint, token, entry, directory)
        assertEquals(ReportUploadResult.Success, result)
        // A repeat after an uncertain response is safe all the way through finalization.
        assertEquals(ReportUploadResult.Success, InspectionServerClient.uploadBundle(endpoint, token, entry, directory))
        assertNull(InspectionServerClient.nextTask(endpoint, token).getOrThrow())
    }
}
