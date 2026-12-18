package com.inspection.demo.protocol

import org.junit.Assert.*
import org.junit.Test

class GuardRegressionTest {
    private val asset = InspectionStep("asset", "asset_check", "确认", "核对", StepRequirements())
    private val mode = InspectionStep("mode", "photo_check", "模式", "填写", StepRequirements(resultRequired = true),
        listOf(ReadingField("mode", "模式", "select", options = listOf("自动", "手动"), expected = "自动")))
    private val review = InspectionStep("review", "review_submit", "提交", "核对", StepRequirements())
    private val task = TaskDispatchPayload(InspectionTemplate("test", "巡检", 1),
        InspectionAsset("a", "ID-A", "设备", "机房"), InspectionAssignee("u", "工人"),
        listOf(asset, mode, review), InspectionSchedule("2026-12-18", "03:00", "夜班"))
    private val done = StepCompletePayload("mode", 2, "normal", mapOf("mode" to "自动"), confirmed = true)
    private fun checkStep(value: StepCompletePayload, category: String? = null) = TaskGuard.validateStepCompletion(
        task.copy(template = task.template.copy(category = category)), value, setOf("asset"), emptyMap())

    @Test fun resultIsBoundToCategoryAndReasonDoesNotDependOnTemplateFlag() {
        val inactive = done.copy(result = "not_applicable", note = "无此设备", readings = emptyMap())
        assertTrue(checkStep(inactive, "暖通").isEmpty())
        assertTrue(checkStep(inactive, "电气").isNotEmpty())
        assertTrue(checkStep(inactive.copy(result = "standby")).isNotEmpty())
        assertTrue(checkStep(inactive.copy(note = " "), "暖通").isNotEmpty())
        assertTrue(checkStep(done.copy(result = "abnormal")).isNotEmpty())
        assertTrue(checkStep(done.copy(faultTime = "03:12")).isNotEmpty())
    }

    @Test fun invalidSelectorsAreNeverReadingsEvenWithNote() {
        for (value in listOf("", "手动 ", "任意值")) {
            assertTrue(checkStep(done.copy(readings = mapOf("mode" to value), result = "abnormal", note = "说明")).isNotEmpty())
        }
        assertTrue(checkStep(done.copy(readings = mapOf("mode" to "手动"))).isNotEmpty())
        assertTrue(checkStep(done.copy(readings = mapOf("mode" to "手动"), result = "abnormal", note = "人工")).isEmpty())
    }

    @Test fun cannotAddAFuturePhotoOrAckWithoutEvidenceOfOriginalCommit() {
        val photo = PhotoUploadPayload("p1", "mode", "p1.png", "image/png", 1, 1)
        assertTrue(TaskGuard.validatePhotoMetadata(task, photo, emptySet(), emptyMap()).isNotEmpty())
        assertTrue(TaskGuard.validatePhotoMetadata(task, photo, setOf("asset"), emptyMap()).isEmpty())
        assertTrue(TaskGuard.validateStepCompletion(task, done, setOf("asset", "mode"), emptyMap()).isNotEmpty())
        assertFalse(TaskGuard.acceptsStepCompletion(task, done.copy(revision = 1), setOf("asset", "mode")))
        assertFalse(TaskGuard.acceptsStepDraft(task, StepDraftPayload("mode", 1), setOf("asset")))
    }

    @Test fun sameOutcomeForNewRequestSurvivesLedgerRestore() {
        fun rejection(id: String) = ProtocolEnvelope("step.ack", commandId = ProtocolCommandIds.stepAck("t", "mode", 2, false),
            taskId = "t", sentAt = "2026-12-18T03:12:00+08:00", payload = ProtocolCodec.json(mapOf(
                "expectedStepId" to "mode", "revision" to 2, "accepted" to false, "requestId" to id)))
        val ledger = ProtocolReplayLedger()
        assertTrue(ledger.remember(rejection("old")))
        val recovered = ProtocolReplayLedger(ledger.snapshot())
        assertTrue(recovered.remember(rejection("new")))
        assertFalse(recovered.remember(rejection("new")))
    }

    @Test fun dispatchMustHaveAManuallyEnterableCode() {
        fun errors(code: String) = TaskGuard.validateDispatch(task.copy(asset = task.asset.copy(code = code)))
        assertTrue(errors("机柜-01").isEmpty())
        assertTrue(errors("T".repeat(257)).any { "资产码" in it })
        assertTrue(errors("A🎁B").any { "资产码" in it })
    }

    @Test fun jsonStringsAreNotNumbersOrBooleans() {
        val ack = ProtocolEnvelope("step.ack", taskId = "t", sentAt = "2026-12-18T03:12:00+08:00",
            commandId = ProtocolCommandIds.stepAck("t", "mode", 2, true))
        for ((key, value) in listOf("accepted" to "true", "revision" to "2", "revision" to 2.5, "revision" to 0)) {
            val malformed = ProtocolCodec.json(mapOf("expectedStepId" to "mode", "revision" to 2, "accepted" to true, key to value))
            assertTrue(runCatching { ProtocolCodec.payload(ack.copy(payload = malformed), StepAckPayload::class.java) }.isFailure)
        }
    }

    @Test fun leaseWithMissingTimestampCanRecoverAndTerminalStatesStayTerminal() {
        val interrupted = InspectionSyncEntry("t", "t", "{}", 1, state = InspectionSyncEntry.STATE_SENDING)
        assertEquals(InspectionSyncEntry.STATE_FAILED, InspectionSyncQueue.recoverStaleSending(listOf(interrupted), 999).single().state)
        for (state in listOf(InspectionSyncEntry.STATE_SUCCEEDED, InspectionSyncEntry.STATE_REJECTED)) {
            val terminal = listOf(interrupted.copy(state = state))
            assertEquals(terminal, InspectionSyncQueue.markSending(terminal, "t"))
            assertEquals(terminal, InspectionSyncQueue.markFailed(terminal, "t", 42, "late"))
        }
    }
}
