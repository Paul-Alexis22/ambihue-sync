package io.github.doc_clemens.ambihue

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

typealias Zone = Pair<String, Int>

/**
 * Maps Ambilight zones (screen edges) onto Hue entertainment channels.
 * Screen space: u = -1 left .. 1 right, v = -1 bottom .. 1 top.
 * Hue channel positions: x = left/right, y = depth (ignored), z = height.
 */
class Mapper(
    topology: JSONObject,
    channels: JSONArray,
    names: Map<Int, String>,
    lights: JSONObject,
    tvWidthCm: Int,
    private val spread: Float = 0.45f,
    flipRight: Boolean = false,
    flipBottom: Boolean = false,
) {
    private val zones = HashMap<Zone, FloatArray>()
    private val mapping = HashMap<Int, List<Pair<Float, Zone>>>()
    private val tops = ArrayList<Pair<Float, Zone>>()
    private val hasBottom: Boolean

    init {
        val nl = topology.optInt("left"); val nt = topology.optInt("top")
        val nr = topology.optInt("right"); val nb = topology.optInt("bottom")
        for (i in 0 until nl) zones["left" to i] = floatArrayOf(-1f, -1f + (2 * i + 1f) / nl)
        for (i in 0 until nt) zones["top" to i] = floatArrayOf(-1f + (2 * i + 1f) / nt, 1f)
        for (i in 0 until nr) {
            val v = -1f + (2 * i + 1f) / nr
            zones["right" to i] = floatArrayOf(1f, if (flipRight) -v else v)
        }
        for (i in 0 until nb) {
            val u = 1f - (2 * i + 1f) / nb
            zones["bottom" to i] = floatArrayOf(if (flipBottom) -u else u, -1f)
        }
        hasBottom = nb > 0
        if (!hasBottom) for (i in 0 until 15) zones["vbottom" to i] = floatArrayOf(-1f + (2 * i + 1f) / 15, -1f)
        for ((k, p) in zones) if (k.first == "top") tops.add(p[0] to k)
        tops.sortBy { it.first }

        // sample points per channel: (u, v, gain)
        val samples = HashMap<Int, List<FloatArray>>()
        val byLight = HashMap<String, MutableList<Int>>()
        val pos = HashMap<Int, FloatArray>()
        for (i in 0 until channels.length()) {
            val ch = channels.getJSONObject(i)
            val id = ch.getInt("channel_id")
            val p = ch.getJSONObject("position")
            pos[id] = floatArrayOf(p.getDouble("x").toFloat(), p.getDouble("z").toFloat())
            samples[id] = listOf(floatArrayOf(pos[id]!![0], pos[id]!![1], 1f))
            names[id]?.let { byLight.getOrPut(it) { mutableListOf() }.add(id) }
        }
        // strips wider than the TV: spread the channels over the physical strip, picture on the TV-wide middle
        for (name in lights.keys()) {
            val o = lights.optJSONObject(name) ?: continue
            val ids = byLight[name]?.sortedBy { pos[it]!![0] }?.let { if (o.optBoolean("reverse")) it.reversed() else it } ?: continue
            val (uL, uR) = stripExtent(o, tvWidthCm) ?: continue
            val fade = o.optBoolean("fade", true)
            val v = o.optDouble("v", -1.15).toFloat()
            val n = ids.size
            ids.forEachIndexed { idx, id ->
                val a0 = uL + (uR - uL) * idx / n
                val a1 = uL + (uR - uL) * (idx + 1) / n
                samples[id] = (0 until 7).map { j ->
                    val u = a0 + (a1 - a0) * (j + 0.5f) / 7
                    floatArrayOf(u.coerceIn(-1f, 1f), v, fadeAt(u, uL, uR, fade))
                }
            }
        }
        val safeSpread = spread.coerceIn(0.1f, 2f)
        for ((id, ss) in samples) {
            val acc = HashMap<Zone, Float>()
            for (s in ss) {
                val w = zones.map { (k, z) ->
                    val d2 = (s[0] - z[0]).pow(2) + (s[1] - z[1]).pow(2)
                    k to exp(-d2 / (2 * safeSpread * safeSpread))
                }
                val sum = w.sumOf { it.second.toDouble() }.toFloat().takeIf { it > 0 } ?: 1f
                for ((k, x) in w) acc[k] = (acc[k] ?: 0f) + s[2] * x / sum / ss.size
            }
            mapping[id] = acc.filter { it.value > 0.01f }.map { it.value to it.key }
        }
    }

    val channelIds: Set<Int> get() = mapping.keys

    companion object {
        /**
         * Physical extent of a light strip in screen units (TV picture = -1..1), from the light's settings:
         * leftCm/rightCm = distance from the TV centre to the strip's left/right end (asymmetric strips),
         * or lengthCm for a strip centred under the TV. null = no strip geometry set.
         */
        fun stripExtent(o: JSONObject, tvWidthCm: Int): Pair<Float, Float>? {
            val half = tvWidthCm / 2f
            if (o.has("leftCm") && o.has("rightCm"))
                return -o.getDouble("leftCm").toFloat() / half to o.getDouble("rightCm").toFloat() / half
            val len = o.optDouble("lengthCm", 0.0).toFloat()
            if (len <= 0) return null
            if (len <= tvWidthCm) return -1f to 1f   // not wider than the TV: spread over the whole picture
            return -len / 2 / half to len / 2 / half
        }

        /** Strip parts beyond the picture carry the edge colour and fade out towards the strip's end. */
        fun fadeAt(u: Float, uL: Float, uR: Float, fade: Boolean): Float {
            if (!fade) return 1f
            if (u < -1 && uL < -1) return max(0f, 1 - (-1 - u) / (-1 - uL))
            if (u > 1 && uR > 1) return max(0f, 1 - (u - 1) / (uR - 1))
            return 1f
        }
    }

    private fun topAt(cols: Map<Zone, FloatArray>, u: Float): FloatArray? {
        if (tops.isEmpty()) return null
        if (u <= tops.first().first) return cols[tops.first().second]
        for (i in 0 until tops.size - 1) {
            val (u0, k0) = tops[i]; val (u1, k1) = tops[i + 1]
            if (u <= u1) {
                val c0 = cols[k0] ?: return null; val c1 = cols[k1] ?: return null
                val t = (u - u0) / (u1 - u0)
                return FloatArray(3) { c0[it] * (1 - t) + c1[it] * t }
            }
        }
        return cols[tops.last().second]
    }

    /**
     * No bottom LEDs: estimate the bottom edge from all zones – each top-edge column corrected by the
     * top-to-bottom change seen at the sides (lowest side zones weighted with the next one up a little).
     */
    private fun withVirtualBottom(cols: Map<Zone, FloatArray>): Map<Zone, FloatArray> {
        if (hasBottom) return cols
        fun low(side: String): FloatArray? {
            val c0 = cols[side to 0] ?: return null
            val c1 = cols[side to 1] ?: return c0
            return FloatArray(3) { c0[it] * 0.8f + c1[it] * 0.2f }
        }
        val l = low("left") ?: return cols
        val r = low("right") ?: return cols
        val out = HashMap(cols)
        for ((k, z) in zones) {
            if (k.first != "vbottom") continue
            val u = z[0]; val t = (u + 1) / 2
            val side = FloatArray(3) { l[it] * (1 - t) + r[it] * t }
            val top = topAt(cols, u)
            val tl = if (tops.isEmpty()) null else cols[tops.first().second]
            val tr = if (tops.isEmpty()) null else cols[tops.last().second]
            out[k] = if (top == null || tl == null || tr == null) side else {
                // Coons patch: the top-edge column above, shifted by how the colour changes from top to bottom
                // at the two sides (lowest side zones vs. top corners), blended linearly across the picture.
                // Every column keeps its own colour, the corners match the lowest side LEDs.
                FloatArray(3) { (top[it] + (l[it] - tl[it]) * (1 - t) + (r[it] - tr[it]) * t).coerceIn(0f, 1f) }
            }
        }
        return out
    }

    fun map(cols: Map<Zone, FloatArray>): Map<Int, FloatArray> {
        val full = withVirtualBottom(cols)
        return mapping.mapValues { (_, ws) ->
            val c = FloatArray(3)
            for ((w, k) in ws) full[k]?.let { z -> for (i in 0..2) c[i] += w * z[i] }
            c
        }
    }
}

/** Exponential smoothing with faster reaction on scene cuts, plus colour tuning. */
class Smoother {
    private val state = HashMap<Int, FloatArray>()
    private var last = System.nanoTime()

    fun step(
        target: Map<Int, FloatArray>,
        tauMs: Int,
        brightness: Float,
        saturation: Float,
        sceneCut: Float = 0.35f,
        gamma: Float = 1f,
        whiteBrightness: Float = brightness,
    ): Map<Int, FloatArray> {
        val now = System.nanoTime()
        val dt = ((now - last) / 1e9f).coerceIn(0f, 1f)
        last = now
        val safeGamma = gamma.coerceIn(0.5f, 3f)
        val safeBri = brightness.coerceIn(0f, 2f)
        val safeWhiteBri = whiteBrightness.coerceIn(0f, 2f)
        val safeSat = saturation.coerceIn(0f, 2f)
        val safeCut = sceneCut.coerceIn(0.05f, 2f)
        val out = HashMap<Int, FloatArray>()
        for ((id, t) in target) {
            val p = state[id] ?: t.copyOf()
            val jump = (0..2).maxOf { abs(t[it] - p[it]) }
            val tau = (if (jump > safeCut) tauMs / 4f else tauMs.toFloat()) / 1000f
            val k = if (tau > 0f) 1f - exp(-dt / tau) else 1f
            val n = FloatArray(3) { p[it] + (t[it] - p[it]) * k }
            state[id] = n
            var (r, g, b) = Triple(n[0], n[1], n[2])
            if (safeSat != 1f) {
                val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = y + (r - y) * safeSat; g = y + (g - y) * safeSat; b = y + (b - y) * safeSat
            }
            r = r.coerceIn(0f, 1f); g = g.coerceIn(0f, 1f); b = b.coerceIn(0f, 1f)
            if (safeGamma != 1f) {
                r = r.pow(safeGamma); g = g.pow(safeGamma); b = b.pow(safeGamma)
            }
            val hi = max(r, max(g, b))
            val lo = min(r, min(g, b))
            val w = if (hi > 0f) lo / hi else 0f
            val gain = safeBri * (1f - w) + safeWhiteBri * w
            out[id] = floatArrayOf((r * gain).coerceIn(0f, 1f), (g * gain).coerceIn(0f, 1f), (b * gain).coerceIn(0f, 1f))
        }
        return out
    }

    fun reset() = state.clear()
}
