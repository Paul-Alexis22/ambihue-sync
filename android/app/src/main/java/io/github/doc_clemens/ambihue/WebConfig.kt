package io.github.doc_clemens.ambihue

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
    private val liveVisualizer: LiveVisualizer = SyncService.liveVisualizer,
    private val identifyHandler: ((String) -> String)? = null,
    private val maxConcurrentPerIp: Int = MAX_CONCURRENT_PER_IP,
    private val requestDeadlineMs: Long = REQUEST_DEADLINE_MS,
    private val rateLimitClockMs: () -> Long = System::currentTimeMillis,
    private val authFailureLimitPerMin: Int = AUTH_FAILURE_LIMIT_PER_MIN,
) {
    private var server: ServerSocket? = null
    private var pool: ThreadPoolExecutor? = null
    private val started = CountDownLatch(1)
    private val activePerIpLock = Any()
    private val activePerIp = LinkedHashMap<String, Int>()
    private val authFailLimiter = SlidingWindowLimiter(MAX_TRACKED_IPS, 60_000L, rateLimitClockMs)
    private val expensiveLimiter = SlidingWindowLimiter(MAX_TRACKED_IPS, 60_000L, rateLimitClockMs)
    private class CachedHtml(
        val raw: ByteArray,
        val gzip: ByteArray,
        val etag: String,
        val csp: String,
    )

    private val cachedHtml: CachedHtml by lazy {
        val bytes = htmlProvider()
        val csp = computeHtmlCsp(bytes)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val etag = "\"${Net.toHex(digest).take(16)}\""
        val gzOut = ByteArrayOutputStream(bytes.size / 3)
        java.util.zip.GZIPOutputStream(gzOut).use { it.write(bytes) }
        CachedHtml(bytes, gzOut.toByteArray(), etag, csp)
    }
    @Volatile var boundPort: Int = port
        private set
    @Volatile private var tvPending: Triple<JointSpace, JointSpace.Pending, String?>? = null

    private fun tryAcquireIpSlot(ip: String): Boolean = synchronized(activePerIpLock) {
        val cur = activePerIp[ip] ?: 0
        if (cur >= maxConcurrentPerIp) return false
        if (activePerIp.size >= MAX_TRACKED_IPS && !activePerIp.containsKey(ip)) return false
        activePerIp[ip] = cur + 1
        true
    }

    private fun releaseIpSlot(ip: String) {
        synchronized(activePerIpLock) {
            val cur = activePerIp[ip] ?: return
            if (cur <= 1) activePerIp.remove(ip) else activePerIp[ip] = cur - 1
        }
    }

    fun start() {
        val seq = AtomicInteger(1)
        val exec = ThreadPoolExecutor(
            2,
            16,
            30L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(32),
            ThreadFactory { r -> Thread(r, "ambihue-http-${seq.getAndIncrement()}").apply { isDaemon = true } },
        ).apply { allowCoreThreadTimeOut(true) }
        pool = exec
        thread(name = "ambihue-web", isDaemon = true) {
            try {
                runCatching {
                    val s = ServerSocket().apply {
                        reuseAddress = true
                        bind(java.net.InetSocketAddress(port))
                    }
                    server = s
                    boundPort = s.localPort
                    started.countDown()
                    while (!s.isClosed) {
                        val c = runCatching { s.accept() }.getOrNull() ?: break
                        val remoteIp = c.inetAddress?.hostAddress
                        // Reject non-local peers (e.g. exposed global IPv6 or VPN interfaces) before touching the pool
                        if (!Net.isLocalIpLiteral(remoteIp)) {
                            runCatching { c.close() }
                            continue
                        }
                        val peerKey = Net.normalizeIpLiteral(remoteIp) ?: remoteIp!!
                        if (!tryAcquireIpSlot(peerKey)) {
                            runCatching {
                                c.soTimeout = 1000
                                replyJson(c, 429, JSONObject().put("error", "too many connections"), extraHeaders = "Retry-After: 5\r\n")
                                c.shutdownOutput()
                            }
                            runCatching { c.close() }
                            continue
                        }
                        try {
                            exec.execute {
                                try {
                                    runCatching { handle(c, peerKey) }
                                } finally {
                                    releaseIpSlot(peerKey)
                                    runCatching { c.close() }
                                }
                            }
                        } catch (_: RejectedExecutionException) {
                            releaseIpSlot(peerKey)
                            runCatching {
                                c.soTimeout = 1000
                                replyJson(c, 503, JSONObject().put("error", "busy"))
                                c.shutdownOutput()
                            }
                            runCatching { c.close() }
                        }
                    }
                }
            } finally {
                started.countDown()
            }
        }
    }

    internal fun awaitStart(timeoutMs: Long = 3000): Boolean = started.await(timeoutMs, TimeUnit.MILLISECONDS)

    fun stop() {
        runCatching { server?.close() }
        runCatching { pool?.shutdownNow() }
        pool = null
    }

    // ------------------------------------------------------------------ HTTP
    private class Req(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>, val raw: ByteArray) {
        val body: String get() = String(raw, Charsets.UTF_8)
        fun json(): JSONObject = runCatching { JSONObject(body) }.getOrDefault(JSONObject())
    }

    private class RequestTimeoutException : Exception("request timeout")

    private fun remainingMs(deadlineNs: Long): Int {
        val rem = (deadlineNs - System.nanoTime()) / 1_000_000L
        if (rem <= 0L) throw RequestTimeoutException()
        return rem.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private fun readLine(
        c: Socket,
        ins: java.io.InputStream,
        deadlineNs: Long,
        b: ByteArrayOutputStream,
        maxBytes: Int = MAX_HEADER_LINE_BYTES,
    ): String? {
        b.reset()
        c.soTimeout = remainingMs(deadlineNs).coerceAtMost(2_000)
        var n = 0
        while (true) {
            if ((++n and 0xFF) == 0) {
                c.soTimeout = remainingMs(deadlineNs).coerceAtMost(2_000)
            }
            val ch = try {
                ins.read()
            } catch (_: java.net.SocketTimeoutException) {
                throw RequestTimeoutException()
            }
            if (ch < 0) return if (b.size() == 0) null else b.toString("UTF-8")
            if (ch == '\n'.code) return b.toString("UTF-8").trimEnd('\r')
            b.write(ch)
            if (b.size() > maxBytes) return null
        }
    }

    private fun handle(c: Socket, remoteIp: String) {
        val deadlineNs = System.nanoTime() + requestDeadlineMs.coerceAtLeast(100L) * 1_000_000L
        val ins = BufferedInputStream(c.getInputStream())
        val lineBuf = ByteArrayOutputStream(256)
        val first = try {
            readLine(c, ins, deadlineNs, lineBuf, MAX_REQUEST_LINE_BYTES)
        } catch (_: RequestTimeoutException) {
            return replyJson(c, 408, JSONObject().put("error", "timeout"))
        } ?: return
        val parts = first.split(" ")
        if (parts.size < 2) {
            return replyJson(c, 400, JSONObject().put("error", "bad request"))
        }
        val headers = HashMap<String, String>()
        var headerCount = 0
        var totalHeaderBytes = first.length
        while (true) {
            val l = try {
                readLine(c, ins, deadlineNs, lineBuf, MAX_HEADER_LINE_BYTES)
            } catch (_: RequestTimeoutException) {
                return replyJson(c, 408, JSONObject().put("error", "timeout"))
            } ?: return replyJson(c, 400, JSONObject().put("error", "header too large"))
            if (l.isEmpty()) break
            totalHeaderBytes += l.length + 2
            if (totalHeaderBytes > MAX_TOTAL_HEADER_BYTES) {
                return replyJson(c, 400, JSONObject().put("error", "headers too large"))
            }
            if (++headerCount > MAX_HEADERS) return replyJson(c, 400, JSONObject().put("error", "too many headers"))
            if (':' in l) headers[l.substringBefore(':').trim().lowercase(Locale.US)] = l.substringAfter(':').trim()
        }

        // Anti-DNS-Rebinding: strictly require a local IP literal or localhost Host header on all routes
        val hostHeader = headers["host"]
        if (!isAllowedHostHeader(hostHeader, boundPort)) {
            return replyJson(c, 421, JSONObject().put("error", "invalid host"))
        }

        val method = parts[0].uppercase(Locale.US)
        val target = parts[1]
        val path = target.substringBefore('?')
        val rawQuery = target.substringAfter('?', "")
        val query = HashMap<String, String>()
        if (rawQuery.isNotEmpty()) {
            for (pair in rawQuery.split('&')) {
                if ('=' !in pair) continue
                val k = runCatching { URLDecoder.decode(pair.substringBefore('='), "UTF-8") }.getOrNull()
                    ?: return replyJson(c, 400, JSONObject().put("error", "invalid query"))
                val v = runCatching { URLDecoder.decode(pair.substringAfter('='), "UTF-8") }.getOrNull()
                    ?: return replyJson(c, 400, JSONObject().put("error", "invalid query"))
                query[k] = v
            }
        }

        if (!path.startsWith("/api/")) {
            if (method != "GET" && method != "HEAD") {
                return replyJson(
                    c,
                    405,
                    JSONObject().put("error", "method not allowed"),
                    extraHeaders = "Allow: GET, HEAD\r\n",
                )
            }
            return when (path) {
                "/manifest.webmanifest" -> reply(
                    c,
                    200,
                    MANIFEST_BYTES,
                    "application/manifest+json; charset=utf-8",
                    cacheControl = "public, max-age=3600",
                    csp = DEFAULT_API_CSP,
                    headOnly = method == "HEAD",
                )
                "/icon.svg" -> reply(
                    c,
                    200,
                    ICON_BYTES,
                    "image/svg+xml; charset=utf-8",
                    cacheControl = "public, max-age=3600",
                    csp = DEFAULT_API_CSP,
                    headOnly = method == "HEAD",
                )
                else -> {
                    val cached = cachedHtml
                    val cacheControl = if (query.isNotEmpty()) "no-store" else "no-cache"
                    val inm = headers["if-none-match"]
                    if (query.isEmpty() && inm != null && (inm.trim() == cached.etag || inm.contains(cached.etag))) {
                        reply(
                            c,
                            304,
                            EMPTY_BYTES,
                            "text/html; charset=utf-8",
                            cacheControl = cacheControl,
                            csp = cached.csp,
                            extraHeaders = "ETag: ${cached.etag}\r\nVary: Accept-Encoding\r\n",
                            headOnly = true,
                        )
                    } else {
                        val acceptGzip = headers["accept-encoding"]?.contains("gzip", ignoreCase = true) == true
                        val bodyBytes = if (acceptGzip) cached.gzip else cached.raw
                        val extra = buildString {
                            append("ETag: ").append(cached.etag).append("\r\n")
                            append("Vary: Accept-Encoding\r\n")
                            if (acceptGzip) append("Content-Encoding: gzip\r\n")
                        }
                        reply(
                            c,
                            200,
                            bodyBytes,
                            "text/html; charset=utf-8",
                            cacheControl = cacheControl,
                            csp = cached.csp,
                            extraHeaders = extra,
                            headOnly = method == "HEAD",
                        )
                    }
                }
            }
        }

        val apiExtra = "Vary: Origin, Sec-Fetch-Dest, Sec-Fetch-Mode, Sec-Fetch-Site\r\n"

        // Fetch Metadata + Origin CSRF isolation before authentication check
        val secFetchSite = headers["sec-fetch-site"]
        if (secFetchSite != null &&
            !secFetchSite.equals("same-origin", ignoreCase = true) &&
            !secFetchSite.equals("none", ignoreCase = true)
        ) {
            return replyJson(c, 403, JSONObject().put("error", "cross-site"), extraHeaders = apiExtra)
        }
        val origin = headers["origin"]
        if (origin != null && !isAllowedOriginHeader(origin, hostHeader, boundPort)) {
            return replyJson(c, 403, JSONObject().put("error", "origin"), extraHeaders = apiExtra)
        }

        // Enforce expected HTTP method per API endpoint
        val expectedMethod = when (path) {
            in GET_ENDPOINTS -> "GET"
            in POST_ENDPOINTS -> "POST"
            else -> null
        }
        if (expectedMethod != null && method != expectedMethod) {
            return replyJson(
                c,
                405,
                JSONObject().put("error", "method not allowed"),
                extraHeaders = "${apiExtra}Allow: $expectedMethod\r\n",
            )
        }

        if (authFailLimiter.isBlocked(remoteIp, authFailureLimitPerMin)) {
            return replyJson(
                c,
                429,
                JSONObject().put("error", "rate limited"),
                extraHeaders = "${apiExtra}Retry-After: 60\r\n",
            )
        }

        // API routes strictly require X-Token header (never accept secret tokens in URL query strings)
        val token = headers["x-token"] ?: ""
        val validToken = MessageDigest.isEqual(
            token.toByteArray(Charsets.UTF_8),
            prefs.webToken.toByteArray(Charsets.UTF_8),
        )
        if (!validToken) {
            authFailLimiter.record(remoteIp)
            return replyJson(c, 403, JSONObject().put("error", "token"), extraHeaders = apiExtra)
        }

        val expensiveLimit = when (path) {
            "/api/hue/pair" -> 45
            "/api/hue/discover", "/api/tv/request", "/api/tv/grant", "/api/lights/identify", "/api/token/rotate" -> 20
            else -> 0
        }
        if (expensiveLimit > 0 && !expensiveLimiter.tryAcquire("$remoteIp:$path", expensiveLimit)) {
            return replyJson(
                c,
                429,
                JSONObject().put("error", "rate limited"),
                extraHeaders = "${apiExtra}Retry-After: 60\r\n",
            )
        }

        val clHeader = headers["content-length"]
        val len = if (clHeader != null) {
            val parsed = clHeader.toIntOrNull()
                ?: return replyJson(c, 400, JSONObject().put("error", "invalid content-length"), extraHeaders = apiExtra)
            if (parsed < 0) return replyJson(c, 400, JSONObject().put("error", "invalid content-length"), extraHeaders = apiExtra)
            if (parsed > MAX_BODY_BYTES) return replyJson(c, 413, JSONObject().put("error", "payload too large"), extraHeaders = apiExtra)
            parsed
        } else {
            0
        }
        val buf = ByteArray(len)
        var read = 0
        try {
            while (read < len) {
                c.soTimeout = remainingMs(deadlineNs).coerceAtMost(2_000)
                val n = try {
                    ins.read(buf, read, len - read)
                } catch (_: java.net.SocketTimeoutException) {
                    throw RequestTimeoutException()
                }
                if (n < 0) break
                read += n
            }
        } catch (_: RequestTimeoutException) {
            return replyJson(c, 408, JSONObject().put("error", "timeout"), extraHeaders = apiExtra)
        }
        val req = Req(method, path, query, headers, if (read == len) buf else buf.copyOf(read))

        val out = runCatching { api(req) }.getOrElse { e ->
            val safeMsg = when (e) {
                is IllegalArgumentException, is IllegalStateException -> (e.message ?: "invalid request").take(160)
                else -> "request failed"
            }
            JSONObject().put("ok", false).put("error", safeMsg)
        }
        replyJson(c, 200, out, extraHeaders = apiExtra)
    }

    private fun reply(
        c: Socket,
        code: Int,
        body: ByteArray,
        type: String,
        cacheControl: String = "no-store",
        csp: String = DEFAULT_API_CSP,
        extraHeaders: String = "",
        headOnly: Boolean = false,
    ) {
        val status = when (code) {
            200 -> "200 OK"
            304 -> "304 Not Modified"
            400 -> "400 Bad Request"
            403 -> "403 Forbidden"
            405 -> "405 Method Not Allowed"
            408 -> "408 Request Timeout"
            413 -> "413 Payload Too Large"
            421 -> "421 Misdirected Request"
            429 -> "429 Too Many Requests"
            503 -> "503 Service Unavailable"
            else -> "$code"
        }
        val header = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Content-Type: ").append(type).append("\r\n")
            append("Cache-Control: ").append(cacheControl).append("\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("X-Frame-Options: DENY\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append("Permissions-Policy: camera=(), geolocation=(), microphone=(), payment=(), usb=()\r\n")
            append("Cross-Origin-Resource-Policy: same-origin\r\n")
            append("Cross-Origin-Opener-Policy: same-origin\r\n")
            append("Content-Security-Policy: ").append(csp).append("\r\n")
            if (extraHeaders.isNotEmpty()) append(extraHeaders)
            if (code != 304) append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        c.getOutputStream().apply {
            write(header.toByteArray(Charsets.UTF_8))
            if (!headOnly && code != 304) write(body)
            flush()
        }
    }

    private fun replyJson(c: Socket, code: Int, j: JSONObject, extraHeaders: String = "") =
        reply(
            c,
            code,
            j.toString().toByteArray(Charsets.UTF_8),
            "application/json; charset=utf-8",
            cacheControl = "no-store",
            csp = DEFAULT_API_CSP,
            extraHeaders = extraHeaders,
        )

    // ------------------------------------------------------------------ API
    private fun hue() = Hue(
        prefs.bridgeIp ?: throw IllegalStateException("bridge not paired"),
        prefs.appKey,
        certPin = prefs.hueCertPin,
        onCertPin = { prefs.hueCertPin = it },
    )

    private fun api(r: Req): JSONObject = when (r.path) {
        "/api/state" -> state()

        "/api/hue/discover" -> {
            val ip = prefs.bridgeIp ?: Hue.discover(ctx ?: throw IllegalStateException("no context"))
            JSONObject().put("ok", ip != null).put("ip", ip)
        }

        "/api/hue/pair" -> {
            val rawIp = r.json().optString("ip").trim().ifEmpty { prefs.bridgeIp ?: throw IllegalStateException("no bridge ip") }
            val ip = Net.normalizeIpLiteral(rawIp) ?: throw IllegalArgumentException("invalid bridge ip")
            require(Net.isLocalLanIpLiteral(ip)) { "invalid or non-local bridge ip" }
            val capturedPin = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val res = Hue(ip, onCertPin = { capturedPin.set(it) }).tryPair()
            if (res != null) {
                prefs.bridgeIp = ip; prefs.appKey = res.first; prefs.clientKey = res.second
                prefs.hueCertPin = capturedPin.get()
                prefs.resetArea()
            }
            JSONObject().put("ok", res != null)
        }

        "/api/areas" -> {
            val hue = hue()
            val list = hue.areas()
            val cat = if (list.isNotEmpty()) runCatching { hue.loadCatalog() }.getOrNull() else null
            val arr = JSONArray()
            for (a in list) {
                val names = runCatching { hue.channelNames(a, cat).values.distinct() }.getOrDefault(emptyList())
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
            val cat = hue.loadCatalog()
            if (SyncService.knownLights.get().isEmpty()) {
                runCatching { hue.channelNames(a, cat).values.distinct() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let {
                    SyncService.knownLights.set(it)
                }
            }
            val strips = Strips.candidates(hue, a, cat)
            JSONObject().put("ok", true).put("strips", Strips.toJson(strips, prefs.lights))
                .put("tv", JSONObject().put("model", TvInfo.model ?: JSONObject.NULL).put("inch", TvInfo.diagonalInch ?: JSONObject.NULL)
                    .put("widthCm", prefs.tvWidthCm).put("auto", prefs.tvWidthAuto))
        }

        "/api/area" -> {
            val id = (r.json().opt("id") as? String)?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("invalid area id")
            val hue = hue()
            val a = hue.areas().firstOrNull { it.id == id } ?: throw IllegalStateException("area not found")
            prefs.areaId = a.id; prefs.areaName = a.name
            runCatching { SyncService.knownLights.set(hue.channelNames(a).values.distinct()) }
            JSONObject().put("ok", true)
        }

        "/api/tv/request" -> tvRequest()

        "/api/tv/grant" -> {
            val (js, p, certPin) = tvPending ?: throw IllegalStateException("no pairing in progress")
            val pin = (r.json().opt("pin") as? String)?.trim() ?: throw IllegalArgumentException("invalid pin")
            require(PIN_REGEX.matches(pin)) { "invalid pin" }
            val ok = js.pairGrant(p, pin)
            if (ok) {
                prefs.tvHost = js.host; prefs.tvUser = js.user; prefs.tvPass = js.pass
                prefs.tvCertPin = certPin
                tvPending = null
            }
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
            boolv("intermissionEnabled")?.let { prefs.intermissionEnabled = it }
            intv("intermissionDelaySec")?.let {
                prefs.intermissionDelaySec = it.coerceIn(IntermissionConfig.MIN_DELAY_SEC, IntermissionConfig.MAX_DELAY_SEC)
            }
            dbl("intermissionBrightness")?.let {
                prefs.intermissionBrightness = it.toFloat().coerceIn(IntermissionConfig.MIN_BRIGHTNESS, IntermissionConfig.MAX_BRIGHTNESS)
            }
            if (j.has("intermissionZone") && !j.isNull("intermissionZone")) {
                (j.opt("intermissionZone") as? String)?.let { rawZone ->
                    val norm = rawZone.trim().lowercase(Locale.US)
                    if (norm in setOf(IntermissionConfig.ZONE_REAR, IntermissionConfig.ZONE_ALL)) {
                        prefs.intermissionZone = norm
                    }
                }
            }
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
                .put("intermissionEnabled", prefs.intermissionEnabled)
                .put("intermissionActive", SyncService.intermissionActive.get())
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

        "/api/toggle" -> {
            val j = r.json()
            val presetId = if (j.has("preset") && !j.isNull("preset")) {
                j.opt("preset") as? String ?: throw IllegalArgumentException("invalid preset")
            } else null
            val presetObj = if (presetId != null) {
                Presets.find(presetId, prefs.customPresets) ?: throw IllegalArgumentException("preset not found")
            } else null
            val hasExplicitMode = (j.has("action") && !j.isNull("action")) || (j.has("mode") && !j.isNull("mode"))
            val reqMode = when {
                j.has("action") && !j.isNull("action") -> j.opt("action") as? String ?: throw IllegalArgumentException("invalid action")
                j.has("mode") && !j.isNull("mode") -> j.opt("mode") as? String ?: throw IllegalArgumentException("invalid mode")
                else -> null
            }
            if (hasExplicitMode) {
                prefs.toggleMode(reqMode)
            } else if (presetObj == null) {
                prefs.toggleMode("toggle")
            }
            if (presetObj != null) {
                Presets.apply(presetObj, prefs)
            }
            SyncService.poke()
            JSONObject()
                .put("ok", true)
                .put("mode", prefs.mode)
                .put("lastActiveMode", prefs.lastActiveMode)
                .put("activePreset", Presets.resolveActivePreset(prefs) ?: JSONObject.NULL)
                .put("status", SyncService.status.get().name)
        }

        "/api/live" -> {
            liveVisualizer.markWatched()
            liveVisualizer.toJson(SyncService.status.get().name, intermissionActive = SyncService.intermissionActive.get())
        }

        "/api/lights/identify" -> {
            val j = r.json()
            val name = if (j.has("name") && !j.isNull("name")) j.opt("name") as? String else null
            if (name.isNullOrBlank() || name.length > 128) throw IllegalArgumentException("invalid light name")
            val method = when {
                identifyHandler != null -> identifyHandler.invoke(name)
                SyncService.status.get() == SyncService.Status.SYNCING -> {
                    liveVisualizer.triggerIdentify(name)
                    "stream"
                }
                prefs.huePaired && prefs.areaId != null -> {
                    val h = hue()
                    val a = h.areas().firstOrNull { it.id == prefs.areaId } ?: throw IllegalStateException("area not found")
                    if (!h.identifyLight(a, name)) throw IllegalStateException("light not found")
                    "rest"
                }
                else -> throw IllegalStateException("hue not ready")
            }
            JSONObject().put("ok", true).put("light", name).put("method", method)
        }

        "/api/reset" -> {
            when (r.json().optString("what")) {
                "hue" -> prefs.resetHuePairing()
                "tv" -> prefs.resetTvPairing()
                "area" -> prefs.resetArea()
                "all" -> prefs.resetPairing()
            }
            JSONObject().put("ok", true)
        }

        else -> throw IllegalArgumentException("unknown ${r.path}")
    }

    private fun tvRequest(): JSONObject {
        var err: Throwable? = null
        for (h in listOfNotNull("127.0.0.1", localIp())) {
            val capturedPin = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val js = JointSpace(h, onCertPin = { capturedPin.set(it) })
            val p = runCatching { js.pairRequest() }.onFailure { err = it }.getOrNull() ?: continue
            tvPending = Triple(js, p, capturedPin.get())
            return JSONObject().put("ok", true)
        }
        throw IllegalStateException("TV API not reachable (${err?.javaClass?.simpleName ?: "error"})")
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
            .put("lastActiveMode", prefs.lastActiveMode)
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
            .put("intermissionEnabled", prefs.intermissionEnabled)
            .put("intermissionDelaySec", prefs.intermissionDelaySec)
            .put("intermissionBrightness", prefs.intermissionBrightness.toDouble())
            .put("intermissionZone", prefs.intermissionZone)
            .put("intermissionActive", SyncService.intermissionActive.get())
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

    /** Bounded LRU sliding-window rate limiter to cap memory usage and stop brute-force / floods. */
    private class SlidingWindowLimiter(
        private val maxKeys: Int,
        private val windowMs: Long,
        private val clockMs: () -> Long,
    ) {
        private val buckets = object : LinkedHashMap<String, java.util.ArrayDeque<Long>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, java.util.ArrayDeque<Long>>?): Boolean =
                size > maxKeys
        }

        private fun prune(q: java.util.ArrayDeque<Long>, cutoff: Long) {
            while (q.isNotEmpty() && q.peekFirst()!! < cutoff) q.removeFirst()
        }

        @Synchronized
        fun isBlocked(key: String, limit: Int): Boolean {
            if (limit <= 0) return false
            val q = buckets[key] ?: return false
            val cutoff = clockMs() - windowMs
            prune(q, cutoff)
            if (q.isEmpty()) {
                buckets.remove(key)
                return false
            }
            return q.size >= limit
        }

        @Synchronized
        fun record(key: String) {
            val now = clockMs()
            val q = buckets.getOrPut(key) { java.util.ArrayDeque() }
            prune(q, now - windowMs)
            q.addLast(now)
        }

        @Synchronized
        fun tryAcquire(key: String, limit: Int): Boolean {
            if (limit <= 0) return true
            val now = clockMs()
            val q = buckets.getOrPut(key) { java.util.ArrayDeque() }
            prune(q, now - windowMs)
            if (q.size >= limit) return false
            q.addLast(now)
            return true
        }
    }

    companion object {
        const val PORT = 8099
        private val EMPTY_BYTES = ByteArray(0)
        private const val MAX_REQUEST_LINE_BYTES = 4096
        private const val MAX_HEADER_LINE_BYTES = 4096
        private const val MAX_TOTAL_HEADER_BYTES = 16_384
        private const val MAX_HEADERS = 48
        private const val MAX_BODY_BYTES = 65_536
        private const val MAX_CONCURRENT_PER_IP = 8
        private const val MAX_TRACKED_IPS = 128
        private const val REQUEST_DEADLINE_MS = 5_000L
        private const val AUTH_FAILURE_LIMIT_PER_MIN = 10
        private const val DEFAULT_API_CSP = "default-src 'none'; frame-ancestors 'none'"
        private val PIN_REGEX = Regex("^\\d{4}$")

        private val GET_ENDPOINTS = setOf(
            "/api/state",
            "/api/areas",
            "/api/lights",
            "/api/strips",
            "/api/config/export",
            "/api/diagnostics",
            "/api/live",
        )

        private val POST_ENDPOINTS = setOf(
            "/api/hue/discover",
            "/api/hue/pair",
            "/api/area",
            "/api/tv/request",
            "/api/tv/grant",
            "/api/settings",
            "/api/preset/apply",
            "/api/preset/save",
            "/api/preset/delete",
            "/api/config/import",
            "/api/diagnostics/reset",
            "/api/token/rotate",
            "/api/toggle",
            "/api/lights/identify",
            "/api/reset",
        )

        /** Parses `host` or `host:port` (including bracketed IPv6 `[::1]:8099`), returning `(host, port?)`. */
        internal fun parseHostPort(raw: String?): Pair<String, Int?>? {
            val s = raw?.trim() ?: return null
            if (s.isEmpty() || '/' in s || '@' in s || ' ' in s || '\t' in s) return null
            if (s.startsWith("[")) {
                val close = s.indexOf(']')
                if (close <= 1) return null
                val host = s.substring(1, close)
                val rest = s.substring(close + 1)
                if (rest.isEmpty()) return host to null
                if (!rest.startsWith(":")) return null
                val port = rest.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                return host to port
            }
            val firstColon = s.indexOf(':')
            val lastColon = s.lastIndexOf(':')
            if (firstColon != lastColon) return null // unbracketed IPv6 is invalid in Host
            if (firstColon >= 0) {
                val host = s.substring(0, firstColon)
                val port = s.substring(firstColon + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                return if (host.isNotEmpty()) host to port else null
            }
            return s to null
        }

        /** Rejects DNS rebinding domains: Host must be `localhost` or a local IP literal on the expected port. */
        internal fun isAllowedHostHeader(hostHeader: String?, expectedPort: Int): Boolean {
            val (host, port) = parseHostPort(hostHeader) ?: return false
            if (port != null && expectedPort > 0 && port != expectedPort) return false
            return host.equals("localhost", ignoreCase = true) || Net.isLocalIpLiteral(host)
        }

        /** Validates browser `Origin` against the already-validated `Host` header. */
        internal fun isAllowedOriginHeader(originHeader: String?, hostHeader: String?, expectedPort: Int): Boolean {
            val o = originHeader?.trim() ?: return false
            if (o.equals("null", ignoreCase = true)) return false
            val authority = when {
                o.startsWith("http://", ignoreCase = true) -> o.substring(7)
                o.startsWith("https://", ignoreCase = true) -> o.substring(8)
                else -> return false
            }
            val (origHost, origPort) = parseHostPort(authority) ?: return false
            val (reqHost, reqPort) = parseHostPort(hostHeader) ?: return false
            if (!origHost.equals(reqHost, ignoreCase = true)) return false
            val effectiveReqPort = reqPort ?: expectedPort
            val effectiveOrigPort = origPort ?: 80
            return effectiveOrigPort == effectiveReqPort
        }

        internal fun computeHtmlCsp(htmlBytes: ByteArray): String {
            val html = String(htmlBytes, Charsets.UTF_8)
            val openTag = "<script>"
            val closeTag = "</script>"
            val start = html.indexOf(openTag)
            val end = html.lastIndexOf(closeTag)
            val scriptSrc = if (start >= 0 && end > start + openTag.length) {
                val script = html.substring(start + openTag.length, end).replace("\r\n", "\n")
                val digest = MessageDigest.getInstance("SHA-256").digest(script.toByteArray(Charsets.UTF_8))
                val hash = Base64.getEncoder().encodeToString(digest)
                "'sha256-$hash'"
            } else {
                "'none'"
            }
            return "default-src 'none'; script-src $scriptSrc; style-src 'unsafe-inline'; img-src 'self' data:; " +
                "connect-src 'self'; manifest-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; " +
                "form-action 'self'; require-trusted-types-for 'script'"
        }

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

        private val MANIFEST_BYTES: ByteArray = MANIFEST_JSON.toByteArray(Charsets.UTF_8)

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

        private val ICON_BYTES: ByteArray = ICON_SVG.toByteArray(Charsets.UTF_8)

        fun localIp(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .sortedBy { if (it.name.startsWith("eth") || it.name.startsWith("wlan")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
        }.getOrNull()

        fun address(): String? = localIp()?.let { "http://$it:$PORT" }

        /** What the QR code on the TV points to (hash fragment keeps token out of HTTP GET URLs). */
        fun setupUrl(prefs: Prefs): String? = address()?.let { "$it/#t=${prefs.webToken}" }
    }
}
