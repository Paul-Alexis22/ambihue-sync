package io.github.doc_clemens.ambihue

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.pow

/**
 * Gradient light strips driven through the normal Hue REST API with 5 colour points
 * (the entertainment stream only offers 3 fixed sections for these strips).
 * Slower (~5 updates/s) but finer; the bridge fades between updates.
 */
class GradientDriver(private val hue: Hue, val lightId: String, val points: Int = 5) {
    private var hasLast = false
    private var lastEnabled = false
    private var lastDurationMs = -1
    private var lastBriTenths = -1
    private var lastCount = 0
    private var lastQx = IntArray(points)
    private var lastQy = IntArray(points)
    private var curQx = IntArray(points)
    private var curQy = IntArray(points)

    /** colours: r,g,b 0..1 per point, left to right */
    /** @return true if a request was sent (unchanged colours are skipped) */
    fun send(colours: List<FloatArray>, durationMs: Int = 200, enabled: Boolean = true): Boolean {
        if (!enabled) {
            if (hasLast && !lastEnabled) return false
            val body = JSONObject().put("on", JSONObject().put("on", false))
            val r = hue.put("light/$lightId", body)
            if (r.code in 200..299) {
                hasLast = true
                lastEnabled = false
                return true
            }
            return false
        }
        val count = colours.size
        if (count == 0) return false
        if (curQx.size < count) {
            curQx = IntArray(count)
            curQy = IntArray(count)
            lastQx = IntArray(count)
            lastQy = IntArray(count)
        }
        var bri = 0f
        for (i in 0 until count) {
            val c = colours[i]
            val r = sanitizeChannel(c, 0)
            val g = sanitizeChannel(c, 1)
            val b = sanitizeChannel(c, 2)
            val peak = max(r, max(g, b))
            if (peak > bri) bri = peak
            val (x, y) = xy(r, g, b)
            curQx[i] = Math.round(x * 10000.0).toInt()
            curQy[i] = Math.round(y * 10000.0).toInt()
        }
        val briTenths = Math.round((bri * 100f).coerceIn(1f, 100f) * 10.0).toInt()
        if (hasLast && lastEnabled && lastDurationMs == durationMs && lastBriTenths == briTenths && lastCount == count) {
            var same = true
            for (i in 0 until count) {
                if (curQx[i] != lastQx[i] || curQy[i] != lastQy[i]) {
                    same = false
                    break
                }
            }
            if (same) return false
        }
        val pts = JSONArray()
        for (i in 0 until count) {
            pts.put(
                JSONObject().put(
                    "color",
                    JSONObject().put("xy", JSONObject().put("x", curQx[i] / 10000.0).put("y", curQy[i] / 10000.0))
                )
            )
        }
        val body = JSONObject()
            .put("on", JSONObject().put("on", true))
            .put("dimming", JSONObject().put("brightness", briTenths / 10.0))
            .put("gradient", JSONObject().put("points", pts).put("mode", "interpolated_palette"))
            .put("dynamics", JSONObject().put("duration", durationMs))
        val r = hue.put("light/$lightId", body)
        if (r.code in 200..299) {
            hasLast = true
            lastEnabled = true
            lastDurationMs = durationMs
            lastBriTenths = briTenths
            lastCount = count
            curQx.copyInto(lastQx, 0, 0, count)
            curQy.copyInto(lastQy, 0, 0, count)
            return true
        }
        return false
    }

    companion object {
        private fun sanitizeChannel(c: FloatArray, i: Int): Float {
            val v = c.getOrElse(i) { 0f }
            return if (v.isFinite()) v.coerceIn(0f, 1f) else 0f
        }

        private fun xy(rIn: Float, gIn: Float, bIn: Float): Pair<Double, Double> {
            fun lin(v: Float) = if (v > 0.04045f) ((v + 0.055) / 1.055).pow(2.4) else v / 12.92
            val r = lin(rIn); val g = lin(gIn); val b = lin(bIn)
            val x = r * 0.664511 + g * 0.154324 + b * 0.162028
            val y = r * 0.283881 + g * 0.668433 + b * 0.047685
            val z = r * 0.000088 + g * 0.072310 + b * 0.986039
            val s = x + y + z
            if (!s.isFinite() || s < 1e-6) return 0.3227 to 0.329
            return (x / s) to (y / s)
        }

        /** sRGB (0..1) -> CIE xy (wide-gamut D65 matrix used by Hue). Black/very dark returns a neutral white point. */
        fun xy(c: FloatArray): Pair<Double, Double> =
            xy(sanitizeChannel(c, 0), sanitizeChannel(c, 1), sanitizeChannel(c, 2))
    }
}
