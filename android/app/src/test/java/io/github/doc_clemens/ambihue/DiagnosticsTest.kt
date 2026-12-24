package io.github.doc_clemens.ambihue

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsTest {
    private val eps = 1e-3

    @Test
    fun initialSnapshotIsEmptyAndZeroed() {
        val d = SyncDiagnostics { 10_000L }
        val snap = d.snapshot()
        assertEquals("none", snap.activeSource)
        assertEquals(0.0, snap.tvReadFps, eps)
        assertEquals(0.0, snap.tvChangedFps, eps)
        assertEquals(0.0, snap.sentFps, eps)
        assertEquals(0.0, snap.avgReadLatencyMs, eps)
        assertEquals(0L, snap.maxReadLatencyMs)
        assertEquals(0L, snap.validReads)
        assertEquals(0L, snap.repeatedReads)
        assertEquals(0L, snap.readErrors)
        assertEquals(0L, snap.sessionsStarted)
        assertEquals(0L, snap.reconnects)
        assertEquals(0L, snap.sessionUptimeSec)
        assertEquals("", snap.lastError)
        assertTrue(snap.recentErrors.isEmpty())
    }

    @Test
    fun deterministicWindowPublishesExactRatesAndLatency() {
        var now = 1_000L
        val d = SyncDiagnostics { now }
        d.recordSessionStart()

        // 4 reads (3 changed, 1 repeated) and 2 sends across 2000 ms
        d.recordRead("processed", 10L, changed = true)
        d.recordSend()
        now = 1_500L
        d.recordRead("processed", 30L, changed = true)
        now = 2_000L
        d.recordRead("MEASURED", 20L, changed = false)
        d.recordSend()
        now = 3_000L
        d.recordRead("measured", 40L, changed = true)

        val snap = d.snapshot()
        assertEquals("measured", snap.activeSource)
        assertEquals(2.0, snap.tvReadFps, eps)     // 4 reads / 2 s
        assertEquals(1.5, snap.tvChangedFps, eps)  // 3 changed / 2 s
        assertEquals(1.0, snap.sentFps, eps)       // 2 sends / 2 s
        assertEquals(25.0, snap.avgReadLatencyMs, eps)
        assertEquals(40L, snap.maxReadLatencyMs)
        assertEquals(4L, snap.validReads)
        assertEquals(1L, snap.repeatedReads)
        assertEquals(1L, snap.sessionsStarted)
        assertEquals(2L, snap.sessionUptimeSec)
    }

    @Test
    fun earlyPartialWindowShowsRatesAfter250MsOnly() {
        var now = 10_000L
        val d = SyncDiagnostics { now }
        d.recordSessionStart()
        d.recordRead("processed", 12L, changed = true)
        d.recordSend()

        // Before 250 ms: rates stay at 0
        now = 10_200L
        val tooEarly = d.snapshot()
        assertEquals(0.0, tooEarly.tvReadFps, eps)
        assertEquals(0.0, tooEarly.sentFps, eps)

        // At 500 ms: early partial window activates (1 / 0.5 s = 2.0 fps)
        now = 10_500L
        val early = d.snapshot()
        assertEquals(2.0, early.tvReadFps, eps)
        assertEquals(2.0, early.tvChangedFps, eps)
        assertEquals(2.0, early.sentFps, eps)
        assertEquals(12.0, early.avgReadLatencyMs, eps)
        assertEquals(12L, early.maxReadLatencyMs)
    }

    @Test
    fun recordSessionStopClearsLiveMetricsButKeepsCumulativeCounters() {
        var now = 1_000L
        val d = SyncDiagnostics { now }
        d.recordSessionStart()
        d.recordRead("processed", 15L, changed = true)
        d.recordSend()
        now = 3_000L
        assertTrue(d.snapshot().tvReadFps > 0.0)

        d.recordSessionStop()
        val stopped = d.snapshot()
        assertEquals("none", stopped.activeSource)
        assertEquals(0.0, stopped.tvReadFps, eps)
        assertEquals(0.0, stopped.tvChangedFps, eps)
        assertEquals(0.0, stopped.sentFps, eps)
        assertEquals(0.0, stopped.avgReadLatencyMs, eps)
        assertEquals(0L, stopped.maxReadLatencyMs)
        assertEquals(0L, stopped.sessionUptimeSec)
        assertEquals(1L, stopped.validReads)
        assertEquals(1L, stopped.sessionsStarted)
    }

    @Test
    fun handlesNegativeLatencyUnknownSourceAndBackwardsClockJump() {
        var now = 5_000L
        val d = SyncDiagnostics { now }
        d.recordSessionStart()
        d.recordRead("unexpected", -42L, changed = true)

        // Jump clock backwards
        now = 2_000L
        d.recordRead("processed", 10L, changed = true)
        val snap = d.snapshot()
        assertEquals("processed", snap.activeSource)
        assertEquals(0L, snap.sessionUptimeSec)
        assertEquals(2L, snap.validReads)
        assertTrue(snap.avgReadLatencyMs.isFinite())
        assertTrue(snap.maxReadLatencyMs >= 0L)

        // Unknown source normalizes to "none"
        d.recordRead("bogus", -1L, changed = false)
        assertEquals("none", d.snapshot().activeSource)
    }

    @Test
    fun sanitizesErrorsEnforcesRingBufferAndResetsCleanly() {
        var now = 1_700_000_000_000L
        val d = SyncDiagnostics { now }
        d.recordReadError(null)
        d.recordReadError("   \n\t  ")
        d.recordReadError("line1\n\tline2 " + "x".repeat(300))

        val firstSnap = d.snapshot()
        assertEquals(3L, firstSnap.readErrors)
        assertEquals(DiagnosticsMaxLenHelper.expectedLen, firstSnap.lastError.length)
        assertFalse(firstSnap.lastError.contains('\n'))
        assertFalse(firstSnap.lastError.contains('\t'))
        assertEquals("unknown error", firstSnap.recentErrors[1].message)
        assertEquals("unknown error", firstSnap.recentErrors[2].message)

        // Push past MAX_ERRORS (20) — newest stays first, oldest evicted
        for (i in 1..25) {
            now += 1000L
            d.recordReconnect("err-$i")
        }
        val full = d.snapshot()
        assertEquals(25L, full.reconnects)
        assertEquals(SyncDiagnostics.MAX_ERRORS, full.recentErrors.size)
        assertEquals("err-25", full.recentErrors.first().message)
        assertEquals("err-6", full.recentErrors.last().message)
        assertEquals("err-25", full.lastError)

        // Verify JSON structure and formatting
        val json = d.toJson()
        assertEquals(25L, json.getLong("reconnects"))
        assertEquals(3L, json.getLong("readErrors"))
        assertEquals(SyncDiagnostics.MAX_ERRORS, json.getJSONArray("recentErrors").length())
        val firstJsonErr = json.getJSONArray("recentErrors").getJSONObject(0)
        assertTrue(Regex("^\\d{2}:\\d{2}:\\d{2}$").matches(firstJsonErr.getString("time")))
        assertEquals("err-25", firstJsonErr.getString("message"))

        // Reset clears counters, rates and error history
        d.reset()
        val afterReset = d.snapshot()
        assertEquals(0L, afterReset.validReads)
        assertEquals(0L, afterReset.repeatedReads)
        assertEquals(0L, afterReset.readErrors)
        assertEquals(0L, afterReset.sessionsStarted)
        assertEquals(0L, afterReset.reconnects)
        assertEquals("", afterReset.lastError)
        assertTrue(afterReset.recentErrors.isEmpty())
    }

    @Test
    fun framesEqualHandlesToleranceMissingZonesNaNInfinityAndShortArrays() {
        val z0: Zone = "left" to 0
        val z1: Zone = "right" to 0
        val a = mapOf(z0 to floatArrayOf(0.5f, 0.2f, 0.1f))
        val b = mapOf(z0 to floatArrayOf(0.5005f, 0.2f, 0.1f))
        val c = mapOf(z0 to floatArrayOf(0.51f, 0.2f, 0.1f))
        val d = mapOf(z1 to floatArrayOf(0.5f, 0.2f, 0.1f))
        val e = mapOf(z0 to floatArrayOf(0.5f, 0.2f, 0.1f), z1 to floatArrayOf(0f, 0f, 0f))

        assertTrue(SyncDiagnostics.framesEqual(emptyMap(), emptyMap()))
        assertTrue(SyncDiagnostics.framesEqual(a, b))
        assertFalse(SyncDiagnostics.framesEqual(a, c))
        assertFalse(SyncDiagnostics.framesEqual(a, d))
        assertFalse(SyncDiagnostics.framesEqual(a, e))

        // NaN / Infinity sanitize to 0f; short arrays pad with 0f; invalid eps falls back
        val dirty = mapOf(z0 to floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY))
        val zeros = mapOf(z0 to floatArrayOf(0f, 0f, 0f))
        assertTrue(SyncDiagnostics.framesEqual(dirty, zeros, eps = Float.NaN))
        assertTrue(SyncDiagnostics.framesEqual(dirty, zeros, eps = -1f))
        assertFalse(SyncDiagnostics.framesEqual(mapOf(z0 to floatArrayOf(0.2f)), zeros))
    }

    private object DiagnosticsMaxLenHelper {
        const val expectedLen = SyncDiagnostics.MAX_MSG_LEN
    }
}
