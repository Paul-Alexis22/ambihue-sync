package io.github.doc_clemens.ambihue

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.time.LocalTime
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Impact of a SharedPreferences key change on [SyncService]. */
enum class PrefImpact {
    NONE,
    WAKE_ONLY,
    REBUILD_MAPPER,
    RESTART_SESSION,
}

/** Classifies SharedPreferences keys so colour tweaks never rebuild mappers or restart sessions. */
object PrefClassifier {
    private val restartKeys = setOf(
        "area_id",
        "strip_mode",
        "bridge_ip",
        "app_key",
        "client_key",
        "tv_host",
        "tv_user",
        "tv_pass",
    )

    private val mapperKeys = setOf(
        "spread",
        "tv_width_cm",
        "flip_right",
        "flip_bottom",
        "lights",
    )

    private val wakeKeys = setOf(
        "mode",
        "smoothing_ms",
        "brightness",
        "white_brightness",
        "saturation",
        "gamma",
        "scene_cut",
        "fps",
        "min_brightness",
        "min_brightness_warm",
        "preserve_hue",
        "night_enabled",
        "night_start_min",
        "night_end_min",
        "night_brightness_scale",
        "night_white_scale",
        "active_preset",
        "custom_presets",
    )

    fun classify(key: String?): PrefImpact = when {
        key == null || key in restartKeys -> PrefImpact.RESTART_SESSION
        key in mapperKeys -> PrefImpact.REBUILD_MAPPER
        key in wakeKeys -> PrefImpact.WAKE_ONLY
        else -> PrefImpact.NONE
    }
}

/** Automatic night-mode dimming schedule configuration. */
data class NightConfig(
    val enabled: Boolean = false,
    val startMin: Int = 22 * 60 + 30,
    val endMin: Int = 7 * 60,
    val brightnessScale: Float = 0.6f,
    val whiteScale: Float = 0.5f,
)

/** Evaluates night-mode time windows safely across midnight boundaries. */
object NightSchedule {
    private val timeRegex = Regex("^(\\d{1,2}):(\\d{2})$")

    fun currentMinutesOfDay(): Int = LocalTime.now().let { it.hour * 60 + it.minute }

    fun isActive(nowMinutes: Int, enabled: Boolean, startMin: Int, endMin: Int): Boolean {
        if (!enabled) return false
        val now = nowMinutes.coerceIn(0, 1439)
        val start = startMin.coerceIn(0, 1439)
        val end = endMin.coerceIn(0, 1439)
        if (start == end) return false // empty window never dims 24/7
        return if (start < end) {
            now in start until end
        } else {
            now >= start || now < end
        }
    }

    fun isActive(nowMinutes: Int, cfg: NightConfig): Boolean =
        isActive(nowMinutes, cfg.enabled, cfg.startMin, cfg.endMin)

    /** Returns `(brightnessMultiplier, whiteBrightnessMultiplier)` for [nowMinutes]. */
    fun effectiveMultipliers(nowMinutes: Int, cfg: NightConfig): Pair<Float, Float> {
        if (!isActive(nowMinutes, cfg)) return 1f to 1f
        val bri = cfg.brightnessScale.takeIf { it.isFinite() }?.coerceIn(0.1f, 1f) ?: 1f
        val white = cfg.whiteScale.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f
        return bri to white
    }

    fun parseTimeMinutes(hhmm: String?): Int? {
        if (hhmm == null) return null
        val m = timeRegex.matchEntire(hhmm.trim()) ?: return null
        val h = m.groupValues[1].toIntOrNull() ?: return null
        val min = m.groupValues[2].toIntOrNull() ?: return null
        if (h !in 0..23 || min !in 0..59) return null
        return h * 60 + min
    }

    fun formatTimeMinutes(min: Int): String {
        val c = min.coerceIn(0, 1439)
        return String.format(Locale.US, "%02d:%02d", c / 60, c % 60)
    }
}

/** Per-light override parsed from `prefs.lights`. */
data class LightTuning(
    val enabled: Boolean = true,
    val gain: Float = 1f,
)

/** Per-light enable/disable toggle and post-gamma brightness multiplier. */
object LightControl {
    const val MIN_GAIN = 0f
    const val MAX_GAIN = 1.5f
    const val MAX_LIGHTS = 64

    private fun copyJson(src: JSONObject?): JSONObject =
        if (src == null) JSONObject() else runCatching { JSONObject(src.toString()) }.getOrDefault(JSONObject())

    private fun clampGain(raw: Any?): Float? {
        val d = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.toDoubleOrNull() ?: Double.NaN
            else -> Double.NaN
        }
        return if (d.isFinite()) d.toFloat().coerceIn(MIN_GAIN, MAX_GAIN) else null
    }

    /**
     * Parses only active per-light overrides (`!enabled || gain != 1f`).
     * Light names are preserved verbatim (never trimmed).
     */
    fun parse(lights: JSONObject?): Map<String, LightTuning> {
        if (lights == null || lights.length() == 0) return emptyMap()
        val out = LinkedHashMap<String, LightTuning>()
        for (name in lights.keys()) {
            val o = lights.optJSONObject(name) ?: continue
            val enabled = if (o.has("enabled") && !o.isNull("enabled")) {
                o.opt("enabled") as? Boolean ?: true
            } else {
                true
            }
            val gain = if (o.has("gain") && !o.isNull("gain")) {
                o.optDouble("gain", Double.NaN).takeIf { it.isFinite() }?.toFloat()?.coerceIn(MIN_GAIN, MAX_GAIN) ?: 1f
            } else {
                1f
            }
            if (!enabled || gain != 1f) {
                out[name] = LightTuning(enabled = enabled, gain = gain)
            }
        }
        return out
    }

    private fun scaleRgb(rgb: FloatArray, gain: Float): FloatArray = FloatArray(3) { i ->
        val v = rgb.getOrElse(i) { 0f }
        val safe = if (v.isFinite()) v else 0f
        (safe * gain).coerceIn(0f, 1f)
    }

    /** Applies per-light enable/gain overrides to Entertainment stream channels. */
    fun applyToChannels(
        channels: Map<Int, FloatArray>,
        channelNames: Map<Int, String>,
        lights: JSONObject?,
    ): Map<Int, FloatArray> {
        if (channels.isEmpty()) return channels
        return applyToChannels(channels, channelNames, parse(lights))
    }

    /** Zero-JSON-parse overload for hot loops using pre-parsed [overrides]. */
    fun applyToChannels(
        channels: Map<Int, FloatArray>,
        channelNames: Map<Int, String>,
        overrides: Map<String, LightTuning>,
    ): Map<Int, FloatArray> {
        if (channels.isEmpty() || overrides.isEmpty()) return channels
        val out = HashMap<Int, FloatArray>(channels.size)
        for ((cid, rgb) in channels) {
            val name = channelNames[cid]
            val ov = if (name != null) overrides[name] else null
            out[cid] = when {
                ov == null -> rgb
                !ov.enabled -> floatArrayOf(0f, 0f, 0f)
                ov.gain != 1f -> scaleRgb(rgb, ov.gain)
                else -> rgb
            }
        }
        return out
    }

    /** Applies per-light enable/gain override to a REST gradient strip's colour points. */
    fun applyToGradientLight(
        lightName: String,
        points: List<FloatArray>,
        lights: JSONObject?,
    ): Pair<Boolean, List<FloatArray>> = applyToGradientLight(lightName, points, parse(lights))

    /** Zero-JSON-parse overload for hot loops using pre-parsed [overrides]. */
    fun applyToGradientLight(
        lightName: String,
        points: List<FloatArray>,
        overrides: Map<String, LightTuning>,
    ): Pair<Boolean, List<FloatArray>> {
        val ov = overrides[lightName] ?: return true to points
        if (!ov.enabled) return false to List(points.size) { floatArrayOf(0f, 0f, 0f) }
        if (ov.gain == 1f) return true to points
        return true to points.map { scaleRgb(it, ov.gain) }
    }

    /**
     * Merges an `enabled` and/or `gain` update for one light while preserving existing
     * keys (`lengthCm`, `leftCm`, `rightCm`, `fade`, `reverse`, `v`, etc.) and exact key spacing.
     */
    fun mergeLightPatch(
        existing: JSONObject?,
        name: String,
        enabled: Boolean?,
        gain: Float?,
    ): JSONObject {
        val out = copyJson(existing)
        if (name.isBlank() || name.length > MAX_LIGHT_NAME_LEN) return out
        if (!out.has(name) && out.length() >= MAX_LIGHTS) return out
        val entry = out.optJSONObject(name)?.let(::copyJson) ?: JSONObject()
        if (enabled != null) entry.put("enabled", enabled)
        if (gain != null && gain.isFinite()) entry.put("gain", gain.coerceIn(MIN_GAIN, MAX_GAIN).toDouble())
        out.put(name, entry)
        return out
    }

    /** Copies and validates up to [MAX_LIGHTS] light entries, preserving exact keys (including trailing spaces). */
    fun sanitizeLightsJson(raw: JSONObject?): JSONObject {
        val out = JSONObject()
        if (raw == null) return out
        var count = 0
        for (name in raw.keys()) {
            if (count >= MAX_LIGHTS) break
            if (name.isBlank() || name.length > MAX_LIGHT_NAME_LEN) continue
            val src = raw.optJSONObject(name) ?: continue
            val dst = JSONObject()
            for (k in listOf("lengthCm", "leftCm", "rightCm", "v")) {
                if (src.has(k) && !src.isNull(k)) {
                    val d = src.optDouble(k, Double.NaN)
                    if (d.isFinite()) dst.put(k, d)
                }
            }
            for (k in listOf("fade", "reverse", "enabled")) {
                if (src.has(k) && !src.isNull(k)) {
                    (src.opt(k) as? Boolean)?.let { dst.put(k, it) }
                }
            }
            if (src.has("gain") && !src.isNull("gain")) {
                clampGain(src.opt("gain"))?.let { dst.put("gain", it.toDouble()) }
            }
            out.put(name, dst)
            count++
        }
        return out
    }

    const val MAX_LIGHT_NAME_LEN = 128
}

/** Named colour & dynamics preset that can be applied in one tap. */
data class Preset(
    val id: String,
    val nameFr: String,
    val nameEn: String,
    val builtin: Boolean,
    val brightness: Float,
    val whiteBrightness: Float,
    val saturation: Float,
    val gamma: Float,
    val smoothingMs: Int,
    val sceneCut: Float,
    val spread: Float,
    val targetFps: Int,
    val minBrightness: Float,
)

/** Built-in and user-saved presets stored in `prefs.customPresets`. */
object Presets {
    const val MAX_CUSTOM_PRESETS = 12
    private const val MAX_NAME_LEN = 32
    private const val FLOAT_EPS = 1e-3f

    val BUILTINS: List<Preset> = listOf(
        Preset(
            id = "cinema",
            nameFr = "Cinéma",
            nameEn = "Cinema",
            builtin = true,
            brightness = 1.35f,
            whiteBrightness = 0.30f,
            saturation = 1.35f,
            gamma = 1.6f,
            smoothingMs = 250,
            sceneCut = 0.55f,
            spread = 0.45f,
            targetFps = 25,
            minBrightness = 0.02f,
        ),
        Preset(
            id = "ambilight_max",
            nameFr = "Ambilight Max",
            nameEn = "Ambilight Max",
            builtin = true,
            brightness = 1.45f,
            whiteBrightness = 0.85f,
            saturation = 1.35f,
            gamma = 1.1f,
            smoothingMs = 150,
            sceneCut = 0.30f,
            spread = 0.45f,
            targetFps = 25,
            minBrightness = 0f,
        ),
        Preset(
            id = "gaming",
            nameFr = "Jeux / Sport",
            nameEn = "Gaming / Sports",
            builtin = true,
            brightness = 1.25f,
            whiteBrightness = 0.55f,
            saturation = 1.40f,
            gamma = 1.2f,
            smoothingMs = 80,
            sceneCut = 0.25f,
            spread = 0.35f,
            targetFps = 25,
            minBrightness = 0f,
        ),
        Preset(
            id = "chill",
            nameFr = "Soirée douce",
            nameEn = "Relaxed",
            builtin = true,
            brightness = 0.85f,
            whiteBrightness = 0.25f,
            saturation = 1.05f,
            gamma = 1.4f,
            smoothingMs = 550,
            sceneCut = 0.75f,
            spread = 0.65f,
            targetFps = 20,
            minBrightness = 0.02f,
        ),
        Preset(
            id = "night",
            nameFr = "Nuit",
            nameEn = "Night",
            builtin = true,
            brightness = 0.55f,
            whiteBrightness = 0.15f,
            saturation = 1.00f,
            gamma = 1.8f,
            smoothingMs = 450,
            sceneCut = 0.65f,
            spread = 0.55f,
            targetFps = 20,
            minBrightness = 0.01f,
        ),
        Preset(
            id = "default",
            nameFr = "Standard",
            nameEn = "Default",
            builtin = true,
            brightness = 1.0f,
            whiteBrightness = 1.0f,
            saturation = 1.0f,
            gamma = 1.0f,
            smoothingMs = 300,
            sceneCut = 0.35f,
            spread = 0.45f,
            targetFps = 25,
            minBrightness = 0f,
        ),
    )

    val BUILTIN_IDS: Set<String> = BUILTINS.map { it.id }.toSet()

    private fun optFiniteFloat(o: JSONObject, key: String, def: Float, min: Float, max: Float): Float {
        if (!o.has(key) || o.isNull(key)) return def.coerceIn(min, max)
        val d = o.optDouble(key, Double.NaN)
        return if (d.isFinite()) d.toFloat().coerceIn(min, max) else def.coerceIn(min, max)
    }

    private fun optClampedInt(o: JSONObject, key: String, def: Int, min: Int, max: Int): Int {
        if (!o.has(key) || o.isNull(key)) return def.coerceIn(min, max)
        val d = o.optDouble(key, Double.NaN)
        return if (d.isFinite()) d.roundToInt().coerceIn(min, max) else def.coerceIn(min, max)
    }

    private val COMBINING_MARKS_REGEX = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
    private val CUSTOM_ID_REGEX = Regex("^u_[a-z0-9_]{1,24}$")

    private fun slugify(name: String): String {
        val normalized = Normalizer.normalize(name, Normalizer.Form.NFD)
            .replace(COMBINING_MARKS_REGEX, "")
            .lowercase(Locale.US)
            .replace(NON_ALNUM_REGEX, "_")
            .trim('_')
            .take(24)
        return "u_" + normalized.ifEmpty { "custom" }
    }

    private fun presetToJson(p: Preset): JSONObject = JSONObject()
        .put("id", p.id)
        .put("nameFr", p.nameFr)
        .put("nameEn", p.nameEn)
        .put("builtin", p.builtin)
        .put("brightness", p.brightness.toDouble())
        .put("whiteBrightness", p.whiteBrightness.toDouble())
        .put("saturation", p.saturation.toDouble())
        .put("gamma", p.gamma.toDouble())
        .put("smoothingMs", p.smoothingMs)
        .put("sceneCut", p.sceneCut.toDouble())
        .put("spread", p.spread.toDouble())
        .put("targetFps", p.targetFps)
        .put("minBrightness", p.minBrightness.toDouble())

    fun parseCustom(raw: JSONObject?): List<Preset> {
        if (raw == null || raw.length() == 0) return emptyList()
        val out = ArrayList<Preset>()
        for (id in raw.keys()) {
            if (out.size >= MAX_CUSTOM_PRESETS) break
            if (id.isBlank() || id in BUILTIN_IDS || !CUSTOM_ID_REGEX.matches(id)) continue
            val o = raw.optJSONObject(id) ?: continue
            val name = (o.optString("nameFr").ifBlank { o.optString("nameEn") }.ifBlank { o.optString("name") })
                .trim()
                .take(MAX_NAME_LEN)
            if (name.isEmpty()) continue
            val nameEn = o.optString("nameEn").trim().take(MAX_NAME_LEN).ifEmpty { name }
            val bri = optFiniteFloat(o, "brightness", 1f, 0.05f, 1.5f)
            out.add(
                Preset(
                    id = id,
                    nameFr = name,
                    nameEn = nameEn,
                    builtin = false,
                    brightness = bri,
                    whiteBrightness = optFiniteFloat(o, "whiteBrightness", bri, 0f, 1.5f),
                    saturation = optFiniteFloat(o, "saturation", 1f, 0f, 2f),
                    gamma = optFiniteFloat(o, "gamma", 1f, 0.5f, 3f),
                    smoothingMs = optClampedInt(o, "smoothingMs", 300, 0, 3000),
                    sceneCut = optFiniteFloat(o, "sceneCut", 0.35f, 0.05f, 1.05f),
                    spread = optFiniteFloat(o, "spread", 0.45f, 0.15f, 1.2f),
                    targetFps = optClampedInt(o, "targetFps", 25, 5, 25),
                    minBrightness = optFiniteFloat(o, "minBrightness", 0f, 0f, 0.25f),
                )
            )
        }
        return out
    }

    fun all(customRaw: JSONObject?): List<Preset> = BUILTINS + parseCustom(customRaw)

    fun find(id: String?, customRaw: JSONObject?): Preset? {
        if (id.isNullOrBlank()) return null
        return all(customRaw).firstOrNull { it.id == id }
    }

    /** Applies only the preset's tuning values and active ID (never touches pairing, mode, night or lights). */
    fun apply(preset: Preset, prefs: Prefs) = prefs.applyPresetTuning(preset)

    /** Cycles to the next preset (built-in + custom) and applies it atomically. */
    fun cyclePreset(prefs: Prefs): Preset {
        val list = all(prefs.customPresets)
        val currentId = resolveActivePreset(prefs)
        val idx = if (currentId == null) -1 else list.indexOfFirst { it.id == currentId }
        val next = list[(idx + 1) % list.size]
        apply(next, prefs)
        return next
    }

    fun matchesPrefs(preset: Preset, prefs: Prefs): Boolean =
        abs(preset.brightness - prefs.brightness) <= FLOAT_EPS &&
            abs(preset.whiteBrightness - prefs.whiteBrightness) <= FLOAT_EPS &&
            abs(preset.saturation - prefs.saturation) <= FLOAT_EPS &&
            abs(preset.gamma - prefs.gamma) <= FLOAT_EPS &&
            preset.smoothingMs == prefs.smoothingMs &&
            abs(preset.sceneCut - prefs.sceneCut) <= FLOAT_EPS &&
            abs(preset.spread - prefs.spread) <= FLOAT_EPS &&
            preset.targetFps == prefs.fps &&
            abs(preset.minBrightness - prefs.minBrightness) <= FLOAT_EPS

    fun resolveActivePreset(prefs: Prefs): String? {
        val current = prefs.activePreset ?: return null
        val p = find(current, prefs.customPresets) ?: return null
        return if (matchesPrefs(p, prefs)) p.id else null
    }

    fun saveCustom(name: String?, prefs: Prefs): Preset {
        val cleanName = name?.trim()?.take(MAX_NAME_LEN) ?: ""
        if (cleanName.isEmpty()) throw IllegalArgumentException("invalid preset name")
        val id = slugify(cleanName)
        val existingMap = JSONObject()
        for (p in parseCustom(prefs.customPresets)) {
            existingMap.put(p.id, presetToJson(p))
        }
        if (!existingMap.has(id) && existingMap.length() >= MAX_CUSTOM_PRESETS) {
            throw IllegalStateException("max presets reached")
        }
        val created = Preset(
            id = id,
            nameFr = cleanName,
            nameEn = cleanName,
            builtin = false,
            brightness = prefs.brightness,
            whiteBrightness = prefs.whiteBrightness,
            saturation = prefs.saturation,
            gamma = prefs.gamma,
            smoothingMs = prefs.smoothingMs,
            sceneCut = prefs.sceneCut,
            spread = prefs.spread,
            targetFps = prefs.fps,
            minBrightness = prefs.minBrightness,
        )
        existingMap.put(id, presetToJson(created))
        prefs.customPresets = existingMap
        prefs.activePreset = id
        return created
    }

    fun deleteCustom(id: String?, prefs: Prefs): Boolean {
        if (id in BUILTIN_IDS) throw IllegalArgumentException("cannot delete builtin preset")
        if (id.isNullOrBlank()) return false
        val current = JSONObject()
        var removed = false
        for (p in parseCustom(prefs.customPresets)) {
            if (p.id == id) {
                removed = true
            } else {
                current.put(p.id, presetToJson(p))
            }
        }
        if (removed) {
            prefs.customPresets = current
            if (prefs.activePreset == id) prefs.activePreset = null
        }
        return removed
    }

    fun toJsonArray(customRaw: JSONObject?): JSONArray = JSONArray().apply {
        for (p in all(customRaw)) put(presetToJson(p))
    }
}

/** Safe JSON import/export for non-secret settings (also supports Python prototype `config.json`). */
object ConfigCodec {
    const val SCHEMA_VERSION = 1

    data class ImportResult(val appliedKeys: List<String>)

    fun exportJson(prefs: Prefs): JSONObject {
        val customObj = JSONObject()
        for (p in Presets.parseCustom(prefs.customPresets)) {
            customObj.put(
                p.id,
                JSONObject()
                    .put("nameFr", p.nameFr)
                    .put("nameEn", p.nameEn)
                    .put("brightness", p.brightness.toDouble())
                    .put("whiteBrightness", p.whiteBrightness.toDouble())
                    .put("saturation", p.saturation.toDouble())
                    .put("gamma", p.gamma.toDouble())
                    .put("smoothingMs", p.smoothingMs)
                    .put("sceneCut", p.sceneCut.toDouble())
                    .put("spread", p.spread.toDouble())
                    .put("targetFps", p.targetFps)
                    .put("minBrightness", p.minBrightness.toDouble())
            )
        }
        val night = JSONObject()
            .put("enabled", prefs.nightEnabled)
            .put("startMin", prefs.nightStartMin)
            .put("endMin", prefs.nightEndMin)
            .put("start", NightSchedule.formatTimeMinutes(prefs.nightStartMin))
            .put("end", NightSchedule.formatTimeMinutes(prefs.nightEndMin))
            .put("brightnessScale", prefs.nightBrightnessScale.toDouble())
            .put("whiteScale", prefs.nightWhiteScale.toDouble())

        return JSONObject()
            .put("schemaVersion", SCHEMA_VERSION)
            .put("mode", prefs.mode)
            .put("stripMode", prefs.stripMode)
            .put("brightness", prefs.brightness.toDouble())
            .put("whiteBrightness", prefs.whiteBrightness.toDouble())
            .put("saturation", prefs.saturation.toDouble())
            .put("gamma", prefs.gamma.toDouble())
            .put("smoothingMs", prefs.smoothingMs)
            .put("sceneCut", prefs.sceneCut.toDouble())
            .put("spread", prefs.spread.toDouble())
            .put("targetFps", prefs.fps)
            .put("minBrightness", prefs.minBrightness.toDouble())
            .put("minBrightnessWarm", prefs.minBrightnessWarm)
            .put("preserveHue", prefs.preserveHue)
            .put("flipRight", prefs.flipRight)
            .put("flipBottom", prefs.flipBottom)
            .put("tvWidthCm", if (prefs.tvWidthAuto) 0 else prefs.tvWidthCm)
            .put("night", night)
            .put("lights", LightControl.sanitizeLightsJson(prefs.lights))
            .put("customPresets", customObj)
    }

    fun importJson(rawText: String?, prefs: Prefs): ImportResult {
        val text = rawText?.trim() ?: ""
        if (text.isEmpty() || !text.startsWith("{")) throw IllegalArgumentException("invalid json")
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: throw IllegalArgumentException("invalid json")
        return importJson(obj, prefs)
    }

    fun importJson(j: JSONObject, prefs: Prefs): ImportResult {
        fun finiteDouble(obj: JSONObject, key: String): Double? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val raw = obj.opt(key)
            val d = when (raw) {
                is Number -> raw.toDouble()
                else -> return null
            }
            return d.takeIf { it.isFinite() }
        }

        fun boolVal(obj: JSONObject, key: String): Boolean? =
            if (obj.has(key) && !obj.isNull(key)) obj.opt(key) as? Boolean else null

        val mutations = ArrayList<() -> Unit>()
        val applied = ArrayList<String>()

        fun add(key: String, op: () -> Unit) {
            applied.add(key)
            mutations.add(op)
        }

        if (j.has("mode") && !j.isNull("mode")) {
            val m = j.opt("mode") as? String
            if (m in setOf("ambilight", "always", "off")) add("mode") { prefs.mode = m!! }
        }
        if (j.has("stripMode") && !j.isNull("stripMode")) {
            val sm = j.opt("stripMode") as? String
            if (sm in setOf("fast", "precise")) add("stripMode") { prefs.stripMode = sm!! }
        }
        finiteDouble(j, "brightness")?.let { d ->
            add("brightness") { prefs.brightness = d.toFloat().coerceIn(0.05f, 1.5f) }
        }
        when {
            j.has("whiteBrightness") -> {
                if (j.isNull("whiteBrightness")) add("whiteBrightness") { prefs.clearWhiteBrightness() }
                else finiteDouble(j, "whiteBrightness")?.let { d ->
                    add("whiteBrightness") { prefs.whiteBrightness = d.toFloat().coerceIn(0f, 1.5f) }
                }
            }
            j.has("white_brightness") -> {
                if (j.isNull("white_brightness")) add("whiteBrightness") { prefs.clearWhiteBrightness() }
                else finiteDouble(j, "white_brightness")?.let { d ->
                    add("whiteBrightness") { prefs.whiteBrightness = d.toFloat().coerceIn(0f, 1.5f) }
                }
            }
        }
        finiteDouble(j, "saturation")?.let { d ->
            add("saturation") { prefs.saturation = d.toFloat().coerceIn(0f, 2f) }
        }
        finiteDouble(j, "gamma")?.let { d ->
            add("gamma") { prefs.gamma = d.toFloat().coerceIn(0.5f, 3f) }
        }
        (finiteDouble(j, "smoothingMs") ?: finiteDouble(j, "smoothing_ms"))?.let { d ->
            add("smoothingMs") { prefs.smoothingMs = d.roundToInt().coerceIn(0, 3000) }
        }
        (finiteDouble(j, "sceneCut") ?: finiteDouble(j, "scene_cut"))?.let { d ->
            add("sceneCut") { prefs.sceneCut = d.toFloat().coerceIn(0.05f, 1.05f) }
        }
        finiteDouble(j, "spread")?.let { d ->
            add("spread") { prefs.spread = d.toFloat().coerceIn(0.15f, 1.2f) }
        }
        (finiteDouble(j, "targetFps") ?: finiteDouble(j, "fps"))?.let { d ->
            add("targetFps") { prefs.fps = d.roundToInt().coerceIn(5, 25) }
        }
        (finiteDouble(j, "minBrightness") ?: finiteDouble(j, "min_brightness"))?.let { d ->
            add("minBrightness") { prefs.minBrightness = d.toFloat().coerceIn(0f, 0.25f) }
        }
        (boolVal(j, "minBrightnessWarm") ?: boolVal(j, "min_brightness_warm"))?.let { b ->
            add("minBrightnessWarm") { prefs.minBrightnessWarm = b }
        }
        (boolVal(j, "preserveHue") ?: boolVal(j, "preserve_hue"))?.let { b ->
            add("preserveHue") { prefs.preserveHue = b }
        }
        finiteDouble(j, "tvWidthCm")?.let { d ->
            val v = d.roundToInt()
            add("tvWidthCm") { prefs.tvWidthCm = if (v <= 0) 0 else v.coerceIn(30, 400) }
        }
        when {
            j.has("flipRight") -> boolVal(j, "flipRight")?.let { b ->
                add("flipRight") { prefs.flipRight = b }
            }
            j.has("right_zero_at_bottom") -> boolVal(j, "right_zero_at_bottom")?.let { b ->
                add("flipRight") { prefs.flipRight = !b }
            }
        }
        boolVal(j, "flipBottom")?.let { b ->
            add("flipBottom") { prefs.flipBottom = b }
        }
        j.optJSONObject("night")?.let { n ->
            boolVal(n, "enabled")?.let { b ->
                add("night.enabled") { prefs.nightEnabled = b }
            }
            val startMin = finiteDouble(n, "startMin")?.roundToInt()
                ?: if (n.has("start") && !n.isNull("start")) NightSchedule.parseTimeMinutes(n.opt("start") as? String) else null
            startMin?.let { m ->
                add("night.startMin") { prefs.nightStartMin = m.coerceIn(0, 1439) }
            }
            val endMin = finiteDouble(n, "endMin")?.roundToInt()
                ?: if (n.has("end") && !n.isNull("end")) NightSchedule.parseTimeMinutes(n.opt("end") as? String) else null
            endMin?.let { m ->
                add("night.endMin") { prefs.nightEndMin = m.coerceIn(0, 1439) }
            }
            finiteDouble(n, "brightnessScale")?.let { d ->
                add("night.brightnessScale") { prefs.nightBrightnessScale = d.toFloat().coerceIn(0.1f, 1f) }
            }
            finiteDouble(n, "whiteScale")?.let { d ->
                add("night.whiteScale") { prefs.nightWhiteScale = d.toFloat().coerceIn(0f, 1f) }
            }
        }
        j.optJSONObject("lights")?.let { rawLights ->
            val sanitized = LightControl.sanitizeLightsJson(rawLights)
            add("lights") { prefs.lights = sanitized }
        }
        j.optJSONObject("customPresets")?.let { rawPresets ->
            val cleaned = JSONObject()
            for (p in Presets.parseCustom(rawPresets)) {
                cleaned.put(
                    p.id,
                    JSONObject()
                        .put("nameFr", p.nameFr)
                        .put("nameEn", p.nameEn)
                        .put("brightness", p.brightness.toDouble())
                        .put("whiteBrightness", p.whiteBrightness.toDouble())
                        .put("saturation", p.saturation.toDouble())
                        .put("gamma", p.gamma.toDouble())
                        .put("smoothingMs", p.smoothingMs)
                        .put("sceneCut", p.sceneCut.toDouble())
                        .put("spread", p.spread.toDouble())
                        .put("targetFps", p.targetFps)
                        .put("minBrightness", p.minBrightness.toDouble())
                )
            }
            add("customPresets") { prefs.customPresets = cleaned }
        }

        if (mutations.isEmpty()) {
            throw IllegalArgumentException("no supported settings found")
        }
        for (m in mutations) m()
        prefs.activePreset = Presets.resolveActivePreset(prefs)
        return ImportResult(applied)
    }
}
