package com.inspection.demo.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportSyncPolicyTest {
    private fun entry(id: String) = InspectionSyncEntry(
        reportId = id,
        taskId = id,
        reportJson = "{}",
        enqueuedAtEpochMs = 1_000L,
    )

    @Test
    fun interruptedUploadKeepsWakeupsThroughRecoveryAndBackoffUntilAccepted() {
        val sending = InspectionSyncQueue.markSending(listOf(entry("restart")), "restart", 1_000L)

        // WorkManager can restart before the five-minute sending lease expires.
        val recent = InspectionSyncQueue.recoverStaleSending(sending, 31_000L)
        assertTrue(InspectionSyncQueue.due(recent, 31_000L).isEmpty())
        assertTrue(ReportSyncPolicy.requiresRetry(recent))

        // Recovery starts a new backoff, so even a now-stale entry is not due yet.
        val recovered = InspectionSyncQueue.recoverStaleSending(recent, 301_000L)
        assertEquals(InspectionSyncEntry.STATE_FAILED, recovered.single().state)
        assertTrue(InspectionSyncQueue.due(recovered, 301_000L).isEmpty())
        assertTrue(ReportSyncPolicy.requiresRetry(recovered))

        assertEquals(listOf("restart"), InspectionSyncQueue.due(recovered, 331_000L).map { it.reportId })
        val retried = InspectionSyncQueue.markSending(recovered, "restart", 331_000L)
        val accepted = InspectionSyncQueue.markSucceeded(retried, "restart")
        assertFalse(ReportSyncPolicy.requiresRetry(accepted))
    }

    @Test
    fun earlyWakeupCannotFinishAReportStillInLongBackoff() {
        var failed = listOf(entry("offline"))
        repeat(12) {
            failed = InspectionSyncQueue.markFailed(failed, "offline", 1_000L, "offline")
        }
        // WorkManager caps its own backoff below the queue's six-hour cap.
        val earlyWakeup = 1_000L + 5L * 60L * 60L * 1_000L
        assertTrue(InspectionSyncQueue.due(failed, earlyWakeup).isEmpty())
        assertTrue(ReportSyncPolicy.requiresRetry(failed))
        assertEquals(1, InspectionSyncQueue.due(failed, failed.single().nextAttemptAtEpochMs).size)
    }

    @Test
    fun finishingDueReportRetainsWakeupForAnotherDelayedReport() {
        val delayed = InspectionSyncQueue.markFailed(listOf(entry("delayed")), "delayed", 1_000L, "offline")
        val queue = delayed + entry("ready")
        assertEquals(listOf("ready"), InspectionSyncQueue.due(queue, 2_000L).map { it.reportId })
        val afterBatch = InspectionSyncQueue.markSucceeded(queue, "ready")
        assertTrue(InspectionSyncQueue.due(afterBatch, 2_000L).isEmpty())
        assertTrue(ReportSyncPolicy.requiresRetry(afterBatch))
    }

    @Test
    fun emptyAndTerminalQueuesStopButNewReportsStillWake() {
        assertFalse(ReportSyncPolicy.requiresRetry(emptyList()))
        val accepted = InspectionSyncQueue.markSucceeded(listOf(entry("accepted")), "accepted")
        val rejected = InspectionSyncQueue.markRejected(listOf(entry("rejected")), "rejected", "HTTP 400")
        assertFalse(ReportSyncPolicy.requiresRetry(accepted + rejected))
        assertTrue(ReportSyncPolicy.requiresRetry(accepted + rejected + entry("new")))
    }

    @Test
    fun endpointRequiresHttpsHostAndNoUserInfo() {
        assertNull(ReportSyncPolicy.endpointError("https://inspection.example.com/api/reports"))
        assertTrue(ReportSyncPolicy.endpointError("http://inspection.example.com/api")!!.contains("HTTPS"))
        assertTrue(ReportSyncPolicy.endpointError("https:///missing-host")!!.contains("主机名"))
        assertTrue(ReportSyncPolicy.endpointError("https://user:secret@inspection.example.com/api")!!.contains("用户信息"))
        assertTrue(ReportSyncPolicy.endpointError(" ")!!.contains("为空"))
    }

    @Test
    fun statusClassificationMatchesQueueSemantics() {
        assertEquals(ReportSyncPolicy.Disposition.SUCCESS, ReportSyncPolicy.classifyHttpStatus(200))
        assertEquals(ReportSyncPolicy.Disposition.SUCCESS, ReportSyncPolicy.classifyHttpStatus(299))
        assertEquals(ReportSyncPolicy.Disposition.REJECT, ReportSyncPolicy.classifyHttpStatus(302))
        assertEquals(ReportSyncPolicy.Disposition.RETRY, ReportSyncPolicy.classifyHttpStatus(408))
        assertEquals(ReportSyncPolicy.Disposition.RETRY, ReportSyncPolicy.classifyHttpStatus(429))
        assertEquals(ReportSyncPolicy.Disposition.RETRY, ReportSyncPolicy.classifyHttpStatus(503))
        assertEquals(ReportSyncPolicy.Disposition.REJECT, ReportSyncPolicy.classifyHttpStatus(400))
    }
}
