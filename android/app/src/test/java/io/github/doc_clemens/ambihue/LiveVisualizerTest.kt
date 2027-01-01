package io.github.doc_clemens.ambihue

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveVisualizerTest {

    @Test
    fun unwatchedStoreSkipsPublishUntilWatchedAndExpires() {
        var nowNs = 1_000_000_000L
        val viz = LiveVisualizer(nanoClock = { nowNs }, wallClockMs = { 42_000L })

        assertFalse(viz.isWatched())
        assertFalse(viz.shouldPublish())

        viz.markWatched(durationMs = 2_000L)
        assertTrue(viz.isWatched())
        assertTrue(viz.shouldPublish()) // first snapshot always publishes immediately

        viz.update(
            cols = mapOf(("top" to 0) to floatArrayOf(1f, 0f, 0f)),
            channelPositions = mapOf(1 to LiveVisualizer.ChannelPos(-1f, 0.2f, 0f)),
            channels = mapOf(1 to floatArrayOf(1f, 0f, 0f)),
            channelNames = mapOf(1 to "Lampe gauche"),
        )
        assertFalse(viz.shouldPublish(minIntervalMs = 150L))

        nowNs += 100_000_000L // +100ms < 150ms throttle
        assertFalse(viz.shouldPublish(minIntervalMs = 150L))

        nowNs += 60_000_000L // +160ms >= 150ms throttle
        assertTrue(viz.shouldPublish(minIntervalMs = 150L))

        nowNs += 2_000_000_000L // past watch window
        assertFalse(viz.isWatched())
        assertFalse(viz.shouldPublish())
    }

    @Test
    fun updateAndToJsonHandlesFlipsMissingBottomAndNonFiniteColors() {
        val viz = LiveVisualizer(nanoClock = { 0L }, wallClockMs = { 12345L })
        val cols = mapOf(
            ("left" to 0) to floatArrayOf(0.2f, 0.4f, 0.6f),
            ("left" to 1) to floatArrayOf(0.8f, 1.5f, -0.2f),
            ("top" to 0) to floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, 0.5f),
            ("right" to 0) to floatArrayOf(1f, 0f, 0f),
            ("right" to 1) to floatArrayOf(0f, 0f, 1f),
            ("bottom" to 0) to floatArrayOf(0f, 1f, 0f), // Mapper default: index 0 is right
            ("bottom" to 1) to floatArrayOf(1f, 1f, 0f), // index 1 is left
            ("vbottom" to 0) to floatArrayOf(1f, 1f, 1f), // ignored
        )
        val positions = LiveVisualizer.extractChannelPositions(
            JSONArray()
                .put(JSONObject().put("channel_id", 1).put("position", JSONObject().put("x", -0.8).put("y", 0.35).put("z", 0.2)))
                .put(JSONObject().put("channel_id", 2).put("position", JSONObject().put("x", "nan").put("z", 0.0)))
                .put(JSONObject().put("channel_id", 3).put("position", JSONObject().put("x", 2.5).put("z", -0.4)))
                .put(JSONObject().put("channel_id", 4).put("position", JSONObject().put("x", 0.0).put("y", -3.0).put("z", 0.0)))
                .put(JSONObject().put("bad", true))
        )
        assertEquals(3, positions.size)
        assertEquals(0.35f, positions[1]!!.y, 1e-4f)
        assertEquals(1.5f, positions[3]!!.x, 1e-4f)
        assertEquals(1.0f, positions[3]!!.y, 1e-4f) // omitted y defaults to TV wall (+1)
        assertEquals(-1.5f, positions[4]!!.y, 1e-4f) // y clamped to [-1.5, 1.5]

        // Default orientation: bottom reversed to left->right, right ascending
        viz.update(
            cols = cols,
            channelPositions = positions,
            channels = mapOf(1 to floatArrayOf(1f, 0.5f, 0f), 2 to floatArrayOf(Float.NaN, 0f, 0f)),
            channelNames = mapOf(1 to "Mur TV amp droite "),
            flipRight = false,
            flipBottom = false,
        )
        val j1 = viz.toJson("SYNCING")
        assertTrue(j1.getBoolean("active"))
        assertEquals(12345L, j1.getLong("updatedAtMs"))
        val edges1 = j1.getJSONObject("edges")
        assertEquals(listOf(255, 255, 0), jsonIntList(edges1.getJSONArray("bottom").getJSONArray(0)))
        assertEquals(listOf(0, 255, 0), jsonIntList(edges1.getJSONArray("bottom").getJSONArray(1)))
        assertEquals(listOf(255, 0, 0), jsonIntList(edges1.getJSONArray("right").getJSONArray(0)))
        assertEquals(listOf(0, 0, 255), jsonIntList(edges1.getJSONArray("right").getJSONArray(1)))
        assertEquals(listOf(0, 0, 128), jsonIntList(edges1.getJSONArray("top").getJSONArray(0)))
        assertEquals(listOf(204, 255, 0), jsonIntList(edges1.getJSONArray("left").getJSONArray(1)))

        val chs = j1.getJSONArray("channels")
        assertEquals(2, chs.length())
        assertEquals("Mur TV amp droite ", chs.getJSONObject(0).getString("name"))
        assertEquals(0.35, chs.getJSONObject(0).getDouble("y"), 1e-4)
        assertEquals("#2", chs.getJSONObject(1).getString("name"))
        assertEquals(1.0, chs.getJSONObject(1).getDouble("y"), 1e-4)
        assertEquals(listOf(0, 0, 0), jsonIntList(chs.getJSONObject(1).getJSONArray("rgb")))

        // Flipped orientation reverses right and keeps bottom ascending
        viz.update(cols, positions, emptyMap(), emptyMap(), flipRight = true, flipBottom = true)
        val edges2 = viz.toJson("SYNCING").getJSONObject("edges")
        assertEquals(listOf(0, 255, 0), jsonIntList(edges2.getJSONArray("bottom").getJSONArray(0)))
        assertEquals(listOf(0, 0, 255), jsonIntList(edges2.getJSONArray("right").getJSONArray(0)))
    }

    @Test
    fun identifyOverlayPulsesVerbatimLightNameAndLeavesOthersUntouched() {
        var nowNs = 10_000_000_000L
        val viz = LiveVisualizer(nanoClock = { nowNs })
        val names = mapOf(1 to "Mur TV amp droite ", 2 to "Mur TV amp droite", 3 to "Bandeau")
        val red = floatArrayOf(1f, 0f, 0f)
        val green = floatArrayOf(0f, 1f, 0f)
        val blue = floatArrayOf(0f, 0f, 1f)
        val frame = mapOf(1 to red, 2 to green, 3 to blue)

        // Idle fast path returns exact same map reference
        assertSame(frame, viz.applyIdentifyOverlay(frame, names))

        viz.triggerIdentify("Mur TV amp droite ", durationMs = 2_400L)
        assertEquals("Mur TV amp droite ", viz.currentIdentifying())

        // t=0ms -> pulse ON (white) only for exact trailing-space match
        val on = viz.applyIdentifyOverlay(frame, names)
        assertNotSame(frame, on)
        assertEquals(1f, on[1]!![0], 1e-4f)
        assertEquals(1f, on[1]!![1], 1e-4f)
        assertEquals(1f, on[1]!![2], 1e-4f)
        assertSame(green, on[2])
        assertSame(blue, on[3])

        // t=450ms -> pulse OFF (black)
        nowNs += 450_000_000L
        val off = viz.applyIdentifyOverlay(frame, names)
        assertEquals(0f, off[1]!![0], 1e-4f)
        assertEquals(0f, off[1]!![1], 1e-4f)
        assertEquals(0f, off[1]!![2], 1e-4f)

        // Gradient strip temporarily enabled during identify pulse
        val (gEn, gPts) = viz.applyIdentifyToGradient("Mur TV amp droite ", false, listOf(red, green))
        assertTrue(gEn)
        assertEquals(2, gPts.size)
        assertEquals(0f, gPts[0][0], 1e-4f)

        // Different gradient light untouched
        val rawPts = listOf(blue)
        val (otherEn, otherPts) = viz.applyIdentifyToGradient("Bandeau", false, rawPts)
        assertFalse(otherEn)
        assertSame(rawPts, otherPts)

        // Expired identify clears cleanly and restores zero-alloc fast path
        nowNs += 2_500_000_000L
        assertNull(viz.currentIdentifying())
        assertSame(frame, viz.applyIdentifyOverlay(frame, names))
    }

    @Test
    fun clearResetsSnapshotAndActiveFlag() {
        val viz = LiveVisualizer(nanoClock = { 100L }, wallClockMs = { 5000L })
        viz.update(
            cols = mapOf(("top" to 0) to floatArrayOf(1f, 0f, 0f)),
            channelPositions = emptyMap(),
            channels = mapOf(1 to floatArrayOf(1f, 0f, 0f)),
            channelNames = mapOf(1 to "A"),
        )
        assertTrue(viz.toJson("SYNCING").getBoolean("active"))
        viz.clear()
        val j = viz.toJson("IDLE")
        assertFalse(j.getBoolean("active"))
        assertEquals(0, j.getJSONArray("channels").length())
        assertEquals(0, j.getJSONObject("edges").getJSONArray("top").length())
    }

    @Test
    fun triggerIdentifyRejectsInvalidNamesAndClearResetsIdentify() {
        val viz = LiveVisualizer(nanoClock = { 500L })
        for (bad in listOf("", "   ", "\t\n", "a".repeat(129))) {
            var threw = false
            try { viz.triggerIdentify(bad) } catch (_: IllegalArgumentException) { threw = true }
            assertTrue("expected rejection for invalid name len=${bad.length}", threw)
        }
        viz.triggerIdentify("Mur TV amp droite ")
        assertEquals("Mur TV amp droite ", viz.currentIdentifying())
        viz.clear()
        assertNull(viz.currentIdentifying())
        assertFalse(viz.toJson("SYNCING").getBoolean("active"))
        assertTrue(viz.toJson("SYNCING").isNull("identifying"))
    }

    @Test
    fun concurrentUpdatesReadsIdentifyAndClearAreThreadSafe() {
        val viz = LiveVisualizer()
        val errors = java.util.Collections.synchronizedList(ArrayList<Throwable>())
        val latch = java.util.concurrent.CountDownLatch(8)
        val names = mapOf(0 to "A", 1 to "B ")
        val pos = mapOf(0 to LiveVisualizer.ChannelPos(-1f, 0.5f, 0f), 1 to LiveVisualizer.ChannelPos(1f, 0.9f, 0f))
        val cols = mapOf(("top" to 0) to floatArrayOf(0.5f, 0.2f, 0.8f))
        val chs = mapOf(0 to floatArrayOf(0.5f, 0.2f, 0.8f), 1 to floatArrayOf(0.1f, 0.9f, 0.3f))
        val grad = listOf(floatArrayOf(0.2f, 0.4f, 0.6f))
        repeat(8) { tid ->
            Thread {
                try {
                    for (i in 0 until 200) {
                        when ((tid + i) % 7) {
                            0 -> viz.markWatched(1000L)
                            1 -> viz.update(cols, pos, chs, names, flipRight = i % 2 == 0, flipBottom = tid % 2 == 0)
                            2 -> assertTrue(viz.toJson("SYNCING").getBoolean("ok"))
                            3 -> viz.triggerIdentify(if (i % 2 == 0) "A" else "B ", durationMs = 500L)
                            4 -> assertEquals(2, viz.applyIdentifyOverlay(chs, names).size)
                            5 -> assertEquals(1, viz.applyIdentifyToGradient("B ", false, grad).second.size)
                            6 -> viz.clear()
                        }
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    latch.countDown()
                }
            }.start()
        }
        assertTrue(latch.await(10, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue("Unexpected concurrency errors: $errors", errors.isEmpty())
    }

    @Test
    fun detectLayoutChangeDistinguishesNoopMoveAndTopologyChange() {
        val base = mapOf(
            0 to LiveVisualizer.ChannelPos(-0.6f, 0.9f, 0.2f),
            1 to LiveVisualizer.ChannelPos(0.6f, 0.9f, 0.2f),
        )
        assertEquals(LiveVisualizer.LayoutChange.NONE, LiveVisualizer.detectLayoutChange(emptyMap(), emptyMap()))
        assertEquals(LiveVisualizer.LayoutChange.TOPOLOGY_CHANGED, LiveVisualizer.detectLayoutChange(emptyMap(), base))
        assertEquals(LiveVisualizer.LayoutChange.NONE, LiveVisualizer.detectLayoutChange(base, base))

        // Sub-epsilon jitter ignored
        val jitter = mapOf(
            0 to LiveVisualizer.ChannelPos(-0.601f, 0.901f, 0.199f),
            1 to LiveVisualizer.ChannelPos(0.6f, 0.9f, 0.2f),
        )
        assertEquals(LiveVisualizer.LayoutChange.NONE, LiveVisualizer.detectLayoutChange(base, jitter))

        // Move on x only, y only, z only -> MOVED
        val moveX = mapOf(0 to LiveVisualizer.ChannelPos(-0.2f, 0.9f, 0.2f), 1 to base[1]!!)
        val moveY = mapOf(0 to LiveVisualizer.ChannelPos(-0.6f, 0.1f, 0.2f), 1 to base[1]!!)
        val moveZ = mapOf(0 to LiveVisualizer.ChannelPos(-0.6f, 0.9f, -0.4f), 1 to base[1]!!)
        assertEquals(LiveVisualizer.LayoutChange.MOVED, LiveVisualizer.detectLayoutChange(base, moveX))
        assertEquals(LiveVisualizer.LayoutChange.MOVED, LiveVisualizer.detectLayoutChange(base, moveY))
        assertEquals(LiveVisualizer.LayoutChange.MOVED, LiveVisualizer.detectLayoutChange(base, moveZ))

        // Added, removed, or swapped channel id -> TOPOLOGY_CHANGED
        val added = base + (2 to LiveVisualizer.ChannelPos(0f, -0.5f, 0f))
        val removed = mapOf(0 to base[0]!!)
        val swappedId = mapOf(0 to base[0]!!, 9 to base[1]!!)
        assertEquals(LiveVisualizer.LayoutChange.TOPOLOGY_CHANGED, LiveVisualizer.detectLayoutChange(base, added))
        assertEquals(LiveVisualizer.LayoutChange.TOPOLOGY_CHANGED, LiveVisualizer.detectLayoutChange(base, removed))
        assertEquals(LiveVisualizer.LayoutChange.TOPOLOGY_CHANGED, LiveVisualizer.detectLayoutChange(base, swappedId))
    }

    @Test
    fun movingBulbUpdatesBothVisualizerCoordinatesAndMapperColors() {
        val viz = LiveVisualizer(nanoClock = { 0L }, wallClockMs = { 1000L })
        val topo = JSONObject().put("left", 3).put("top", 3).put("right", 3).put("bottom", 3)
        val names = mapOf(1 to "Mur TV amp droite ")
        val cols = buildMap<Zone, FloatArray> {
            for (i in 0 until 3) {
                put("left" to i, floatArrayOf(1f, 0f, 0f))   // pure red on left edge
                put("right" to i, floatArrayOf(0f, 0f, 1f))  // pure blue on right edge
                put("top" to i, floatArrayOf(0f, 0f, 0f))
                put("bottom" to i, floatArrayOf(0f, 0f, 0f))
            }
        }

        val initialChannels = JSONArray().put(
            JSONObject().put("channel_id", 1).put("position", JSONObject().put("x", -1.0).put("y", 0.9).put("z", 0.0))
        )
        val posBefore = LiveVisualizer.extractChannelPositions(initialChannels)
        val mapperBefore = Mapper(topo, initialChannels, names, JSONObject(), tvWidthCm = 144)
        val mappedBefore = mapperBefore.map(cols)
        assertTrue("Expected red-dominant color on left edge", mappedBefore[1]!![0] > mappedBefore[1]!![2] + 0.5f)
        viz.update(cols, posBefore, mappedBefore, names)
        val chBefore = viz.toJson("SYNCING").getJSONArray("channels").getJSONObject(0)
        assertEquals("Mur TV amp droite ", chBefore.getString("name"))
        assertEquals(-1.0, chBefore.getDouble("x"), 1e-4)
        assertEquals(0.9, chBefore.getDouble("y"), 1e-4)
        assertEquals(0.0, chBefore.getDouble("z"), 1e-4)

        // Move the exact same channel across the room to the right/sofa
        val movedChannels = JSONArray().put(
            JSONObject().put("channel_id", 1).put("position", JSONObject().put("x", 1.0).put("y", -0.8).put("z", 0.5))
        )
        val posAfter = LiveVisualizer.extractChannelPositions(movedChannels)
        assertEquals(LiveVisualizer.LayoutChange.MOVED, LiveVisualizer.detectLayoutChange(posBefore, posAfter))
        val mapperAfter = Mapper(topo, movedChannels, names, JSONObject(), tvWidthCm = 144)
        val mappedAfter = mapperAfter.map(cols)
        assertTrue("Expected blue-dominant color after move to right edge", mappedAfter[1]!![2] > mappedAfter[1]!![0] + 0.5f)
        viz.update(cols, posAfter, mappedAfter, names)
        val chAfter = viz.toJson("SYNCING").getJSONArray("channels").getJSONObject(0)
        assertEquals("Mur TV amp droite ", chAfter.getString("name"))
        assertEquals(1.0, chAfter.getDouble("x"), 1e-4)
        assertEquals(-0.8, chAfter.getDouble("y"), 1e-4)
        assertEquals(0.5, chAfter.getDouble("z"), 1e-4)
    }

    @Test
    fun hueAreaFetchTracksLiveBulbMovesAdditionsAndRejectsUnsafeIds() {
        val responseBody = java.util.concurrent.atomic.AtomicReference("")
        val responseCode = java.util.concurrent.atomic.AtomicInteger(200)
        val hitCount = java.util.concurrent.atomic.AtomicInteger(0)
        val server = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val alive = java.util.concurrent.atomic.AtomicBoolean(true)
        val thread = Thread {
            while (alive.get()) {
                val sock = try { server.accept() } catch (_: Exception) { break }
                try {
                    sock.soTimeout = 2000
                    val reader = sock.getInputStream().bufferedReader(Charsets.UTF_8)
                    val reqLine = reader.readLine() ?: continue
                    while (true) {
                        val h = reader.readLine()
                        if (h.isNullOrEmpty()) break
                    }
                    hitCount.incrementAndGet()
                    val code = responseCode.get()
                    val body = if (reqLine.contains("/clip/v2/resource/entertainment_configuration/area-1 ")) {
                        responseBody.get()
                    } else {
                        """{"data":[]}"""
                    }
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    val out = sock.getOutputStream()
                    out.write("HTTP/1.1 $code OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8))
                    out.write(bytes)
                    out.flush()
                } catch (_: Exception) {
                } finally {
                    runCatching { sock.close() }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val hue = Hue("127.0.0.1", appKey = "test-key", port = server.localPort, scheme = "http")

            // 1. Initial layout (2 bulbs)
            responseBody.set("""{"data":[{"id":"area-1","metadata":{"name":"Salon"},"channels":[
                {"channel_id":0,"position":{"x":-0.64,"y":0.9,"z":0.22}},
                {"channel_id":1,"position":{"x":0.64,"y":0.9,"z":0.22}}
            ]}]}""")
            val a1 = hue.area("area-1")!!
            assertEquals("area-1", a1.id)
            assertEquals("Salon", a1.name)
            val p1 = LiveVisualizer.extractChannelPositions(a1.channels)
            assertEquals(2, p1.size)
            assertEquals(-0.64f, p1[0]!!.x, 1e-4f)

            // 2. Move bulb 0 across the room -> detected as MOVED
            responseBody.set("""{"data":[{"id":"area-1","metadata":{"name":"Salon"},"channels":[
                {"channel_id":0,"position":{"x":0.75,"y":-0.7,"z":-0.3}},
                {"channel_id":1,"position":{"x":0.64,"y":0.9,"z":0.22}}
            ]}]}""")
            val p2 = LiveVisualizer.extractChannelPositions(hue.area("area-1")!!.channels)
            assertEquals(LiveVisualizer.LayoutChange.MOVED, LiveVisualizer.detectLayoutChange(p1, p2))
            assertEquals(0.75f, p2[0]!!.x, 1e-4f)
            assertEquals(-0.7f, p2[0]!!.y, 1e-4f)
            assertEquals(-0.3f, p2[0]!!.z, 1e-4f)

            // 3. Add bulb 2 -> detected as TOPOLOGY_CHANGED
            responseBody.set("""{"data":[{"id":"area-1","metadata":{"name":"Salon"},"channels":[
                {"channel_id":0,"position":{"x":0.75,"y":-0.7,"z":-0.3}},
                {"channel_id":1,"position":{"x":0.64,"y":0.9,"z":0.22}},
                {"channel_id":2,"position":{"x":-0.9,"y":0.1,"z":0.4}}
            ]}]}""")
            val p3 = LiveVisualizer.extractChannelPositions(hue.area("area-1")!!.channels)
            assertEquals(LiveVisualizer.LayoutChange.TOPOLOGY_CHANGED, LiveVisualizer.detectLayoutChange(p2, p3))

            // 4. Unsafe IDs rejected client-side without hitting the bridge
            val hitsBeforeUnsafe = hitCount.get()
            for (badId in listOf("", "   ", "../device", "a/b", "a?k=v", "a#x")) {
                assertNull("Expected null for unsafe id '$badId'", hue.area(badId))
            }
            assertEquals(hitsBeforeUnsafe, hitCount.get())

            // 5. HTTP 500 and invalid JSON fail gracefully
            responseCode.set(500)
            responseBody.set("boom")
            assertNull(hue.area("area-1"))
            responseCode.set(200)
            responseBody.set("{not json")
            assertNull(hue.area("area-1"))
        } finally {
            alive.set(false)
            runCatching { server.close() }
            runCatching { thread.join(1000) }
        }
    }

    @Test
    fun toJsonReportsIntermissionActiveOnlyWhileSyncing() {
        val viz = LiveVisualizer(nanoClock = { 0L }, wallClockMs = { 1000L })
        assertFalse(viz.toJson("SYNCING").getBoolean("intermissionActive"))
        assertTrue(viz.toJson("SYNCING", intermissionActive = true).getBoolean("intermissionActive"))
        assertFalse(viz.toJson("IDLE", intermissionActive = true).getBoolean("intermissionActive"))
        assertFalse(viz.toJson("WAITING", intermissionActive = true).getBoolean("intermissionActive"))
    }

    private fun jsonIntList(arr: JSONArray): List<Int> =
        (0 until arr.length()).map { arr.getInt(it) }
}
