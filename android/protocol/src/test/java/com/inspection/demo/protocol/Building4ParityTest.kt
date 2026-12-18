package com.inspection.demo.protocol

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.GZIPInputStream

internal val repository = generateSequence(File(".").canonicalFile) { it.parentFile }
    .first { File(it, "seed/building4-catalog.json").isFile }

/** Unmodified Web oracle from the review kit. The classpath copy is also available without the original ZIP. */
class Building4ParityTest {
    companion object {
        private val oracle: JsonObject by lazy {
            val source = File(repository, "android/protocol/src/test/resources/Glass3_Building4_Cases.json.gz")
            val bytes = GZIPInputStream(source.inputStream()).use { it.readBytes() }
            assertEquals("c678b3b909d3bb5d6e7175318cb083af6896e648ab3dbbb6bf9d2d497fc3136b", PhotoIntegrity.sha256(bytes))
            JsonParser.parseString(bytes.toString(Charsets.UTF_8)).asJsonObject
        }
        private val seed = File(repository, "seed/building4-catalog.json")
        private val catalogFile = System.getProperty("inspection.catalog")?.let { File(it) } ?: seed
        private val catalog by lazy { Building4Catalog(catalogFile.bufferedReader()) }
        private val tasks by lazy { catalog.listTemplates().associate { option ->
            option.id to catalog.loadTask(option.id, taskId = "test-${option.id}",
                schedule = InspectionSchedule("2026-12-18", "03:00", "夜班"))
        } }
    }

    @Test fun assetMatchesReviewedSeedAndAllStepsAreReachable() {
        val signature = oracle["info"].asJsonObject["catalogSha256"].asString
        assertEquals(signature, PhotoIntegrity.sha256(seed.readBytes()))
        if (!java.lang.Boolean.getBoolean("inspection.site")) {
            assertEquals(signature, PhotoIntegrity.sha256(catalogFile.readBytes()))
            assertTrue(catalog.isDemo)
        }
        assertEquals(12, tasks.size)
        assertEquals(30, tasks.keys.flatMap { catalog.listAssets(it) }.distinctBy { it.id }.size)
        assertEquals(135, tasks.values.sumOf { it.steps.count { step -> step.type == "photo_check" } })
        assertEquals(setOf("chiller", "diesel", "parallel", "oil"), tasks.keys.filter(catalog::supportsEngineer).toSet())
        tasks.values.forEach {
            assertTrue(TaskGuard.validateDispatch(it).isEmpty())
            assertEquals(catalog.isDemo, it.demo)
            assertEquals(!catalog.isDemo, catalog.matchesSiteTask(it))
            assertFalse(catalog.matchesSiteTask(it.copy(asset = it.asset.copy(code = "modified"))))
        }
    }

    @Test fun validateEverySyntheticCaseWithTheSharedGuard() {
        var accepted = 0
        val ids = mutableSetOf<String>()
        val steps = mutableSetOf<Pair<String, String>>()
        val differences = mutableListOf<String>()
        val cases = oracle.getAsJsonArray("cases")
        cases.forEach {
            val row = it.asJsonObject
            val id = row["id"].asString
            assertTrue(ids.add(id))
            val templateId = row["templateId"].asString
            val stepId = row["stepId"].asString
            val task = tasks.getValue(templateId)
            val index = task.steps.indexOfFirst { step -> step.id == stepId }
            require(index in 1 until task.steps.lastIndex) { "Unknown item $templateId/$stepId for $id" }
            steps.add(templateId to stepId)
            val record = StepCompletePayload(
                stepId, index + 1, row["result"].asString,
                row["readings"].asJsonObject.entrySet().associate { (k, v) -> k to v.asString },
                note = row["note"].asString, confirmed = true, photoIds = emptyList(), requestId = id,
            )
            val errors = TaskGuard.validateStepCompletion(task, record, task.steps.take(index).map { s -> s.id }.toSet(), emptyMap())
            val actual = errors.isEmpty()
            val expected = row["expectedAccepted"].asBoolean
            if (actual) accepted++
            if (actual != expected) differences.add("$id $templateId/$stepId $record Web=$expected Android=$actual errors=$errors")
        }
        println("Production TaskGuard: ${ids.size} cases / ${steps.size} items, $accepted accepted, ${ids.size - accepted} rejected, ${differences.size} different")
        assertTrue(differences.joinToString("\n"), differences.isEmpty())
        assertEquals(1184, ids.size)
        assertEquals(135, steps.size)
        assertEquals(547, accepted)
        assertEquals(637, ids.size - accepted)
    }

    @Test fun createAndRoundTripEveryDispatch() {
        val expected = oracle.getAsJsonArray("dispatches").map { it.asJsonObject }
        val actual = mutableListOf<JsonObject>()
        catalog.listTemplates().forEach { option ->
            catalog.listAssets(option.id).forEach { asset ->
                catalog.listTimeSlots(option.id).forEach { slot ->
                    val id = "host-${option.id}-${asset.id}-${slot.replace(":", "")}"
                    val shift = if (slot == "03:00" || slot >= "20:00") "夜班" else "白班"
                    val schedule = InspectionSchedule("2026-12-18", slot, shift)
                    val task = catalog.loadTask(option.id, asset.id, id, schedule = schedule)
                    val envelope = ProtocolEnvelope("task.dispatch", taskId = id, commandId = ProtocolCommandIds.dispatch(id),
                        sentAt = "2026-12-18T03:00:00+08:00", payload = ProtocolCodec.json(task))
                    val decoded = ProtocolCodec.decode(ProtocolCodec.encode(envelope))
                    assertTrue(TaskGuard.validateDispatchEnvelope(decoded).isEmpty())
                    val restored = ProtocolCodec.payload(decoded, TaskDispatchPayload::class.java) as TaskDispatchPayload
                    assertTrue("$id snapshot changed", task == restored)
                    val errors = catalog.validateImportedTask(restored)
                    assertTrue("$id $errors", errors.isEmpty())
                    actual += ProtocolCodec.json(mapOf("templateId" to restored.template.id, "assetId" to restored.asset.id,
                        "schedule" to restored.schedule))
                }
            }
        }
        assertEquals(120, actual.distinct().size)
        assertEquals(expected, actual)
        println("Production catalog, codec and guard: ${actual.size} verified dispatch combinations")
    }

    @Test fun boundarySentinelsUseRealFields() {
        fun checkReading(templateId: String, stepId: String, value: String) {
            val task = tasks.getValue(templateId)
            val step = task.steps.single { it.id == stepId }
            val readings = mapOf(step.fields.single().id to value)
            fun errors(result: String, note: String?) =
                StepValidator.validate(step, result, readings, note, emptyList(), template = task.template)
            assertTrue(errors("normal", null).single().contains("不符合标准"))
            assertTrue(errors("abnormal", "临界值").isEmpty())
            assertTrue(errors("abnormal", " ").single().contains("说明"))
        }
        checkReading("diesel", "diesel-01", "手动")
        checkReading("chiller", "chiller-03", "958")
        checkReading("pump", "pump-08", "0.38")
        checkReading("pump", "pump-08", "0.6")
    }

    @Test fun sourceFieldsCannotBeReassignedButWebRevisionsRetainTheirOrder() {
        val catalog = Building4Catalog(seed.bufferedReader())
        val base = catalog.loadTask("chiller", taskId = "example", schedule = InspectionSchedule("2026-12-18", "03:00", "夜班"))
        fun rejected(task: TaskDispatchPayload) = assertTrue(catalog.validateImportedTask(task).isNotEmpty())
        rejected(base.copy(template = base.template.copy(category = "电气")))
        rejected(base.copy(template = base.template.copy(source = null)))
        rejected(base.copy(asset = base.asset.copy(code = "B4-CHILLER-2")))
        rejected(base.copy(demo = false))
        val swapped = base.copy(steps = base.steps.toMutableList().apply { java.util.Collections.swap(this, 1, 3) })
        rejected(swapped)
        val edited = swapped.copy(template = base.template.copy(version = 2))
        assertTrue(catalog.validateImportedTask(edited).isEmpty())
        val fields = edited.steps[1].fields.map { it.copy(maxExclusive = false) }
        rejected(edited.copy(steps = edited.steps.toMutableList().apply { set(1, get(1).copy(fields = fields)) }))
        val bypass = base.copy(template = base.template.copy(assetIds = listOf("tower-1")),
            asset = catalog.loadTask("tower", taskId = "tower").asset)
        rejected(bypass)
    }
}
