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
    private class WeightedZone(val weight: Float, val zone: Zone, val vbottomIdx: Int)

    private val zones = HashMap<Zone, FloatArray>()
    private val mapping = HashMap<Int, Array<WeightedZone>>()
    private val tops = ArrayList<Pair<Float, Zone>>()
    private val vbottomU = FloatArray(15)
    private val vbottomBuf = Array(15) { FloatArray(3) }
    private val lowLeftBuf = FloatArray(3)
    private val lowRightBuf = FloatArray(3)
    private val topTmpBuf = FloatArray(3)
    private val reusableOut: HashMap<Int, FloatArray>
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
        if (!hasBottom) {
            for (i in 0 until 15) {
                val u = -1f + (2 * i + 1f) / 15
                val k = "vbottom" to i
                zones[k] = floatArrayOf(u, -1f)
                vbottomU[i] = u
            }
        }
        for ((k, p) in zones) if (k.first == "top") tops.add(p[0] to k)
        tops.sortBy { it.first }

        // sample points per channel: (u, v, gain)
        val samples = HashMap<Int, List<FloatArray>>()
        val byLight = HashMap<String, MutableList<Int>>()
        val pos = HashMap<Int, FloatArray>()
        for (i in 0 until channels.length()) {
            val ch = channels.optJSONObject(i) ?: continue
            if (!ch.has("channel_id")) continue
            val id = ch.optInt("channel_id", Int.MIN_VALUE)
            if (id == Int.MIN_VALUE) continue
            val p = ch.optJSONObject("position") ?: continue
            val px = p.optDouble("x", Double.NaN)
            val pz = p.optDouble("z", Double.NaN)
            if (!px.isFinite() || !pz.isFinite()) continue
            val xf = px.toFloat()
            val zf = pz.toFloat()
            pos[id] = floatArrayOf(xf, zf)
            samples[id] = listOf(floatArrayOf(xf, zf, 1f))
            names[id]?.let { byLight.getOrPut(it) { mutableListOf() }.add(id) }
        }
        // strips wider than the TV: spread the channels over the physical strip, picture on the TV-wide middle
        for (name in lights.keys()) {
            val o = lights.optJSONObject(name) ?: continue
            val ids = byLight[name]?.sortedBy { pos[it]!![0] }?.let { if (o.optBoolean("reverse")) it.reversed() else it } ?: continue
            val (uL, uR) = stripExtent(o, tvWidthCm) ?: continue
            val fade = o.optBoolean("fade", true)
            val v = o.optDouble("v", -1.15).let { if (it.isFinite()) it.toFloat() else -1.15f }
            val n = ids.size
            if (n == 0) continue
            ids.forEachIndexed { idx, id ->
                val a0 = uL + (uR - uL) * idx / n
                val a1 = uL + (uR - uL) * (idx + 1) / n
                samples[id] = (0 until 7).map { j ->
                    val u = a0 + (a1 - a0) * (j + 0.5f) / 7
                    floatArrayOf(u.coerceIn(-1f, 1f), v, fadeAt(u, uL, uR, fade))
                }
            }
        }
        val safeSpread = if (spread.isFinite()) spread.coerceIn(0.1f, 2f) else 0.45f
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
            val list = ArrayList<WeightedZone>()
            for ((k, weight) in acc) {
                if (weight > 0.01f) {
                    list.add(WeightedZone(weight, k, if (k.first == "vbottom") k.second else -1))
                }
            }
            mapping[id] = list.toTypedArray()
        }
        reusableOut = HashMap(mapping.size)
        for (id in mapping.keys) reusableOut[id] = FloatArray(3)
    }

    val channelIds: Set<Int> get() = mapping.keys

    companion object {
        private val LEFT_0: Zone = "left" to 0
        private val LEFT_1: Zone = "left" to 1
        private val RIGHT_0: Zone = "right" to 0
        private val RIGHT_1: Zone = "right" to 1

        /**
         * Physical extent of a light strip in screen units (TV picture = -1..1), from the light's settings:
         * leftCm/rightCm = distance from the TV centre to the strip's left/right end (asymmetric strips),
         * or lengthCm for a strip centred under the TV. null = no strip geometry set.
         */
        fun stripExtent(o: JSONObject, tvWidthCm: Int): Pair<Float, Float>? {
            if (tvWidthCm <= 0) return null
            val half = tvWidthCm / 2f
            if (o.has("leftCm") && o.has("rightCm") && !o.isNull("leftCm") && !o.isNull("rightCm")) {
                val l = o.optDouble("leftCm", Double.NaN)
                val r = o.optDouble("rightCm", Double.NaN)
                if (!l.isFinite() || !r.isFinite()) return null
                return -l.toFloat() / half to r.toFloat() / half
            }
            val len = o.optDouble("lengthCm", 0.0).takeIf { it.isFinite() }?.toFloat() ?: 0f
            if (len <= 0f) return null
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

    private fun topAtInto(cols: Map<Zone, FloatArray>, u: Float, dst: FloatArray): FloatArray? {
        if (tops.isEmpty()) return null
        if (u <= tops.first().first) return cols[tops.first().second]
        for (i in 0 until tops.size - 1) {
            val (u0, k0) = tops[i]; val (u1, k1) = tops[i + 1]
            if (u <= u1) {
                val c0 = cols[k0] ?: return null; val c1 = cols[k1] ?: return null
                val t = (u - u0) / (u1 - u0)
                val inv = 1f - t
                dst[0] = c0[0] * inv + c1[0] * t
                dst[1] = c0[1] * inv + c1[1] * t
                dst[2] = c0[2] * inv + c1[2] * t
                return dst
            }
        }
        return cols[tops.last().second]
    }

    private fun lowSideInto(cols: Map<Zone, FloatArray>, z0: Zone, z1: Zone, dst: FloatArray): FloatArray? {
        val c0 = cols[z0] ?: return null
        val c1 = cols[z1] ?: return c0
        dst[0] = c0[0] * 0.8f + c1[0] * 0.2f
        dst[1] = c0[1] * 0.8f + c1[1] * 0.2f
        dst[2] = c0[2] * 0.8f + c1[2] * 0.2f
        return dst
    }

    /**
     * No bottom LEDs: estimate the bottom edge from all zones into pre-allocated [vbottomBuf]
     * without copying [cols] or allocating per-frame FloatArrays.
     */
    private fun computeVirtualBottom(cols: Map<Zone, FloatArray>): Boolean {
        if (hasBottom) return false
        val l = lowSideInto(cols, LEFT_0, LEFT_1, lowLeftBuf) ?: return false
        val r = lowSideInto(cols, RIGHT_0, RIGHT_1, lowRightBuf) ?: return false
        val tl = if (tops.isEmpty()) null else cols[tops.first().second]
        val tr = if (tops.isEmpty()) null else cols[tops.last().second]
        for (i in 0 until 15) {
            val u = vbottomU[i]
            val t = (u + 1f) / 2f
            val inv = 1f - t
            val dst = vbottomBuf[i]
            val top = if (tl != null && tr != null) topAtInto(cols, u, topTmpBuf) else null
            if (top == null || tl == null || tr == null) {
                dst[0] = l[0] * inv + r[0] * t
                dst[1] = l[1] * inv + r[1] * t
                dst[2] = l[2] * inv + r[2] * t
            } else {
                // Coons patch: the top-edge column above, shifted by how the colour changes from top to bottom
                // at the two sides (lowest side zones vs. top corners), blended linearly across the picture.
                dst[0] = (top[0] + (l[0] - tl[0]) * inv + (r[0] - tr[0]) * t).coerceIn(0f, 1f)
                dst[1] = (top[1] + (l[1] - tl[1]) * inv + (r[1] - tr[1]) * t).coerceIn(0f, 1f)
                dst[2] = (top[2] + (l[2] - tl[2]) * inv + (r[2] - tr[2]) * t).coerceIn(0f, 1f)
            }
        }
        return true
    }

    fun map(cols: Map<Zone, FloatArray>, reuseOutput: Boolean = false): Map<Int, FloatArray> {
        val hasVbottom = computeVirtualBottom(cols)
        val out = if (reuseOutput) reusableOut else HashMap(mapping.size)
        for ((id, ws) in mapping) {
            var r = 0f; var g = 0f; var b = 0f
            for (wz in ws) {
                val z = if (wz.vbottomIdx >= 0) {
                    if (hasVbottom) vbottomBuf[wz.vbottomIdx] else continue
                } else {
                    cols[wz.zone] ?: continue
                }
                val w = wz.weight
                r += w * z[0]
                g += w * z[1]
                b += w * z[2]
            }
            if (reuseOutput) {
                val dst = reusableOut[id]!!
                dst[0] = r; dst[1] = g; dst[2] = b
            } else {
                out[id] = floatArrayOf(r, g, b)
            }
        }
        return out
    }
}

/** Exponential smoothing with faster reaction on scene cuts, plus colour tuning. */
class Smoother(private val nanoClock: () -> Long = System::nanoTime) {
    private val state = HashMap<Int, FloatArray>()
    private val reusableOut = HashMap<Int, FloatArray>()
    private var last = nanoClock()

    fun step(
        target: Map<Int, FloatArray>,
        tauMs: Int,
        brightness: Float,
        saturation: Float,
        sceneCut: Float = 0.35f,
        gamma: Float = 1f,
        whiteBrightness: Float = brightness,
        minBrightness: Float = 0f,
        minBrightnessWarm: Boolean = true,
        preserveHue: Boolean = false,
        reuseOutput: Boolean = false,
    ): Map<Int, FloatArray> {
        val now = nanoClock()
        val dt = ((now - last) / 1e9f).let { if (it.isFinite()) it.coerceIn(0f, 1f) else 0f }
        last = now
        val safeTauMs = tauMs.coerceAtLeast(0)
        val safeGamma = if (gamma.isFinite()) gamma.coerceIn(0.5f, 3f) else 1f
        val safeBri = if (brightness.isFinite()) brightness.coerceIn(0f, 2f) else 1f
        val safeWhiteBri = if (whiteBrightness.isFinite()) whiteBrightness.coerceIn(0f, 2f) else safeBri
        val safeSat = if (saturation.isFinite()) saturation.coerceIn(0f, 2f) else 1f
        val safeCut = if (sceneCut.isFinite()) sceneCut.coerceIn(0.05f, 2f) else 0.35f
        val safeMinBri = if (minBrightness.isFinite()) minBrightness.coerceIn(0f, 0.25f) else 0f
        val tG = if (minBrightnessWarm) 0.72f else 1f
        val tB = if (minBrightnessWarm) 0.42f else 1f
        val out = if (reuseOutput) {
            if (reusableOut.size != target.size) reusableOut.clear()
            reusableOut
        } else {
            HashMap(target.size)
        }
        for ((id, rawT) in target) {
            val rRaw = rawT.getOrElse(0) { 0f }
            val gRaw = rawT.getOrElse(1) { 0f }
            val bRaw = rawT.getOrElse(2) { 0f }
            val t0 = if (rRaw.isFinite()) rRaw.coerceIn(0f, 1f) else 0f
            val t1 = if (gRaw.isFinite()) gRaw.coerceIn(0f, 1f) else 0f
            val t2 = if (bRaw.isFinite()) bRaw.coerceIn(0f, 1f) else 0f
            var p = state[id]
            if (p == null) {
                p = floatArrayOf(t0, t1, t2)
                state[id] = p
            } else {
                val jump = max(abs(t0 - p[0]), max(abs(t1 - p[1]), abs(t2 - p[2])))
                val tau = (if (jump > safeCut) safeTauMs / 4f else safeTauMs.toFloat()) / 1000f
                val k = if (tau > 0f) 1f - exp(-dt / tau) else 1f
                p[0] += (t0 - p[0]) * k
                p[1] += (t1 - p[1]) * k
                p[2] += (t2 - p[2]) * k
            }
            var r = p[0]
            var g = p[1]
            var b = p[2]
            if (safeSat != 1f) {
                val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = y + (r - y) * safeSat
                g = y + (g - y) * safeSat
                b = y + (b - y) * safeSat
            }
            r = r.coerceIn(0f, 1f)
            g = g.coerceIn(0f, 1f)
            b = b.coerceIn(0f, 1f)
            if (safeGamma != 1f) {
                r = r.pow(safeGamma)
                g = g.pow(safeGamma)
                b = b.pow(safeGamma)
            }
            val hi = max(r, max(g, b))
            val lo = min(r, min(g, b))
            val w = if (hi > 0f) lo / hi else 0f
            val rawGain = safeBri * (1f - w) + safeWhiteBri * w
            val gain = if (preserveHue && rawGain > 1f && hi > 0f) min(rawGain, 1f / hi) else rawGain
            var outR = (r * gain).coerceIn(0f, 1f)
            var outG = (g * gain).coerceIn(0f, 1f)
            var outB = (b * gain).coerceIn(0f, 1f)
            if (safeMinBri > 0f) {
                val peak = max(outR, max(outG, outB))
                if (peak < safeMinBri) {
                    val add = safeMinBri - peak
                    outR = (outR + add).coerceIn(0f, 1f)
                    outG = (outG + add * tG).coerceIn(0f, 1f)
                    outB = (outB + add * tB).coerceIn(0f, 1f)
                }
            }
            if (reuseOutput) {
                val dst = out.getOrPut(id) { FloatArray(3) }
                dst[0] = outR; dst[1] = outG; dst[2] = outB
            } else {
                out[id] = floatArrayOf(outR, outG, outB)
            }
        }
        return out
    }

    fun reset() {
        state.clear()
        reusableOut.clear()
    }
}
