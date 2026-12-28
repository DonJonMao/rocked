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

    @Test fun invalidRetakeLinkAndInvalidTargetsRejected() {
        for (ids in listOf(null, listOf(), listOf("other"), listOf("meter", "meter"))) {
            assertTrue(TaskGuard.validateDispatch(task.copy(requiredPhotoStepIds = ids)).isNotEmpty())
        }
        assertTrue(TaskGuard.validateDispatch(task.copy(recheckOf = null)).isNotEmpty())
        assertTrue(runCatching {
            ProtocolCodec.payload(dispatch(task.copy(recheckOf = "retake")), TaskDispatchPayload::class.java)
        }.isFailure)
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
        assertTrue(runCatching { parse(ack, "another") }.isFailure)
        for (bad in listOf(ack.copy(reason = " "), ack.copy(accepted = false), ack.copy(retryable = true))) {
            assertTrue(runCatching { parse(bad) }.isFailure)
        }
    }
}
