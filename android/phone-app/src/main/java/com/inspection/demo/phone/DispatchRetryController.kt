package com.inspection.demo.phone

import com.inspection.demo.protocol.ProtocolCodec
import com.inspection.demo.protocol.TaskAckPayload
import com.inspection.demo.protocol.ProtocolCommandIds
import com.inspection.demo.protocol.ProtocolEnvelope
import com.inspection.demo.protocol.TaskDispatchPayload

/** Single-threaded retry loop; its owner supplies the main-loop timer and durable task. */
class DispatchRetryController(
    private val loadCurrent: () -> Task?,
    private val send: (Task) -> Unit,
    private val schedule: (delayMs: Long, callback: () -> Unit) -> Unit,
    private val cancel: () -> Unit,
    private val retryDelayMs: Long = 4_000L,
    private val expired: () -> Unit = {},
) {
    data class Task(
        val taskId: String, val payload: TaskDispatchPayload, val completed: Boolean = false,
        val localRecheck: Boolean = false,
    )

    private var targetTaskId: String? = null
    private var generation = 0L
    private var closed = false

    init {
        require(retryDelayMs > 0L)
    }

    /** Send the current saved task once, then retry up to three times with exponential backoff. */
    fun start() {
        if (closed) return
        val task = loadCurrent()
        if (task == null || task.completed || task.taskId.isBlank()) {
            stop()
            return
        }
        // SDK onReady and link-ready can both fire for the same connection.
        if (targetTaskId == task.taskId) return
        stop()
        targetTaskId = task.taskId
        sendAndSchedule(task, generation, 0)
    }

    /** Return true only for a matching, well-formed reply. A temporary refusal keeps one timer alive. */
    fun onAcknowledgement(envelope: ProtocolEnvelope): Boolean {
        val target = targetTaskId ?: return false
        if (closed || envelope.version != 1 || envelope.type != "task.ack" || envelope.taskId != target) return false
        val ack = runCatching { ProtocolCodec.payload(envelope, TaskAckPayload::class.java) as TaskAckPayload }
            .getOrNull() ?: return false
        if (envelope.commandId != ProtocolCommandIds.taskAck(target, ack.accepted)) return false
        if (ack.accepted || !ack.retryable) stop()
        return true
    }

    fun confirmedByStep(taskId: String) {
        if (targetTaskId == taskId) stop()
    }

    /** Invalidate callbacks that were already posted when the Activity was destroyed. */
    fun close() {
        if (closed) return
        closed = true
        stop()
    }

    fun stop() {
        generation++
        targetTaskId = null
        cancel()
    }

    private fun sendAndSchedule(task: Task, ticket: Long, attempt: Int) {
        if (attempt >= 4) {
            stop()
            expired()
            return
        }
        // The transport reports send failures itself. A synchronous throw must
        // still leave a retry scheduled, just like a lost ACK does.
        runCatching { send(task) }
        if (!isCurrent(task.taskId, ticket)) return
        schedule(retryDelayMs shl attempt) {
            if (!isCurrent(task.taskId, ticket)) return@schedule
            // Consume this timer so duplicate/late delivery cannot create a
            // second retry chain, even if cancel cannot retract a queued call.
            generation++
            val next = loadCurrent()
            if (next == null || next.completed || next.taskId != task.taskId) {
                stop()
            } else {
                sendAndSchedule(next, generation, attempt + 1)
            }
        }
    }

    private fun isCurrent(taskId: String, ticket: Long): Boolean =
        !closed && generation == ticket && targetTaskId == taskId
}
