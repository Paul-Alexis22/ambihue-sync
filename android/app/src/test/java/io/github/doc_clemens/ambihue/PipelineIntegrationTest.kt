package io.github.doc_clemens.ambihue

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

class PipelineIntegrationTest {
    private val eps = 1e-4f
    private val trailingLight = "Mur TV amp droite "
    private val topo65 = JSONObject().put("left", 3).put("top", 8).put("right", 3).put("bottom", 9)
    private val names = mapOf(
        0 to trailingLight,
        1 to "Mur TV amp Gauche",
        2 to "Mur gauche Amp Gauche",
        3 to "Mur G Amp Droite",
    )
    private val channels = JSONArray()
        .put(JSONObject().put("channel_id", 0).put("position", JSONObject().put("x", 0.6).put("z", 0.0)))
        .put(JSONObject().put("channel_id", 1).put("position", JSONObject().put("x", -0.6).put("z", 0.0)))
        .put(JSONObject().put("channel_id", 2).put("position", JSONObject().put("x", -1.0).put("z", -0.5)))
        .put(JSONObject().put("channel_id", 3).put("position", JSONObject().put("x", -1.0).put("z", 0.5)))

    @Test
    fun baselinePipelineWithDefaultsHasZeroSideEffect() {
        val prefs = Prefs(InMemorySharedPreferences()).apply {
            brightness = 1.35f
            whiteBrightness = 0.30f
            saturation = 1.35f
            gamma = 1.6f
            smoothingMs = 0
            minBrightness = 0f
            nightEnabled = false
        }
        val mapper = Mapper(topo65, channels, names, prefs.lights, tvWidthCm = 144, spread = prefs.spread)
        val smoother = Smoother { 0L }
        val zones = mapOf(
            ("top" to 0) to floatArrayOf(1f, 0f, 0f),
            ("right" to 2) to floatArrayOf(0f, 0f, 1f),
        )
        val mapped = mapper.map(zones)
        val (nBri, nWhite) = NightSchedule.effectiveMultipliers(23 * 60, prefs.nightConfig)
        val direct = smoother.step(mapped, 0, prefs.brightness, prefs.saturation, prefs.sceneCut, prefs.gamma, prefs.whiteBrightness)
        val wired = LightControl.applyToChannels(
            smoother.step(mapped, 0, prefs.brightness * nBri, prefs.saturation, prefs.sceneCut, prefs.gamma, prefs.whiteBrightness * nWhite, prefs.minBrightness, prefs.minBrightnessWarm),
            names,
            prefs.lights,
        )
        assertEquals(1f, nBri, eps)
        assertEquals(1f, nWhite, eps)
        for (id in 0..3) {
            for (c in 0..2) {
                assertEquals(direct.getValue(id)[c], wired.getValue(id)[c], eps)
            }
        }
    }

    @Test
    fun disabledLightStaysStrictlyZeroEvenWithOledFloorAndNightMode() {
        val prefs = Prefs(InMemorySharedPreferences()).apply {
            minBrightness = 0.08f
            minBrightnessWarm = true
            nightEnabled = true
            nightStartMin = 22 * 60
            nightEndMin = 7 * 60
            nightBrightnessScale = 0.5f
            nightWhiteScale = 0.4f
            lights = LightControl.mergeLightPatch(null, trailingLight, enabled = false, gain = 1.0f)
                .let { LightControl.mergeLightPatch(it, "Mur gauche Amp Gauche", enabled = true, gain = 0.5f) }
        }
        val mapper = Mapper(topo65, channels, names, prefs.lights, tvWidthCm = 144, spread = prefs.spread)
        val smoother = Smoother { 0L }
        val (nBri, nWhite) = NightSchedule.effectiveMultipliers(23 * 60, prefs.nightConfig)
        val raw = smoother.step(
            mapper.map(emptyMap()),
            0,
            prefs.brightness * nBri,
            prefs.saturation,
            prefs.sceneCut,
            prefs.gamma,
            prefs.whiteBrightness * nWhite,
            prefs.minBrightness,
            prefs.minBrightnessWarm,
        )
        val final = LightControl.applyToChannels(raw, names, prefs.lights)

        // Disabled bulb with trailing space must stay strictly (0, 0, 0)
        assertEquals(0f, final.getValue(0)[0], eps)
        assertEquals(0f, final.getValue(0)[1], eps)
        assertEquals(0f, final.getValue(0)[2], eps)

        // Enabled bulb with no gain override keeps warm OLED floor
        assertEquals(0.08f, final.getValue(1)[0], eps)
        assertEquals(0.08f * 0.72f, final.getValue(1)[1], eps)

        // Enabled bulb with 0.5 gain halves the post-floor output linearly
        assertEquals(0.04f, final.getValue(2)[0], eps)
        assertEquals(0.04f * 0.72f, final.getValue(2)[1], eps)
    }

    @Test
    fun nightModeAndPerLightGainComposePostGamma() {
        val prefs = Prefs(InMemorySharedPreferences()).apply {
            brightness = 1.0f
            whiteBrightness = 1.0f
            gamma = 2.0f
            saturation = 1.0f
            smoothingMs = 0
            nightEnabled = true
            nightStartMin = 22 * 60
            nightEndMin = 6 * 60
            nightBrightnessScale = 0.6f
            nightWhiteScale = 0.5f
            lights = LightControl.mergeLightPatch(null, trailingLight, enabled = true, gain = 0.5f)
        }
        val (nBri, nWhite) = NightSchedule.effectiveMultipliers(23 * 60, prefs.nightConfig)
        val s = Smoother { 0L }
        val pureBlue = mapOf(0 to floatArrayOf(0f, 0f, 0.5f))
        val out = LightControl.applyToChannels(
            s.step(pureBlue, 0, prefs.brightness * nBri, prefs.saturation, 0.35f, prefs.gamma, prefs.whiteBrightness * nWhite),
            names,
            prefs.lights,
        )
        // (0.5^2.0) * 0.6 (night) * 0.5 (gain) = 0.25 * 0.6 * 0.5 = 0.075
        assertEquals(0.075f, out.getValue(0)[2], eps)
    }

    @Test
    fun gradientDriverRespectsEnabledFlagAndDeduplicatesRequests() {
        val received = Collections.synchronizedList(ArrayList<String>())
        val server = ServerSocket(0)
        val port = server.localPort
        val t = thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                runCatching { handlePut(sock, received) }
                runCatching { sock.close() }
            }
        }
        try {
            val hue = Hue("127.0.0.1", "test-key", port = port, scheme = "http")
            val driver = GradientDriver(hue, "strip-1")
            val pts = List(5) { floatArrayOf(1f, 0f, 0f) }

            assertFalse(driver.send(emptyList(), enabled = true))
            assertEquals(0, received.size)

            assertTrue(driver.send(pts, durationMs = 200, enabled = true))
            assertEquals(1, received.size)
            assertTrue(JSONObject(received[0]).getJSONObject("on").getBoolean("on"))

            // Identical frame is skipped
            assertFalse(driver.send(pts, durationMs = 200, enabled = true))
            assertEquals(1, received.size)

            // Disabling sends {"on":{"on":false}} once and deduplicates repeats
            assertTrue(driver.send(pts, durationMs = 200, enabled = false))
            assertEquals(2, received.size)
            assertFalse(JSONObject(received[1]).getJSONObject("on").getBoolean("on"))

            assertFalse(driver.send(pts, durationMs = 200, enabled = false))
            assertEquals(2, received.size)

            // Re-enabling sends again
            assertTrue(driver.send(pts, durationMs = 200, enabled = true))
            assertEquals(3, received.size)
            assertTrue(JSONObject(received[2]).getJSONObject("on").getBoolean("on"))
        } finally {
            runCatching { server.close() }
            t.join(1000)
        }
    }

    @Test
    fun gradientDriverRetriesAfterHttp500AndSanitizesBadChannels() {
        val attempts = java.util.concurrent.atomic.AtomicInteger(0)
        val received = Collections.synchronizedList(ArrayList<String>())
        val server = ServerSocket(0)
        val port = server.localPort
        val t = thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    sock.soTimeout = 3000
                    val ins = BufferedInputStream(sock.getInputStream())
                    val headers = readHeaders(ins) ?: return@runCatching
                    val len = headers["content-length"]?.toIntOrNull() ?: 0
                    val buf = ByteArray(len)
                    var read = 0
                    while (read < len) { val n = ins.read(buf, read, len - read); if (n < 0) break; read += n }
                    received.add(String(buf, 0, read, Charsets.UTF_8))
                    val failFirst = attempts.incrementAndGet() == 1
                    val status = if (failFirst) "500 Internal Server Error" else "200 OK"
                    val resp = """{"data":[]}""".toByteArray()
                    sock.getOutputStream().apply {
                        write("HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${resp.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(resp); flush()
                    }
                }
                runCatching { sock.close() }
            }
        }
        try {
            val hue = Hue("127.0.0.1", "test-key", port = port, scheme = "http")
            val driver = GradientDriver(hue, "strip-2")
            val dirty = listOf(floatArrayOf(Float.NaN, 0.5f), floatArrayOf(1f, Float.POSITIVE_INFINITY, 0f))

            assertFalse("500 response must return false", driver.send(dirty, durationMs = 200, enabled = true))
            assertEquals(1, received.size)
            assertTrue("Identical frame must retry after 500", driver.send(dirty, durationMs = 200, enabled = true))
            assertEquals(2, received.size)
            assertFalse("Now cached after 200 OK", driver.send(dirty, durationMs = 200, enabled = true))
            assertEquals(2, received.size)
        } finally {
            runCatching { server.close() }
            t.join(1000)
        }
    }

    @Test
    fun lightControlPreParsedOverloadsMatchJsonOverloads() {
        val lights = LightControl.mergeLightPatch(null, trailingLight, enabled = false, gain = 1.0f)
            .let { LightControl.mergeLightPatch(it, "Mur gauche Amp Gauche", enabled = true, gain = 0.5f) }
        val overrides = LightControl.parse(lights)
        val channels = mapOf(
            0 to floatArrayOf(0.8f, 0.4f, 0.2f),
            1 to floatArrayOf(0.6f, 0.6f, 0.6f),
            2 to floatArrayOf(0.4f, 0.8f, 0.2f),
        )
        val byJson = LightControl.applyToChannels(channels, names, lights)
        val byMap = LightControl.applyToChannels(channels, names, overrides)
        for (id in 0..2) {
            for (c in 0..2) assertEquals(byJson.getValue(id)[c], byMap.getValue(id)[c], eps)
        }
        val pts = listOf(floatArrayOf(0.8f, 0.4f, 0.2f))
        val (eJ, pJ) = LightControl.applyToGradientLight("Mur gauche Amp Gauche", pts, lights)
        val (eM, pM) = LightControl.applyToGradientLight("Mur gauche Amp Gauche", pts, overrides)
        assertEquals(eJ, eM)
        for (c in 0..2) assertEquals(pJ[0][c], pM[0][c], eps)
    }

    @Test
    fun fullPipelineWithLiveVisualizerAndIdentifyHasZeroSideEffectWhenIdleAndPulsesTargetOnly() {
        var nowNs = 1_000_000_000L
        val viz = LiveVisualizer(nanoClock = { nowNs }, wallClockMs = { 55_000L })
        val areaBytes = "area-e2e".toByteArray(Charsets.US_ASCII)
        val pos = LiveVisualizer.extractChannelPositions(channels)
        val mapper4 = Mapper(topo65, channels, names, JSONObject(), tvWidthCm = 144, spread = 0.45f)
        val topo3 = JSONObject().put("left", 3).put("top", 8).put("right", 3).put("bottom", 0)
        val mapper3 = Mapper(topo3, channels, names, JSONObject(), tvWidthCm = 144, spread = 0.45f)
        val smoother = Smoother { nowNs }
        val overrides = LightControl.parse(JSONObject())
        val zones = mapOf(
            ("left" to 1) to floatArrayOf(0f, 1f, 0f),
            ("top" to 4) to floatArrayOf(0f, 0f, 1f),
            ("right" to 1) to floatArrayOf(1f, 0f, 0f),
            ("bottom" to 4) to floatArrayOf(0.5f, 0.5f, 0f),
        )

        // Idle fast path: exact same reference and byte-identical HueStream packet
        val mapped4 = mapper4.map(zones)
        val smoothed = smoother.step(mapped4, 0, 1.0f, 1.0f)
        val controlled = LightControl.applyToChannels(smoothed, names, overrides)
        val idleOut = viz.applyIdentifyOverlay(controlled, names, nowNs)
        assertTrue(idleOut === controlled)
        val (pktBase, lenBase) = HueStream.encodePacket(areaBytes, 7, controlled.toSortedMap())
        val (pktIdle, lenIdle) = HueStream.encodePacket(areaBytes, 7, idleOut.toSortedMap())
        assertEquals(lenBase, lenIdle)
        assertTrue(pktBase.copyOf(lenBase).contentEquals(pktIdle.copyOf(lenIdle)))

        // 3-sided topology also publishes cleanly when watched
        viz.markWatched()
        val out3 = LightControl.applyToChannels(smoother.step(mapper3.map(zones), 0, 1.0f, 1.0f), names, overrides)
        viz.update(zones, pos, out3, names, flipRight = false, flipBottom = false, nowNs = nowNs)
        assertTrue(viz.toJson("SYNCING").getBoolean("active"))

        // Trigger identify on verbatim trailing-space name
        viz.triggerIdentify(trailingLight, durationMs = 2_400L)
        val onOut = viz.applyIdentifyOverlay(controlled, names, nowNs)
        assertEquals(1f, onOut.getValue(0)[0], eps)
        assertEquals(1f, onOut.getValue(0)[1], eps)
        assertEquals(1f, onOut.getValue(0)[2], eps)
        assertTrue(onOut.getValue(1) === controlled.getValue(1))
        val (pktOn, lenOn) = HueStream.encodePacket(areaBytes, 8, onOut.toSortedMap())
        val ch0Offset = 16 + areaBytes.size
        assertEquals(lenBase, lenOn)
        assertEquals(0xFF.toByte(), pktOn[ch0Offset + 1])
        assertEquals(0xFF.toByte(), pktOn[ch0Offset + 2])
        assertEquals(0xFF.toByte(), pktOn[ch0Offset + 3])
        assertEquals(0xFF.toByte(), pktOn[ch0Offset + 4])
        assertEquals(0xFF.toByte(), pktOn[ch0Offset + 5])
        assertEquals(0xFF.toByte(), pktOn[ch0Offset + 6])
        viz.update(zones, pos, onOut, names, flipRight = false, flipBottom = false, nowNs = nowNs)
        val jOn = viz.toJson("SYNCING", nowNs)
        assertEquals(trailingLight, jOn.getString("identifying"))
        assertEquals(255, jOn.getJSONArray("channels").getJSONObject(0).getJSONArray("rgb").getInt(0))

        // Half-period later -> pulse OFF (0x0000) only for target channel
        nowNs += 450_000_000L
        val offOut = viz.applyIdentifyOverlay(controlled, names, nowNs)
        val (pktOff, _) = HueStream.encodePacket(areaBytes, 9, offOut.toSortedMap())
        for (bIdx in 1..6) assertEquals(0.toByte(), pktOff[ch0Offset + bIdx])
        viz.update(zones, pos, offOut, names, flipRight = false, flipBottom = false, nowNs = nowNs)
        val jOff = viz.toJson("SYNCING", nowNs)
        assertEquals(0, jOff.getJSONArray("channels").getJSONObject(0).getJSONArray("rgb").getInt(0))

        // Disabled gradient strip temporarily flashes during identify and restores disabled after expiry
        val gPts = listOf(floatArrayOf(0.2f, 0.3f, 0.4f), floatArrayOf(0.5f, 0.6f, 0.7f))
        val (gEnActive, gPtsActive) = viz.applyIdentifyToGradient(trailingLight, false, gPts, nowNs)
        assertTrue(gEnActive)
        assertEquals(0f, gPtsActive[0][0], eps)
        nowNs += 2_500_000_000L
        val (gEnAfter, gPtsAfter) = viz.applyIdentifyToGradient(trailingLight, false, gPts, nowNs)
        assertFalse(gEnAfter)
        assertTrue(gPtsAfter === gPts)
    }

    private fun handlePut(sock: Socket, out: MutableList<String>) {
        sock.soTimeout = 3000
        val ins = BufferedInputStream(sock.getInputStream())
        val headers = readHeaders(ins) ?: return
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        val buf = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = ins.read(buf, read, len - read)
            if (n < 0) break
            read += n
        }
        out.add(String(buf, 0, read, Charsets.UTF_8))
        val resp = """{"data":[]}""".toByteArray()
        sock.getOutputStream().apply {
            write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${resp.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(resp)
            flush()
        }
    }

    private fun readHeaders(ins: BufferedInputStream): Map<String, String>? {
        fun readLine(): String? {
            val b = ByteArrayOutputStream()
            while (true) {
                val c = ins.read()
                if (c < 0) return if (b.size() == 0) null else b.toString("UTF-8")
                if (c == '\n'.code) return b.toString("UTF-8").trimEnd('\r')
                b.write(c)
            }
        }
        readLine() ?: return null
        val h = HashMap<String, String>()
        while (true) {
            val l = readLine() ?: break
            if (l.isEmpty()) break
            if (':' in l) h[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':').trim()
        }
        return h
    }
}
