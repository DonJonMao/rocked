package com.inspection.demo.phone

import com.inspection.demo.protocol.ProtocolCodec
import com.inspection.demo.protocol.ProtocolCommandIds
import com.inspection.demo.protocol.ProtocolEnvelope
import com.inspection.demo.protocol.TaskAckPayload

/** A restarted glasses app announces its saved task even if the link never disconnected. */
object TaskCompletionRecovery {
    data class Snapshot(
        val taskId: String,
        val stepIds: List<String>,
        val completedStepIds: Set<String>,
    )

    /**
     * Re-send only a durable terminal state for the acknowledged task. This
     * deliberately remains repeatable: a previous task.complete may have been
     * lost after the final step ACK, leaving no step submission to retry.
     */
    fun onTaskAcknowledged(
        envelope: ProtocolEnvelope,
        loadSnapshot: (String) -> Snapshot?,
        sendTaskComplete: (String) -> Unit,
    ): Boolean {
        if (envelope.type != "task.ack") return false
        val taskId = envelope.taskId?.takeIf(String::isNotBlank) ?: return false
        val ack = runCatching {
            ProtocolCodec.payload(envelope, TaskAckPayload::class.java) as TaskAckPayload
        }.getOrNull() ?: return false
        if (!ack.accepted || envelope.commandId != ProtocolCommandIds.taskAck(taskId, true)) return false
        val state = loadSnapshot(taskId) ?: return false
        if (state.taskId != taskId || state.stepIds.isEmpty()) return false
        if (state.stepIds.any { it !in state.completedStepIds }) return false
        sendTaskComplete(taskId)
        return true
    }
}
