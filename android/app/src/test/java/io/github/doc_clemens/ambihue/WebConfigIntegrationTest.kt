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
    private var simMinutes = 21 * 60
    private val trailingLight = "Mur TV amp droite "

    @Before
    fun setUp() {
        SyncService.fps.set(0f)
        SyncService.knownLights.set(emptyList())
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
        )
        web.start()
        assertTrue("WebConfig did not start in time", web.awaitStart(3000))
    }

    @After
    fun tearDown() {
        web.stop()
        SyncService.fps.set(0f)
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
    fun authRejectsMissingAndInvalidTokenAndAcceptsHeaderOrQuery() {
        val (cHtml, html) = req("GET", "/", tokenHeader = null)
        assertEquals(200, cHtml)
        assertTrue(html.contains("<html>ok</html>"))

        assertEquals(403, req("GET", "/api/state", tokenHeader = null).first)
        assertEquals(403, req("GET", "/api/state", tokenHeader = "wrong-token").first)

        val (cHeader, bodyH) = req("GET", "/api/state", tokenHeader = prefs.webToken)
        assertEquals(200, cHeader)
        assertTrue(JSONObject(bodyH).getBoolean("ok"))

        val (cQuery, bodyQ) = req("GET", "/api/state?t=${prefs.webToken}", tokenHeader = null)
        assertEquals(200, cQuery)
        assertTrue(JSONObject(bodyQ).getBoolean("ok"))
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
}
