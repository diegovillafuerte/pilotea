package mx.kompara.capture.telemetry

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import mx.kompara.capture.HostVersionCodes
import mx.kompara.data.db.dao.TelemetryCounterDao
import mx.kompara.parsers.spec.SpecRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.lang.reflect.Proxy

/** A failed counter write (a full disk) costs that one outcome; the collector keeps counting and still ends on cancellation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TelemetryCollectorFailureTest {
    private val uber = "com.ubercab.driver"

    private class Counters(var failures: Int, val failWith: () -> Throwable) {
        var counted = 0
        var calls = 0
        val dao = Proxy.newProxyInstance(TelemetryCounterDao::class.java.classLoader, arrayOf(TelemetryCounterDao::class.java)) { _, method, _ ->
            when (method.name) {
                "increment" -> {
                    calls++
                    if (failures > 0) { failures--; throw failWith() }
                    counted++
                    Unit
                }
                else -> error("Unexpected DAO call: ${method.name}")
            }
        } as TelemetryCounterDao
    }

    private fun collector(counters: Counters) = TelemetryCollector(counters.dao, SpecRegistry(emptyList()), HostVersionCodes { null })

    @Test fun `one failed counter write costs that outcome only`() = runBlocking {
        ShadowLog.clear()
        val counters = Counters(1) { android.database.sqlite.SQLiteFullException("database or disk is full") }
        collector(counters).collectOcr(flowOf(OcrReadOutcome(uber, OcrReadOutcome.Kind.READ),
            OcrReadOutcome(uber, OcrReadOutcome.Kind.UNREAD), OcrReadOutcome(uber, OcrReadOutcome.Kind.FAILED)))
        assertEquals("The two after the failed one are counted, nothing replayed", 2, counters.counted)
        assertEquals(3, counters.calls)
        assertEquals(listOf("parse-telemetry dropped one READ after SQLiteFullException"),
            ShadowLog.getLogsForTag("KomparaCapture").map { it.msg })
    }

    @Test fun `cancellation still ends the collector`() = runBlocking {
        val counters = Counters(1) { CancellationException("the collector's scope ended") }
        try {
            collector(counters).collectOcr(flowOf(OcrReadOutcome(uber, OcrReadOutcome.Kind.READ),
                OcrReadOutcome(uber, OcrReadOutcome.Kind.READ)))
            fail("Cancellation must propagate")
        } catch (expected: CancellationException) {
            assertEquals(1, counters.calls)
        }
    }
}
