package com.inspection.demo.phone

import android.content.Context
import com.inspection.demo.protocol.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.time.Instant
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@ConscryptMode(ConscryptMode.Mode.OFF)
class EmployeeRelayTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val endpoint = "https://site.example/api/inspection/reports"
    private val phone = "p-" + UUID.randomUUID()
    private fun shift(id: String, duration: Long = 28800) = EmployeeSession(
        endpoint.removeSuffix("/reports"), phone, id, "员工", UUID.randomUUID().toString(),
        Instant.now().plusSeconds(duration).toString())
    private val one = shift("a")
    private val two = shift("b")
    private val task = TaskDispatchPayload(
        InspectionTemplate("simple", "机柜", 1), InspectionAsset("a", "A-1", "机柜1", "演示"),
        InspectionAssignee("a", "员工"), listOf(
            InspectionStep("first", "asset_check", "设备", "核对", StepRequirements()),
            InspectionStep("second", "photo_check", "检查", "填写", StepRequirements(0, true, true, false)),
            InspectionStep("third", "review_submit", "提交", "核对", StepRequirements())))
    private fun database(who: EmployeeSession) = InspectionDatabase.scoped(app, who.scope)
    private fun store(who: EmployeeSession) = PhoneTaskStore(app, database(who), who)
    private fun queue(who: EmployeeSession) = PhoneSyncStore(app, database(who), endpoint, who.scope)

    @Before fun open() {
        installSqliteForLinuxArm()
        SyncSession.update("")
    }

    @After fun close() {
        SyncSession.update("")
        for (worker in listOf(one, two)) {
            database(worker).close()
            app.deleteDatabase("relay-${worker.scope}.db")
        }
    }

    @Test fun sessionIsForOneEndpointAndOneShift() {
        assertThrows(IllegalArgumentException::class.java) { SyncSession.begin(shift("a", -1), endpoint) }
        assertThrows(IllegalArgumentException::class.java) { SyncSession.begin(one, "https://elsewhere.example/reports") }
        SyncSession.begin(one, endpoint)
        val generation = SyncSession.currentGeneration()
        assertSame(one, SyncSession.worker())
        val token = checkNotNull(SyncSession.token())
        assertTrue(SyncSession.isCurrent(generation, token))
        SyncSession.begin(two, endpoint)
        assertFalse(SyncSession.isCurrent(generation, token))
        assertSame(two, SyncSession.worker())
        SyncSession.update("")
        assertNull(SyncSession.worker())
        assertNull(SyncSession.token())
    }

    @Test fun roomAndEvidenceAreScopedAndAnotherEmployeeCannotSubmit() = runBlocking {
        val a = store(one)
        val b = store(two)
        assertNotEquals(a.files, b.files)
        assertNotEquals(a.companionId, b.companionId)
        assertEquals(a.companionId, store(shift("a")).companionId)
        assertTrue(checkNotNull(a.companionId).matches(Regex("relay-[a-f0-9]{32}")))
        assertNotEquals(a.namespace("parts"), b.namespace("parts"))
        assertFalse(a.saveDispatch("id", task).accepted)
        assertFalse(b.saveServerDispatch("id", task, endpoint).accepted)
        assertFalse(a.saveServerDispatch("id", task, "https://other.example/reports").accepted)
        assertTrue(a.saveServerDispatch("id", task, endpoint).accepted)
        assertTrue(a.markStepComplete("id", StepCompletePayload("first", 1, confirmed = true, assetCode = "A-1")).accepted)
        assertTrue(a.markStepComplete("id", StepCompletePayload("second", 2, result = "normal")).accepted)
        assertTrue(a.markStepComplete("id", StepCompletePayload("third", 3, confirmed = true)).accepted)
        val report = queue(shift("a")).load().single()
        assertEquals("id", report.taskId)
        assertTrue(ReportOrigin.matches(report, endpoint))
        assertFalse(report.reportJson.contains(one.tokenForReports(endpoint)))
        assertTrue(queue(two).load().isEmpty())
        assertTrue(b.loadHistory().isEmpty())
        assertNull(b.currentSummary())
    }

    @Test fun pendingReturnBlocksEditsUntilServerRejection() = runBlocking {
        val a = store(one)
        assertTrue(a.saveServerDispatch("id", task, endpoint).accepted)
        assertTrue(a.requestReturn("id", "误领", endpoint).accepted)
        val first = StepCompletePayload("first", 1, confirmed = true, assetCode = "A-1")
        assertFalse(a.markStepComplete("id", first).accepted)
        val pending = EmployeeReceipt("received", true, null, 0)
        assertFalse(a.resumeRejected("id", endpoint, pending).accepted)
        val rejected = pending.copy(returnPending = false, reason = "驳回")
        assertFalse(a.resumeRejected("id", "https://other.example/reports", rejected).accepted)
        assertTrue(store(shift("a")).resumeRejected("id", endpoint, rejected).accepted)
        assertTrue(a.markStepComplete("id", first).accepted)
        assertEquals(1, a.currentSummary()?.completedStepIds?.size)
    }
}
