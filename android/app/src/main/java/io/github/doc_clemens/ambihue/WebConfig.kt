package io.github.doc_clemens.ambihue

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * Phone setup & settings: a small web app served by the TV on http://<tv-ip>:8099/.
 * The page itself is static (assets/web/index.html); everything else goes through a JSON API
 * that only answers requests carrying the token from the QR code shown on the TV.
 */
class WebConfig(
    private val ctx: Context?,
    private val prefs: Prefs,
    private val port: Int = PORT,
    private val htmlProvider: () -> ByteArray = { ctx!!.assets.open("web/index.html").use { it.readBytes() } },
    private val versionProvider: () -> String = { runCatching { ctx!!.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?" },
    private val nowMinutesProvider: () -> Int = { NightSchedule.currentMinutesOfDay() },
    private val lightsResolver: (() -> List<String>)? = null,
    private val diagnostics: SyncDiagnostics = SyncService.diagnostics,
) {
    private var server: ServerSocket? = null
    private val started = CountDownLatch(1)
    @Volatile var boundPort: Int = port
        private set
    @Volatile private var tvPending: Pair<JointSpace, JointSpace.Pending>? = null

    fun start() {
        thread(name = "ambihue-web", isDaemon = true) {
            try {
                runCatching {
                    val s = ServerSocket(port)
                    server = s
                    boundPort = s.localPort
                    started.countDown()
                    while (!s.isClosed) {
                        val c = runCatching { s.accept() }.getOrNull() ?: break
                        thread(isDaemon = true) { runCatching { handle(c) }; runCatching { c.close() } }
                    }
                }
            } finally {
                started.countDown()
            }
        }
    }

    internal fun awaitStart(timeoutMs: Long = 3000): Boolean = started.await(timeoutMs, TimeUnit.MILLISECONDS)

    fun stop() { runCatching { server?.close() } }

    // ------------------------------------------------------------------ HTTP
    private class Req(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>, val raw: ByteArray) {
        val body: String get() = String(raw, Charsets.UTF_8)
        fun json(): JSONObject = runCatching { JSONObject(body) }.getOrDefault(JSONObject())
    }

    private fun readLine(ins: java.io.InputStream): String? {
        val b = java.io.ByteArrayOutputStream()
        while (true) {
            val c = ins.read()
            if (c < 0) return if (b.size() == 0) null else b.toString("UTF-8")
            if (c == '\n'.code) return b.toString("UTF-8").trimEnd('\r')
            b.write(c)
            if (b.size() > 16384) return null
        }
    }

    private fun handle(c: Socket) {
        c.soTimeout = 30000
        val ins = java.io.BufferedInputStream(c.getInputStream())
        val first = readLine(ins) ?: return
        val headers = HashMap<String, String>()
        while (true) {
            val l = readLine(ins) ?: break
            if (l.isEmpty()) break
            if (':' in l) headers[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':').trim()
        }
        val parts = first.split(" ")
        val target = parts.getOrElse(1) { "/" }
        val path = target.substringBefore('?')
        val query = target.substringAfter('?', "").split('&').filter { '=' in it }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }

        if (!path.startsWith("/api/")) {
            return when (path) {
                "/manifest.webmanifest" -> reply(
                    c,
                    200,
                    MANIFEST_JSON.toByteArray(Charsets.UTF_8),
                    "application/manifest+json; charset=utf-8"
                )
                "/icon.svg" -> reply(
                    c,
                    200,
                    ICON_SVG.toByteArray(Charsets.UTF_8),
                    "image/svg+xml; charset=utf-8"
                )
                else -> reply(c, 200, htmlProvider(), "text/html; charset=utf-8")
            }
        }
        val token = headers["x-token"] ?: query["t"] ?: ""
        val validToken = java.security.MessageDigest.isEqual(
            token.toByteArray(Charsets.UTF_8),
            prefs.webToken.toByteArray(Charsets.UTF_8)
        )
        if (!validToken) return replyJson(c, 403, JSONObject().put("error", "token"))

        val len = (headers["content-length"]?.toIntOrNull() ?: 0).coerceIn(0, 65_536)
        val buf = ByteArray(len); var read = 0
        while (read < len) { val n = ins.read(buf, read, len - read); if (n < 0) break; read += n }
        val req = Req(parts[0], path, query, headers, if (read == len) buf else buf.copyOf(read))

        val out = runCatching { api(req) }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: it.javaClass.simpleName) }
        replyJson(c, 200, out)
    }

    private fun reply(c: Socket, code: Int, body: ByteArray, type: String) {
        val status = when (code) { 200 -> "200 OK"; 403 -> "403 Forbidden"; else -> "$code" }
        c.getOutputStream().apply {
            write(("HTTP/1.1 $status\r\nContent-Type: $type\r\nCache-Control: no-store\r\n" +
                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray())
            write(body); flush()
        }
    }

    private fun replyJson(c: Socket, code: Int, j: JSONObject) = reply(c, code, j.toString().toByteArray(), "application/json")

    // ------------------------------------------------------------------ API
    private fun hue() = Hue(prefs.bridgeIp ?: throw IllegalStateException("bridge not paired"), prefs.appKey)

    private fun api(r: Req): JSONObject = when (r.path) {
        "/api/state" -> state()

        "/api/hue/discover" -> {
            val ip = prefs.bridgeIp ?: Hue.discover(ctx ?: throw IllegalStateException("no context"))
            JSONObject().put("ok", ip != null).put("ip", ip)
        }

        "/api/hue/pair" -> {
            val rawIp = r.json().optString("ip").trim().ifEmpty { prefs.bridgeIp ?: throw IllegalStateException("no bridge ip") }
            val ip = rawIp.substringBefore('%').removeSurrounding("[", "]")
            require(Regex("^[0-9a-fA-F.:]{3,45}$").matches(ip)) { "invalid bridge ip" }
            val res = Hue(ip).tryPair()
            if (res != null) {
                prefs.bridgeIp = ip; prefs.appKey = res.first; prefs.clientKey = res.second
                prefs.areaId = null; prefs.areaName = null
            }
            JSONObject().put("ok", res != null)
        }

        "/api/areas" -> {
            val hue = hue()
            val arr = JSONArray()
            for (a in hue.areas()) {
                val names = runCatching { hue.channelNames(a).values.distinct() }.getOrDefault(emptyList())
                arr.put(JSONObject().put("id", a.id).put("name", a.name).put("channels", a.channels.length()).put("lights", JSONArray(names)))
            }
            JSONObject().put("ok", true).put("areas", arr)
        }

        "/api/lights" -> {
            val cached = SyncService.knownLights.get()
            val list = when {
                cached.isNotEmpty() -> cached
                lightsResolver != null -> runCatching { lightsResolver?.invoke().orEmpty() }.getOrDefault(emptyList()).also {
                    if (it.isNotEmpty()) SyncService.knownLights.set(it.distinct())
                }
                prefs.huePaired && prefs.areaId != null -> runCatching {
                    val h = hue()
                    val a = h.areas().firstOrNull { it.id == prefs.areaId }
                    if (a != null) h.channelNames(a).values.distinct().also {
                        if (it.isNotEmpty()) SyncService.knownLights.set(it)
                    } else emptyList()
                }.getOrDefault(emptyList())
                else -> emptyList()
            }
            val finalNames = if (list.isNotEmpty()) list.distinct() else prefs.lights.keys().asSequence().toList()
            JSONObject().put("ok", true).put("lights", JSONArray(finalNames))
        }

        "/api/strips" -> {
            val hue = hue()
            val a = hue.areas().firstOrNull { it.id == prefs.areaId } ?: throw IllegalStateException("no area")
            if (SyncService.knownLights.get().isEmpty()) {
                runCatching { hue.channelNames(a).values.distinct() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let {
                    SyncService.knownLights.set(it)
                }
            }
            val strips = Strips.candidates(hue, a)
            JSONObject().put("ok", true).put("strips", Strips.toJson(strips, prefs.lights))
                .put("tv", JSONObject().put("model", TvInfo.model ?: JSONObject.NULL).put("inch", TvInfo.diagonalInch ?: JSONObject.NULL)
                    .put("widthCm", prefs.tvWidthCm).put("auto", prefs.tvWidthAuto))
        }

        "/api/area" -> {
            val id = r.json().getString("id")
            val hue = hue()
            val a = hue.areas().firstOrNull { it.id == id } ?: throw IllegalStateException("area not found")
            prefs.areaId = a.id; prefs.areaName = a.name
            runCatching { SyncService.knownLights.set(hue.channelNames(a).values.distinct()) }
            JSONObject().put("ok", true)
        }

        "/api/tv/request" -> tvRequest()

        "/api/tv/grant" -> {
            val (js, p) = tvPending ?: throw IllegalStateException("no pairing in progress")
            val ok = js.pairGrant(p, r.json().getString("pin").trim())
            if (ok) { prefs.tvHost = js.host; prefs.tvUser = js.user; prefs.tvPass = js.pass; tvPending = null }
            JSONObject().put("ok", ok)
        }

        "/api/settings" -> {
            val j = r.json()
            fun dbl(k: String): Double? {
                if (!j.has(k) || j.isNull(k)) return null
                val raw = j.opt(k)
                return if (raw is Number) raw.toDouble().takeIf { it.isFinite() } else null
            }
            fun intv(k: String): Int? = dbl(k)?.roundToInt()
            fun boolv(k: String): Boolean? = if (j.has(k) && !j.isNull(k)) j.opt(k) as? Boolean else null

            if (j.has("mode") && !j.isNull("mode")) (j.opt("mode") as? String)?.let { if (it in setOf("ambilight", "always", "off")) prefs.mode = it }
            intv("smoothingMs")?.let { prefs.smoothingMs = it.coerceIn(0, 3000) }
            dbl("brightness")?.let { prefs.brightness = it.toFloat().coerceIn(0.05f, 1.5f) }
            dbl("whiteBrightness")?.let { prefs.whiteBrightness = it.toFloat().coerceIn(0f, 1.5f) }
            dbl("saturation")?.let { prefs.saturation = it.toFloat().coerceIn(0f, 2f) }
            dbl("gamma")?.let { prefs.gamma = it.toFloat().coerceIn(0.5f, 3f) }
            dbl("sceneCut")?.let { prefs.sceneCut = it.toFloat().coerceIn(0.05f, 1.05f) }
            dbl("spread")?.let { prefs.spread = it.toFloat().coerceIn(0.15f, 1.2f) }
            (intv("targetFps") ?: intv("fps"))?.let { prefs.fps = it.coerceIn(5, 25) }
            dbl("minBrightness")?.let { prefs.minBrightness = it.toFloat().coerceIn(0f, 0.25f) }
            boolv("minBrightnessWarm")?.let { prefs.minBrightnessWarm = it }
            boolv("preserveHue")?.let { prefs.preserveHue = it }
            boolv("nightEnabled")?.let { prefs.nightEnabled = it }
            intv("nightStartMin")?.let { prefs.nightStartMin = it.coerceIn(0, 1439) }
            if (j.has("nightStart") && !j.isNull("nightStart")) {
                NightSchedule.parseTimeMinutes(j.opt("nightStart") as? String)?.let { prefs.nightStartMin = it }
            }
            intv("nightEndMin")?.let { prefs.nightEndMin = it.coerceIn(0, 1439) }
            if (j.has("nightEnd") && !j.isNull("nightEnd")) {
                NightSchedule.parseTimeMinutes(j.opt("nightEnd") as? String)?.let { prefs.nightEndMin = it }
            }
            dbl("nightBrightnessScale")?.let { prefs.nightBrightnessScale = it.toFloat().coerceIn(0.1f, 1f) }
            dbl("nightWhiteScale")?.let { prefs.nightWhiteScale = it.toFloat().coerceIn(0f, 1f) }
            if (j.has("stripMode") && !j.isNull("stripMode")) (j.opt("stripMode") as? String)?.let { if (it in setOf("fast", "precise")) prefs.stripMode = it }
            intv("tvWidthCm")?.let { prefs.tvWidthCm = if (it <= 0) 0 else it.coerceIn(30, 400) }
            boolv("flipRight")?.let { prefs.flipRight = it }
            boolv("flipBottom")?.let { prefs.flipBottom = it }
            j.optJSONObject("light")?.let { lp ->
                // Preserve exact light name (never trim trailing spaces)
                val name = if (lp.has("name") && !lp.isNull("name")) lp.opt("name") as? String else null
                if (!name.isNullOrBlank()) {
                    val en = if (lp.has("enabled") && !lp.isNull("enabled")) lp.opt("enabled") as? Boolean else null
                    val g = if (lp.has("gain") && !lp.isNull("gain")) {
                        (lp.opt("gain") as? Number)?.toDouble()?.takeIf { it.isFinite() }?.toFloat()
                    } else null
                    prefs.lights = LightControl.mergeLightPatch(prefs.lights, name, en, g)
                }
            }
            j.optJSONObject("lights")?.let { prefs.lights = LightControl.sanitizeLightsJson(it) }
            prefs.activePreset = Presets.resolveActivePreset(prefs)
            JSONObject().put("ok", true)
        }

        "/api/preset/apply" -> {
            val id = r.json().opt("id") as? String
            val preset = Presets.find(id, prefs.customPresets) ?: throw IllegalArgumentException("preset not found")
            Presets.apply(preset, prefs)
            JSONObject().put("ok", true).put("activePreset", preset.id)
        }

        "/api/preset/save" -> {
            val name = r.json().opt("name") as? String
            val created = Presets.saveCustom(name, prefs)
            JSONObject()
                .put("ok", true)
                .put("activePreset", created.id)
                .put("preset", JSONObject().put("id", created.id).put("nameFr", created.nameFr).put("nameEn", created.nameEn))
                .put("presets", Presets.toJsonArray(prefs.customPresets))
        }

        "/api/preset/delete" -> {
            val id = r.json().opt("id") as? String
            val removed = Presets.deleteCustom(id, prefs)
            JSONObject()
                .put("ok", removed)
                .put("activePreset", Presets.resolveActivePreset(prefs) ?: JSONObject.NULL)
                .put("presets", Presets.toJsonArray(prefs.customPresets))
        }

        "/api/config/export" -> {
            JSONObject().put("ok", true).put("config", ConfigCodec.exportJson(prefs))
        }

        "/api/config/import" -> {
            val j = r.json()
            val res = when {
                j.optJSONObject("config") != null -> ConfigCodec.importJson(j.getJSONObject("config"), prefs)
                j.has("raw") && !j.isNull("raw") -> ConfigCodec.importJson(j.opt("raw") as? String, prefs)
                else -> ConfigCodec.importJson(j, prefs)
            }
            JSONObject().put("ok", true).put("applied", JSONArray(res.appliedKeys))
        }

        "/api/diagnostics" -> {
            JSONObject()
                .put("ok", true)
                .put("status", SyncService.status.get().name)
                .put("mode", prefs.mode)
                .put("targetFps", prefs.fps)
                .put("nightActive", NightSchedule.isActive(nowMinutesProvider(), prefs.nightConfig))
                .put("minBrightness", prefs.minBrightness.toDouble())
                .put("preserveHue", prefs.preserveHue)
                .put("diagnostics", diagnostics.toJson())
        }

        "/api/diagnostics/reset" -> {
            diagnostics.reset()
            JSONObject().put("ok", true).put("diagnostics", diagnostics.toJson())
        }

        "/api/token/rotate" -> {
            val next = prefs.rotateWebToken()
            JSONObject().put("ok", true).put("token", next)
        }

        "/api/reset" -> {
            when (r.json().optString("what")) {
                "hue" -> { prefs.bridgeIp = null; prefs.appKey = null; prefs.clientKey = null; prefs.areaId = null; prefs.areaName = null }
                "tv" -> { prefs.tvUser = null; prefs.tvPass = null }
                "area" -> { prefs.areaId = null; prefs.areaName = null }
                "all" -> prefs.resetPairing()
            }
            JSONObject().put("ok", true)
        }

        else -> throw IllegalArgumentException("unknown ${r.path}")
    }

    private fun tvRequest(): JSONObject {
        var err: Throwable? = null
        for (h in listOfNotNull("127.0.0.1", localIp())) {
            val js = JointSpace(h)
            val p = runCatching { js.pairRequest() }.onFailure { err = it }.getOrNull() ?: continue
            tvPending = js to p
            return JSONObject().put("ok", true)
        }
        throw IllegalStateException("TV API not reachable: ${err?.message}")
    }

    private fun state(): JSONObject {
        val version = versionProvider()
        val nightActive = NightSchedule.isActive(nowMinutesProvider(), prefs.nightConfig)
        return JSONObject()
            .put("ok", true)
            .put("version", version)
            .put("ready", prefs.ready)
            .put("huePaired", prefs.huePaired)
            .put("bridgeIp", prefs.bridgeIp)
            .put("tvPaired", prefs.tvPaired)
            .put("areaId", prefs.areaId)
            .put("areaName", prefs.areaName)
            .put("mode", prefs.mode)
            .put("smoothingMs", prefs.smoothingMs)
            .put("brightness", prefs.brightness.toDouble())
            .put("whiteBrightness", prefs.whiteBrightness.toDouble())
            .put("saturation", prefs.saturation.toDouble())
            .put("gamma", prefs.gamma.toDouble())
            .put("sceneCut", prefs.sceneCut.toDouble())
            .put("spread", prefs.spread.toDouble())
            .put("targetFps", prefs.fps)
            .put("minBrightness", prefs.minBrightness.toDouble())
            .put("minBrightnessWarm", prefs.minBrightnessWarm)
            .put("preserveHue", prefs.preserveHue)
            .put("nightEnabled", prefs.nightEnabled)
            .put("nightStartMin", prefs.nightStartMin)
            .put("nightEndMin", prefs.nightEndMin)
            .put("nightStart", NightSchedule.formatTimeMinutes(prefs.nightStartMin))
            .put("nightEnd", NightSchedule.formatTimeMinutes(prefs.nightEndMin))
            .put("nightBrightnessScale", prefs.nightBrightnessScale.toDouble())
            .put("nightWhiteScale", prefs.nightWhiteScale.toDouble())
            .put("nightActive", nightActive)
            .put("activePreset", Presets.resolveActivePreset(prefs) ?: JSONObject.NULL)
            .put("presets", Presets.toJsonArray(prefs.customPresets))
            .put("tvWidthCm", prefs.tvWidthCm)
            .put("stripMode", prefs.stripMode)
            .put("hasGradient", SyncService.hasGradient ?: JSONObject.NULL)
            .put("hasBottom", SyncService.hasBottom ?: JSONObject.NULL)
            .put("flipRight", prefs.flipRight)
            .put("flipBottom", prefs.flipBottom)
            .put("tvWidthAuto", prefs.tvWidthAuto)
            .put("tvModel", TvInfo.model ?: JSONObject.NULL)
            .put("lights", prefs.lights)
            .put("knownLights", JSONArray(SyncService.knownLights.get()))
            .put("status", SyncService.status.get().name)
            .put("fps", SyncService.fps.get().toDouble())
            .put("restRate", SyncService.restRate.get().toDouble())
            .put("error", SyncService.lastError.get())
    }

    companion object {
        const val PORT = 8099

        val MANIFEST_JSON: String = """
            {
              "name": "AmbiHue Sync",
              "short_name": "AmbiHue",
              "start_url": "/",
              "display": "standalone",
              "background_color": "#000000",
              "theme_color": "#0a84ff",
              "icons": [
                {
                  "src": "/icon.svg",
                  "sizes": "any",
                  "type": "image/svg+xml",
                  "purpose": "any maskable"
                }
              ]
            }
        """.trimIndent()

        val ICON_SVG: String = """
            <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 128 128">
              <defs>
                <radialGradient id="halo" cx="50%" cy="50%" r="50%">
                  <stop offset="0%" stop-color="#0a84ff" stop-opacity="0.95"/>
                  <stop offset="55%" stop-color="#7d7aff" stop-opacity="0.55"/>
                  <stop offset="100%" stop-color="#ff6e5a" stop-opacity="0"/>
                </radialGradient>
              </defs>
              <rect width="128" height="128" rx="28" fill="#111322"/>
              <circle cx="64" cy="64" r="54" fill="url(#halo)"/>
              <rect x="26" y="40" width="76" height="46" rx="8" fill="#1c1c2e" stroke="#f5f5f7" stroke-width="4"/>
              <rect x="52" y="88" width="24" height="5" rx="2.5" fill="#f5f5f7"/>
            </svg>
        """.trimIndent()

        fun localIp(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .sortedBy { if (it.name.startsWith("eth") || it.name.startsWith("wlan")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
        }.getOrNull()

        fun address(ctx: Context): String? = localIp()?.let { "http://$it:$PORT" }

        /** What the QR code on the TV points to. */
        fun setupUrl(ctx: Context, prefs: Prefs): String? = address(ctx)?.let { "$it/?t=${prefs.webToken}" }
    }
}
