package com.inspection.demo.protocol

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.GZIPInputStream

/** Validate every row in context, with a full independently constructed v1 report. */
class FullReportParityTest {
    private val gson = Gson()
    private val baseline = GZIPInputStream(File(repository,
        "android/protocol/src/test/resources/Glass3_Building4_Cases.json.gz").inputStream()).use {
        JsonParser.parseReader(it.reader(Charsets.UTF_8)).asJsonObject
    }
    private val catalog = Building4Catalog(File(repository, "seed/building4-catalog.json").bufferedReader())
    private val cases = baseline.getAsJsonArray("cases").map { it.asJsonObject }
    private val normal = cases.filter { it["kind"].asString == "normal" }
        .associateBy { it["templateId"].asString to it["stepId"].asString }
    private val tasks = catalog.listTemplates().associate { option ->
        val choice = baseline.getAsJsonArray("dispatches").first { it.asJsonObject["templateId"].asString == option.id }.asJsonObject
        option.id to catalog.loadTask(option.id, choice["assetId"].asString, "test",
            schedule = gson.fromJson(choice["schedule"], InspectionSchedule::class.java))
    }
    private val reason = mapOf(
        "abnormal-missing-note" to "说明", "shutdown-missing-reason" to "原因",
        "required-field" to "请填写", "non-finite" to "有效数字", "invalid-option" to "选项范围",
        "not-applicable-by-category" to "模板不支持", "unexpected-normal" to "不符合标准",
        "boundary-normal" to "不符合标准", "exceed-normal" to "不符合标准", "exceed-no-note" to "说明",
        "X01" to "有效数字", "X02" to "有效数字", "X03" to "有效数字", "X04" to "选项范围",
        "X05" to "故障发现时间", "X06" to "未定义检查字段", "X10" to "不符合标准",
    )

    private fun checkCase(row: JsonObject): Boolean {
        val id = row["id"].asString
        val stepId = row["stepId"].asString
        val task = tasks.values.single { it.steps.any { step -> step.id == stepId } }
        val template = task.template.id
        if (row.has("templateId")) assertEquals(row["templateId"].asString, template)
        val expected = (row["expectedAccepted"] ?: row["expected"]).asBoolean
        val records = linkedMapOf<String, StepCompletePayload>()
        task.steps.forEachIndexed { index, step ->
            val input = if (step.id == stepId) row else normal[template to step.id]
            val readings = when {
                input == null -> emptyMap()
                input.has("value") -> buildMap {
                    put("value-1", input["value"].asString)
                    if (input["extra"]?.asBoolean == true) put("undocumented", "x")
                }
                else -> input.getAsJsonObject("readings").entrySet().associate { it.key to it.value.asString }
            }
            records[step.id] = StepCompletePayload(
                step.id, index + 1, input?.let { it["result"]?.asString ?: "normal" }, readings,
                input?.get("note")?.asString, assetCode = task.asset.code.takeIf { index == 0 },
                confirmed = true, faultTime = input?.get("faultTime")?.asString, requestId = "$id-$index",
            )
        }
        val report = InspectionReportBuilder.build("qa-$id", task, records, emptyMap(), "2026-12-18T10:30:00+08:00")
        assertEquals("completed", report.status)
        assertEquals(task.steps.size, report.completedStepCount)
        assertEquals(report, gson.fromJson(InspectionReportCodec.encode(report), InspectionReport::class.java))
        val wire = JsonParser.parseString(InspectionReportCodec.encodeForUpload(report)).asJsonObject
        val earlier = linkedSetOf<String>()
        val errors = mutableListOf<String>()
        report.steps.forEachIndexed { i, item ->
            val value = checkNotNull(item.completion)
            val result = TaskGuard.validateStepCompletion(task, value, earlier, emptyMap())
            if (item.step.id == stepId) errors.addAll(result)
            else assertTrue("$id: ${item.step.id} $result", result.isEmpty())
            val uploaded = wire.getAsJsonArray("steps")[i].asJsonObject.getAsJsonObject("completion")
            assertEquals(value.copy(requestId = null), gson.fromJson(uploaded, StepCompletePayload::class.java))
            earlier += item.step.id
        }
        assertEquals("$id: $errors", expected, errors.isEmpty())
        if (!expected) {
            val fragment = reason.getValue(row["kind"]?.asString ?: id)
            assertTrue("$id: $errors", errors.single().contains(fragment))
        }
        return errors.isEmpty()
    }

    @Test fun all1184ReportsMatchTheFrozenOracleIncludingRejectionReasons() {
        assertEquals(135, normal.size)
        val allowed = cases.count(::checkCase)
        assertEquals(547, allowed)
        assertEquals(637, cases.size - allowed)
        println("Kotlin full report parity: 547 accepted, 637 rejected, 0 different")
    }

    @Test fun elevenSeparateEdgesPreserveRawReadingsAndValidateReasons() {
        val raw = File(repository, "tests/fixtures/Glass3_Edges.json").readBytes()
        assertEquals("eea44edda292366c8447a10b8edba82c2dab22cec51999fe3908e1a1278e0f3e", PhotoIntegrity.sha256(raw))
        val edges = JsonParser.parseString(raw.decodeToString()).asJsonArray
        assertEquals(11, edges.size())
        assertEquals(4, edges.count { checkCase(it.asJsonObject) })
        println("Kotlin X01-X11: 4 accepted, 7 rejected, 0 different")
    }
}
