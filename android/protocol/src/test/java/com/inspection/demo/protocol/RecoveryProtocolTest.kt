package com.inspection.demo.protocol

import org.junit.Assert.*
import org.junit.Test

class RecoveryProtocolTest {
    private val task = TaskDispatchPayload(
        InspectionTemplate("test", "巡检", 1), InspectionAsset("a", "ID-A", "设备", "机房"),
        InspectionAssignee("worker", "复检人"), listOf(
            InspectionStep("asset", "asset_check", "核对", "确认", StepRequirements()),
            InspectionStep("meter", "photo_check", "仪表", "核对", StepRequirements(resultRequired = true)),
            InspectionStep("review", "review_submit", "提交", "核对", StepRequirements())
        ), InspectionSchedule("2026-12-28", "03:00", "夜班"),
        recheckOf = "original", requiredPhotoStepIds = listOf("meter")
    )
    private fun dispatch(body: TaskDispatchPayload) = ProtocolEnvelope("task.dispatch",
        taskId = "retake", commandId = ProtocolCommandIds.dispatch("retake"),
        sentAt = "2026-12-28T01:00:00Z", payload = ProtocolCodec.json(body))

    @Test fun preserveRetakeScopeAndRequirePhotoOnRightStep() {
        val envelope = ProtocolCodec.decode(ProtocolCodec.encode(dispatch(task)))
        assertEquals(task, ProtocolCodec.payload(envelope, TaskDispatchPayload::class.java))
        assertTrue(TaskGuard.validateDispatch(task).isEmpty())
        val done = StepCompletePayload("meter", 2, "normal", confirmed = true)
        val photos = mapOf("pic" to PhotoUploadPayload("pic", "meter", "pic.png", "image/png", 1, 1))
        assertTrue(TaskGuard.validateStepCompletion(task, done, setOf("asset"), photos).isNotEmpty())
        val attached = done.copy(photoIds = listOf("pic"))
        assertTrue(TaskGuard.validateStepCompletion(task, attached, setOf("asset"), photos).isEmpty())
        assertTrue(TaskGuard.validateStepCompletion(task.copy(requiredPhotoStepIds = null, recheckOf = null),
            done, setOf("asset"), emptyMap()).isEmpty())
        val report = InspectionReportBuilder.build("retake", task, mapOf("meter" to attached), photos, "2026-12-28T01:00:00Z")
        assertEquals("original", report.recheckOf)
        assertEquals(listOf("meter"), report.requiredPhotoStepIds)
        assertFalse(InspectionReportCodec.encodeForUpload(report).contains("requiredPhotoStepIds"))
    }

    @Test fun versionIsRequiredOnlyForNewRetakesAndCannotBeUsedForUnrelatedMessages() {
        val legacy = dispatch(task)
        val next = ProtocolCodec.dispatch("retake", task, legacy.sentAt)
        assertEquals(2, next.version)
        assertEquals(task, ProtocolCodec.payload(ProtocolCodec.decode(ProtocolCodec.encode(next)), TaskDispatchPayload::class.java))
        val ordinary = ProtocolCodec.dispatch("ordinary", task.copy(recheckOf = null, requiredPhotoStepIds = null), legacy.sentAt)
        assertEquals(1, ordinary.version)
        val malformed = ordinary.copy(version = 2)
        assertTrue(TaskGuard.validateDispatchEnvelope(malformed).isNotEmpty())
        assertTrue(runCatching { ProtocolCodec.decode(ProtocolCodec.encode(malformed)) }.isFailure)
        assertTrue(runCatching { ProtocolCodec.payload(next.copy(type = "task.ack"), TaskAckPayload::class.java) }.isFailure)
        assertTrue(runCatching { ProtocolCodec.dispatch("original", task, legacy.sentAt) }.isFailure)
    }

    @Test fun requestOriginalIsExplicitAndNeverAnAcceptance() {
        val ack = PhotoAckPayload("image", false, "请补回", retryable = true, requestOriginal = true)
        val response = ProtocolEnvelope("photo.ack", taskId = "retake", sentAt = "2026-12-28T01:00:00Z",
            commandId = ProtocolCommandIds.photoAck("image", false), payload = ProtocolCodec.json(ack))
        fun parse(): PhotoAckPayload = ProtocolCodec.payload(
            ProtocolCodec.decode(ProtocolCodec.encode(response)), PhotoAckPayload::class.java) as PhotoAckPayload
        assertEquals(ack, parse())
        response.payload.remove("requestOriginal")
        assertFalse(parse().requestOriginal)
        response.payload.addProperty("requestOriginal", true)
        response.payload.addProperty("retryable", false)
        assertTrue(runCatching { parse() }.isFailure)
        assertTrue(runCatching { ack.copy(accepted = true) }.isFailure)
    }

    @Test fun invalidRetakeLinkAndInvalidTargetsRejected() {
        for (ids in listOf(null, listOf(), listOf("other"), listOf("meter", "meter"))) {
            assertTrue(TaskGuard.validateDispatch(task.copy(requiredPhotoStepIds = ids)).isNotEmpty())
        }
        assertTrue(TaskGuard.validateDispatch(task.copy(recheckOf = null)).isNotEmpty())
        assertTrue(runCatching {
            ProtocolCodec.payload(dispatch(task.copy(recheckOf = "retake")), TaskDispatchPayload::class.java)
        }.isFailure)
    }

    @Test fun dateValidationIsSharedByPreviewAndDispatch() {
        for (day in listOf("", "   ", "2026-02-29", "2026-12-3", "2026-12-30T12:00")) {
            assertFalse(day, TaskGuard.validDate(day))
            val payload = task.copy(schedule = task.schedule!!.copy(date = day))
            assertTrue(TaskGuard.validateDispatch(payload).contains("巡检日期无效"))
        }
        assertTrue(TaskGuard.validDate("2028-02-29"))
    }

    @Test fun onlyExplicitlyLinkedIntactRetakesCoverEachMissingStep() {
        val due = setOf("meter", "valve")
        val damaged = RecheckEvidence("b", task) { false }
        val replacement = RecheckEvidence("c", task.copy(recheckOf = "b")) { it == "meter" }
        val legacy = RecheckEvidence("legacy", task.copy(requiredPhotoStepIds = null)) { fail(); true }
        val unrelated = RecheckEvidence("other", task.copy(recheckOf = "elsewhere")) { fail(); true }
        val attempts = listOf(replacement, legacy, unrelated)
        assertEquals(due, remainingPhotoSteps("original", due, attempts))
        assertEquals(setOf("valve"), remainingPhotoSteps("original", due, attempts + damaged))
        val cycle = RecheckEvidence("original", task.copy(recheckOf = "b")) { fail(); true }
        assertEquals(due, remainingPhotoSteps("original", due, listOf(damaged, cycle)))
    }

    @Test fun returnedReportCannotBeRequeuedOrOverwrittenByLateCompletions() {
        val jobs = listOf(InspectionSyncEntry("r", "r", "{}", 1, state = InspectionSyncEntry.STATE_RETURNED))
        with(InspectionSyncQueue) {
            assertTrue(due(jobs, Long.MAX_VALUE).isEmpty())
            assertEquals(jobs, markSending(jobs, "r"))
            assertEquals(jobs, markSucceeded(jobs, "r"))
            assertEquals(jobs, markRejected(jobs, "r", "409"))
            assertEquals(jobs, markFailed(jobs, "r", 5, "timeout"))
            assertEquals(jobs, recoverStaleSending(jobs, Long.MAX_VALUE))
        }
    }

    @Test fun returnIsBoundToItsTaskAndRequiresConfirmedReason() {
        fun parse(ack: TaskAckPayload, id: String = "retake"): Any {
            val envelope = ProtocolEnvelope("task.return", taskId = id,
                commandId = ProtocolCommandIds.taskReturn("retake"),
                sentAt = "2026-12-28T01:00:00Z", payload = ProtocolCodec.json(ack))
            return ProtocolCodec.payload(ProtocolCodec.decode(ProtocolCodec.encode(envelope)), TaskAckPayload::class.java)
        }
        val ack = TaskAckPayload(true, "退回")
        assertEquals(ack, parse(ack))
        val replaced = ack.copy(replacementTaskId = "recheck-2")
        assertEquals(replaced, parse(replaced))
        for (invalid in listOf("", "retake", "other task")) {
            assertTrue(runCatching { parse(ack.copy(replacementTaskId = invalid)) }.isFailure)
        }
        assertTrue(runCatching { parse(ack, "another") }.isFailure)
        for (bad in listOf(ack.copy(reason = " "), ack.copy(accepted = false), ack.copy(retryable = true))) {
            assertTrue(runCatching { parse(bad) }.isFailure)
        }
    }
}
