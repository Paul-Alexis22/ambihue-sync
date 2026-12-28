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
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

class JointSpaceIntegrationTest {
    private data class Req(val method: String, val path: String, val auth: String?, val body: String)

    private fun startMockTv(handler: (Req) -> Triple<Int, Map<String, String>, String>): Pair<ServerSocket, MutableList<Req>> {
        val recorded = Collections.synchronizedList(ArrayList<Req>())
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
                    val req = Req(method, path, headers["authorization"], String(buf, 0, read, Charsets.UTF_8))
                    recorded.add(req)
                    val (code, extra, respBody) = handler(req)
                    val bytes = respBody.toByteArray(Charsets.UTF_8)
                    val status = when (code) {
                        200 -> "200 OK"
                        401 -> "401 Unauthorized"
                        else -> "$code"
                    }
                    val head = buildString {
                        append("HTTP/1.1 ").append(status).append("\r\n")
                        append("Content-Type: application/json\r\n")
                        for ((k, v) in extra) append(k).append(": ").append(v).append("\r\n")
                        append("Content-Length: ").append(bytes.size).append("\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    sock.getOutputStream().apply {
                        write(head.toByteArray(Charsets.UTF_8))
                        write(bytes)
                        flush()
                    }
                }
                runCatching { sock.close() }
            }
        }
        return server to recorded
    }

    private fun md5(s: String) =
        Net.toHex(MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8)))

    @Test
    fun digestAuthHandlesQuotedCommaIncrementsNcAndReusesValidCredentials() {
        val realm = "TV, Living Room"
        val nonce = "abc123def456"
        val authHits = AtomicInteger(0)
        val (server, recorded) = startMockTv { req ->
            val auth = req.auth
            if (auth == null) {
                Triple(
                    401,
                    mapOf("WWW-Authenticate" to """Digest realm="$realm", nonce="$nonce", qop=auth, opaque="op1""""),
                    """{"error":"unauthorized"}""",
                )
            } else {
                val cnonce = Regex("""cnonce="([0-9a-f]{16})"""").find(auth)?.groupValues?.get(1)
                val nc = Regex("""nc=([0-9a-f]{8})""").find(auth)?.groupValues?.get(1)
                val resp = Regex("""response="([0-9a-f]{32})"""").find(auth)?.groupValues?.get(1)
                assertTrue("valid 16-hex cnonce required: $auth", cnonce != null)
                assertTrue("valid 8-hex nc required: $auth", nc != null)
                assertTrue("opaque should be echoed: $auth", auth.contains("""opaque="op1""""))
                val ha1 = md5("tvuser:$realm:tvpass")
                val ha2 = md5("${req.method}:${req.path}")
                val expected = md5("$ha1:$nonce:$nc:$cnonce:auth:$ha2")
                assertEquals(expected, resp)
                authHits.incrementAndGet()
                Triple(200, emptyMap(), """{"ok":true}""")
            }
        }
        try {
            val tv = JointSpace("127.0.0.1", "tvuser", "tvpass", port = server.localPort, scheme = "http")
            assertEquals(200, tv.get("ambilight/topology").code)
            assertEquals(200, tv.get("ambilight/topology").code)
            assertEquals(2, authHits.get())
            val authHeaders = recorded.mapNotNull { it.auth }
            assertEquals(2, authHeaders.size)
            assertTrue(authHeaders[0].contains("nc=00000001"))
            assertTrue(authHeaders[1].contains("nc=00000002"))
        } finally {
            runCatching { server.close() }
        }
    }

    @Test
    fun readLayerIgnoresMalformedEntriesAndClampsChannels() {
        val payload = """
            {
              "layer1": {
                "left": {
                  "0": {"r": 300, "g": -10, "b": 127},
                  "badIdx": {"r": 10, "g": 20, "b": 30},
                  "1": "not-an-object",
                  "2": null
                },
                "right": null
              }
            }
        """.trimIndent()
        val (server, _) = startMockTv { Triple(200, emptyMap(), payload) }
        try {
            val tv = JointSpace("127.0.0.1", port = server.localPort, scheme = "http")
            val cols = tv.readLayer("processed")
            assertEquals(1, cols.size)
            val c = cols.getValue("left" to 0)
            assertEquals(1f, c[0], 1e-4f)
            assertEquals(0f, c[1], 1e-4f)
            assertEquals(127f / 255f, c[2], 1e-4f)
        } finally {
            runCatching { server.close() }
        }
    }

    @Test
    fun ambilightOnUsesMenuStructureThenFallsBackToCurrentConfiguration() {
        var activeNode = 200L
        var includeStructure = true
        val structure = JSONObject().put(
            "node",
            JSONObject()
                .put("context", "root")
                .put(
                    "data",
                    JSONObject().put(
                        "nodes",
                        JSONArray().put(
                            JSONObject()
                                .put("context", "ambilight_style")
                                .put("node_id", 100L)
                                .put(
                                    "data",
                                    JSONObject().put(
                                        "nodes",
                                        JSONArray()
                                            .put(JSONObject().put("context", "ambilight_off").put("node_id", 200L))
                                            .put(JSONObject().put("context", "follow_video").put("node_id", 201L)),
                                    ),
                                ),
                        ),
                    ),
                ),
        ).toString()

        val (server, _) = startMockTv { req ->
            when {
                req.path.endsWith("/menuitems/settings/structure") ->
                    if (includeStructure) Triple(200, emptyMap(), structure) else Triple(404, emptyMap(), "{}")
                req.path.endsWith("/menuitems/settings/current") ->
                    Triple(
                        200,
                        emptyMap(),
                        JSONObject().put(
                            "values",
                            JSONArray().put(
                                JSONObject().put(
                                    "value",
                                    JSONObject().put("data", JSONObject().put("activenode_id", activeNode)),
                                ),
                            ),
                        ).toString(),
                    )
                req.path.endsWith("/ambilight/currentconfiguration") ->
                    Triple(200, emptyMap(), """{"styleName":"FOLLOW_VIDEO"}""")
                else -> Triple(200, emptyMap(), "{}")
            }
        }
        try {
            // Host 127.0.0.1 gets menu structure
            val tv1 = JointSpace("127.0.0.1", port = server.localPort, scheme = "http")
            assertFalse(tv1.ambilightOn()!!)
            activeNode = 201L
            assertTrue(tv1.ambilightOn()!!)

            // Distinct host alias without structure falls back to currentconfiguration
            includeStructure = false
            val tv2 = JointSpace("localhost", port = server.localPort, scheme = "http")
            assertTrue(tv2.ambilightOn()!!)
        } finally {
            runCatching { server.close() }
        }
    }

    @Test
    fun pairGrantSignsTimestampAndPinWithStandardBase64() {
        val (server, recorded) = startMockTv { Triple(200, emptyMap(), """{"error_id":"SUCCESS"}""") }
        try {
            val tv = JointSpace("127.0.0.1", port = server.localPort, scheme = "http")
            val pending = JointSpace.Pending("dev123", "secretKey", 1700000000L)
            assertTrue(tv.pairGrant(pending, "4321"))
            val body = JSONObject(recorded.single().body)
            val auth = body.getJSONObject("auth")
            assertEquals("4321", auth.getString("pin"))
            assertEquals(1700000000L, auth.getLong("auth_timestamp"))

            val key = Base64.getDecoder().decode(JointSpace.SECRET)
            val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(key, "HmacSHA1")) }
            val expectedHex = Net.toHex(mac.doFinal("17000000004321".toByteArray(Charsets.UTF_8)))
            val expectedSig = Base64.getEncoder().encodeToString(expectedHex.toByteArray(Charsets.UTF_8))
            assertEquals(expectedSig, auth.getString("auth_signature"))
        } finally {
            runCatching { server.close() }
        }
    }

    @Test
    fun pairRequestTriesReadScopeFirstAndFallsBackToFullScope() {
        val seenScopes = Collections.synchronizedList(ArrayList<List<String>>())
        var rejectReadOnly = false
        val (server, _) = startMockTv { req ->
            val scopeArr = JSONObject(req.body).getJSONArray("scope")
            val scope = (0 until scopeArr.length()).map { scopeArr.getString(it) }
            seenScopes.add(scope)
            if (rejectReadOnly && scope == listOf("read")) {
                Triple(400, emptyMap(), """{"error_id":"INVALID_SCOPE"}""")
            } else {
                Triple(200, emptyMap(), """{"auth_key":"k123","timestamp":1700000000}""")
            }
        }
        try {
            val tv = JointSpace("127.0.0.1", port = server.localPort, scheme = "http")
            val p1 = tv.pairRequest()
            assertEquals("k123", p1.authKey)
            assertEquals(listOf(listOf("read")), seenScopes.toList())

            seenScopes.clear()
            rejectReadOnly = true
            val p2 = tv.pairRequest()
            assertEquals("k123", p2.authKey)
            assertEquals(listOf(listOf("read"), listOf("read", "write", "control")), seenScopes.toList())
        } finally {
            runCatching { server.close() }
        }
    }
}
