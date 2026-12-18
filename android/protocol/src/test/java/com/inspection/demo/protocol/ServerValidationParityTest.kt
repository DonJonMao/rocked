package com.inspection.demo.protocol

import org.junit.Assert.assertTrue
import org.junit.Test

class ServerValidationParityTest {
    private val step = InspectionStep("pressure", "photo_check", "压力", "读取仪表",
        StepRequirements(resultRequired = true, abnormalNoteRequired = true),
        listOf(ReadingField("value", "压力", "number", max = 958.0, maxExclusive = true)))

    @Test fun outOfRangeRequiresDocumentedAbnormalResult() {
        assertTrue(StepValidator.validate(step, "normal", mapOf("value" to "958"), null, emptyList()).isNotEmpty())
        assertTrue(StepValidator.validate(step, "abnormal", mapOf("value" to "958"), null, emptyList()).isNotEmpty())
        assertTrue(StepValidator.validate(step, "abnormal", mapOf("value" to "958"), "压力超限，已登记", emptyList()).isEmpty())
    }

    @Test fun nonFiniteReadingsAreNeverAccepted() {
        for (value in listOf("NaN", "Infinity", "-Infinity")) {
            assertTrue(StepValidator.validate(step, "abnormal", mapOf("value" to value), "异常", emptyList()).isNotEmpty())
        }
    }
}
