package io.github.doc_clemens.ambihue

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

class WebConfigIntegrationTest {
    private lateinit var prefs: Prefs
    private lateinit var web: WebConfig
    private lateinit var diag: SyncDiagnostics
    private var simMinutes = 21 * 60
    private var diagNowMs = 1_700_000_000_000L
    private val trailingLight = "Mur TV amp droite "

    @Before
    fun setUp() {
        SyncService.fps.set(0f)
        SyncService.intermissionActive.set(false)
        SyncService.knownLights.set(emptyList())
        diagNowMs = 1_700_000_000_000L
        diag = SyncDiagnostics { diagNowMs }
        prefs = Prefs(InMemorySharedPreferences()).apply {
            tvUser = "secret-tv-user"
            tvPass = "secret-tv-pass"
            bridgeIp = "192.168.1.187"
            appKey = "secret-app-key"
            clientKey = "secret-client-key"
            areaId = "area-1"
            areaName = "Coin télé"
        }
        web = WebConfig(
            ctx = null,
            prefs = prefs,
            port = 0,
            htmlProvider = { "<html>ok</html>".toByteArray() },
            versionProvider = { "0.8.0-test" },
            nowMinutesProvider = { simMinutes },
            lightsResolver = { listOf(trailingLight, "Mur TV amp Gauche", "Mur gauche Amp Gauche", "Mur G Amp Droite") },
            diagnostics = diag,
            maxConcurrentPerIp = 24,
            authFailureLimitPerMin = 100,
        )
        web.start()
        assertTrue("WebConfig did not start in time", web.awaitStart(3000))
    }

    @After
    fun tearDown() {
        web.stop()
        SyncService.fps.set(0f)
        SyncService.intermissionActive.set(false)
        SyncService.knownLights.set(emptyList())
    }

    private fun req(
        method: String,
        path: String,
        body: String? = null,
        tokenHeader: String? = prefs.webToken,
    ): Pair<Int, String> {
        val c = URL("http://127.0.0.1:${web.boundPort}$path").openConnection() as HttpURLConnection
        c.connectTimeout = 3000
        c.readTimeout = 3000
        c.requestMethod = method
        if (tokenHeader != null) c.setRequestProperty("X-Token", tokenHeader)
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        c.disconnect()
        return code to text
    }

    @Test
    fun authRejectsMissingInvalidAndQueryTokenOnApiAndAcceptsHeader() {
        val (cHtml, html) = req("GET", "/", tokenHeader = null)
        assertEquals(200, cHtml)
        assertTrue(html.contains("<html>ok</html>"))

        assertEquals(403, req("GET", "/api/state", tokenHeader = null).first)
        assertEquals(403, req("GET", "/api/state", tokenHeader = "wrong-token").first)
        // Query ?t= is strictly rejected on /api/* (X-Token header only)
        assertEquals(403, req("GET", "/api/state?t=${prefs.webToken}", tokenHeader = null).first)

        val (cHeader, bodyH) = req("GET", "/api/state", tokenHeader = prefs.webToken)
        assertEquals(200, cHeader)
        assertTrue(JSONObject(bodyH).getBoolean("ok"))
    }

    @Test
    fun stateSeparatesTargetFpsFromLiveFpsAndSupportsLegacyFpsWrite() {
        prefs.fps = 25
        SyncService.fps.set(0f)

        val s1 = JSONObject(req("GET", "/api/state").second)
        assertEquals(25, s1.getInt("targetFps"))
        assertEquals(0.0, s1.getDouble("fps"), 1e-4)

        SyncService.fps.set(23.5f)
        val s2 = JSONObject(req("GET", "/api/state").second)
        assertEquals(25, s2.getInt("targetFps"))
        assertEquals(23.5, s2.getDouble("fps"), 1e-3)

        // targetFps write
        assertTrue(JSONObject(req("POST", "/api/settings", """{"targetFps":18}""").second).getBoolean("ok"))
        assertEquals(18, prefs.fps)

        // legacy fps write fallback
        assertTrue(JSONObject(req("POST", "/api/settings", """{"fps":15}""").second).getBoolean("ok"))
        assertEquals(15, prefs.fps)
    }

    @Test
    fun presetsCrudAndErrorHandling() {
        val applyResp = JSONObject(req("POST", "/api/preset/apply", """{"id":"cinema"}""").second)
        assertTrue(applyResp.getBoolean("ok"))
        assertEquals("cinema", applyResp.getString("activePreset"))
        assertEquals(1.35f, prefs.brightness, 1e-4f)
        assertEquals(0.02f, prefs.minBrightness, 1e-4f)

        val badApply = JSONObject(req("POST", "/api/preset/apply", """{"id":"does-not-exist"}""").second)
        assertFalse(badApply.getBoolean("ok"))

        val saveResp = JSONObject(req("POST", "/api/preset/save", """{"name":"Match Foot"}""").second)
        assertTrue(saveResp.getBoolean("ok"))
        val savedId = saveResp.getString("activePreset")
        assertEquals("u_match_foot", savedId)

        val badSave = JSONObject(req("POST", "/api/preset/save", """{"name":"   "}""").second)
        assertFalse(badSave.getBoolean("ok"))

        // Changing brightness diverges activePreset
        req("POST", "/api/settings", """{"brightness":1.1}""")
        val st = JSONObject(req("GET", "/api/state").second)
        assertTrue(st.isNull("activePreset"))

        val badDel = JSONObject(req("POST", "/api/preset/delete", """{"id":"cinema"}""").second)
        assertFalse(badDel.getBoolean("ok"))

        val delResp = JSONObject(req("POST", "/api/preset/delete", """{"id":"$savedId"}""").second)
        assertTrue(delResp.getBoolean("ok"))
    }

    @Test
    fun configExportExcludesSecretsAndImportHandlesPrototypeAndErrors() {
        req("POST", "/api/settings", """{"brightness":1.2,"whiteBrightness":0.35,"minBrightness":0.04}""")
        val expText = req("GET", "/api/config/export").second
        val exp = JSONObject(expText)
        assertTrue(exp.getBoolean("ok"))
        val cfgStr = exp.getJSONObject("config").toString()
        for (secret in listOf("secret-tv-user", "secret-tv-pass", "secret-app-key", "secret-client-key", prefs.webToken)) {
            assertFalse("export leaked $secret", cfgStr.contains(secret))
        }

        // Import Python prototype format via {"raw": "..."}
        val proto = """{"brightness":1.4,"white_brightness":0.2,"smoothing_ms":180,"fps":20}"""
        val impPayload = JSONObject().put("raw", proto).toString()
        val impResp = JSONObject(req("POST", "/api/config/import", impPayload).second)
        assertTrue(impResp.getBoolean("ok"))
        assertEquals(1.4f, prefs.brightness, 1e-4f)
        assertEquals(0.2f, prefs.whiteBrightness, 1e-4f)
        assertEquals(180, prefs.smoothingMs)
        assertEquals(20, prefs.fps)

        // Malformed / empty imports fail cleanly without modifying prefs
        val badImp = JSONObject(req("POST", "/api/config/import", """{"raw":"{not json"}""").second)
        assertFalse(badImp.getBoolean("ok"))
        assertEquals(1.4f, prefs.brightness, 1e-4f)
    }

    @Test
    fun nightScheduleLightsPatchAndHostilePayloadsWorkSafely() {
        // Night mode scheduling reflected in /api/state nightActive
        simMinutes = 21 * 60
        req("POST", "/api/settings", """{"nightEnabled":true,"nightStart":"22:30","nightEnd":"07:00","nightBrightnessScale":0.5,"nightWhiteScale":0.3}""")
        assertFalse(JSONObject(req("GET", "/api/state").second).getBoolean("nightActive"))

        simMinutes = 23 * 60
        assertTrue(JSONObject(req("GET", "/api/state").second).getBoolean("nightActive"))

        // /api/lights resolves trailing-space name verbatim
        val lightsResp = JSONObject(req("GET", "/api/lights").second)
        assertTrue(lightsResp.getBoolean("ok"))
        val arr: JSONArray = lightsResp.getJSONArray("lights")
        assertEquals(trailingLight, arr.getString(0))

        // Seed strip geometry and patch only gain/enabled
        prefs.lights = JSONObject().put(trailingLight, JSONObject().put("lengthCm", 200).put("fade", true))
        val patchBody = JSONObject().put("light", JSONObject().put("name", trailingLight).put("gain", 0.65).put("enabled", false)).toString()
        assertTrue(JSONObject(req("POST", "/api/settings", patchBody).second).getBoolean("ok"))
        val entry = prefs.lights.getJSONObject(trailingLight)
        assertEquals(200, entry.getInt("lengthCm"))
        assertTrue(entry.getBoolean("fade"))
        assertEquals(0.65, entry.getDouble("gain"), 1e-4)
        assertFalse(entry.getBoolean("enabled"))

        // Hostile / null / wrong-type / malformed JSON payloads never crash or corrupt prefs
        val hostile = listOf(
            """{broken""",
            """{"brightness":null,"gamma":"bad","flipRight":"yes","tvWidthCm":"wide"}""",
            """{"minBrightness":999,"nightStart":"25:99","nightEnd":"xx"}""",
            """{"light":{"name":"   ","gain":0.1}}""",
        )
        for (p in hostile) {
            val (code, body) = req("POST", "/api/settings", p)
            assertEquals(200, code)
            assertTrue(JSONObject(body).getBoolean("ok"))
        }
        assertEquals(0.25f, prefs.minBrightness, 1e-4f)
        assertEquals(22 * 60 + 30, prefs.nightStartMin)
    }

    private fun reqWithType(
        method: String,
        path: String,
        tokenHeader: String? = prefs.webToken,
    ): Triple<Int, String, String> {
        val c = URL("http://127.0.0.1:${web.boundPort}$path").openConnection() as HttpURLConnection
        c.connectTimeout = 3000
        c.readTimeout = 3000
        c.requestMethod = method
        if (tokenHeader != null) c.setRequestProperty("X-Token", tokenHeader)
        val code = c.responseCode
        val ct = c.contentType ?: ""
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        c.disconnect()
        return Triple(code, ct, text)
    }

    @Test
    fun pwaManifestAndIconAreServedPubliclyWithoutSecrets() {
        val (mc, mType, mBody) = reqWithType("GET", "/manifest.webmanifest", tokenHeader = null)
        assertEquals(200, mc)
        assertTrue("unexpected content-type: $mType", mType.startsWith("application/manifest+json"))
        val manifest = JSONObject(mBody)
        assertEquals("AmbiHue Sync", manifest.getString("name"))
        assertEquals("/icon.svg", manifest.getJSONArray("icons").getJSONObject(0).getString("src"))
        for (secret in listOf("secret-tv-user", "secret-tv-pass", "secret-app-key", "secret-client-key", prefs.webToken)) {
            assertFalse("manifest leaked $secret", mBody.contains(secret))
        }

        val (ic, iType, iBody) = reqWithType("GET", "/icon.svg", tokenHeader = null)
        assertEquals(200, ic)
        assertTrue("unexpected content-type: $iType", iType.startsWith("image/svg+xml"))
        assertTrue(iBody.contains("<svg"))
    }

    @Test
    fun diagnosticsEndpointsRequireTokenAndReflectInjectedCollector() {
        assertEquals(403, req("GET", "/api/diagnostics", tokenHeader = null).first)
        assertEquals(403, req("POST", "/api/diagnostics/reset", "{}", tokenHeader = null).first)

        diag.recordSessionStart()
        diag.recordRead("processed", 14L, changed = true)
        diag.recordSend()
        diagNowMs += 2000L
        diag.recordRead("processed", 26L, changed = false)
        diag.recordReadError("sample tv timeout")

        val (code, body) = req("GET", "/api/diagnostics")
        assertEquals(200, code)
        val j = JSONObject(body)
        assertTrue(j.getBoolean("ok"))
        val d = j.getJSONObject("diagnostics")
        assertEquals("processed", d.getString("activeSource"))
        assertEquals(2L, d.getLong("validReads"))
        assertEquals(1L, d.getLong("repeatedReads"))
        assertEquals(1L, d.getLong("readErrors"))
        assertEquals("sample tv timeout", d.getString("lastError"))

        val (rc, rBody) = req("POST", "/api/diagnostics/reset", "{}")
        assertEquals(200, rc)
        val rd = JSONObject(rBody).getJSONObject("diagnostics")
        assertEquals(0L, rd.getLong("validReads"))
        assertEquals(0L, rd.getLong("readErrors"))
        assertEquals("", rd.getString("lastError"))
    }

    @Test
    fun preserveHueWorksAcrossSettingsStateExportAndImport() {
        assertFalse(JSONObject(req("GET", "/api/state").second).getBoolean("preserveHue"))
        assertTrue(JSONObject(req("POST", "/api/settings", """{"preserveHue":true}""").second).getBoolean("ok"))
        assertTrue(prefs.preserveHue)
        assertTrue(JSONObject(req("GET", "/api/state").second).getBoolean("preserveHue"))

        val exported = JSONObject(req("GET", "/api/config/export").second).getJSONObject("config")
        assertTrue(exported.getBoolean("preserveHue"))

        req("POST", "/api/settings", """{"preserveHue":false}""")
        assertFalse(prefs.preserveHue)
        val imp = JSONObject(req("POST", "/api/config/import", """{"raw":"{\"preserve_hue\":true}"}""").second)
        assertTrue(imp.getBoolean("ok"))
        assertTrue(prefs.preserveHue)
    }

    @Test
    fun tokenRotateRequiresAuthAndImmediatelyInvalidatesOldToken() {
        val oldToken = prefs.webToken
        assertEquals(403, req("POST", "/api/token/rotate", "{}", tokenHeader = null).first)
        assertEquals(403, req("POST", "/api/token/rotate", "{}", tokenHeader = "bad").first)

        val (code, body) = req("POST", "/api/token/rotate", "{}", tokenHeader = oldToken)
        assertEquals(200, code)
        val resp = JSONObject(body)
        assertTrue(resp.getBoolean("ok"))
        val newToken = resp.getString("token")
        assertTrue(Regex("^[0-9a-f]{32}$").matches(newToken))
        assertFalse("new token must differ from old", oldToken == newToken)

        assertEquals(403, req("GET", "/api/state", tokenHeader = oldToken).first)
        assertEquals(200, req("GET", "/api/state", tokenHeader = newToken).first)
    }

    private fun reqFull(
        method: String,
        path: String,
        body: String? = null,
        tokenHeader: String? = prefs.webToken,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Triple<Int, Map<String, String>, String> {
        val c = URL("http://127.0.0.1:${web.boundPort}$path").openConnection() as HttpURLConnection
        c.connectTimeout = 3000
        c.readTimeout = 3000
        c.requestMethod = method
        if (tokenHeader != null) c.setRequestProperty("X-Token", tokenHeader)
        for ((k, v) in extraHeaders) c.setRequestProperty(k, v)
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = c.responseCode
        val hdrs = HashMap<String, String>()
        c.headerFields.forEach { (k, v) -> if (k != null && v.isNotEmpty()) hdrs[k.lowercase()] = v.first() }
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        c.disconnect()
        return Triple(code, hdrs, text)
    }

    @Test
    fun securityHeadersAndCspSha256HashAreReturnedOnAllRoutes() {
        // Bare HTML response
        val (hc, hHdr, _) = reqFull("GET", "/", tokenHeader = null)
        assertEquals(200, hc)
        assertEquals("nosniff", hHdr["x-content-type-options"])
        assertEquals("DENY", hHdr["x-frame-options"])
        assertEquals("no-referrer", hHdr["referrer-policy"])
        assertEquals("same-origin", hHdr["cross-origin-resource-policy"])
        assertEquals("same-origin", hHdr["cross-origin-opener-policy"])
        assertTrue(hHdr["permissions-policy"]?.contains("camera=()") == true)
        assertEquals("no-cache", hHdr["cache-control"])
        assertTrue(hHdr["content-security-policy"]?.contains("script-src 'none'") == true)

        // Token query HTML must be no-store
        val (qc, qHdr, _) = reqFull("GET", "/?t=${prefs.webToken}", tokenHeader = null)
        assertEquals(200, qc)
        assertEquals("no-store", qHdr["cache-control"])

        // Manifest & SVG caching + headers
        val (_, mHdr, _) = reqFull("GET", "/manifest.webmanifest", tokenHeader = null)
        assertEquals("public, max-age=3600", mHdr["cache-control"])
        assertEquals("nosniff", mHdr["x-content-type-options"])
        val (_, iHdr, _) = reqFull("GET", "/icon.svg", tokenHeader = null)
        assertEquals("public, max-age=3600", iHdr["cache-control"])
        assertEquals("DENY", iHdr["x-frame-options"])

        // API headers include Vary and strict CSP
        val (ac, aHdr, _) = reqFull("GET", "/api/state")
        assertEquals(200, ac)
        assertEquals("no-store", aHdr["cache-control"])
        assertTrue(aHdr["vary"]?.contains("Sec-Fetch-Site") == true)
        assertEquals("default-src 'none'; frame-ancestors 'none'", aHdr["content-security-policy"])

        // Verify SHA-256 CSP computation for HTML containing an inline <script>
        val sampleHtml = "<html><script>console.log('ok')</script></html>".toByteArray(Charsets.UTF_8)
        val csp = WebConfig.computeHtmlCsp(sampleHtml)
        val expectedHash = java.util.Base64.getEncoder().encodeToString(
            java.security.MessageDigest.getInstance("SHA-256").digest("console.log('ok')".toByteArray(Charsets.UTF_8))
        )
        assertTrue("expected sha256 hash in CSP: $csp", csp.contains("script-src 'sha256-$expectedHash'"))
    }

    @Test
    fun fetchMetadataBlocksCrossSiteAndMethodsAreEnforced() {
        // Use raw sockets because JDK HttpURLConnection silently strips Sec-Fetch-Site
        fun rawGet(path: String, secFetchSite: String): Int {
            return java.net.Socket("127.0.0.1", web.boundPort).use { s ->
                s.soTimeout = 3000
                val out = s.getOutputStream()
                val reqStr = buildString {
                    append("GET ").append(path).append(" HTTP/1.1\r\n")
                    append("Host: 127.0.0.1\r\n")
                    append("X-Token: ").append(prefs.webToken).append("\r\n")
                    append("Sec-Fetch-Site: ").append(secFetchSite).append("\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(reqStr.toByteArray(Charsets.UTF_8))
                out.flush()
                val statusLine = s.getInputStream().bufferedReader().readLine() ?: ""
                statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: -1
            }
        }
        assertEquals(403, rawGet("/api/state", "cross-site"))
        assertEquals(200, rawGet("/api/state", "same-origin"))

        val beforeBri = prefs.brightness
        for (postOnly in listOf("/api/settings", "/api/reset", "/api/token/rotate", "/api/diagnostics/reset", "/api/preset/apply")) {
            val (code, hdrs, _) = reqFull("GET", postOnly)
            assertEquals("expected 405 for GET $postOnly", 405, code)
            assertEquals("POST", hdrs["allow"])
        }
        assertEquals(beforeBri, prefs.brightness, 1e-4f)

        val (statePostCode, statePostHdrs, _) = reqFull("POST", "/api/state", "{}")
        assertEquals(405, statePostCode)
        assertEquals("GET", statePostHdrs["allow"])
    }

    @Test
    fun ssrfLimitsMalformedQueryAndConcurrencyAreHandledSafely() {
        // SSRF / invalid IPs rejected on /api/hue/pair
        for (badIp in listOf("8.8.8.8", "0.0.0.0", "999.1.1.1", "example.com")) {
            val (code, body) = req("POST", "/api/hue/pair", """{"ip":"$badIp"}""")
            assertEquals(200, code)
            assertFalse("expected rejection for $badIp", JSONObject(body).getBoolean("ok"))
        }

        // Oversized Content-Length -> 413 Payload Too Large (raw socket avoids sending 70KB)
        val sock = java.net.Socket("127.0.0.1", web.boundPort)
        val bigResp = sock.use { s ->
            s.soTimeout = 3000
            val out = s.getOutputStream()
            out.write(("POST /api/settings HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Token: ${prefs.webToken}\r\nContent-Length: 70000\r\nConnection: close\r\n\r\n").toByteArray())
            out.flush()
            s.getInputStream().bufferedReader().readText()
        }
        assertTrue("expected 413 response, got: $bigResp", bigResp.startsWith("HTTP/1.1 413"))

        // Malformed query percent-encoding -> 400 Bad Request, server stays healthy
        assertEquals(400, req("GET", "/?t=%ZZ", tokenHeader = null).first)
        assertEquals(200, req("GET", "/api/state").first)

        // 20 concurrent /api/state requests under bounded ThreadPoolExecutor
        val latch = java.util.concurrent.CountDownLatch(20)
        val okCount = java.util.concurrent.atomic.AtomicInteger(0)
        repeat(20) {
            Thread {
                try {
                    if (req("GET", "/api/state").first == 200) okCount.incrementAndGet()
                } finally {
                    latch.countDown()
                }
            }.start()
        }
        assertTrue(latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(20, okCount.get())
    }

    @Test
    fun toggleEndpointSupportsToggleExplicitModesPresetAndEnforcesSecurity() {
        prefs.mode = "always"
        assertEquals(403, req("POST", "/api/toggle", "{}", tokenHeader = null).first)
        val (getCode, getHdrs, _) = reqFull("GET", "/api/toggle")
        assertEquals(405, getCode)
        assertEquals("POST", getHdrs["allow"])

        // Raw socket cross-site check
        val crossCode = java.net.Socket("127.0.0.1", web.boundPort).use { s ->
            s.soTimeout = 3000
            val out = s.getOutputStream()
            out.write(("POST /api/toggle HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Token: ${prefs.webToken}\r\nSec-Fetch-Site: cross-site\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}").toByteArray())
            out.flush()
            s.getInputStream().bufferedReader().readLine()?.split(" ")?.getOrNull(1)?.toIntOrNull() ?: -1
        }
        assertEquals(403, crossCode)

        // Empty body toggles always -> off -> always
        val offResp = JSONObject(req("POST", "/api/toggle", "").second)
        assertTrue(offResp.getBoolean("ok"))
        assertEquals("off", offResp.getString("mode"))
        assertEquals("always", offResp.getString("lastActiveMode"))
        val onResp = JSONObject(req("POST", "/api/toggle", "{}").second)
        assertEquals("always", onResp.getString("mode"))

        // Explicit action + preset
        val cinemaResp = JSONObject(req("POST", "/api/toggle", """{"action":"ambilight","preset":"cinema"}""").second)
        assertTrue(cinemaResp.getBoolean("ok"))
        assertEquals("ambilight", cinemaResp.getString("mode"))
        assertEquals("cinema", cinemaResp.getString("activePreset"))

        // Preset-only keeps current mode intact
        val keepResp = JSONObject(req("POST", "/api/toggle", """{"preset":"default"}""").second)
        assertTrue(keepResp.getBoolean("ok"))
        assertEquals("ambilight", keepResp.getString("mode"))
        assertEquals("default", keepResp.getString("activePreset"))

        // Unknown preset rejected without mutating mode
        val badPreset = JSONObject(req("POST", "/api/toggle", """{"action":"off","preset":"does_not_exist"}""").second)
        assertFalse(badPreset.getBoolean("ok"))
        assertEquals("ambilight", prefs.mode)
        assertEquals("default", prefs.activePreset)

        // Invalid action rejected
        val badAction = JSONObject(req("POST", "/api/toggle", """{"action":"explode"}""").second)
        assertFalse(badAction.getBoolean("ok"))
        assertEquals("ambilight", prefs.mode)
    }

    @Test
    fun liveEndpointReturnsSnapshotMarksWatchedAndEnforcesMethod() {
        val viz = LiveVisualizer(nanoClock = { 1_000_000_000L }, wallClockMs = { 99_000L })
        val liveWeb = WebConfig(
            ctx = null,
            prefs = prefs,
            port = 0,
            htmlProvider = { "<html>ok</html>".toByteArray(Charsets.UTF_8) },
            versionProvider = { "test" },
            nowMinutesProvider = { 12 * 60 },
            liveVisualizer = viz,
        )
        liveWeb.start()
        assertTrue(liveWeb.awaitStart(3000))
        try {
            fun lreq(method: String, path: String, token: String? = prefs.webToken): Triple<Int, Map<String, String>, String> {
                val c = URL("http://127.0.0.1:${liveWeb.boundPort}$path").openConnection() as HttpURLConnection
                c.requestMethod = method
                if (token != null) c.setRequestProperty("X-Token", token)
                val code = c.responseCode
                val hdrs = HashMap<String, String>()
                c.headerFields.forEach { (k, v) -> if (k != null && v.isNotEmpty()) hdrs[k.lowercase()] = v.first() }
                val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
                c.disconnect()
                return Triple(code, hdrs, text)
            }

            assertEquals(403, lreq("GET", "/api/live", token = null).first)
            val (postCode, postHdrs, _) = lreq("POST", "/api/live")
            assertEquals(405, postCode)
            assertEquals("GET", postHdrs["allow"])

            assertFalse(viz.isWatched(1_000_000_000L))
            val idle = JSONObject(lreq("GET", "/api/live").third)
            assertTrue(idle.getBoolean("ok"))
            assertFalse(idle.getBoolean("active"))
            assertTrue(viz.isWatched(1_000_000_000L))

            viz.update(
                cols = mapOf(("top" to 0) to floatArrayOf(1f, 0f, 0.5f)),
                channelPositions = mapOf(7 to LiveVisualizer.ChannelPos(0.5f, 0.8f, -0.2f)),
                channels = mapOf(7 to floatArrayOf(0f, 1f, 0f)),
                channelNames = mapOf(7 to "Play gauche"),
            )
            SyncService.status.set(SyncService.Status.SYNCING)
            val active = JSONObject(lreq("GET", "/api/live").third)
            assertTrue(active.getBoolean("active"))
            assertEquals(1, active.getJSONArray("channels").length())
            val ch0 = active.getJSONArray("channels").getJSONObject(0)
            assertEquals("Play gauche", ch0.getString("name"))
            assertEquals(0.8, ch0.getDouble("y"), 1e-4)
        } finally {
            SyncService.status.set(SyncService.Status.IDLE)
            liveWeb.stop()
        }
    }

    @Test
    fun identifyEndpointPreservesVerbatimNameAndValidatesInputs() {
        val seenNames = java.util.Collections.synchronizedList(ArrayList<String>())
        val viz = LiveVisualizer()
        val idWeb = WebConfig(
            ctx = null,
            prefs = prefs,
            port = 0,
            htmlProvider = { "<html>ok</html>".toByteArray(Charsets.UTF_8) },
            versionProvider = { "test" },
            nowMinutesProvider = { 12 * 60 },
            liveVisualizer = viz,
            identifyHandler = { name -> seenNames.add(name); "rest" },
        )
        idWeb.start()
        assertTrue(idWeb.awaitStart(3000))
        try {
            fun ireq(method: String, body: String? = null, token: String? = prefs.webToken): Triple<Int, Map<String, String>, String> {
                val c = URL("http://127.0.0.1:${idWeb.boundPort}/api/lights/identify").openConnection() as HttpURLConnection
                c.requestMethod = method
                if (token != null) c.setRequestProperty("X-Token", token)
                if (body != null) {
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val code = c.responseCode
                val hdrs = HashMap<String, String>()
                c.headerFields.forEach { (k, v) -> if (k != null && v.isNotEmpty()) hdrs[k.lowercase()] = v.first() }
                val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
                c.disconnect()
                return Triple(code, hdrs, text)
            }

            assertEquals(403, ireq("POST", """{"name":"A"}""", token = null).first)
            val (getCode, getHdrs, _) = ireq("GET")
            assertEquals(405, getCode)
            assertEquals("POST", getHdrs["allow"])

            for (badBody in listOf("{}", """{"name":""}""", """{"name":"   "}""", """{"name":"${"a".repeat(129)}"}""")) {
                assertFalse("expected reject for $badBody", JSONObject(ireq("POST", badBody).third).getBoolean("ok"))
            }

            val okJson = JSONObject(ireq("POST", """{"name":"Mur TV amp droite "}""").third)
            assertTrue(okJson.getBoolean("ok"))
            assertEquals("rest", okJson.getString("method"))
            assertEquals("Mur TV amp droite ", okJson.getString("light"))
            assertEquals(listOf("Mur TV amp droite "), seenNames)
        } finally {
            idWeb.stop()
        }

        // Default stream fallback when SyncService is SYNCING
        val prevStatus = SyncService.status.get()
        SyncService.status.set(SyncService.Status.SYNCING)
        try {
            val streamResp = JSONObject(req("POST", "/api/lights/identify", """{"name":"Bandeau TV"}""").second)
            assertTrue(streamResp.getBoolean("ok"))
            assertEquals("stream", streamResp.getString("method"))
            assertEquals("Bandeau TV", SyncService.liveVisualizer.currentIdentifying())
        } finally {
            SyncService.liveVisualizer.clear()
            SyncService.status.set(prevStatus)
        }
    }

    @Test
    fun lotBEndpointsRejectHostilePayloadsCrossSiteAndHandleConcurrency() {
        prefs.mode = "ambilight"

        // /api/toggle hostile types & empty preset
        for (bad in listOf(
            """{"action":123}""",
            """{"action":[]}""",
            """{"action":{}}""",
            """{"mode":42}""",
            """{"preset":99}""",
            """{"preset":""}""",
        )) {
            val resp = JSONObject(req("POST", "/api/toggle", bad).second)
            assertFalse("expected rejection for $bad", resp.getBoolean("ok"))
            assertEquals("ambilight", prefs.mode)
        }

        // Whitespace-padded action/mode normalized cleanly
        assertEquals("off", JSONObject(req("POST", "/api/toggle", """{"action":"  OFF  "}""").second).getString("mode"))
        assertEquals("ambilight", JSONObject(req("POST", "/api/toggle", """{"action":"  On  "}""").second).getString("mode"))

        // Oversized body on /api/toggle -> 413
        val bigCode = java.net.Socket("127.0.0.1", web.boundPort).use { s ->
            s.soTimeout = 3000
            val out = s.getOutputStream()
            out.write(("POST /api/toggle HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Token: ${prefs.webToken}\r\nContent-Length: 70000\r\nConnection: close\r\n\r\n").toByteArray())
            out.flush()
            s.getInputStream().bufferedReader().readLine()?.split(" ")?.getOrNull(1)?.toIntOrNull() ?: -1
        }
        assertEquals(413, bigCode)

        // /api/live security headers + cross-site block
        val (liveCode, liveHdrs, _) = reqFull("GET", "/api/live")
        assertEquals(200, liveCode)
        assertEquals("nosniff", liveHdrs["x-content-type-options"])
        assertEquals("no-store", liveHdrs["cache-control"])
        assertTrue(liveHdrs["vary"]?.contains("Sec-Fetch-Site") == true)
        assertEquals("default-src 'none'; frame-ancestors 'none'", liveHdrs["content-security-policy"])

        fun rawCrossSite(method: String, path: String, body: String = ""): Int =
            java.net.Socket("127.0.0.1", web.boundPort).use { s ->
                s.soTimeout = 3000
                val bytes = body.toByteArray(Charsets.UTF_8)
                val out = s.getOutputStream()
                val reqStr = buildString {
                    append("$method $path HTTP/1.1\r\n")
                    append("Host: 127.0.0.1\r\n")
                    append("X-Token: ${prefs.webToken}\r\n")
                    append("Sec-Fetch-Site: cross-site\r\n")
                    if (method == "POST") append("Content-Length: ${bytes.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(reqStr.toByteArray(Charsets.UTF_8))
                if (method == "POST" && bytes.isNotEmpty()) out.write(bytes)
                out.flush()
                s.getInputStream().bufferedReader().readLine()?.split(" ")?.getOrNull(1)?.toIntOrNull() ?: -1
            }

        assertEquals(403, rawCrossSite("GET", "/api/live"))
        assertEquals(403, rawCrossSite("POST", "/api/lights/identify", """{"name":"A"}"""))

        // /api/lights/identify rejects non-string names and fails cleanly when Hue not paired
        for (bad in listOf("""{"name":123}""", """{"name":true}""", """{"name":{}}""", """{"name":null}""")) {
            assertFalse("expected reject for $bad", JSONObject(req("POST", "/api/lights/identify", bad).second).getBoolean("ok"))
        }
        prefs.resetHuePairing()
        val unpaired = JSONObject(req("POST", "/api/lights/identify", """{"name":"Salon"}""").second)
        assertFalse(unpaired.getBoolean("ok"))
        assertEquals("hue not ready", unpaired.getString("error"))

        // Concurrent burst across /api/toggle, /api/live, and /api/state
        val latch = java.util.concurrent.CountDownLatch(15)
        val okCount = java.util.concurrent.atomic.AtomicInteger(0)
        repeat(15) { idx ->
            Thread {
                try {
                    val (c, b) = when (idx % 3) {
                        0 -> req("POST", "/api/toggle", "{}")
                        1 -> req("GET", "/api/live")
                        else -> req("GET", "/api/state")
                    }
                    if (c == 200 && JSONObject(b).getBoolean("ok")) okCount.incrementAndGet()
                } finally {
                    latch.countDown()
                }
            }.start()
        }
        assertTrue(latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(15, okCount.get())
    }

    @Test
    fun liveEndpointReflectsMovedAndAddedBulbsAcrossPollsAndServes25dHtmlWithCsp() {
        val indexFile = listOf(
            java.io.File("src/main/assets/web/index.html"),
            java.io.File("android/app/src/main/assets/web/index.html"),
        ).first { it.exists() }
        val realHtml = indexFile.readBytes()
        val viz = LiveVisualizer(nanoClock = { 1_000_000_000L }, wallClockMs = { 50_000L })
        val liveWeb = WebConfig(
            ctx = null,
            prefs = prefs,
            port = 0,
            htmlProvider = { realHtml },
            versionProvider = { "0.5.2-test" },
            nowMinutesProvider = { 12 * 60 },
            liveVisualizer = viz,
        )
        liveWeb.start()
        assertTrue(liveWeb.awaitStart(3000))
        try {
            fun lreq(method: String, path: String, token: String? = prefs.webToken): Triple<Int, Map<String, String>, String> {
                val c = URL("http://127.0.0.1:${liveWeb.boundPort}$path").openConnection() as HttpURLConnection
                c.requestMethod = method
                if (token != null) c.setRequestProperty("X-Token", token)
                val code = c.responseCode
                val hdrs = HashMap<String, String>()
                c.headerFields.forEach { (k, v) -> if (k != null && v.isNotEmpty()) hdrs[k.lowercase()] = v.first() }
                val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
                c.disconnect()
                return Triple(code, hdrs, text)
            }

            // GET / serves real index.html with 4-view Salon 2.5D, 2-layer cached SVG, 4-tab Ambilight navigation & Trusted Types SHA-256 CSP
            val (htmlCode, htmlHdrs, htmlBody) = lreq("GET", "/", token = null)
            assertEquals(200, htmlCode)
            assertTrue("Expected Pièce 2.5D in index.html", htmlBody.contains("Pièce 2.5D"))
            assertTrue("Expected Angle 3/4 in index.html", htmlBody.contains("Angle 3/4") && htmlBody.contains("threeq"))
            for (layerId in listOf("lv-room", "lv-wash", "lv-furn", "lv-lamps")) {
                assertTrue("Expected 2-layer SVG group $layerId in index.html", htmlBody.contains("""id: "$layerId""""))
            }
            assertTrue("Expected live-pills in index.html", htmlBody.contains("live-pills"))
            assertTrue("Expected fixed bottom tabbar in index.html", htmlBody.contains("""id="tabbar"""") && htmlBody.contains("""role="tablist""""))
            for (panel in listOf("home", "colors", "lights", "system")) {
                assertTrue("Expected tab panel $panel in index.html", htmlBody.contains(""""data-panel": "$panel""""))
            }
            assertTrue("Expected Ambilight aura backdrop in index.html", htmlBody.contains("ambi-aura") && htmlBody.contains("--ambi-grad"))
            assertTrue("Expected Colors tab info tooltips in index.html", htmlBody.contains("info-btn") && htmlBody.contains("tip-box") && htmlBody.contains("infoBtnNode"))
            assertTrue("Expected rear fixture left-right alignment in index.html", htmlBody.contains(""""Mur canapé Amp Droite": { x: LIVE_REAR_XS[0]""") && htmlBody.contains(""""Mur canapé Amp Gauche": { x: LIVE_REAR_XS[3]"""))
            assertEquals("Expected strictly 1 <script> tag", 1, Regex("<script\\b", RegexOption.IGNORE_CASE).findAll(htmlBody).count())
            assertEquals("Expected strictly 1 </script> tag", 1, Regex("</script>", RegexOption.IGNORE_CASE).findAll(htmlBody).count())
            assertFalse("Unexpected inline on*= handler in index.html", Regex("""\son[a-z]+\s*=""", RegexOption.IGNORE_CASE).containsMatchIn(htmlBody))
            assertFalse(
                "Unexpected DOM XSS sink in index.html",
                Regex("""\b(innerHTML|outerHTML|insertAdjacentHTML|DOMParser|createContextualFragment)\b|document\.write\s*\(|\beval\s*\(|new\s+Function\s*\(|set(Timeout|Interval)\s*\(\s*["'`]""").containsMatchIn(htmlBody),
            )
            assertFalse("Unexpected Apple reference in index.html", Regex("""\b(apple|ios|siri|homekit|macos|homebrew|sfmono|-apple-system)\b""", RegexOption.IGNORE_CASE).containsMatchIn(htmlBody))
            val csp = htmlHdrs["content-security-policy"] ?: ""
            assertTrue("Expected sha256 CSP header, got: $csp", csp.contains("'sha256-"))
            assertTrue("Expected style-src unsafe-inline for pill swatches, got: $csp", csp.contains("style-src 'unsafe-inline'"))
            assertTrue("Expected Trusted Types enforcement in CSP, got: $csp", csp.contains("require-trusted-types-for 'script'"))

            // Initial snapshot: single bulb on right wall
            val names1 = mapOf(7 to "Mur TV amp droite ")
            viz.update(
                cols = mapOf(("top" to 0) to floatArrayOf(1f, 0.5f, 0f)),
                channelPositions = mapOf(7 to LiveVisualizer.ChannelPos(0.5f, 0.8f, -0.2f)),
                channels = mapOf(7 to floatArrayOf(1f, 0.5f, 0f)),
                channelNames = names1,
            )
            SyncService.status.set(SyncService.Status.SYNCING)
            val j1 = JSONObject(lreq("GET", "/api/live").third)
            assertEquals(1, j1.getJSONArray("channels").length())
            assertEquals(0.5, j1.getJSONArray("channels").getJSONObject(0).getDouble("x"), 1e-4)

            // Move bulb 7 across room + add 3-segment gradient strip
            val names2 = mapOf(
                7 to "Mur TV amp droite ",
                10 to "Bandeau TV",
                11 to "Bandeau TV",
                12 to "Bandeau TV",
            )
            viz.update(
                cols = mapOf(("top" to 0) to floatArrayOf(0f, 0.5f, 1f)),
                channelPositions = mapOf(
                    7 to LiveVisualizer.ChannelPos(-0.9f, -0.6f, 0.7f),
                    10 to LiveVisualizer.ChannelPos(-0.5f, 0.95f, -0.6f),
                    11 to LiveVisualizer.ChannelPos(0.0f, 0.95f, -0.6f),
                    12 to LiveVisualizer.ChannelPos(0.5f, 0.95f, -0.6f),
                ),
                channels = mapOf(
                    7 to floatArrayOf(0f, 0.5f, 1f),
                    10 to floatArrayOf(1f, 0f, 0f),
                    11 to floatArrayOf(0f, 1f, 0f),
                    12 to floatArrayOf(0f, 0f, 1f),
                ),
                channelNames = names2,
            )
            val j2 = JSONObject(lreq("GET", "/api/live").third)
            val chs2 = j2.getJSONArray("channels")
            assertEquals(4, chs2.length())
            val moved = chs2.getJSONObject(0)
            assertEquals("Mur TV amp droite ", moved.getString("name"))
            assertEquals(-0.9, moved.getDouble("x"), 1e-4)
            assertEquals(-0.6, moved.getDouble("y"), 1e-4)
            assertEquals(0.7, moved.getDouble("z"), 1e-4)
        } finally {
            SyncService.status.set(SyncService.Status.IDLE)
            liveWeb.stop()
        }
    }

    @Test
    fun dnsRebindingHostOriginSameSiteStaticMethodsAndLoopbackSsrfAreBlocked() {
        fun rawStatus(requestText: String, port: Int = web.boundPort): Int =
            java.net.Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 3000
                s.getOutputStream().apply {
                    write(requestText.toByteArray(Charsets.UTF_8))
                    flush()
                }
                s.getInputStream().bufferedReader().readLine()?.split(" ")?.getOrNull(1)?.toIntOrNull() ?: -1
            }

        // DNS Rebinding Host header rejected on BOTH static routes and API routes
        assertEquals(421, rawStatus("GET / HTTP/1.1\r\nHost: rebind.attacker.tld:${web.boundPort}\r\nConnection: close\r\n\r\n"))
        assertEquals(421, rawStatus("GET /manifest.webmanifest HTTP/1.1\r\nHost: evil.example\r\nConnection: close\r\n\r\n"))
        assertEquals(421, rawStatus("GET /api/state HTTP/1.1\r\nHost: rebind.attacker.tld:${web.boundPort}\r\nX-Token: ${prefs.webToken}\r\nConnection: close\r\n\r\n"))
        // Missing Host header rejected
        assertEquals(421, rawStatus("GET / HTTP/1.1\r\nConnection: close\r\n\r\n"))
        // Wrong port in Host header rejected
        assertEquals(421, rawStatus("GET / HTTP/1.1\r\nHost: 127.0.0.1:12345\r\nConnection: close\r\n\r\n"))
        // Valid localhost & local IP Host headers succeed
        assertEquals(200, rawStatus("GET / HTTP/1.1\r\nHost: localhost:${web.boundPort}\r\nConnection: close\r\n\r\n"))
        assertEquals(200, rawStatus("GET /api/state HTTP/1.1\r\nHost: 127.0.0.1:${web.boundPort}\r\nX-Token: ${prefs.webToken}\r\nConnection: close\r\n\r\n"))

        // Non-GET/HEAD rejected on static routes
        assertEquals(405, rawStatus("POST / HTTP/1.1\r\nHost: 127.0.0.1:${web.boundPort}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"))
        assertEquals(200, rawStatus("HEAD /manifest.webmanifest HTTP/1.1\r\nHost: 127.0.0.1:${web.boundPort}\r\nConnection: close\r\n\r\n"))

        // Fetch Metadata blocks same-site as well as cross-site, while allowing same-origin and none
        assertEquals(403, rawStatus("GET /api/state HTTP/1.1\r\nHost: 127.0.0.1:${web.boundPort}\r\nX-Token: ${prefs.webToken}\r\nSec-Fetch-Site: same-site\r\nConnection: close\r\n\r\n"))
        assertEquals(200, rawStatus("GET /api/state HTTP/1.1\r\nHost: 127.0.0.1:${web.boundPort}\r\nX-Token: ${prefs.webToken}\r\nSec-Fetch-Site: none\r\nConnection: close\r\n\r\n"))

        // Origin header validation blocks external and null origins, allows exact match
        assertEquals(403, rawStatus("GET /api/state HTTP/1.1\r\nHost: 127.0.0.1:${web.boundPort}\r\nX-Token: ${prefs.webToken}\r\nOrigin: https://evil.example\r\nConnection: close\r\n\r\n"))
        assertEquals(403, rawStatus("GET /api/state HTTP/1.1\r\nHost: 127.0.0.1:${web.boundPort}\r\nX-Token: ${prefs.webToken}\r\nOrigin: null\r\nConnection: close\r\n\r\n"))
        assertEquals(403, rawStatus("GET /api/state HTTP/1.1\r\nHost: 127.0.0.1:${web.boundPort}\r\nX-Token: ${prefs.webToken}\r\nOrigin: http://127.0.0.1:9999\r\nConnection: close\r\n\r\n"))
        assertEquals(200, rawStatus("GET /api/state HTTP/1.1\r\nHost: 127.0.0.1:${web.boundPort}\r\nX-Token: ${prefs.webToken}\r\nOrigin: http://127.0.0.1:${web.boundPort}\r\nConnection: close\r\n\r\n"))

        // Loopback & cloud metadata SSRF blocked on /api/hue/pair
        for (badBridgeIp in listOf("127.0.0.1", "::1", "169.254.169.254")) {
            val (code, body) = req("POST", "/api/hue/pair", """{"ip":"$badBridgeIp"}""")
            assertEquals(200, code)
            assertFalse("expected loopback/metadata rejection for $badBridgeIp", JSONObject(body).getBoolean("ok"))
        }

        // QR setup URL uses #t= fragment instead of ?t=
        val setup = WebConfig.setupUrl(prefs)
        if (setup != null) {
            assertTrue("expected #t= fragment in setupUrl, got: $setup", setup.contains("/#t=${prefs.webToken}"))
            assertFalse("setupUrl must not put token in query string", setup.contains("?t="))
        }
    }

    @Test
    fun slowlorisTimeoutPerIpCapAndAuthRateLimitAreEnforced() {
        var nowMs = 1_700_000_000_000L
        val hardened = WebConfig(
            ctx = null,
            prefs = prefs,
            port = 0,
            htmlProvider = { "<html>ok</html>".toByteArray(Charsets.UTF_8) },
            versionProvider = { "test" },
            nowMinutesProvider = { 12 * 60 },
            maxConcurrentPerIp = 2,
            requestDeadlineMs = 300L,
            rateLimitClockMs = { nowMs },
            authFailureLimitPerMin = 3,
        )
        hardened.start()
        assertTrue(hardened.awaitStart(3000))
        try {
            fun rawReq(raw: String, timeoutMs: Int = 3000): Pair<Int, String> =
                java.net.Socket("127.0.0.1", hardened.boundPort).use { s ->
                    s.soTimeout = timeoutMs
                    if (raw.isNotEmpty()) {
                        s.getOutputStream().apply {
                            write(raw.toByteArray(Charsets.UTF_8))
                            flush()
                        }
                    }
                    // On Windows, immediate 429 socket close before draining unread request bytes can emit TCP RST after the full response.
                    val buf = java.io.ByteArrayOutputStream()
                    val tmp = ByteArray(1024)
                    val ins = s.getInputStream()
                    try {
                        while (true) {
                            val n = ins.read(tmp)
                            if (n < 0) break
                            buf.write(tmp, 0, n)
                        }
                    } catch (e: java.net.SocketException) {
                        if (buf.size() == 0) throw e
                    }
                    val resp = buf.toString("UTF-8")
                    val code = resp.lineSequence().firstOrNull()?.split(" ")?.getOrNull(1)?.toIntOrNull() ?: -1
                    code to resp
                }

            // 1. Slowloris partial header times out with 408 Request Timeout within deadline
            val (slowCode, _) = rawReq("GET /api/state HTTP/1.1\r\nHost: 127.0.0.1:${hardened.boundPort}\r\n")
            assertEquals("expected 408 timeout for slowloris partial header", 408, slowCode)

            // 2. Per-IP concurrent socket cap (maxConcurrentPerIp = 2): 3rd simultaneous socket rejected with 429
            val s1 = java.net.Socket("127.0.0.1", hardened.boundPort)
            val s2 = java.net.Socket("127.0.0.1", hardened.boundPort)
            try {
                // Give accept loop a brief moment to acquire the 2 slots; 3rd socket is rejected immediately on accept
                Thread.sleep(60)
                val (capCode, capResp) = rawReq("")
                assertEquals("expected 429 on 3rd concurrent socket from same IP", 429, capCode)
                assertTrue("expected Retry-After header", capResp.contains("Retry-After:"))
            } finally {
                runCatching { s1.close() }
                runCatching { s2.close() }
            }
            // Wait briefly for slow sockets' slots to release
            Thread.sleep(400)

            // 3. Auth failure rate limiting: 3 bad tokens -> 403, 4th call blocked with 429 until window expires
            val badReq = "GET /api/state HTTP/1.1\r\nHost: 127.0.0.1:${hardened.boundPort}\r\nX-Token: wrong\r\nConnection: close\r\n\r\n"
            val goodReq = "GET /api/state HTTP/1.1\r\nHost: 127.0.0.1:${hardened.boundPort}\r\nX-Token: ${prefs.webToken}\r\nConnection: close\r\n\r\n"
            repeat(3) {
                assertEquals(403, rawReq(badReq).first)
            }
            val (blockedCode, blockedResp) = rawReq(goodReq)
            assertEquals("expected 429 after 3 auth failures", 429, blockedCode)
            assertTrue(blockedResp.contains("Retry-After: 60"))

            // Advancing clock past 60s window restores access
            nowMs += 61_000L
            assertEquals(200, rawReq(goodReq).first)
        } finally {
            hardened.stop()
        }
    }

    @Test
    fun htmlEndpointSupportsEtag304AndGzipCompression() {
        // 1. Plain GET / returns ETag and uncompressed HTML
        val c1 = URL("http://127.0.0.1:${web.boundPort}/").openConnection() as HttpURLConnection
        c1.setRequestProperty("Accept-Encoding", "identity")
        assertEquals(200, c1.responseCode)
        val etag = c1.getHeaderField("ETag")
        assertTrue("expected quoted ETag header, got: $etag", etag != null && etag.startsWith("\"") && etag.endsWith("\""))
        val plainBody = c1.inputStream.bufferedReader().use { it.readText() }
        c1.disconnect()

        // 2. Conditional GET with matching If-None-Match returns 304 with empty body
        val c304 = URL("http://127.0.0.1:${web.boundPort}/").openConnection() as HttpURLConnection
        c304.setRequestProperty("If-None-Match", etag)
        assertEquals(304, c304.responseCode)
        assertEquals(etag, c304.getHeaderField("ETag"))
        val empty304 = runCatching { c304.inputStream.readBytes() }.getOrDefault(ByteArray(0))
        assertEquals(0, empty304.size)
        c304.disconnect()

        // 3. GET with Accept-Encoding: gzip returns gzipped payload matching plainBody
        val cGz = URL("http://127.0.0.1:${web.boundPort}/").openConnection() as HttpURLConnection
        cGz.setRequestProperty("Accept-Encoding", "gzip")
        assertEquals(200, cGz.responseCode)
        assertEquals("gzip", cGz.getHeaderField("Content-Encoding"))
        val unzipped = java.util.zip.GZIPInputStream(cGz.inputStream).bufferedReader(Charsets.UTF_8).use { it.readText() }
        assertEquals(plainBody, unzipped)
        cGz.disconnect()
    }

    @Test
    fun intermissionApiSettingsStateLiveDiagnosticsAndExportRoundTrip() {
        SyncService.status.set(SyncService.Status.SYNCING)
        SyncService.intermissionActive.set(false)
        try {
            // Defaults in /api/state
            val s0 = JSONObject(req("GET", "/api/state").second)
            assertFalse(s0.getBoolean("intermissionEnabled"))
            assertEquals(IntermissionConfig.DEFAULT_DELAY_SEC, s0.getInt("intermissionDelaySec"))
            assertEquals(IntermissionConfig.DEFAULT_BRIGHTNESS.toDouble(), s0.getDouble("intermissionBrightness"), 1e-4)
            assertEquals("rear", s0.getString("intermissionZone"))
            assertFalse(s0.getBoolean("intermissionActive"))

            // Enable + tune via /api/settings (including clamping & invalid zone rejection)
            val r1 = JSONObject(
                req(
                    "POST",
                    "/api/settings",
                    """{"intermissionEnabled":true,"intermissionDelaySec":12,"intermissionBrightness":0.45,"intermissionZone":"all"}""",
                ).second
            )
            assertTrue(r1.getBoolean("ok"))
            assertTrue(prefs.intermissionEnabled)
            assertEquals(12, prefs.intermissionDelaySec)
            assertEquals(0.45f, prefs.intermissionBrightness, 1e-4f)
            assertEquals("all", prefs.intermissionZone)

            // Out-of-bounds clamping & unknown zone ignored
            assertTrue(
                JSONObject(
                    req(
                        "POST",
                        "/api/settings",
                        """{"intermissionDelaySec":1,"intermissionBrightness":9.0,"intermissionZone":"invalid"}""",
                    ).second
                ).getBoolean("ok")
            )
            assertEquals(IntermissionConfig.MIN_DELAY_SEC, prefs.intermissionDelaySec)
            assertEquals(IntermissionConfig.MAX_BRIGHTNESS, prefs.intermissionBrightness, 1e-4f)
            assertEquals("all", prefs.intermissionZone)

            // Live + diagnostics + state reflect active intermission while SYNCING
            SyncService.intermissionActive.set(true)
            val s1 = JSONObject(req("GET", "/api/state").second)
            assertTrue(s1.getBoolean("intermissionActive"))
            val live = JSONObject(req("GET", "/api/live").second)
            assertTrue(live.getBoolean("intermissionActive"))
            val diagResp = JSONObject(req("GET", "/api/diagnostics").second)
            assertTrue(diagResp.getBoolean("intermissionEnabled"))
            assertTrue(diagResp.getBoolean("intermissionActive"))

            // Pause toggle via /api/settings turns feature off cleanly
            assertTrue(JSONObject(req("POST", "/api/settings", """{"intermissionEnabled":false}""").second).getBoolean("ok"))
            assertFalse(prefs.intermissionEnabled)

            // Export / import JSON includes intermission block
            val exported = JSONObject(req("GET", "/api/config/export").second).getJSONObject("config")
            assertEquals(IntermissionConfig.MIN_DELAY_SEC, exported.getJSONObject("intermission").getInt("delaySec"))
            exported.getJSONObject("intermission").put("enabled", true).put("delaySec", 9).put("zone", "rear")
            val imp = JSONObject(req("POST", "/api/config/import", JSONObject().put("config", exported).toString()).second)
            assertTrue(imp.getBoolean("ok"))
            assertTrue(prefs.intermissionEnabled)
            assertEquals(9, prefs.intermissionDelaySec)
            assertEquals("rear", prefs.intermissionZone)
        } finally {
            SyncService.intermissionActive.set(false)
            SyncService.status.set(SyncService.Status.IDLE)
        }
    }
}
