package com.inspection.demo.protocol

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ProtocolAcceptanceTest {
    private val dir = File(repository, "protocol")
    private val timestamp = "2026-12-18T03:00:00+08:00"

    private fun message(name: String) = ProtocolCodec.decode(File(dir, "$name.example.json").readText()).also {
        assertEquals(it, ProtocolCodec.decode(ProtocolCodec.encode(it)))
    }

    private inline fun <reified T : Any> read(name: String): T = ProtocolCodec.payload(message(name), T::class.java) as T

    @Test fun exampleSessionFromAssetToFrozenReport() {
        assertEquals(87, read<DeviceHeartbeatPayload>("device-heartbeat").batteryPercent)
        val envelope = message("task-dispatch")
        assertTrue(TaskGuard.validateDispatchEnvelope(envelope).isEmpty())
        val id = requireNotNull(envelope.taskId)
        // An example may be a distinct scenario (e.g. a returned task cannot also complete).
        val sessions = mapOf("task.return" to "job-1", "device.heartbeat" to null)
        dir.listFiles().orEmpty().filter { it.name.endsWith(".example.json") }.forEach { file ->
            val sample = ProtocolCodec.decode(file.readText())
            val expected = if (sample.type == "task.dispatch" && sample.version == 2) "retake-1"
                else sessions.getOrDefault(sample.type, id)
            assertEquals(file.name, expected, sample.taskId)
        }
        val task = read<TaskDispatchPayload>("task-dispatch")
        assertTrue(TaskGuard.validateDispatch(task).isEmpty())
        assertTrue(read<TaskAckPayload>("task-ack").accepted)
        val complete = linkedMapOf<String, StepCompletePayload>()
        val photos = mutableMapOf<String, PhotoUploadPayload>()
        fun accept(name: String) {
            val completion = read<StepCompletePayload>(name)
            val errors = TaskGuard.validateStepCompletion(task, completion, complete.keys, photos)
            assertTrue(errors.joinToString(), errors.isEmpty())
            complete[completion.expectedStepId] = completion
            val ack = read<StepAckPayload>("$name-ack")
            assertTrue(ack.accepted)
            assertEquals(completion.revision, ack.revision)
            assertEquals(completion.expectedStepId, ack.expectedStepId)
            assertEquals(completion.requestId, ack.requestId)
        }
        accept("step-asset")
        val photo = read<PhotoUploadPayload>("photo-upload")
        assertTrue(TaskGuard.validatePhotoMetadata(task, photo, complete.keys, photos).isEmpty())
        assertTrue(PhotoIntegrity.validate(photo, File(dir, "photo-0001.png").readBytes()).isEmpty())
        photos[photo.photoId] = photo
        val photoAck = read<PhotoAckPayload>("photo-ack")
        assertTrue(photoAck.accepted)
        assertEquals(photo.photoId, photoAck.photoId)
        accept("step-complete")
        accept("step-review")
        assertTrue(read<TaskCompletePayload>("task-complete").accepted)
        val report = InspectionReportBuilder.build(id, task, complete, photos, message("task-complete").sentAt)
        assertEquals("completed", report.status)
        assertEquals(1, report.abnormalStepCount)
        assertTrue(report.steps.all { it.completion!!.confirmed })
        assertEquals("958", report.steps[1].completion!!.readings["condensingPressure"])
        assertEquals(photo, report.steps[1].photos.single())
        assertEquals("phone", report.mode)
        assertTrue(report.demo)
        val recheck = report.copy(mode = "local", recheckOf = "previous-job")
        assertTrue(InspectionReportCodec.encode(recheck).contains("previous-job"))
        assertFalse(InspectionReportCodec.encodeForUpload(recheck).contains("recheckOf"))
        val upload = InspectionReportCodec.encodeForUpload(report)
        assertFalse(upload.contains("requestId"))
        assertTrue(upload.contains(photo.sha256!!))
        assertFalse(upload.contains("abnormalStepCount"))
        assertTrue(InspectionReportCodec.encode(report).contains("requestId"))
    }

    @Test fun returnAndRecheckUseSeparateTaskIdentities() {
        val returned = message("task-return")
        assertEquals("job-1", returned.taskId)
        val receipt = read<TaskAckPayload>("task-return")
        assertTrue(receipt.accepted && !receipt.reason.isNullOrBlank())
        val recheck = message("task-recheck")
        val task = read<TaskDispatchPayload>("task-recheck")
        assertTrue(TaskGuard.validateDispatchEnvelope(recheck).isEmpty())
        assertTrue(TaskGuard.validateDispatch(task).isEmpty())
        assertEquals("task-building4-0001", task.recheckOf)
        assertEquals(listOf("chiller-pressure"), task.requiredPhotoStepIds)
        assertEquals(2, recheck.version)
    }

    @Test fun reportBreaksDownAttentionAndPreservesOptionalEngineer() {
        val catalog = Building4Catalog(File(repository, "seed/building4-catalog.json").bufferedReader())
        val task = catalog.loadTask("chiller", taskId = "t", schedule = InspectionSchedule("2026-12-18", "03:00", "夜班", "合成人员"))
        val restored = readTask(ProtocolCodec.json(task))
        assertEquals(task, restored)
        val statuses = listOf("abnormal", "shutdown", "standby", "not_applicable")
        val completions = statuses.mapIndexed { i, status ->
            val step = task.steps[i + 1]
            step.id to StepCompletePayload(step.id, i + 2, status, note = "说明", confirmed = true)
        }.toMap()
        val report = InspectionReportBuilder.build("t", task, completions, emptyMap(), timestamp, "local")
        assertEquals("in_progress", report.status)
        assertEquals("local", report.mode)
        assertEquals(4, report.flaggedStepCount)
        assertEquals(1, report.abnormalStepCount)
        assertEquals(1, report.shutdownStepCount)
        assertEquals(1, report.standbyStepCount)
        assertEquals(1, report.notApplicableStepCount)
        assertEquals("合成人员", report.schedule!!.engineer)
        assertFalse(InspectionReportCodec.encodeForUpload(report).contains("engineer"))
    }

    private fun readTask(body: JsonObject): TaskDispatchPayload {
        val envelope = ProtocolEnvelope("task.dispatch", commandId = "cmd-dispatch-t", taskId = "t", sentAt = timestamp, payload = body)
        return ProtocolCodec.payload(ProtocolCodec.decode(ProtocolCodec.encode(envelope)), TaskDispatchPayload::class.java) as TaskDispatchPayload
    }

    @Test fun rejectsInvalidTypesAndUnsupportedFieldDefinitions() {
        val body = message("task-dispatch").payload
        val mutations = listOf<(JsonObject) -> Unit>(
            { it["template"].asJsonObject.addProperty("version", "1") },
            { it["asset"].asJsonObject.addProperty("id", true) },
            { it["assignee"].asJsonObject.remove("name") },
            { it["steps"].asJsonArray[1].asJsonObject["requirements"].asJsonObject.addProperty("minPhotos", 1.5) },
            { it["steps"].asJsonArray[1].asJsonObject["requirements"].asJsonObject.addProperty("resultRequired", "true") },
            { it["steps"].asJsonArray[1].asJsonObject["fields"].asJsonArray[0].asJsonObject.addProperty("min", "0") },
            { it["steps"].asJsonArray[1].asJsonObject["fields"].asJsonArray[0].asJsonObject.remove("kind") },
        )
        mutations.forEachIndexed { i, change ->
            assertTrue("mutation $i", runCatching { readTask(body.deepCopy().also(change)) }.isFailure)
        }
        val task = readTask(body)
        val check = task.steps[1]
        val field = check.fields.single()
        listOf(
            field.copy(min = Double.NaN), field.copy(max = Double.POSITIVE_INFINITY),
            field.copy(kind = "number", maxExclusive = true, max = null), field.copy(min = 958.0, maxExclusive = true),
            ReadingField("mode", "模式", "select", options = listOf("手动"), expected = "自动"),
            ReadingField("mode", "模式", "select", options = listOf("手动", "手动")),
        ).forEach { badField ->
            val steps = task.steps.toMutableList().apply { set(1, check.copy(fields = listOf(badField))) }
            assertTrue(TaskGuard.validateDispatch(task.copy(steps = steps)).isNotEmpty())
        }
    }

    @Test fun rejectsMismatchedIdentitiesBadPayloadsAndDuplicateProperties() {
        val base = ProtocolCodec.encode(message("step-complete"))
        val malformed = listOf(
            base.replace("\"version\":1", "\"version\":1,\"version\":1"),
            base.replace("\"version\":1", "\"version\":\"1\""),
            base.replace("\"revision\":2", "\"revision\":3"),
            base.replace("\"revision\":2", "\"revision\":1.5"),
            base.replace("\"confirmed\":true", "\"confirmed\":1"),
            base.replace("\"958\"", "958"),
            base.replace("complete-task-building4-0001-chiller-pressure-2", "cmd-step-0002"),
            base.replace("2026-11-05", "2026-02-30"),
            base + "{}",
            "[".repeat(60) + base + "]".repeat(60),
        )
        malformed.forEachIndexed { i, raw ->
            assertNotEquals(base, raw)
            assertTrue("malformed $i", runCatching {
                ProtocolCodec.payload(ProtocolCodec.decode(raw), StepCompletePayload::class.java)
            }.isFailure)
        }
    }

    @Test fun newDispatchRejectsLegacyShiftButSnapshotRemainsDecodable() {
        val body = message("task-dispatch").payload
        body.add("schedule", ProtocolCodec.json(InspectionSchedule("2026-12-18", "03:00", "常规班")))
        val task = readTask(body)
        assertEquals("常规班", task.schedule!!.shift)
        assertTrue(TaskGuard.validateDispatch(task).any { it.contains("班次") })
        val legacy = JsonParser.parseString(ProtocolCodec.encode(message("step-complete"))).asJsonObject
        legacy["payload"].asJsonObject.remove("requestId")
        val completion = ProtocolCodec.payload(ProtocolCodec.decode(legacy.toString()), StepCompletePayload::class.java) as StepCompletePayload
        assertNull(completion.requestId)
    }

    @Test fun cabinetNeverInheritsBuildingStatusOrOptionalEvidence() {
        val base = read<TaskDispatchPayload>("task-dispatch")
        val task = base.copy(template = base.template.copy(id = "template-cabinet-inspection"))
        assertTrue(TaskGuard.validateDispatch(task).any { it.contains("照片") })
        assertEquals(listOf("normal", "abnormal"), StepValidator.allowedResults(task.template))
        val steps = task.steps.toMutableList()
        steps[1] = steps[1].copy(requirements = steps[1].requirements.copy(minPhotos = 1))
        val required = task.copy(steps = steps)
        assertTrue(TaskGuard.validateDispatch(required).isEmpty())
        val value = read<StepCompletePayload>("step-complete").copy(photoIds = emptyList())
        assertTrue(TaskGuard.validateStepCompletion(required, value, setOf("asset-confirm"), emptyMap()).single().contains("照片"))
    }

    @Test fun webEditedAssetAndReviewCanRequireBothResultAndPhotos() {
        val base = read<TaskDispatchPayload>("task-dispatch")
        val edited = base.copy(steps = base.steps.map { it.copy(requirements = StepRequirements(minPhotos = 1, resultRequired = true)) })
        assertTrue(TaskGuard.validateDispatch(edited).isEmpty())
        listOf(0, 2).forEach { index ->
            val id = edited.steps[index].id
            val earlier = edited.steps.take(index).map { it.id }.toSet()
            val metadata = read<PhotoUploadPayload>("photo-upload").copy(stepId = id)
            val record = StepCompletePayload(id, index + 1, confirmed = true, assetCode = edited.asset.code)
            val errors = TaskGuard.validateStepCompletion(edited, record, earlier, emptyMap())
            assertTrue(errors.any { it.contains("照片") })
            assertTrue(errors.any { it.contains("结果") })
            val complete = record.copy(result = "normal", photoIds = listOf(metadata.photoId))
            val photos = mapOf(metadata.photoId to metadata)
            assertTrue(TaskGuard.validateStepCompletion(edited, complete, earlier, photos).isEmpty())
            assertTrue(TaskGuard.validateStepCompletion(edited, complete.copy(confirmed = false), earlier, photos).isNotEmpty())
        }
    }
}
