package com.inspection.demo.protocol

/** Only pass trusted, locally linked replacements. Check their files lazily, by step. */
class RecheckEvidence(val id: String, val task: TaskDispatchPayload, val covers: (String) -> Boolean)

/**
 * Follow an obligation through successive retakes. An unrelated photo, a legacy retake
 * without a checklist, or a new loss on a different step cannot discharge it.
 * Caller decides which jobs are eligible and whether their evidence is still intact.
 */
fun remainingPhotoSteps(
    sourceId: String,
    missing: Set<String>,
    replacements: Collection<RecheckEvidence>,
): Set<String> {
    if (missing.isEmpty() || replacements.isEmpty()) return missing
    val children = replacements.groupBy { it.task.recheckOf }
    fun covered(step: String): Boolean {
        val pending = ArrayDeque(listOf(sourceId))
        val seen = mutableSetOf(sourceId)
        while (pending.isNotEmpty()) {
            for (child in children[pending.removeFirst()].orEmpty()) {
                if (step !in child.task.requiredPhotoStepIds.orEmpty() || !seen.add(child.id)) continue
                if (child.covers(step)) return true
                pending.addLast(child.id)
            }
        }
        return false
    }
    return missing.filterNotTo(linkedSetOf(), ::covered)
}
