package com.inspection.demo.phone

import android.content.Context
import androidx.room.Room
import com.google.gson.JsonParser
import com.inspection.demo.protocol.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.File
import java.util.zip.GZIPInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class SubmissionParityTest {
    @Test fun fullReportsFromPackagedCatalogThroughRoomKeepOnlyAcceptedRawValues() = runBlocking {
        installSqliteForLinuxArm()
        val app: Context = RuntimeEnvironment.getApplication()
        val catalog = Building4Catalog(app)
        val edges = JsonParser.parseString(File("../../tests/fixtures/Glass3_Edges.json").readText()).asJsonArray
        val normal = GZIPInputStream(File("../protocol/src/test/resources/Glass3_Building4_Cases.json.gz")
            .inputStream()).use { JsonParser.parseReader(it.reader(Charsets.UTF_8)) }.asJsonObject
            .getAsJsonArray("cases").map { it.asJsonObject }.filter { it["kind"].asString == "normal" }
            .associateBy { it["stepId"].asString }
        val db = Room.inMemoryDatabaseBuilder(app, InspectionDatabase::class.java).build()
        val endpoint = "https://assigned.example.invalid/api/inspection/reports"
        val store = PhoneTaskStore(app, db)
        val queue = PhoneSyncStore(app, db, endpoint)
        try {
            for (element in edges) {
                val edge = element.asJsonObject
                val id = edge["id"].asString
                val stepId = edge["stepId"].asString
                val template = normal.getValue(stepId)["templateId"].asString
                val task = catalog.loadTask(template, taskId = id,
                    schedule = InspectionSchedule("2026-12-18", "03:00", "夜班"))
                if (catalog.isDemo) {
                    assertFalse(store.saveServerDispatch(id, task, endpoint).accepted)
                    assertTrue(store.saveDispatch(id, task).accepted)
                } else {
                    assertFalse(store.saveServerDispatch(id, task.copy(asset = task.asset.copy(code = "other")), endpoint).accepted)
                    assertTrue(store.saveServerDispatch(id, task, endpoint).accepted)
                }
                val values = linkedMapOf<String, StepCompletePayload>()
                for ((i, step) in task.steps.withIndex()) {
                    val ordinary = normal[step.id]
                    val content = StepCompletePayload(step.id, i + 1, ordinary?.get("result")?.asString,
                        ordinary?.getAsJsonObject("readings")?.entrySet()?.associate { it.key to it.value.asString }.orEmpty(),
                        confirmed = true, requestId = "$id-$i", assetCode = task.asset.code.takeIf { i == 0 })
                    if (step.id == stepId) {
                        val fields = mutableMapOf("value-1" to edge["value"].asString)
                        if (edge["extra"]?.asBoolean == true) fields["undocumented"] = "x"
                        val check = content.copy(readings = fields, result = edge["result"]?.asString ?: "normal",
                            faultTime = edge["faultTime"]?.asString, note = edge["note"]?.asString)
                        val decision = store.markStepComplete(id, check)
                        assertEquals("$id ${decision.reason}", edge["expected"].asBoolean, decision.accepted)
                        if (decision.accepted) {
                            values[step.id] = check
                            continue
                        }
                        assertFalse(decision.retryable)
                        assertFalse(PhoneTaskStore(app, db).load()!!.completions.containsKey(stepId))
                    }
                    assertTrue(store.markStepComplete(id, content.copy(requestId = "$id-fresh-$i")).accepted)
                    values[step.id] = content.copy(requestId = "$id-fresh-$i")
                }
                val saved = PhoneTaskStore(app, db).report(id)!!
                assertEquals("completed", saved.status)
                assertEquals(values.values.toList(), saved.steps.map { it.completion })
                assertEquals(catalog.isDemo, saved.demo)
                assertEquals(!catalog.isDemo, queue.due().any { it.taskId == id })
            }
            assertEquals(11, store.loadHistory().size)
            println("X01-X11 Room submissions with demo=${catalog.isDemo}: checked 11 archives")
        } finally {
            db.close()
        }
    }
}
