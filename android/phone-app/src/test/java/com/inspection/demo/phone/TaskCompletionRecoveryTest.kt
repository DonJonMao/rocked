package com.inspection.demo.phone

import com.inspection.demo.protocol.ProtocolCodec
import com.inspection.demo.protocol.ProtocolCommandIds
import com.inspection.demo.protocol.ProtocolEnvelope
import com.inspection.demo.protocol.ProtocolReplayLedger
import com.inspection.demo.protocol.TaskAckPayload
import com.inspection.demo.protocol.TaskCompletePayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskCompletionRecoveryTest {
    private val snapshot = TaskCompletionRecovery.Snapshot(
        "task-1", listOf("asset", "inspection", "review"), setOf("asset", "inspection", "review"),
    )

    private fun acknowledgement(taskId: String = "task-1", accepted: Boolean = true) = ProtocolEnvelope(
        type = "task.ack",
        taskId = taskId,
        commandId = ProtocolCommandIds.taskAck(taskId, accepted),
        sentAt = "2026-11-12T10:00:00+08:00",
        payload = ProtocolCodec.json(TaskAckPayload(accepted)),
    )

    @Test
    fun glassesRestartRecoversLostTerminalNoticeWithoutAnotherStepOrLinkCallback() {
        // The final step ACK is already durable on the glasses, so there is no
        // pending step.complete. Restart emits only the ordinary saved-task ACK.
        val received = ProtocolCodec.decode(ProtocolCodec.encode(acknowledgement()))
        val sent = mutableListOf<ProtocolEnvelope>()
        val reply: (String) -> Unit = { taskId ->
            sent += ProtocolEnvelope(
                type = "task.complete",
                taskId = taskId,
                commandId = ProtocolCommandIds.taskComplete(taskId),
                sentAt = "2026-11-12T10:00:01+08:00",
                payload = ProtocolCodec.json(TaskCompletePayload(true)),
            )
        }

        assertTrue(TaskCompletionRecovery.onTaskAcknowledged(received, { snapshot }, reply))
        assertEquals("task-1", sent.single().taskId)
        assertEquals("task.complete", sent.single().type)
        val terminal = ProtocolCodec.decode(ProtocolCodec.encode(sent.single()))
        assertTrue((ProtocolCodec.payload(terminal, TaskCompletePayload::class.java) as TaskCompletePayload).accepted)

        // Another restart/duplicate ACK re-sends the same command identity;
        // the glasses' real replay ledger applies the terminal state once.
        assertTrue(TaskCompletionRecovery.onTaskAcknowledged(received, { snapshot }, reply))
        assertEquals(sent.first().commandId, sent.last().commandId)
        val ledger = ProtocolReplayLedger()
        assertTrue(ledger.remember(sent.first()))
        assertFalse(ledger.remember(sent.last()))
    }

    @Test
    fun incompleteOrMissingSnapshotCannotAnnounceCompletion() {
        val incomplete = snapshot.copy(completedStepIds = setOf("asset", "inspection", "unknown"))
        listOf(null, incomplete, snapshot.copy(stepIds = emptyList())).forEach { state ->
            assertFalse(TaskCompletionRecovery.onTaskAcknowledged(acknowledgement(), { state }) {
                throw AssertionError("An unfinished task must not receive task.complete")
            })
        }
    }

    @Test
    fun oldTaskHandshakeUsesItsOwnArchiveAfterPhoneHasAssignedAnotherTask() {
        val nextTask = snapshot.copy(taskId = "task-2", completedStepIds = emptySet())
        val saved = mapOf(snapshot.taskId to snapshot, nextTask.taskId to nextTask)
        val replies = mutableListOf<String>()
        assertTrue(TaskCompletionRecovery.onTaskAcknowledged(acknowledgement(), saved::get, replies::add))
        assertEquals(listOf("task-1"), replies)
        assertEquals(emptySet<String>(), nextTask.completedStepIds)
        assertFalse(TaskCompletionRecovery.onTaskAcknowledged(acknowledgement("task-2"), saved::get, replies::add))
        assertEquals(listOf("task-1"), replies)
    }

    @Test
    fun staleNegativeAndInvalidAcknowledgementsCannotCompleteAnotherTask() {
        val ack = acknowledgement()
        val invalid = listOf(
            acknowledgement("old-task"),
            acknowledgement(accepted = false),
            ack.copy(commandId = "wrong-command"),
            ack.copy(type = "task.start"),
            ack.copy(taskId = ""),
        )
        invalid.forEach { message ->
            assertFalse(TaskCompletionRecovery.onTaskAcknowledged(message, { snapshot }) {
                throw AssertionError("Invalid or unrelated handshake must not receive task.complete")
            })
        }
    }
}
