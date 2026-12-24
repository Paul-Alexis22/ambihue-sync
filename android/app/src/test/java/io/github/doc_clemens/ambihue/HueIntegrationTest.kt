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
}
