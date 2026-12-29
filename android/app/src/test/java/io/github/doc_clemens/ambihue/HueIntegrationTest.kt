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

class HueIntegrationTest {
    private data class RecordedReq(val method: String, val path: String, val connectionHeader: String?, val body: String)

    private fun startMockBridge(handler: (String, String) -> String): Pair<ServerSocket, MutableList<RecordedReq>> {
        val recorded = Collections.synchronizedList(ArrayList<RecordedReq>())
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    sock.soTimeout = 3000
                    val ins = BufferedInputStream(sock.getInputStream())
                    fun readLine(): String? {
                        val b = ByteArrayOutputStream()
                        while (true) {
                            val c = ins.read()
                            if (c < 0) return if (b.size() == 0) null else b.toString("UTF-8")
                            if (c == '\n'.code) return b.toString("UTF-8").trimEnd('\r')
                            b.write(c)
                        }
                    }
                    val reqLine = readLine() ?: return@runCatching
                    val parts = reqLine.split(" ")
                    val method = parts.getOrElse(0) { "GET" }
                    val path = parts.getOrElse(1) { "/" }
                    val headers = HashMap<String, String>()
                    while (true) {
                        val l = readLine() ?: break
                        if (l.isEmpty()) break
                        if (':' in l) headers[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':').trim()
                    }
                    val len = headers["content-length"]?.toIntOrNull() ?: 0
                    val buf = ByteArray(len)
                    var read = 0
                    while (read < len) {
                        val n = ins.read(buf, read, len - read)
                        if (n < 0) break
                        read += n
                    }
                    val body = String(buf, 0, read, Charsets.UTF_8)
                    recorded.add(RecordedReq(method, path, headers["connection"], body))
                    val resp = handler(method, path).toByteArray(Charsets.UTF_8)
                    sock.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${resp.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(resp)
                        flush()
                    }
                }
                runCatching { sock.close() }
            }
        }
        return server to recorded
    }

    @Test
    fun putWithCloseAndRestoreSendConnectionCloseHeader() {
        val (server, recorded) = startMockBridge { _, _ -> """{"data":[]}""" }
        try {
            val hue = Hue("127.0.0.1", "k", port = server.localPort, scheme = "http")
            hue.put("entertainment_configuration/a1", JSONObject().put("action", "start"), close = true)
            assertEquals("close", recorded.last().connectionHeader?.lowercase())

            // Active scene recall
            val sceneSnap = Hue.Snapshot(scenes = listOf("scene-1", "scene-2"), lights = emptyMap())
            hue.restore(sceneSnap, delayMs = 0)
            val sceneReqs = recorded.filter { it.path.contains("/scene/") }
            assertEquals(2, sceneReqs.size)
            assertTrue(sceneReqs.all { it.connectionHeader?.lowercase() == "close" })

            // Individual light ON/OFF restore
            val lightSnap = Hue.Snapshot(
                scenes = emptyList(),
                lights = linkedMapOf(
                    "light-off" to JSONObject().put("on", JSONObject().put("on", false)),
                    "light-on" to JSONObject().put("on", JSONObject().put("on", true)).put("dimming", JSONObject().put("brightness", 80.0)),
                ),
            )
            hue.restore(lightSnap, delayMs = 0)
            val offReq = recorded.first { it.path.endsWith("/light/light-off") }
            val onReq = recorded.first { it.path.endsWith("/light/light-on") }
            assertEquals("close", offReq.connectionHeader?.lowercase())
            assertEquals("close", onReq.connectionHeader?.lowercase())
            assertFalse(JSONObject(offReq.body).getJSONObject("on").getBoolean("on"))
            assertTrue(JSONObject(onReq.body).getJSONObject("on").getBoolean("on"))
        } finally {
            runCatching { server.close() }
        }
    }

    @Test
    fun channelNamesAndSnapshotHandleTrailingSpacesAndMalformedEntries() {
        val entData = JSONObject().put(
            "data", JSONArray()
                .put(JSONObject().put("id", "e0").put("owner", JSONObject().put("rid", "d0")))
                .put(JSONObject().put("id", "e-broken")) // missing owner
        ).toString()
        val devData = JSONObject().put(
            "data", JSONArray()
                .put(JSONObject().put("id", "d0").put("metadata", JSONObject().put("name", "Mur TV amp droite ")))
                .put(JSONObject().put("id", "d-no-meta"))
        ).toString()
        val lightData = JSONObject().put(
            "data", JSONArray()
                .put(
                    JSONObject()
                        .put("id", "l0")
                        .put("owner", JSONObject().put("rid", "d0"))
                        .put("on", JSONObject().put("on", true))
                        .put("dimming", JSONObject().put("brightness", 75.0))
                )
                .put(JSONObject().put("id", "l-broken").put("owner", JSONObject().put("rid", "d1"))) // missing "on"
        ).toString()
        val sceneData = JSONObject().put(
            "data", JSONArray()
                .put(
                    JSONObject()
                        .put("id", "sc1")
                        .put("status", JSONObject().put("active", "static"))
                        .put("actions", JSONArray().put(JSONObject().put("target", JSONObject().put("rid", "l0"))))
                )
                .put(JSONObject().put("id", "sc-broken"))
        ).toString()

        val (server, _) = startMockBridge { _, path ->
            when {
                path.endsWith("/entertainment") -> entData
                path.endsWith("/device") -> devData
                path.endsWith("/light") -> lightData
                path.endsWith("/scene") -> sceneData
                else -> """{"data":[]}"""
            }
        }
        try {
            val hue = Hue("127.0.0.1", "k", port = server.localPort, scheme = "http")
            val chs = JSONArray()
                .put(
                    JSONObject()
                        .put("channel_id", 0)
                        .put("members", JSONArray().put(JSONObject().put("service", JSONObject().put("rid", "e0"))))
                )
                .put(JSONObject().put("channel_id", 1).put("members", JSONArray()))
                .put(JSONObject()) // completely malformed
            val area = Hue.Area("area-1", "Coin télé", chs)

            val names = hue.channelNames(area)
            assertEquals(mapOf(0 to "Mur TV amp droite "), names)

            val snap = hue.snapshot(area)
            assertEquals(listOf("sc1"), snap.scenes)
            assertTrue(snap.lights.containsKey("l0"))
            assertFalse(snap.lights.containsKey("l-broken"))
        } finally {
            runCatching { server.close() }
        }
    }

    @Test
    fun netIsLocalIpLiteralAllowsPrivateRangesAndRejectsPublicOrMalformed() {
        for (ok in listOf("127.0.0.1", "192.168.1.187", "10.0.0.5", "172.16.0.1", "::1", "fe80::1%wlan0", "[fd12:3456::1]")) {
            assertTrue("expected local: $ok", Net.isLocalIpLiteral(ok))
        }
        for (bad in listOf(null, "", "8.8.8.8", "1.1.1.1", "0.0.0.0", "224.0.0.1", "999.1.1.1", "example.com", "192.168.1.1%bad/zone", "2001:db8::1")) {
            assertFalse("expected rejected: $bad", Net.isLocalIpLiteral(bad))
        }

        // External LAN helper rejects loopback & cloud metadata in addition to public IPs
        for (okLan in listOf("192.168.1.187", "10.0.0.5", "172.16.0.1", "fe80::1%wlan0", "[fd12:3456::1]")) {
            assertTrue("expected local LAN: $okLan", Net.isLocalLanIpLiteral(okLan))
        }
        for (badLan in listOf("127.0.0.1", "::1", "169.254.169.254", "8.8.8.8", "0.0.0.0", "example.com")) {
            assertFalse("expected non-LAN rejected: $badLan", Net.isLocalLanIpLiteral(badLan))
        }
    }

    @Test
    fun tofuCertPinningCapturesEnforcesAndRejectsMitmCert() {
        fun startTlsMock(cn: String): Pair<javax.net.ssl.SSLServerSocket, java.io.File> {
            val ksFile = java.io.File.createTempFile("ambihue-tls-$cn-", ".p12")
            ksFile.delete()
            val proc = ProcessBuilder(
                "keytool", "-genkeypair",
                "-keystore", ksFile.absolutePath,
                "-storetype", "PKCS12",
                "-storepass", "changeit",
                "-keypass", "changeit",
                "-alias", "test",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "1",
                "-dname", "CN=$cn",
            ).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            assertEquals("keytool failed: $out", 0, proc.waitFor())
            val ks = java.security.KeyStore.getInstance("PKCS12").apply {
                ksFile.inputStream().use { load(it, "changeit".toCharArray()) }
            }
            val kmf = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(ks, "changeit".toCharArray())
            }
            val ctx = javax.net.ssl.SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, null, Net.secureRandom)
            }
            val server = ctx.serverSocketFactory.createServerSocket(0) as javax.net.ssl.SSLServerSocket
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: break
                    runCatching {
                        sock.soTimeout = 3000
                        val ins = BufferedInputStream(sock.getInputStream())
                        val b = ByteArrayOutputStream()
                        while (true) {
                            val ch = ins.read()
                            if (ch < 0) break
                            b.write(ch)
                            val s = b.toString("UTF-8")
                            if (s.endsWith("\r\n\r\n")) break
                        }
                        val resp = """{"data":[]}""".toByteArray(Charsets.UTF_8)
                        sock.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${resp.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(resp)
                            flush()
                        }
                    }
                    runCatching { sock.close() }
                }
            }
            return server to ksFile
        }

        val (srvA, fileA) = startTlsMock("bridge-real")
        val (srvB, fileB) = startTlsMock("bridge-mitm")
        try {
            // 1. Unpinned client without TOFU callback MUST reject self-signed server (no blanket trustAll)
            var unpinnedRejected = false
            try {
                Hue("127.0.0.1", "k", port = srvA.localPort, scheme = "https").req("GET", "/clip/v2/resource/device", close = true)
            } catch (_: javax.net.ssl.SSLHandshakeException) {
                unpinnedRejected = true
            }
            assertTrue("expected unpinned HTTPS call to fail", unpinnedRejected)

            // 2. TOFU pairing captures 64-hex SHA-256 fingerprint of server A
            var capturedPin: String? = null
            val hueTofu = Hue("127.0.0.1", "k", port = srvA.localPort, scheme = "https", onCertPin = { capturedPin = it })
            assertEquals(200, hueTofu.req("GET", "/clip/v2/resource/device", close = true).code)
            assertTrue("expected 64-hex SHA-256 pin, got: $capturedPin", capturedPin != null && Regex("^[0-9a-f]{64}$").matches(capturedPin!!))

            // 3. Subsequent pinned client succeeds against real server A
            val huePinned = Hue("127.0.0.1", "k", port = srvA.localPort, scheme = "https", certPin = capturedPin)
            assertEquals(200, huePinned.req("GET", "/clip/v2/resource/device", close = true).code)

            // 4. Pinned client rejects MitM server B with a different certificate
            var mitmRejected = false
            try {
                Hue("127.0.0.1", "k", port = srvB.localPort, scheme = "https", certPin = capturedPin)
                    .req("GET", "/clip/v2/resource/device", close = true)
            } catch (_: javax.net.ssl.SSLHandshakeException) {
                mitmRejected = true
            }
            assertTrue("expected MitM server with different certificate to be rejected", mitmRejected)
        } finally {
            runCatching { srvA.close() }
            runCatching { srvB.close() }
            fileA.delete()
            fileB.delete()
        }
    }

    @Test
    fun hueStreamEncodePacketAndDecodeClientKeyHandleReuseAndEdgeCases() {
        val key = HueStream.decodeClientKey("0011aabbff")
        assertEquals(5, key.size)
        assertEquals(0x00.toByte(), key[0])
        assertEquals(0xff.toByte(), key[4])

        for (bad in listOf("", "0", "abc", "zz11")) {
            var threw = false
            try { HueStream.decodeClientKey(bad) } catch (_: IllegalArgumentException) { threw = true }
            assertTrue("expected rejection for key '$bad'", threw)
        }

        val areaBytes = "area-1".toByteArray(Charsets.US_ASCII)
        val channels = linkedMapOf(
            0 to floatArrayOf(1f, 0.5f, 0f),
            1 to floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY), // short + non-finite
        )
        val (buf1, len1) = HueStream.encodePacket(areaBytes, 258, channels)
        assertEquals(16 + areaBytes.size + 14, len1)
        assertEquals("HueStream", String(buf1, 0, 9, Charsets.US_ASCII))
        assertEquals(2.toByte(), buf1[9])
        assertEquals(0.toByte(), buf1[10])
        assertEquals(2.toByte(), buf1[11]) // 258 and 0xFF == 2
        assertEquals("area-1", String(buf1, 16, areaBytes.size, Charsets.US_ASCII))

        val o0 = 16 + areaBytes.size
        assertEquals(0.toByte(), buf1[o0])
        assertEquals(0xFF.toByte(), buf1[o0 + 1])
        assertEquals(0xFF.toByte(), buf1[o0 + 2]) // R=1.0 -> 65535
        assertEquals(0.toByte(), buf1[o0 + 5])
        assertEquals(0.toByte(), buf1[o0 + 6])    // B=0.0 -> 0

        val o1 = o0 + 7
        assertEquals(1.toByte(), buf1[o1])
        for (k in 1..6) assertEquals(0.toByte(), buf1[o1 + k]) // sanitized to 0

        // Reuse buffer when size suffices
        val (buf2, len2) = HueStream.encodePacket(areaBytes, 3, channels, buf1)
        assertTrue(buf1 === buf2)
        assertEquals(len1, len2)
        assertEquals(3.toByte(), buf2[11])
    }

    @Test
    fun restoreContinuesRestoringRemainingLightsWhenOneFailsWith500() {
        val recorded = Collections.synchronizedList(ArrayList<RecordedReq>())
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    sock.soTimeout = 3000
                    val ins = BufferedInputStream(sock.getInputStream())
                    fun readLine(): String? {
                        val b = ByteArrayOutputStream()
                        while (true) {
                            val c = ins.read()
                            if (c < 0) return if (b.size() == 0) null else b.toString("UTF-8")
                            if (c == '\n'.code) return b.toString("UTF-8").trimEnd('\r')
                            b.write(c)
                        }
                    }
                    val reqLine = readLine() ?: return@runCatching
                    val parts = reqLine.split(" ")
                    val method = parts.getOrElse(0) { "GET" }
                    val path = parts.getOrElse(1) { "/" }
                    val headers = HashMap<String, String>()
                    while (true) {
                        val l = readLine() ?: break
                        if (l.isEmpty()) break
                        if (':' in l) headers[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':').trim()
                    }
                    val len = headers["content-length"]?.toIntOrNull() ?: 0
                    val buf = ByteArray(len); var r = 0
                    while (r < len) { val n = ins.read(buf, r, len - r); if (n < 0) break; r += n }
                    recorded.add(RecordedReq(method, path, headers["connection"], String(buf, 0, r, Charsets.UTF_8)))
                    val code = if (path.endsWith("/light-fail")) 500 else 200
                    val status = if (code == 500) "500 Internal Server Error" else "200 OK"
                    val resp = """{"data":[]}""".toByteArray(Charsets.UTF_8)
                    sock.getOutputStream().apply {
                        write("HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${resp.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(resp); flush()
                    }
                }
                runCatching { sock.close() }
            }
        }
        try {
            val hue = Hue("127.0.0.1", "k", port = server.localPort, scheme = "http")
            val snap = Hue.Snapshot(
                scenes = emptyList(),
                lights = linkedMapOf(
                    "light-fail" to JSONObject().put("on", JSONObject().put("on", false)),
                    "light-ok" to JSONObject().put("on", JSONObject().put("on", true)),
                ),
            )
            hue.restore(snap, delayMs = 0)
            assertEquals(2, recorded.size)
            assertTrue(recorded.any { it.path.endsWith("/light-fail") && it.connectionHeader?.lowercase() == "close" })
            assertTrue(recorded.any { it.path.endsWith("/light-ok") && it.connectionHeader?.lowercase() == "close" })
        } finally {
            runCatching { server.close() }
        }
    }

    @Test
    fun identifyLightMatchesVerbatimNameAndSendsClipV2Identify() {
        val recorded = Collections.synchronizedList(ArrayList<RecordedReq>())
        var failIdentify = false
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    sock.soTimeout = 3000
                    val ins = BufferedInputStream(sock.getInputStream())
                    fun readLine(): String? {
                        val b = ByteArrayOutputStream()
                        while (true) {
                            val c = ins.read()
                            if (c < 0) return if (b.size() == 0) null else b.toString("UTF-8")
                            if (c == '\n'.code) return b.toString("UTF-8").trimEnd('\r')
                            b.write(c)
                        }
                    }
                    val reqLine = readLine() ?: return@runCatching
                    val parts = reqLine.split(" ")
                    val method = parts.getOrElse(0) { "GET" }
                    val path = parts.getOrElse(1) { "/" }
                    val headers = HashMap<String, String>()
                    while (true) {
                        val l = readLine() ?: break
                        if (l.isEmpty()) break
                        if (':' in l) headers[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':').trim()
                    }
                    val len = headers["content-length"]?.toIntOrNull() ?: 0
                    val buf = ByteArray(len); var r = 0
                    while (r < len) { val n = ins.read(buf, r, len - r); if (n < 0) break; r += n }
                    val bodyStr = String(buf, 0, r, Charsets.UTF_8)
                    recorded.add(RecordedReq(method, path, headers["connection"], bodyStr))

                    val (code, respBody) = when {
                        method == "GET" && path == "/clip/v2/resource/entertainment" ->
                            200 to """{"data":[{"id":"ent-1","owner":{"rid":"dev-1"}}]}"""
                        method == "GET" && path == "/clip/v2/resource/device" ->
                            200 to """{"data":[{"id":"dev-1","metadata":{"name":"Mur TV amp droite "}},{"id":"dev-2","metadata":{"name":"Mur TV amp droite"}}]}"""
                        method == "GET" && path == "/clip/v2/resource/light" ->
                            200 to """{"data":[{"id":"light-1","owner":{"rid":"dev-1"}},{"id":"light-2","owner":{"rid":"dev-2"}}]}"""
                        method == "PUT" && path == "/clip/v2/resource/light/light-1" ->
                            if (failIdentify) 500 to """{"errors":["boom"]}""" else 200 to """{"data":[{"rid":"light-1"}]}"""
                        else -> 404 to """{"errors":["not found"]}"""
                    }
                    val resp = respBody.toByteArray(Charsets.UTF_8)
                    val status = when (code) {
                        200 -> "200 OK"
                        500 -> "500 Internal Server Error"
                        else -> "$code Error"
                    }
                    sock.getOutputStream().apply {
                        write("HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${resp.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(resp); flush()
                    }
                }
                runCatching { sock.close() }
            }
        }
        try {
            val hue = Hue("127.0.0.1", "k", port = server.localPort, scheme = "http")
            val area = Hue.Area(
                id = "area-1",
                name = "Salon",
                channels = JSONArray().put(
                    JSONObject().put("channel_id", 0).put(
                        "members",
                        JSONArray().put(JSONObject().put("service", JSONObject().put("rid", "ent-1")))
                    )
                ),
            )
            // Trimmed name does NOT match "Mur TV amp droite "
            assertFalse(hue.identifyLight(area, "Mur TV amp droite"))
            assertFalse(hue.identifyLight(area, "   "))
            assertFalse(hue.identifyLight(area, "Inconnue"))

            // Exact verbatim name matches dev-1 -> light-1
            assertTrue(hue.identifyLight(area, "Mur TV amp droite "))
            val putReq = recorded.last { it.method == "PUT" }
            assertEquals("/clip/v2/resource/light/light-1", putReq.path)
            assertEquals("identify", JSONObject(putReq.body).getJSONObject("identify").getString("action"))

            // Bridge 500 returns false cleanly without throwing
            failIdentify = true
            assertFalse(hue.identifyLight(area, "Mur TV amp droite "))
        } finally {
            runCatching { server.close() }
        }
    }

    @Test
    fun hueCatalogBatchesStartupQueriesWithoutRedundantRestCalls() {
        val (server, recorded) = startMockBridge { _, path ->
            when (path) {
                "/clip/v2/resource/entertainment" -> """{"data":[{"id":"ent-1","owner":{"rid":"dev-1"}}]}"""
                "/clip/v2/resource/device" -> """{"data":[{"id":"dev-1","metadata":{"name":"Strip TV"},"product_data":{"model_id":"LCX004","product_name":"Hue Play Gradient"}}]}"""
                "/clip/v2/resource/light" -> """{"data":[{"id":"light-1","owner":{"rid":"dev-1"},"on":{"on":true},"gradient":{"points_capable":5}}]}"""
                "/clip/v2/resource/scene" -> """{"data":[]}"""
                else -> "{}"
            }
        }
        try {
            val hue = Hue("127.0.0.1", "k", port = server.localPort, scheme = "http")
            val area = Hue.Area(
                id = "area-1",
                name = "Salon",
                channels = JSONArray()
                    .put(JSONObject().put("channel_id", 0).put("members", JSONArray().put(JSONObject().put("service", JSONObject().put("rid", "ent-1")))))
                    .put(JSONObject().put("channel_id", 1).put("members", JSONArray().put(JSONObject().put("service", JSONObject().put("rid", "ent-1"))))),
            )
            val catalog = hue.loadCatalog()
            assertEquals(mapOf(0 to "Strip TV", 1 to "Strip TV"), hue.channelNames(area, catalog))
            assertEquals(mapOf("Strip TV" to "light-1"), hue.gradientLights(area, catalog))
            assertEquals(mapOf("Strip TV" to ("LCX004" to "Hue Play Gradient")), hue.lightProducts(area, catalog))
            assertEquals(1, Strips.candidates(hue, area, catalog).size)
            val snap = hue.snapshot(area, catalog)
            assertTrue(snap.lights.containsKey("light-1"))

            // Exactly 4 GETs total (entertainment, device, light, scene) instead of 14
            val getPaths = recorded.filter { it.method == "GET" }.map { it.path }
            assertEquals(4, getPaths.size)
            assertEquals(1, getPaths.count { it.endsWith("/entertainment") })
            assertEquals(1, getPaths.count { it.endsWith("/device") })
            assertEquals(1, getPaths.count { it.endsWith("/light") })
            assertEquals(1, getPaths.count { it.endsWith("/scene") })
        } finally {
            runCatching { server.close() }
        }
    }

    @Test
    fun hueCatalogHandlesEightBulbsWithVerbatimTrailingSpaces() {
        val bulbNames = listOf(
            "Mur TV amp Gauche",
            "Mur TV MG",
            "Mur TV MD",
            "Mur TV amp droite ",
            "Mur canapé Amp Gauche",
            "Mur canapé MG",
            "Mur canapé MD",
            "Mur canapé Amp Droite",
        )
        val entArr = JSONArray()
        val devArr = JSONArray()
        val lightArr = JSONArray()
        val channels = JSONArray()
        bulbNames.forEachIndexed { i, name ->
            entArr.put(JSONObject().put("id", "e$i").put("owner", JSONObject().put("rid", "d$i")))
            devArr.put(JSONObject().put("id", "d$i").put("metadata", JSONObject().put("name", name)))
            lightArr.put(
                JSONObject()
                    .put("id", "l$i")
                    .put("owner", JSONObject().put("rid", "d$i"))
                    .put("on", JSONObject().put("on", true))
                    .put("dimming", JSONObject().put("brightness", 80.0))
            )
            channels.put(
                JSONObject()
                    .put("channel_id", i)
                    .put("members", JSONArray().put(JSONObject().put("service", JSONObject().put("rid", "e$i"))))
            )
        }
        val entData = JSONObject().put("data", entArr).toString()
        val devData = JSONObject().put("data", devArr).toString()
        val lightData = JSONObject().put("data", lightArr).toString()

        val (server, recorded) = startMockBridge { _, path ->
            when {
                path.endsWith("/entertainment") -> entData
                path.endsWith("/device") -> devData
                path.endsWith("/light") -> lightData
                path.endsWith("/scene") -> """{"data":[]}"""
                else -> """{"data":[]}"""
            }
        }
        try {
            val hue = Hue("127.0.0.1", "k", port = server.localPort, scheme = "http")
            val area = Hue.Area("area-8", "Coin télé", channels)
            val catalog = hue.loadCatalog()
            val names = hue.channelNames(area, catalog)
            val snap = hue.snapshot(area, catalog)

            assertEquals(8, names.size)
            assertEquals("Mur TV amp droite ", names[3])
            assertEquals("Mur canapé MG", names[5])
            assertEquals(8, snap.lights.size)
            assertEquals(4, recorded.size)
        } finally {
            runCatching { server.close() }
        }
    }

    @Test
    fun dtlsClientConfiguresFiniteHandshakeTimeoutAndGcmOnly() {
        val client = HueStream.createDtlsClient("test-app-key", ByteArray(16) { 0x42 })
        assertEquals(HueStream.DTLS_HANDSHAKE_TIMEOUT_MS, client.handshakeTimeoutMillis)
        assertTrue("handshake timeout must be strictly positive (0 = infinite in BouncyCastle)", client.handshakeTimeoutMillis > 0)
        assertEquals(HueStream.DTLS_HANDSHAKE_RESEND_MS, client.handshakeResendTimeMillis)
        val suites = (client.javaClass.getDeclaredMethod("getSupportedCipherSuites").apply { isAccessible = true }.invoke(client) as IntArray).toSet()
        assertTrue(org.bouncycastle.tls.CipherSuite.TLS_PSK_WITH_AES_128_GCM_SHA256 in suites)
        assertFalse(org.bouncycastle.tls.CipherSuite.TLS_PSK_WITH_AES_128_CBC_SHA256 in suites)
    }

    @Test
    fun syncWakeupWakesTimedAndPassiveWaitersWithoutInterruptFlag() {
        val wakeup = SyncWakeup()

        // 1. Pre-signal is not lost and returns immediately
        wakeup.signal()
        val t0 = System.nanoTime()
        assertFalse(wakeup.await(5000))
        assertTrue((System.nanoTime() - t0) < 500_000_000L)
        assertFalse(Thread.currentThread().isInterrupted)

        // 2. Signaling a timed waiter wakes it promptly WITHOUT setting Thread.isInterrupted
        var awaitResult = true
        var wasInterrupted = true
        val t1 = thread {
            awaitResult = wakeup.await(5000)
            wasInterrupted = Thread.currentThread().isInterrupted
        }
        Thread.sleep(60)
        val tWake = System.nanoTime()
        wakeup.signal()
        t1.join(1500)
        assertFalse(t1.isAlive)
        assertFalse(awaitResult)
        assertFalse("SyncWakeup must never set Thread.isInterrupted", wasInterrupted)
        assertTrue((System.nanoTime() - tWake) < 500_000_000L)

        // 3. Signaling a passive standby waiter (awaitWhile) wakes it cleanly without interrupt flag
        val idleFlag = java.util.concurrent.atomic.AtomicBoolean(true)
        var idleInterrupted = true
        val t2 = thread {
            wakeup.awaitWhile { idleFlag.get() }
            idleInterrupted = Thread.currentThread().isInterrupted
        }
        Thread.sleep(60)
        idleFlag.set(false)
        wakeup.signal()
        t2.join(1500)
        assertFalse(t2.isAlive)
        assertFalse("SyncWakeup.awaitWhile must never set Thread.isInterrupted", idleInterrupted)

        // 4. Normal timeout returns true
        assertTrue(wakeup.await(30))
    }

    @Test
    fun isThreadInterruptFailureDistinguishesInterruptsFromSocketTimeout() {
        assertTrue(SyncService.isThreadInterruptFailure(InterruptedException("sleep interrupted")))
        assertTrue(SyncService.isThreadInterruptFailure(java.io.InterruptedIOException("thread interrupted")))
        assertTrue(SyncService.isThreadInterruptFailure(RuntimeException(java.io.InterruptedIOException("thread interrupted"))))
        assertFalse(SyncService.isThreadInterruptFailure(java.net.SocketTimeoutException("Read timed out")))
        assertFalse(SyncService.isThreadInterruptFailure(java.io.IOException("Connection refused")))
    }

    @Test
    fun localTvConnectRefusedMatchesOnlyLoopbackJointSpaceErrors() {
        val rawConnect = java.net.ConnectException("failed to connect to /192.168.1.187 (port 443)")
        assertFalse(SyncService.isLocalTvConnectRefused(rawConnect))
        val localConnect = JointSpace.LocalTvConnectException(java.net.ConnectException("failed to connect to /127.0.0.1 (port 1926)"))
        assertTrue(SyncService.isLocalTvConnectRefused(localConnect))
        assertTrue(SyncService.isLocalTvConnectRefused(RuntimeException(localConnect)))
        assertTrue(JointSpace.isLoopbackHost("127.0.0.1"))
        assertTrue(JointSpace.isLoopbackHost("::1"))
        assertTrue(JointSpace.isLoopbackHost("[::1]"))
        assertTrue(JointSpace.isLoopbackHost("localhost"))
        assertFalse(JointSpace.isLoopbackHost("192.168.1.25"))

        // Real closed loopback port throws LocalTvConnectException (which is still a ConnectException)
        val closedPort = ServerSocket(0).use { it.localPort }
        var caught: Throwable? = null
        try {
            JointSpace("127.0.0.1", port = closedPort, scheme = "http").get("ambilight/topology")
        } catch (e: java.net.ConnectException) {
            caught = e
        }
        assertTrue("expected LocalTvConnectException on refused loopback port, got: $caught", caught != null && SyncService.isLocalTvConnectRefused(caught))
    }
}

