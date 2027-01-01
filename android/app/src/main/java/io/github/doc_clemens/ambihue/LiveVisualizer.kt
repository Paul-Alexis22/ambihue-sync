package io.github.doc_clemens.ambihue

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Thread-safe store for the optional live TV/Hue visualizer and in-stream light identification.
 *
 * When no client is watching `/api/live`, [shouldPublish] returns false so the sync loop performs
 * zero snapshot allocations. When no light is being identified, [applyIdentifyOverlay] and
 * [applyIdentifyToGradient] return their input references directly.
 */
class LiveVisualizer(
    private val nanoClock: () -> Long = System::nanoTime,
    private val wallClockMs: () -> Long = System::currentTimeMillis,
) {
    data class IdentifyState(
        val lightName: String,
        val startNs: Long,
        val endNs: Long,
    )

    data class ChannelPos(
        val x: Float,
        val y: Float = 1f,
        val z: Float,
    )

    data class ChannelPoint(
        val id: Int,
        val name: String,
        val x: Float,
        val y: Float,
        val z: Float,
        val r: Int,
        val g: Int,
        val b: Int,
    )

    data class Snapshot(
        val updatedAtMs: Long,
        val edges: Map<String, List<IntArray>>,
        val channels: List<ChannelPoint>,
    )

    enum class LayoutChange { NONE, MOVED, TOPOLOGY_CHANGED }

    private val watchUntilNs = AtomicLong(0L)
    private val lastPublishNs = AtomicLong(0L)
    private val identify = AtomicReference<IdentifyState?>(null)
    private val snapshot = AtomicReference<Snapshot?>(null)

    fun markWatched(durationMs: Long = 6_000L) {
        val clamped = durationMs.coerceIn(500L, 30_000L)
        watchUntilNs.set(nanoClock() + clamped * 1_000_000L)
    }

    fun isWatched(nowNs: Long = nanoClock()): Boolean = nowNs < watchUntilNs.get()

    fun shouldPublish(nowNs: Long = nanoClock(), minIntervalMs: Long = 150L): Boolean {
        if (!isWatched(nowNs)) return false
        if (snapshot.get() == null) return true
        return nowNs - lastPublishNs.get() >= minIntervalMs.coerceAtLeast(0L) * 1_000_000L
    }

    /** Triggers a crisp white/off pulse sequence for [lightName] (preserved verbatim, never trimmed). */
    fun triggerIdentify(lightName: String, durationMs: Long = 2_400L) {
        require(lightName.isNotBlank() && lightName.length <= 128) { "invalid light name" }
        val now = nanoClock()
        val clamped = durationMs.coerceIn(400L, 10_000L)
        identify.set(IdentifyState(lightName, now, now + clamped * 1_000_000L))
    }

    fun currentIdentifying(nowNs: Long = nanoClock()): String? {
        val st = identify.get() ?: return null
        if (nowNs < st.endNs) return st.lightName
        identify.compareAndSet(st, null)
        return null
    }

    private fun activeIdentify(nowNs: Long): IdentifyState? {
        val st = identify.get() ?: return null
        if (nowNs < st.endNs) return st
        identify.compareAndSet(st, null)
        return null
    }

    private fun identifyPulseOn(st: IdentifyState, nowNs: Long): Boolean {
        val elapsedNs = (nowNs - st.startNs).coerceAtLeast(0L)
        return ((elapsedNs / PULSE_HALF_PERIOD_NS) % 2L) == 0L
    }

    /** Fast path returns [channels] untouched when no identification is active. */
    fun applyIdentifyOverlay(
        channels: Map<Int, FloatArray>,
        channelNames: Map<Int, String>,
        nowNs: Long = nanoClock(),
    ): Map<Int, FloatArray> {
        val st = activeIdentify(nowNs) ?: return channels
        if (channels.isEmpty()) return channels
        val pulse = if (identifyPulseOn(st, nowNs)) WHITE else BLACK
        var out: HashMap<Int, FloatArray>? = null
        for (cid in channels.keys) {
            if (channelNames[cid] == st.lightName) {
                if (out == null) out = HashMap(channels)
                out[cid] = pulse
            }
        }
        return out ?: channels
    }

    /** Temporarily enables and flashes a gradient strip during identification. */
    fun applyIdentifyToGradient(
        lightName: String,
        enabled: Boolean,
        points: List<FloatArray>,
        nowNs: Long = nanoClock(),
    ): Pair<Boolean, List<FloatArray>> {
        val st = activeIdentify(nowNs) ?: return enabled to points
        if (st.lightName != lightName) return enabled to points
        val pulse = if (identifyPulseOn(st, nowNs)) WHITE else BLACK
        return true to List(points.size) { pulse }
    }

    /**
     * Publishes a normalized snapshot for the SVG visualizer.
     *
     * Edge ordering matches [Mapper] screen coordinates:
     * - `left`: index 0 = bottom (v=-1) -> top (v=+1)
     * - `top`: index 0 = left (u=-1) -> right (u=+1)
     * - `right`: bottom -> top (reversed when [flipRight] is true)
     * - `bottom`: left -> right (Mapper index 0 is right u=+1 unless [flipBottom] is true)
     */
    fun update(
        cols: Map<Zone, FloatArray>,
        channelPositions: Map<Int, ChannelPos>,
        channels: Map<Int, FloatArray>,
        channelNames: Map<Int, String>,
        flipRight: Boolean = false,
        flipBottom: Boolean = false,
        nowNs: Long = nanoClock(),
    ) {
        val bySide = HashMap<String, MutableList<Pair<Int, FloatArray>>>(4)
        for ((zone, rgb) in cols) {
            val side = zone.first
            if (side != "left" && side != "top" && side != "right" && side != "bottom") continue
            bySide.getOrPut(side) { ArrayList() }.add(zone.second to rgb)
        }
        val edges = LinkedHashMap<String, List<IntArray>>(4)
        for (side in SIDES) {
            val list = bySide[side]
            if (list.isNullOrEmpty()) {
                edges[side] = emptyList()
                continue
            }
            list.sortBy { it.first }
            val ordered = when (side) {
                "right" -> if (flipRight) list.asReversed() else list
                "bottom" -> if (!flipBottom) list.asReversed() else list
                else -> list
            }
            edges[side] = ordered.map { (_, rgb) -> toRgbBytes(rgb) }
        }

        val chList = ArrayList<ChannelPoint>(channels.size)
        for (id in channels.keys.sorted()) {
            val rgb = channels[id] ?: continue
            val pos = channelPositions[id] ?: DEFAULT_POS
            val bytes = toRgbBytes(rgb)
            chList.add(
                ChannelPoint(
                    id = id,
                    name = channelNames[id] ?: "#$id",
                    x = pos.x,
                    y = pos.y,
                    z = pos.z,
                    r = bytes[0],
                    g = bytes[1],
                    b = bytes[2],
                )
            )
        }
        snapshot.set(Snapshot(updatedAtMs = wallClockMs(), edges = edges, channels = chList))
        lastPublishNs.set(nowNs)
    }

    fun clear() {
        snapshot.set(null)
        lastPublishNs.set(0L)
        identify.set(null)
    }

    fun toJson(status: String, nowNs: Long = nanoClock(), intermissionActive: Boolean = false): JSONObject {
        val snap = snapshot.get()
        val edgesJson = JSONObject()
        for (side in SIDES) {
            val arr = JSONArray()
            val list = snap?.edges?.get(side).orEmpty()
            for (rgb in list) {
                arr.put(JSONArray().put(rgb[0]).put(rgb[1]).put(rgb[2]))
            }
            edgesJson.put(side, arr)
        }
        val channelsJson = JSONArray()
        snap?.channels?.forEach { ch ->
            channelsJson.put(
                JSONObject()
                    .put("id", ch.id)
                    .put("name", ch.name)
                    .put("x", ch.x.toDouble())
                    .put("y", ch.y.toDouble())
                    .put("z", ch.z.toDouble())
                    .put("rgb", JSONArray().put(ch.r).put(ch.g).put(ch.b))
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("status", status)
            .put("active", snap != null && status == "SYNCING")
            .put("intermissionActive", intermissionActive && status == "SYNCING")
            .put("updatedAtMs", snap?.updatedAtMs ?: 0L)
            .put("identifying", currentIdentifying(nowNs) ?: JSONObject.NULL)
            .put("edges", edgesJson)
            .put("channels", channelsJson)
    }

    companion object {
        private val SIDES = listOf("left", "top", "right", "bottom")
        private const val PULSE_HALF_PERIOD_NS = 400_000_000L
        private val DEFAULT_POS = ChannelPos(0f, 1f, 0f)
        private val WHITE = floatArrayOf(1f, 1f, 1f)
        private val BLACK = floatArrayOf(0f, 0f, 0f)

        private fun toByte(raw: Float): Int =
            if (raw.isFinite()) (raw.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255) else 0

        private fun toRgbBytes(rgb: FloatArray): IntArray = intArrayOf(
            toByte(rgb.getOrElse(0) { 0f }),
            toByte(rgb.getOrElse(1) { 0f }),
            toByte(rgb.getOrElse(2) { 0f }),
        )

        /**
         * Extracts finite `(x, y, z)` channel coordinates from Hue entertainment area JSON.
         * Hue convention: `x` = -1 left .. +1 right, `y` = +1 TV wall .. -1 behind sofa,
         * `z` = -1 floor .. +1 ceiling. When `y` is omitted or non-finite, defaults to `1f` (TV wall).
         */
        fun extractChannelPositions(channelsJson: JSONArray?): Map<Int, ChannelPos> {
            if (channelsJson == null || channelsJson.length() == 0) return emptyMap()
            val out = HashMap<Int, ChannelPos>(channelsJson.length())
            for (i in 0 until channelsJson.length()) {
                val ch = channelsJson.optJSONObject(i) ?: continue
                if (!ch.has("channel_id")) continue
                val id = ch.optInt("channel_id", Int.MIN_VALUE)
                if (id == Int.MIN_VALUE) continue
                val pos = ch.optJSONObject("position") ?: continue
                val x = pos.optDouble("x", Double.NaN)
                val z = pos.optDouble("z", Double.NaN)
                if (!x.isFinite() || !z.isFinite()) continue
                val yRaw = pos.optDouble("y", Double.NaN)
                val y = if (yRaw.isFinite()) yRaw.toFloat().coerceIn(-1.5f, 1.5f) else 1f
                out[id] = ChannelPos(
                    x = x.toFloat().coerceIn(-1.5f, 1.5f),
                    y = y,
                    z = z.toFloat().coerceIn(-1.5f, 1.5f),
                )
            }
            return out
        }

        /** Compares two channel position maps to distinguish moves from channel additions/removals. */
        fun detectLayoutChange(
            previous: Map<Int, ChannelPos>,
            current: Map<Int, ChannelPos>,
            epsilon: Float = 0.005f,
        ): LayoutChange {
            if (previous.keys != current.keys) return LayoutChange.TOPOLOGY_CHANGED
            for ((id, oldPos) in previous) {
                val newPos = current[id] ?: return LayoutChange.TOPOLOGY_CHANGED
                if (kotlin.math.abs(oldPos.x - newPos.x) >= epsilon ||
                    kotlin.math.abs(oldPos.y - newPos.y) >= epsilon ||
                    kotlin.math.abs(oldPos.z - newPos.z) >= epsilon
                ) {
                    return LayoutChange.MOVED
                }
            }
            return LayoutChange.NONE
        }
    }
}
