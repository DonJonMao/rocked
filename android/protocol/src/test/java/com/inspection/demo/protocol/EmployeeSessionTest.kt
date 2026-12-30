package com.inspection.demo.protocol

import org.junit.Assert.*
import org.junit.Test

class EmployeeSessionTest {
    @Test fun expiryHandlesUtcOffsetsAndFractionsOnApi24() {
        assertEquals(0L, ProtocolCodec.instantMillis("1970-01-01T00:00:00Z"))
        assertEquals(300L, ProtocolCodec.instantMillis("1970-01-01T08:00:00.3+08:00"))
        assertEquals(23L, ProtocolCodec.instantMillis("1970-01-01T00:00:00.023999+00:00"))
        assertThrows(Exception::class.java) { ProtocolCodec.instantMillis("2026-02-30T08:00:00Z") }
    }

    @Test fun transportRejectsPlaintextAndCredentialBearingEndpoints() {
        for (address in listOf("http://site.example/api/inspection", "https://user@site.example/api/inspection",
            "https://site.example/api/inspection?token=invalid", "https://site.example:0/api/inspection",
            "https://site.example/other", "https://site.example/api/inspection#data")) {
            assertThrows(IllegalArgumentException::class.java) { EmployeeApi(address) }
        }
    }
}
