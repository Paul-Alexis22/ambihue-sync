package io.github.doc_clemens.ambihue

import android.content.Context
import org.json.JSONObject

/** All settings live in one SharedPreferences file. */
class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("ambihue", Context.MODE_PRIVATE)

    var tvHost: String get() = p.getString("tv_host", "127.0.0.1")!!; set(v) = p.edit().putString("tv_host", v).apply()
    var tvUser: String? get() = p.getString("tv_user", null); set(v) = p.edit().putString("tv_user", v).apply()
    var tvPass: String? get() = p.getString("tv_pass", null); set(v) = p.edit().putString("tv_pass", v).apply()

    var bridgeIp: String? get() = p.getString("bridge_ip", null); set(v) = p.edit().putString("bridge_ip", v).apply()
    var appKey: String? get() = p.getString("app_key", null); set(v) = p.edit().putString("app_key", v).apply()
    var clientKey: String? get() = p.getString("client_key", null); set(v) = p.edit().putString("client_key", v).apply()
    var areaId: String? get() = p.getString("area_id", null); set(v) = p.edit().putString("area_id", v).apply()
    var areaName: String? get() = p.getString("area_name", null); set(v) = p.edit().putString("area_name", v).apply()

    /** "ambilight" = sync while the TV's Ambilight is on, "always", "off" */
    var mode: String get() = p.getString("mode", "ambilight")!!; set(v) = p.edit().putString("mode", v).apply()
    var smoothingMs: Int
        get() = p.getInt("smoothing_ms", 300).coerceIn(0, 3000)
        set(v) = p.edit().putInt("smoothing_ms", v.coerceIn(0, 3000)).apply()
    var brightness: Float
        get() = p.getFloat("brightness", 1f).coerceIn(0.05f, 1.5f)
        set(v) = p.edit().putFloat("brightness", v.coerceIn(0.05f, 1.5f)).apply()
    /** Brightness cap for neutral white/grey (defaults to brightness when unset). */
    var whiteBrightness: Float
        get() = if (p.contains("white_brightness")) p.getFloat("white_brightness", 1f).coerceIn(0f, 1.5f) else brightness
        set(v) = p.edit().putFloat("white_brightness", v.coerceIn(0f, 1.5f)).apply()
    /** Gradient light strips: "fast" (3 segments, entertainment stream) or "precise" (5 colour points, slower). */
    var stripMode: String get() = p.getString("strip_mode", "fast")!!; set(v) = p.edit().putString("strip_mode", v).apply()
    var saturation: Float
        get() = p.getFloat("saturation", 1f).coerceIn(0f, 2f)
        set(v) = p.edit().putFloat("saturation", v.coerceIn(0f, 2f)).apply()
    var gamma: Float
        get() = p.getFloat("gamma", 1f).coerceIn(0.5f, 3f)
        set(v) = p.edit().putFloat("gamma", v.coerceIn(0.5f, 3f)).apply()
    var sceneCut: Float
        get() = p.getFloat("scene_cut", 0.35f).coerceIn(0.05f, 1.05f)
        set(v) = p.edit().putFloat("scene_cut", v.coerceIn(0.05f, 1.05f)).apply()
    var spread: Float
        get() = p.getFloat("spread", 0.45f).coerceIn(0.15f, 1.2f)
        set(v) = p.edit().putFloat("spread", v.coerceIn(0.15f, 1.2f)).apply()
    var fps: Int
        get() = p.getInt("fps", 25).coerceIn(5, 25)
        set(v) = p.edit().putInt("fps", v.coerceIn(5, 25)).apply()
    /** Picture width: set by the user, else derived from the TV's model number (e.g. 55" -> 122 cm). 0 resets to automatic. */
    var tvWidthCm: Int
        get() = if (p.contains("tv_width_cm")) p.getInt("tv_width_cm", 122) else TvInfo.diagonalInch?.let { TvInfo.widthCm(it) } ?: 122
        set(v) { if (v <= 0) p.edit().remove("tv_width_cm").apply() else p.edit().putInt("tv_width_cm", v).apply() }
    val tvWidthAuto get() = !p.contains("tv_width_cm") && TvInfo.diagonalInch != null
    /** Optional LED indexing flips for 3/4-sided Ambilight chassis variations (default false = 2025 OLED + clockwise bottom). */
    var flipRight: Boolean get() = p.getBoolean("flip_right", false); set(v) = p.edit().putBoolean("flip_right", v).apply()
    var flipBottom: Boolean get() = p.getBoolean("flip_bottom", false); set(v) = p.edit().putBoolean("flip_bottom", v).apply()

    /** per light name: {"lengthCm":200,"fade":true} for strips wider than the TV */
    var lights: JSONObject
        get() = runCatching { JSONObject(p.getString("lights", "{}")!!) }.getOrDefault(JSONObject())
        set(v) = p.edit().putString("lights", v.toString()).apply()

    /** Secret in the QR code (128-bit CSPRNG); the phone page needs it for every API call. */
    val webToken: String
        get() = p.getString("web_token", null) ?: ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
            .also { p.edit().putString("web_token", it).apply() }

    fun resetPairing() = p.edit().remove("tv_user").remove("tv_pass").remove("bridge_ip").remove("app_key")
        .remove("client_key").remove("area_id").remove("area_name").apply()

    val tvPaired get() = tvUser != null && tvPass != null
    val huePaired get() = bridgeIp != null && appKey != null && clientKey != null
    val ready get() = tvPaired && huePaired && areaId != null

    fun register(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener) = p.registerOnSharedPreferenceChangeListener(l)
    fun unregister(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener) = p.unregisterOnSharedPreferenceChangeListener(l)
}
