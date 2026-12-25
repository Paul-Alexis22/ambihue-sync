package io.github.doc_clemens.ambihue

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/** All settings live in one SharedPreferences file. */
class Prefs(private val p: SharedPreferences) {
    constructor(ctx: Context) : this(ctx.getSharedPreferences("ambihue", Context.MODE_PRIVATE))

    private fun safeFloat(key: String, def: Float, min: Float, max: Float): Float {
        val v = p.getFloat(key, def)
        return if (v.isFinite()) v.coerceIn(min, max) else def.coerceIn(min, max)
    }

    private fun putSafeFloat(key: String, v: Float, def: Float, min: Float, max: Float) {
        val safe = if (v.isFinite()) v.coerceIn(min, max) else def.coerceIn(min, max)
        p.edit().putFloat(key, safe).apply()
    }

    var tvHost: String get() = p.getString("tv_host", "127.0.0.1") ?: "127.0.0.1"; set(v) = p.edit().putString("tv_host", v).apply()
    var tvUser: String? get() = p.getString("tv_user", null); set(v) = p.edit().putString("tv_user", v).apply()
    var tvPass: String? get() = p.getString("tv_pass", null); set(v) = p.edit().putString("tv_pass", v).apply()

    var bridgeIp: String? get() = p.getString("bridge_ip", null); set(v) = p.edit().putString("bridge_ip", v).apply()
    var appKey: String? get() = p.getString("app_key", null); set(v) = p.edit().putString("app_key", v).apply()
    var clientKey: String? get() = p.getString("client_key", null); set(v) = p.edit().putString("client_key", v).apply()
    var areaId: String? get() = p.getString("area_id", null); set(v) = p.edit().putString("area_id", v).apply()
    var areaName: String? get() = p.getString("area_name", null); set(v) = p.edit().putString("area_name", v).apply()

    /** Last non-off sync mode so pause/resume restores the user's preferred mode. */
    var lastActiveMode: String
        get() = p.getString("last_active_mode", "ambilight")?.takeIf { it == "ambilight" || it == "always" } ?: "ambilight"
        set(v) {
            if (v == "ambilight" || v == "always") p.edit().putString("last_active_mode", v).apply()
        }

    /** "ambilight" = sync while the TV's Ambilight is on, "always", "off" */
    var mode: String
        get() = p.getString("mode", "ambilight") ?: "ambilight"
        set(v) {
            val e = p.edit().putString("mode", v)
            if (v == "ambilight" || v == "always") e.putString("last_active_mode", v)
            e.apply()
        }

    /**
     * Toggles or explicitly sets sync mode while remembering the last active mode.
     * Accepts `null`/blank/`"toggle"`, `"on"`/`"resume"`, `"off"`/`"pause"`, `"ambilight"`, or `"always"`.
     */
    fun toggleMode(requestedMode: String? = null): String {
        val norm = requestedMode?.trim()?.lowercase(java.util.Locale.US).orEmpty()
        val current = mode
        val next = when (norm) {
            "", "toggle" -> if (current == "off") lastActiveMode else "off"
            "off", "pause" -> "off"
            "on", "resume" -> lastActiveMode
            "ambilight", "always" -> norm
            else -> throw IllegalArgumentException("invalid mode or action")
        }
        val e = p.edit().putString("mode", next)
        if (next == "off" && (current == "ambilight" || current == "always")) {
            e.putString("last_active_mode", current)
        } else if (next == "ambilight" || next == "always") {
            e.putString("last_active_mode", next)
        }
        e.apply()
        return next
    }
    var smoothingMs: Int
        get() = p.getInt("smoothing_ms", 300).coerceIn(0, 3000)
        set(v) = p.edit().putInt("smoothing_ms", v.coerceIn(0, 3000)).apply()
    var brightness: Float
        get() = safeFloat("brightness", 1f, 0.05f, 1.5f)
        set(v) = putSafeFloat("brightness", v, 1f, 0.05f, 1.5f)
    /** Brightness cap for neutral white/grey (defaults to brightness when unset). */
    var whiteBrightness: Float
        get() = if (p.contains("white_brightness")) safeFloat("white_brightness", 1f, 0f, 1.5f) else brightness
        set(v) = putSafeFloat("white_brightness", v, brightness, 0f, 1.5f)
    fun clearWhiteBrightness() = p.edit().remove("white_brightness").apply()

    /** Gradient light strips: "fast" (3 segments, entertainment stream) or "precise" (5 colour points, slower). */
    var stripMode: String get() = p.getString("strip_mode", "fast") ?: "fast"; set(v) = p.edit().putString("strip_mode", v).apply()
    var saturation: Float
        get() = safeFloat("saturation", 1f, 0f, 2f)
        set(v) = putSafeFloat("saturation", v, 1f, 0f, 2f)
    var gamma: Float
        get() = safeFloat("gamma", 1f, 0.5f, 3f)
        set(v) = putSafeFloat("gamma", v, 1f, 0.5f, 3f)
    var sceneCut: Float
        get() = safeFloat("scene_cut", 0.35f, 0.05f, 1.05f)
        set(v) = putSafeFloat("scene_cut", v, 0.35f, 0.05f, 1.05f)
    var spread: Float
        get() = safeFloat("spread", 0.45f, 0.15f, 1.2f)
        set(v) = putSafeFloat("spread", v, 0.45f, 0.15f, 1.2f)
    var fps: Int
        get() = p.getInt("fps", 25).coerceIn(5, 25)
        set(v) = p.edit().putInt("fps", v.coerceIn(5, 25)).apply()

    /** OLED anti-black bias lighting floor (0 = disabled, exact no-op). */
    var minBrightness: Float
        get() = safeFloat("min_brightness", 0f, 0f, 0.25f)
        set(v) = putSafeFloat("min_brightness", v, 0f, 0f, 0.25f)
    /** true = warm 2700K tint on the OLED anti-black floor, false = neutral white. */
    var minBrightnessWarm: Boolean
        get() = p.getBoolean("min_brightness_warm", true)
        set(v) = p.edit().putBoolean("min_brightness_warm", v).apply()

    /** Automatic night-mode dimming schedule (disabled by default). */
    var nightEnabled: Boolean
        get() = p.getBoolean("night_enabled", false)
        set(v) = p.edit().putBoolean("night_enabled", v).apply()
    var nightStartMin: Int
        get() = p.getInt("night_start_min", 22 * 60 + 30).coerceIn(0, 1439)
        set(v) = p.edit().putInt("night_start_min", v.coerceIn(0, 1439)).apply()
    var nightEndMin: Int
        get() = p.getInt("night_end_min", 7 * 60).coerceIn(0, 1439)
        set(v) = p.edit().putInt("night_end_min", v.coerceIn(0, 1439)).apply()
    var nightBrightnessScale: Float
        get() = safeFloat("night_brightness_scale", 0.6f, 0.1f, 1f)
        set(v) = putSafeFloat("night_brightness_scale", v, 0.6f, 0.1f, 1f)
    var nightWhiteScale: Float
        get() = safeFloat("night_white_scale", 0.5f, 0f, 1f)
        set(v) = putSafeFloat("night_white_scale", v, 0.5f, 0f, 1f)
    val nightConfig: NightConfig
        get() = NightConfig(
            enabled = nightEnabled,
            startMin = nightStartMin,
            endMin = nightEndMin,
            brightnessScale = nightBrightnessScale,
            whiteScale = nightWhiteScale,
        )

    /** Currently selected preset ID (cleared automatically when sliders diverge). */
    var activePreset: String?
        get() = p.getString("active_preset", null)
        set(v) {
            if (v.isNullOrBlank()) p.edit().remove("active_preset").apply()
            else p.edit().putString("active_preset", v).apply()
        }
    var customPresets: JSONObject
        get() = runCatching { JSONObject(p.getString("custom_presets", "{}") ?: "{}") }.getOrDefault(JSONObject())
        set(v) = p.edit().putString("custom_presets", v.toString()).apply()

    /** Picture width: set by the user, else derived from the TV's model number (e.g. 55" -> 122 cm). 0 resets to automatic. */
    var tvWidthCm: Int
        get() = if (p.contains("tv_width_cm")) p.getInt("tv_width_cm", 122) else TvInfo.diagonalInch?.let { TvInfo.widthCm(it) } ?: 122
        set(v) { if (v <= 0) p.edit().remove("tv_width_cm").apply() else p.edit().putInt("tv_width_cm", v).apply() }
    val tvWidthAuto get() = !p.contains("tv_width_cm") && TvInfo.diagonalInch != null
    /** Optional LED indexing flips for 3/4-sided Ambilight chassis variations (default false = 2025 OLED + clockwise bottom). */
    var flipRight: Boolean get() = p.getBoolean("flip_right", false); set(v) = p.edit().putBoolean("flip_right", v).apply()
    var flipBottom: Boolean get() = p.getBoolean("flip_bottom", false); set(v) = p.edit().putBoolean("flip_bottom", v).apply()

    /** per light name: {"lengthCm":200,"fade":true,"enabled":true,"gain":1.0} */
    var lights: JSONObject
        get() = runCatching { JSONObject(p.getString("lights", "{}") ?: "{}") }.getOrDefault(JSONObject())
        set(v) = p.edit().putString("lights", v.toString()).apply()

    /** Preserve RGB hue ratios when brightness gain exceeds 100% (disabled by default for zero side effect). */
    var preserveHue: Boolean
        get() = p.getBoolean("preserve_hue", false)
        set(v) = p.edit().putBoolean("preserve_hue", v).apply()

    private val tokenLock = Any()

    /** Secret in the QR code (128-bit CSPRNG); the phone page needs it for every API call. */
    val webToken: String
        get() = synchronized(tokenLock) { p.getString("web_token", null) ?: rotateWebTokenLocked() }

    private fun rotateWebTokenLocked(): String {
        val bytes = ByteArray(16).also { Net.secureRandom.nextBytes(it) }
        val next = Net.toHex(bytes)
        p.edit().putString("web_token", next).apply()
        return next
    }

    fun rotateWebToken(): String = synchronized(tokenLock) { rotateWebTokenLocked() }

    /** Atomically writes all preset tuning values and active preset ID in a single Editor transaction. */
    fun applyPresetTuning(preset: Preset) {
        p.edit()
            .putFloat("brightness", preset.brightness.coerceIn(0.05f, 1.5f))
            .putFloat("white_brightness", preset.whiteBrightness.coerceIn(0f, 1.5f))
            .putFloat("saturation", preset.saturation.coerceIn(0f, 2f))
            .putFloat("gamma", preset.gamma.coerceIn(0.5f, 3f))
            .putInt("smoothing_ms", preset.smoothingMs.coerceIn(0, 3000))
            .putFloat("scene_cut", preset.sceneCut.coerceIn(0.05f, 1.05f))
            .putFloat("spread", preset.spread.coerceIn(0.15f, 1.2f))
            .putInt("fps", preset.targetFps.coerceIn(5, 25))
            .putFloat("min_brightness", preset.minBrightness.coerceIn(0f, 0.25f))
            .putString("active_preset", preset.id)
            .apply()
    }

    fun resetHuePairing() = p.edit()
        .remove("bridge_ip")
        .remove("app_key")
        .remove("client_key")
        .remove("area_id")
        .remove("area_name")
        .apply()

    fun resetTvPairing() = p.edit()
        .remove("tv_user")
        .remove("tv_pass")
        .apply()

    fun resetArea() = p.edit()
        .remove("area_id")
        .remove("area_name")
        .apply()

    fun resetPairing() = p.edit().remove("tv_user").remove("tv_pass").remove("bridge_ip").remove("app_key")
        .remove("client_key").remove("area_id").remove("area_name").apply()

    val tvPaired get() = tvUser != null && tvPass != null
    val huePaired get() = bridgeIp != null && appKey != null && clientKey != null
    val ready get() = tvPaired && huePaired && areaId != null

    fun register(l: SharedPreferences.OnSharedPreferenceChangeListener) = p.registerOnSharedPreferenceChangeListener(l)
    fun unregister(l: SharedPreferences.OnSharedPreferenceChangeListener) = p.unregisterOnSharedPreferenceChangeListener(l)
}
