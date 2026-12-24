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
    private var last: String? = null

    /** colours: r,g,b 0..1 per point, left to right */
    /** @return true if a request was sent (unchanged colours are skipped) */
    fun send(colours: List<FloatArray>, durationMs: Int = 200, enabled: Boolean = true): Boolean {
        val body = if (!enabled) {
            JSONObject().put("on", JSONObject().put("on", false))
        } else {
            if (colours.isEmpty()) return false
            val bri = colours.maxOf { max(it[0], max(it[1], it[2])) }
            val pts = JSONArray()
            for (c in colours) {
                val (x, y) = xy(c)
                pts.put(JSONObject().put("color", JSONObject().put("xy", JSONObject().put("x", x).put("y", y))))
            }
            JSONObject()
                .put("on", JSONObject().put("on", true))
                .put("dimming", JSONObject().put("brightness", (bri * 100).coerceIn(1f, 100f).toDouble()))
                .put("gradient", JSONObject().put("points", pts).put("mode", "interpolated_palette"))
                .put("dynamics", JSONObject().put("duration", durationMs))
        }
        val s = body.toString()
        if (s == last) return false
        last = s
        val r = hue.put("light/$lightId", body)
        return r.code in 200..299
    }

    companion object {
        /** sRGB (0..1) -> CIE xy (wide-gamut D65 matrix used by Hue). Black/very dark returns a neutral white point. */
        fun xy(c: FloatArray): Pair<Double, Double> {
            fun lin(v: Float) = if (v > 0.04045f) ((v + 0.055) / 1.055).pow(2.4) else v / 12.92
            val r = lin(c[0]); val g = lin(c[1]); val b = lin(c[2])
            val x = r * 0.664511 + g * 0.154324 + b * 0.162028
            val y = r * 0.283881 + g * 0.668433 + b * 0.047685
            val z = r * 0.000088 + g * 0.072310 + b * 0.986039
            val s = x + y + z
            if (s < 1e-6) return 0.3227 to 0.329
            return (x / s) to (y / s)
        }
    }
}
