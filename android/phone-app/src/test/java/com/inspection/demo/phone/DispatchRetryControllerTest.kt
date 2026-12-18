package com.inspection.demo.phone

import com.inspection.demo.protocol.InspectionAsset
import com.inspection.demo.protocol.InspectionAssignee
import com.inspection.demo.protocol.InspectionStep
import com.inspection.demo.protocol.InspectionTemplate
import com.inspection.demo.protocol.ProtocolCodec
import com.inspection.demo.protocol.ProtocolCommandIds
import com.inspection.demo.protocol.ProtocolEnvelope
import com.inspection.demo.protocol.StepRequirements
import com.inspection.demo.protocol.TaskAckPayload
import com.inspection.demo.protocol.TaskDispatchPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DispatchRetryControllerTest {
    private val payload = TaskDispatchPayload(
        InspectionTemplate("template", "巡检", 1),
        InspectionAsset("asset", "A-1", "设备", "区域"),
        InspectionAssignee("worker", "人员"),
        listOf(InspectionStep("check", "photo_check", "检查", "确认状态", StepRequirements())),
    )

    private fun ack(taskId: String, accepted: Boolean = true, retryable: Boolean = !accepted) = ProtocolEnvelope(
        type = "task.ack",
        taskId = taskId,
        commandId = ProtocolCommandIds.taskAck(taskId, accepted),
        sentAt = "2026-11-12T10:00:00+08:00",
        payload = ProtocolCodec.json(TaskAckPayload(accepted, retryable = retryable)),
    )

    private class Timer {
        var pending: (() -> Unit)? = null
        val delays = mutableListOf<Long>()
        var maxPending = 0

        fun schedule(delay: Long, callback: () -> Unit) {
            check(pending == null) { "A second timer was scheduled without cancelling the first" }
            pending = callback
            delays += delay
            maxPending = 1
        }

        fun cancel() { pending = null }

        fun fire() {
            val callback = checkNotNull(pending)
            pending = null
            callback()
        }
    }

    @Test
    fun newTaskRejectedByOldTaskAutomaticallySucceedsAfterOldFinalAckRecovery() {
        val nextTask = DispatchRetryController.Task("new-task", payload)
        val timer = Timer()
        var glassesStillOnOldTask = true
        val attempts = mutableListOf<String>()
        lateinit var controller: DispatchRetryController
        controller = DispatchRetryController(
            loadCurrent = { nextTask },
            send = {
                attempts += it.taskId
                // Exercise real wire encode/decode and immediate ACK delivery.
                controller.onAcknowledgement(ProtocolCodec.decode(ProtocolCodec.encode(ack(it.taskId, !glassesStillOnOldTask))))
            },
            schedule = timer::schedule,
            cancel = timer::cancel,
        )
        controller.start()
        assertEquals(listOf("new-task"), attempts)
        assertEquals(listOf(4_000L), timer.delays)
        // The old task's final ACK now arrives on the glasses. No phone link
        // event, Activity restart or user click occurs after this point.
        glassesStillOnOldTask = false
        timer.fire()
        assertEquals(listOf("new-task", "new-task"), attempts)
        assertNull(timer.pending)
    }

    @Test
    fun lostAckUsesBackoffAndDuplicateReadyDoesNotMultiplyTimers() {
        val task = DispatchRetryController.Task("task", payload)
        val timer = Timer()
        val attempts = mutableListOf<String>()
        val controller = DispatchRetryController({ task }, { attempts += it.taskId }, timer::schedule, timer::cancel)
        repeat(5) { controller.start() }
        assertEquals(listOf("task"), attempts)
        assertEquals(listOf(4_000L), timer.delays)
        val oldCallback = checkNotNull(timer.pending)
        timer.fire()
        oldCallback() // A callback already queued before cancellation is harmless.
        assertEquals(listOf("task", "task"), attempts)
        assertEquals(listOf(4_000L, 8_000L), timer.delays)
        assertTrue(controller.onAcknowledgement(ack("task")))
        assertNull(timer.pending)
        assertEquals(1, timer.maxPending)
    }

    @Test
    fun staleNegativeMalformedAndUnrelatedAcksDoNotStopTheCurrentRetry() {
        val task = DispatchRetryController.Task("task", payload)
        val timer = Timer()
        var attempts = 0
        val controller = DispatchRetryController({ task }, { attempts++ }, timer::schedule, timer::cancel)
        controller.start()
        val valid = ack("task")
        val badAcks = listOf(
            ack("old-task"), ack("old-task", false, false), valid.copy(type = "task.start"),
            valid.copy(commandId = "wrong"), valid.copy(version = 2),
            valid.copy(payload = ProtocolCodec.json(mapOf("accepted" to "true"))),
            valid.copy(payload = ProtocolCodec.json(emptyMap<String, String>())),
        )
        badAcks.forEach { assertFalse(controller.onAcknowledgement(it)) }
        assertTrue(controller.onAcknowledgement(ack("task", false)))
        timer.fire()
        assertEquals(2, attempts)
        assertTrue(controller.onAcknowledgement(valid))
        assertNull(timer.pending)
    }

    @Test
    fun taskSwitchCancelsOldLoopAndOnlyExplicitStartDispatchesTheNewTask() {
        var current: DispatchRetryController.Task? = DispatchRetryController.Task("old", payload)
        val timer = Timer()
        val attempts = mutableListOf<String>()
        val controller = DispatchRetryController({ current }, { attempts += it.taskId }, timer::schedule, timer::cancel)
        controller.start()
        current = DispatchRetryController.Task("new", payload)
        timer.fire()
        assertEquals(listOf("old"), attempts)
        assertNull(timer.pending)
        controller.start()
        assertEquals(listOf("old", "new"), attempts)
        assertFalse(controller.onAcknowledgement(ack("old")))
        timer.fire()
        assertEquals(listOf("old", "new", "new"), attempts)
        current = current.copy(completed = true)
        timer.fire()
        assertNull(timer.pending)
    }

    @Test
    fun newStartAndCloseBothInvalidateAlreadyQueuedCallbacks() {
        var current: DispatchRetryController.Task? = DispatchRetryController.Task("old", payload)
        val timer = Timer()
        val attempts = mutableListOf<String>()
        val controller = DispatchRetryController({ current }, { attempts += it.taskId }, timer::schedule, timer::cancel)
        controller.start()
        val oldCallback = checkNotNull(timer.pending)
        current = DispatchRetryController.Task("new", payload)
        controller.start()
        oldCallback()
        assertEquals(listOf("old", "new"), attempts)
        val newCallback = checkNotNull(timer.pending)
        controller.close()
        newCallback()
        controller.start()
        assertFalse(controller.onAcknowledgement(ack("new")))
        assertEquals(listOf("old", "new"), attempts)
        assertNull(timer.pending)
    }

    @Test
    fun missingOrCompletedTaskStopsRetriesAndSynchronousSendFailureKeepsRetrying() {
        var current: DispatchRetryController.Task? = DispatchRetryController.Task("task", payload)
        val timer = Timer()
        var attempts = 0
        val controller = DispatchRetryController({ current }, { attempts++; error("temporary transport failure") }, timer::schedule, timer::cancel)
        controller.start()
        timer.fire()
        assertEquals(2, attempts)
        current = null
        timer.fire()
        assertNull(timer.pending)
        current = DispatchRetryController.Task("done", payload, completed = true)
        controller.start()
        assertEquals(2, attempts)
        assertNull(timer.pending)
    }

    @Test fun transientFailureUsesBoundedExponentialBackoff() {
        val task = DispatchRetryController.Task("A", payload)
        val timer = Timer()
        var sent = 0
        var expired = 0
        val controller = DispatchRetryController({ task }, { sent++ }, timer::schedule, timer::cancel, expired = { expired++ })
        controller.start()
        assertTrue(controller.onAcknowledgement(ack("A", false, true)))
        repeat(4) { timer.fire() }
        assertNull(timer.pending)
        assertEquals(4, sent)
        assertEquals(listOf(4000L, 8000L, 16000L, 32000L), timer.delays)
        assertEquals(1, expired)
    }

    @Test fun permanentRejectionAndMatchingAckStopRetries() {
        var task = DispatchRetryController.Task("A", payload)
        val timer = Timer()
        var sent = 0
        var expired = 0
        val controller = DispatchRetryController({ task }, { sent++ }, timer::schedule, timer::cancel, expired = { expired++ })
        controller.start()
        assertFalse(controller.onAcknowledgement(ack("B")))
        timer.fire()
        assertTrue(controller.onAcknowledgement(ack("A", false, false)))
        assertNull(timer.pending)
        task = task.copy(taskId = "B")
        controller.start()
        controller.confirmedByStep("A")
        assertTrue(controller.onAcknowledgement(ack("B")))
        assertNull(timer.pending)
        assertEquals(3, sent)
        assertEquals(0, expired)
    }
}
