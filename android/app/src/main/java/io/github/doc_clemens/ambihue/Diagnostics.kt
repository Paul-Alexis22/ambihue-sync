package io.github.doc_clemens.ambihue

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** Timestamped error entry stored in the diagnostics ring buffer. */
data class ErrorEntry(
    val timestampMs: Long,
    val message: String,
)

/** Immutable snapshot of live synchronization diagnostics. */
data class DiagnosticsSnapshot(
    val activeSource: String = "none",
    val tvReadFps: Double = 0.0,
    val tvChangedFps: Double = 0.0,
    val sentFps: Double = 0.0,
    val avgReadLatencyMs: Double = 0.0,
    val maxReadLatencyMs: Long = 0L,
    val validReads: Long = 0L,
    val repeatedReads: Long = 0L,
    val readErrors: Long = 0L,
    val sessionsStarted: Long = 0L,
    val reconnects: Long = 0L,
    val sessionUptimeSec: Long = 0L,
    val lastError: String = "",
    val recentErrors: List<ErrorEntry> = emptyList(),
)

/**
 * Thread-safe, zero-allocation-friendly diagnostics collector for [SyncService].
 * Keeps rolling cadence/latency metrics and a bounded ring buffer of recent errors.
 */
class SyncDiagnostics(private val nowMs: () -> Long = System::currentTimeMillis) {
    private val lock = Any()

    private var activeSource: String = "none"
    private var sessionStartedAtMs: Long = 0L
    private var windowStartMs: Long = 0L
    private var hasPublishedWindow: Boolean = false

    private var winReads: Long = 0L
    private var winChanged: Long = 0L
    private var winSends: Long = 0L
    private var winLatencySumMs: Long = 0L
    private var winMaxLatencyMs: Long = 0L

    private var tvReadFps: Double = 0.0
    private var tvChangedFps: Double = 0.0
    private var sentFps: Double = 0.0
    private var avgReadLatencyMs: Double = 0.0
    private var maxReadLatencyMs: Long = 0L

    private var validReads: Long = 0L
    private var repeatedReads: Long = 0L
    private var readErrors: Long = 0L
    private var sessionsStarted: Long = 0L
    private var reconnects: Long = 0L

    private var lastError: String = ""
    private val errors = ArrayDeque<ErrorEntry>(MAX_ERRORS)

    private fun normalizeSource(source: String?): String = when (source?.lowercase(Locale.US)) {
        "processed" -> "processed"
        "measured" -> "measured"
        else -> "none"
    }

    private fun sanitizeMessage(error: String?): String {
        val clean = error?.replace(WHITESPACE_REGEX, " ")?.trim() ?: ""
        return (if (clean.isEmpty()) "unknown error" else clean).take(MAX_MSG_LEN)
    }

    private fun pushErrorLocked(raw: String?, now: Long) {
        val msg = sanitizeMessage(raw)
        lastError = msg
        errors.addFirst(ErrorEntry(now, msg))
        while (errors.size > MAX_ERRORS) {
            errors.removeLast()
        }
    }

    private fun resetWindowLocked(now: Long) {
        windowStartMs = now
        winReads = 0L
        winChanged = 0L
        winSends = 0L
        winLatencySumMs = 0L
        winMaxLatencyMs = 0L
    }

    private fun maybeFlushWindowLocked(now: Long) {
        if (windowStartMs <= 0L) {
            resetWindowLocked(now)
            return
        }
        val elapsedMs = now - windowStartMs
        if (elapsedMs < 0L) {
            resetWindowLocked(now)
            return
        }
        if (elapsedMs < WINDOW_MS) return

        val elapsedSec = elapsedMs / 1000.0
        tvReadFps = winReads / elapsedSec
        tvChangedFps = winChanged / elapsedSec
        sentFps = winSends / elapsedSec
        avgReadLatencyMs = if (winReads > 0L) winLatencySumMs.toDouble() / winReads else 0.0
        maxReadLatencyMs = winMaxLatencyMs
        hasPublishedWindow = true
        resetWindowLocked(now)
    }

    fun recordSessionStart() {
        synchronized(lock) {
            val now = nowMs()
            sessionsStarted++
            sessionStartedAtMs = now
            hasPublishedWindow = false
            tvReadFps = 0.0
            tvChangedFps = 0.0
            sentFps = 0.0
            avgReadLatencyMs = 0.0
            maxReadLatencyMs = 0L
            resetWindowLocked(now)
        }
    }

    fun recordSessionStop() {
        synchronized(lock) {
            sessionStartedAtMs = 0L
            activeSource = "none"
            hasPublishedWindow = false
            tvReadFps = 0.0
            tvChangedFps = 0.0
            sentFps = 0.0
            avgReadLatencyMs = 0.0
            maxReadLatencyMs = 0L
            resetWindowLocked(nowMs())
        }
    }

    fun recordRead(source: String, latencyMs: Long, changed: Boolean) {
        synchronized(lock) {
            val now = nowMs()
            val safeLatency = latencyMs.coerceAtLeast(0L)
            activeSource = normalizeSource(source)
            validReads++
            if (!changed) repeatedReads++
            if (windowStartMs <= 0L) resetWindowLocked(now)
            winReads++
            if (changed) winChanged++
            winLatencySumMs += safeLatency
            if (safeLatency > winMaxLatencyMs) winMaxLatencyMs = safeLatency
            maybeFlushWindowLocked(now)
        }
    }

    fun recordReadError(error: String?) {
        synchronized(lock) {
            val now = nowMs()
            readErrors++
            pushErrorLocked(error, now)
        }
    }

    fun recordSend() {
        synchronized(lock) {
            val now = nowMs()
            if (windowStartMs <= 0L) resetWindowLocked(now)
            winSends++
            maybeFlushWindowLocked(now)
        }
    }

    fun recordReconnect(error: String?) {
        synchronized(lock) {
            val now = nowMs()
            reconnects++
            pushErrorLocked(error, now)
        }
    }

    fun reset() {
        synchronized(lock) {
            val now = nowMs()
            validReads = 0L
            repeatedReads = 0L
            readErrors = 0L
            sessionsStarted = 0L
            reconnects = 0L
            lastError = ""
            errors.clear()
            hasPublishedWindow = false
            tvReadFps = 0.0
            tvChangedFps = 0.0
            sentFps = 0.0
            avgReadLatencyMs = 0.0
            maxReadLatencyMs = 0L
            resetWindowLocked(now)
        }
    }

    fun snapshot(): DiagnosticsSnapshot {
        synchronized(lock) {
            val now = nowMs()
            maybeFlushWindowLocked(now)

            var outReadFps = tvReadFps
            var outChangedFps = tvChangedFps
            var outSentFps = sentFps
            var outAvgLatency = avgReadLatencyMs
            var outMaxLatency = maxReadLatencyMs

            // Show early rates once >= 250 ms elapsed before the first full window publishes.
            if (!hasPublishedWindow && sessionStartedAtMs > 0L && windowStartMs > 0L) {
                val elapsedMs = now - windowStartMs
                if (elapsedMs >= 250L) {
                    val elapsedSec = elapsedMs / 1000.0
                    outReadFps = winReads / elapsedSec
                    outChangedFps = winChanged / elapsedSec
                    outSentFps = winSends / elapsedSec
                    outAvgLatency = if (winReads > 0L) winLatencySumMs.toDouble() / winReads else 0.0
                    outMaxLatency = winMaxLatencyMs
                }
            }

            val uptime = if (sessionStartedAtMs > 0L) ((now - sessionStartedAtMs) / 1000L).coerceAtLeast(0L) else 0L
            return DiagnosticsSnapshot(
                activeSource = activeSource,
                tvReadFps = outReadFps,
                tvChangedFps = outChangedFps,
                sentFps = outSentFps,
                avgReadLatencyMs = outAvgLatency,
                maxReadLatencyMs = outMaxLatency,
                validReads = validReads,
                repeatedReads = repeatedReads,
                readErrors = readErrors,
                sessionsStarted = sessionsStarted,
                reconnects = reconnects,
                sessionUptimeSec = uptime,
                lastError = lastError,
                recentErrors = errors.toList(),
            )
        }
    }

    fun toJson(): JSONObject {
        val snap = snapshot()
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        val errArr = JSONArray()
        for (e in snap.recentErrors) {
            errArr.put(
                JSONObject()
                    .put("timestampMs", e.timestampMs)
                    .put("time", fmt.format(Date(e.timestampMs.coerceAtLeast(0L))))
                    .put("message", e.message)
            )
        }
        return JSONObject()
            .put("activeSource", snap.activeSource)
            .put("tvReadFps", snap.tvReadFps)
            .put("tvChangedFps", snap.tvChangedFps)
            .put("sentFps", snap.sentFps)
            .put("avgReadLatencyMs", snap.avgReadLatencyMs)
            .put("maxReadLatencyMs", snap.maxReadLatencyMs)
            .put("validReads", snap.validReads)
            .put("repeatedReads", snap.repeatedReads)
            .put("readErrors", snap.readErrors)
            .put("sessionsStarted", snap.sessionsStarted)
            .put("reconnects", snap.reconnects)
            .put("sessionUptimeSec", snap.sessionUptimeSec)
            .put("lastError", snap.lastError)
            .put("recentErrors", errArr)
    }

    companion object {
        const val MAX_ERRORS = 20
        const val MAX_MSG_LEN = 200
        const val WINDOW_MS = 2000L
        private val WHITESPACE_REGEX = Regex("[\\r\\n\\t]+")

        /** Compares two Ambilight zone maps within [eps], tolerating NaN/Infinity/short arrays safely. */
        fun framesEqual(a: Map<Zone, FloatArray>, b: Map<Zone, FloatArray>, eps: Float = 1e-3f): Boolean {
            if (a.size != b.size) return false
            val safeEps = if (eps.isFinite() && eps >= 0f) eps else 1e-3f
            for ((zone, ca) in a) {
                val cb = b[zone] ?: return false
                for (i in 0..2) {
                    val va = ca.getOrElse(i) { 0f }.let { if (it.isFinite()) it else 0f }
                    val vb = cb.getOrElse(i) { 0f }.let { if (it.isFinite()) it else 0f }
                    if (abs(va - vb) > safeEps) return false
                }
            }
            return true
        }
    }
}
