package io.github.doc_clemens.ambihue

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TuningUnitTest {
    private val eps = 1e-4f
    private val trailingLight = "Mur TV amp droite "

    // ---------------------------------------------------------------- PrefClassifier
    @Test
    fun prefClassifierSeparatesWakeMapperAndRestartKeys() {
        assertEquals(PrefImpact.RESTART_SESSION, PrefClassifier.classify(null))
        assertEquals(PrefImpact.RESTART_SESSION, PrefClassifier.classify("area_id"))
        assertEquals(PrefImpact.RESTART_SESSION, PrefClassifier.classify("strip_mode"))
        assertEquals(PrefImpact.RESTART_SESSION, PrefClassifier.classify("bridge_ip"))
        assertEquals(PrefImpact.REBUILD_MAPPER, PrefClassifier.classify("spread"))
        assertEquals(PrefImpact.REBUILD_MAPPER, PrefClassifier.classify("tv_width_cm"))
        assertEquals(PrefImpact.REBUILD_MAPPER, PrefClassifier.classify("flip_right"))
        assertEquals(PrefImpact.REBUILD_MAPPER, PrefClassifier.classify("flip_bottom"))
        assertEquals(PrefImpact.REBUILD_MAPPER, PrefClassifier.classify("lights"))
        assertEquals(PrefImpact.WAKE_ONLY, PrefClassifier.classify("brightness"))
        assertEquals(PrefImpact.WAKE_ONLY, PrefClassifier.classify("white_brightness"))
        assertEquals(PrefImpact.WAKE_ONLY, PrefClassifier.classify("gamma"))
        assertEquals(PrefImpact.WAKE_ONLY, PrefClassifier.classify("fps"))
        assertEquals(PrefImpact.WAKE_ONLY, PrefClassifier.classify("min_brightness"))
        assertEquals(PrefImpact.WAKE_ONLY, PrefClassifier.classify("preserve_hue"))
        assertEquals(PrefImpact.WAKE_ONLY, PrefClassifier.classify("night_enabled"))
        assertEquals(PrefImpact.WAKE_ONLY, PrefClassifier.classify("intermission_enabled"))
        assertEquals(PrefImpact.WAKE_ONLY, PrefClassifier.classify("intermission_delay_sec"))
        assertEquals(PrefImpact.WAKE_ONLY, PrefClassifier.classify("intermission_brightness"))
        assertEquals(PrefImpact.WAKE_ONLY, PrefClassifier.classify("intermission_zone"))
        assertEquals(PrefImpact.WAKE_ONLY, PrefClassifier.classify("active_preset"))
        assertEquals(PrefImpact.NONE, PrefClassifier.classify("web_token"))
        assertEquals(PrefImpact.NONE, PrefClassifier.classify("unknown_key"))
    }

    // ---------------------------------------------------------------- NightSchedule
    @Test
    fun nightScheduleHandlesOvernightAndSameDayWindowsAndEdgeCases() {
        val overnight = NightConfig(enabled = true, startMin = 22 * 60 + 30, endMin = 7 * 60, brightnessScale = 0.6f, whiteScale = 0.5f)
        assertFalse(NightSchedule.isActive(22 * 60 + 29, overnight))
        assertTrue(NightSchedule.isActive(22 * 60 + 30, overnight))
        assertTrue(NightSchedule.isActive(0, overnight))
        assertTrue(NightSchedule.isActive(6 * 60 + 59, overnight))
        assertFalse(NightSchedule.isActive(7 * 60, overnight))
        assertEquals(0.6f to 0.5f, NightSchedule.effectiveMultipliers(23 * 60, overnight))
        assertEquals(1f to 1f, NightSchedule.effectiveMultipliers(12 * 60, overnight))

        val sameDay = NightConfig(enabled = true, startMin = 13 * 60, endMin = 15 * 60, brightnessScale = 0.5f, whiteScale = 0.25f)
        assertFalse(NightSchedule.isActive(12 * 60 + 59, sameDay))
        assertTrue(NightSchedule.isActive(13 * 60, sameDay))
        assertFalse(NightSchedule.isActive(15 * 60, sameDay))

        // Empty window (start == end) must never dim 24/7
        val empty = NightConfig(enabled = true, startMin = 22 * 60, endMin = 22 * 60)
        assertFalse(NightSchedule.isActive(22 * 60, empty))
        assertFalse(NightSchedule.isActive(3 * 60, empty))

        // Disabled schedule ignores matching time
        assertFalse(NightSchedule.isActive(23 * 60, overnight.copy(enabled = false)))
        assertEquals(1f to 1f, NightSchedule.effectiveMultipliers(23 * 60, overnight.copy(enabled = false)))

        // NaN multipliers fall back safely
        val nanCfg = overnight.copy(brightnessScale = Float.NaN, whiteScale = Float.POSITIVE_INFINITY)
        assertEquals(1f to 1f, NightSchedule.effectiveMultipliers(23 * 60, nanCfg))

        // Out-of-bounds clamping
        assertEquals(0.1f to 0f, NightSchedule.effectiveMultipliers(23 * 60, overnight.copy(brightnessScale = 0f, whiteScale = -1f)))
    }

    @Test
    fun nightScheduleParsesAndFormatsTimesStrictly() {
        assertEquals(22 * 60 + 30, NightSchedule.parseTimeMinutes("22:30"))
        assertEquals(7 * 60 + 5, NightSchedule.parseTimeMinutes(" 7:05 "))
        assertEquals(0, NightSchedule.parseTimeMinutes("00:00"))
        assertEquals(1439, NightSchedule.parseTimeMinutes("23:59"))
        assertNull(NightSchedule.parseTimeMinutes(null))
        assertNull(NightSchedule.parseTimeMinutes(""))
        assertNull(NightSchedule.parseTimeMinutes("24:00"))
        assertNull(NightSchedule.parseTimeMinutes("12:60"))
        assertNull(NightSchedule.parseTimeMinutes("abc"))
        assertNull(NightSchedule.parseTimeMinutes("12:3"))

        assertEquals("00:00", NightSchedule.formatTimeMinutes(-50))
        assertEquals("07:05", NightSchedule.formatTimeMinutes(7 * 60 + 5))
        assertEquals("22:30", NightSchedule.formatTimeMinutes(22 * 60 + 30))
        assertEquals("23:59", NightSchedule.formatTimeMinutes(9999))
    }

    // ---------------------------------------------------------------- LightControl
    @Test
    fun lightControlPreservesTrailingSpaceAndStripGeometry() {
        val initial = JSONObject().put(
            trailingLight,
            JSONObject().put("lengthCm", 200).put("fade", true).put("reverse", true).put("v", -1.15)
        )
        val merged = LightControl.mergeLightPatch(initial, trailingLight, enabled = false, gain = 0.75f)
        val entry = merged.getJSONObject(trailingLight)
        assertFalse(merged.has(trailingLight.trim()))
        assertEquals(200, entry.getInt("lengthCm"))
        assertTrue(entry.getBoolean("fade"))
        assertTrue(entry.getBoolean("reverse"))
        assertEquals(-1.15, entry.getDouble("v"), 1e-4)
        assertFalse(entry.getBoolean("enabled"))
        assertEquals(0.75, entry.getDouble("gain"), 1e-4)

        // Blank name is ignored safely
        val unchanged = LightControl.mergeLightPatch(merged, "   ", enabled = false, gain = 0.2f)
        assertEquals(1, unchanged.length())
    }

    @Test
    fun lightControlFastPathAndOverridesAndSanitization() {
        val channels = mapOf(0 to floatArrayOf(0.8f, 0.4f, 0.2f), 1 to floatArrayOf(0.6f, 0.6f, 0.6f))
        val names = mapOf(0 to trailingLight, 1 to "Mur gauche Amp Gauche")

        // No overrides -> exact same map reference (zero allocation fast path)
        assertSame(channels, LightControl.applyToChannels(channels, names, JSONObject()))
        assertSame(channels, LightControl.applyToChannels(channels, names, null))

        // Corrupt JSON entries ignored cleanly
        val cfg = JSONObject()
            .put("badString", "oops")
            .put("badNull", JSONObject.NULL)
            .put(trailingLight, JSONObject().put("enabled", false).put("gain", 0.9))
            .put("Mur gauche Amp Gauche", JSONObject().put("gain", 0.5))
        val out = LightControl.applyToChannels(channels, names, cfg)
        assertEquals(0f, out.getValue(0)[0], eps)
        assertEquals(0f, out.getValue(0)[1], eps)
        assertEquals(0f, out.getValue(0)[2], eps)
        assertEquals(0.3f, out.getValue(1)[0], eps)
        assertEquals(0.3f, out.getValue(1)[1], eps)
        assertEquals(0.3f, out.getValue(1)[2], eps)

        // Gradient helper
        val pts = listOf(floatArrayOf(0.8f, 0.4f, 0.2f), floatArrayOf(1f, 1f, 1f))
        val (enOff, ptsOff) = LightControl.applyToGradientLight(trailingLight, pts, cfg)
        assertFalse(enOff)
        assertEquals(0f, ptsOff[0][0], eps)
        val (enGain, ptsGain) = LightControl.applyToGradientLight("Mur gauche Amp Gauche", pts, cfg)
        assertTrue(enGain)
        assertEquals(0.4f, ptsGain[0][0], eps)
        assertEquals(0.5f, ptsGain[1][2], eps)

        // Sanitization clamps gain, keeps trailing spaces, drops invalid types & enforces MAX_LIGHTS
        val dirty = JSONObject()
            .put(trailingLight, JSONObject().put("gain", 99.0).put("enabled", "yes").put("lengthCm", 200))
            .put("   ", JSONObject().put("gain", 0.5))
            .put("notObj", 42)
        val sanitized = LightControl.sanitizeLightsJson(dirty)
        assertEquals(1, sanitized.length())
        assertTrue(sanitized.has(trailingLight))
        assertEquals(1.5, sanitized.getJSONObject(trailingLight).getDouble("gain"), 1e-4)
        assertFalse(sanitized.getJSONObject(trailingLight).has("enabled"))
        assertEquals(200.0, sanitized.getJSONObject(trailingLight).getDouble("lengthCm"), 1e-4)

        val tooMany = JSONObject()
        for (i in 0 until 80) tooMany.put("L$i", JSONObject().put("gain", 0.8))
        assertEquals(LightControl.MAX_LIGHTS, LightControl.sanitizeLightsJson(tooMany).length())
    }

    // ---------------------------------------------------------------- Presets
    @Test
    fun presetsApplySaveOverwriteDeleteAndDivergence() {
        val sp = InMemorySharedPreferences()
        val prefs = Prefs(sp)
        prefs.bridgeIp = "192.168.1.187"
        prefs.mode = "always"
        prefs.nightEnabled = true
        prefs.lights = JSONObject().put(trailingLight, JSONObject().put("gain", 0.7))

        val cinema = Presets.find("cinema", prefs.customPresets)!!
        Presets.apply(cinema, prefs)
        assertEquals("cinema", Presets.resolveActivePreset(prefs))
        assertEquals(1.35f, prefs.brightness, eps)
        assertEquals(0.30f, prefs.whiteBrightness, eps)
        assertEquals(0.02f, prefs.minBrightness, eps)
        // Ambilight Max built-in preset exists, applies cleanly, and cannot be deleted
        val ambiMax = Presets.find("ambilight_max", prefs.customPresets)!!
        assertTrue(ambiMax.builtin)
        assertEquals("Ambilight Max", ambiMax.nameFr)
        Presets.apply(ambiMax, prefs)
        assertEquals("ambilight_max", Presets.resolveActivePreset(prefs))
        assertEquals(1.45f, prefs.brightness, eps)
        assertEquals(0.85f, prefs.whiteBrightness, eps)
        assertEquals(1.1f, prefs.gamma, eps)
        assertEquals(150, prefs.smoothingMs)
        var threwDeleteAmbiMax = false
        try { Presets.deleteCustom("ambilight_max", prefs) } catch (_: IllegalArgumentException) { threwDeleteAmbiMax = true }
        assertTrue(threwDeleteAmbiMax)
        // Restore cinema for subsequent checks
        Presets.apply(cinema, prefs)
        // Must never alter pairing, mode, night or lights
        assertEquals("192.168.1.187", prefs.bridgeIp)
        assertEquals("always", prefs.mode)
        assertTrue(prefs.nightEnabled)
        assertEquals(0.7, prefs.lights.getJSONObject(trailingLight).getDouble("gain"), 1e-4)

        // Modifying a slider clears activePreset
        prefs.brightness = 1.1f
        assertNull(Presets.resolveActivePreset(prefs))

        // Save custom preset with French accents
        val saved = Presets.saveCustom("Soirée Écran", prefs)
        assertEquals("u_soiree_ecran", saved.id)
        assertEquals("u_soiree_ecran", Presets.resolveActivePreset(prefs))

        // Blank name rejected
        var threwBlank = false
        try { Presets.saveCustom("   ", prefs) } catch (_: IllegalArgumentException) { threwBlank = true }
        assertTrue(threwBlank)

        // Overwriting same custom ID succeeds
        prefs.gamma = 2.2f
        val overwritten = Presets.saveCustom("Soirée Écran", prefs)
        assertEquals(saved.id, overwritten.id)
        assertEquals(2.2f, overwritten.gamma, eps)

        // Deleting builtin rejected
        var threwBuiltin = false
        try { Presets.deleteCustom("cinema", prefs) } catch (_: IllegalArgumentException) { threwBuiltin = true }
        assertTrue(threwBuiltin)

        // Delete missing returns false
        assertFalse(Presets.deleteCustom("u_missing", prefs))

        // Delete custom succeeds and clears activePreset
        assertTrue(Presets.deleteCustom(saved.id, prefs))
        assertNull(Presets.resolveActivePreset(prefs))
        assertNull(Presets.find(saved.id, prefs.customPresets))

        // Cap at MAX_CUSTOM_PRESETS
        for (i in 1..Presets.MAX_CUSTOM_PRESETS) {
            Presets.saveCustom("P$i", prefs)
        }
        var threwMax = false
        try { Presets.saveCustom("Overflow", prefs) } catch (_: IllegalStateException) { threwMax = true }
        assertTrue(threwMax)
    }

    // ---------------------------------------------------------------- ConfigCodec
    @Test
    fun configCodecExportExcludesSecretsAndRoundTrips() {
        val src = Prefs(InMemorySharedPreferences()).apply {
            tvHost = "192.168.1.25"
            tvUser = "secret-tv-user"
            tvPass = "secret-tv-pass"
            bridgeIp = "192.168.1.187"
            appKey = "secret-app-key"
            clientKey = "secret-client-key"
            areaId = "area-123"
            areaName = "Coin télé"
            mode = "always"
            stripMode = "precise"
            brightness = 1.35f
            whiteBrightness = 0.30f
            saturation = 1.35f
            gamma = 1.6f
            smoothingMs = 250
            sceneCut = 0.55f
            spread = 0.45f
            fps = 20
            minBrightness = 0.03f
            minBrightnessWarm = false
            nightEnabled = true
            nightStartMin = 23 * 60 + 15
            nightEndMin = 6 * 60 + 45
            nightBrightnessScale = 0.55f
            nightWhiteScale = 0.40f
            flipRight = true
            flipBottom = true
            tvWidthCm = 144
            lights = JSONObject().put(trailingLight, JSONObject().put("gain", 0.65).put("enabled", true))
        }
        Presets.saveCustom("Film", src)

        val exported = ConfigCodec.exportJson(src)
        val raw = exported.toString()
        for (forbidden in listOf("tvUser", "tvPass", "appKey", "clientKey", "webToken", "bridgeIp", "tvHost", "areaId", "areaName", "secret-tv-user", "secret-app-key", "secret-client-key")) {
            assertFalse("export must not leak $forbidden", raw.contains(forbidden))
        }

        val dst = Prefs(InMemorySharedPreferences()).apply {
            tvUser = "keep-me"
            appKey = "keep-key"
        }
        val res = ConfigCodec.importJson(raw, dst)
        assertTrue(res.appliedKeys.isNotEmpty())
        assertEquals("keep-me", dst.tvUser)
        assertEquals("keep-key", dst.appKey)
        assertEquals("always", dst.mode)
        assertEquals("precise", dst.stripMode)
        assertEquals(1.35f, dst.brightness, eps)
        assertEquals(0.30f, dst.whiteBrightness, eps)
        assertEquals(20, dst.fps)
        assertEquals(0.03f, dst.minBrightness, eps)
        assertFalse(dst.minBrightnessWarm)
        assertTrue(dst.nightEnabled)
        assertEquals(23 * 60 + 15, dst.nightStartMin)
        assertEquals(6 * 60 + 45, dst.nightEndMin)
        assertEquals(0.55f, dst.nightBrightnessScale, eps)
        assertEquals(0.40f, dst.nightWhiteScale, eps)
        assertTrue(dst.flipRight)
        assertTrue(dst.flipBottom)
        assertEquals(144, dst.tvWidthCm)
        assertEquals(0.65, dst.lights.getJSONObject(trailingLight).getDouble("gain"), 1e-4)
        assertNotNull(Presets.find("u_film", dst.customPresets))
    }

    @Test
    fun configCodecSupportsPythonPrototypeAndRejectsBadInputsAtomically() {
        val prefs = Prefs(InMemorySharedPreferences()).apply {
            brightness = 1.2f
            whiteBrightness = 0.4f
        }
        val proto = """
            {
              "brightness": 1.35,
              "white_brightness": null,
              "saturation": 1.4,
              "gamma": 1.6,
              "smoothing_ms": 250,
              "scene_cut": 0.55,
              "spread": 0.5,
              "fps": 18,
              "right_zero_at_bottom": false,
              "tv_user": "should-be-ignored"
            }
        """.trimIndent()
        val res = ConfigCodec.importJson(proto, prefs)
        assertTrue(res.appliedKeys.contains("whiteBrightness"))
        assertEquals(1.35f, prefs.brightness, eps)
        // white_brightness: null clears override so it follows brightness
        assertEquals(1.35f, prefs.whiteBrightness, eps)
        assertEquals(1.4f, prefs.saturation, eps)
        assertEquals(250, prefs.smoothingMs)
        assertEquals(18, prefs.fps)
        assertTrue(prefs.flipRight)
        assertNull(prefs.tvUser)

        // Malformed / empty / unsupported JSON throws and leaves prefs untouched
        val before = prefs.brightness
        for (bad in listOf(null, "", "  ", "[]", "{broken", """{"foo":"bar"}""")) {
            var threw = false
            try { ConfigCodec.importJson(bad, prefs) } catch (_: IllegalArgumentException) { threw = true }
            assertTrue("expected rejection for: $bad", threw)
            assertEquals(before, prefs.brightness, eps)
        }
    }

    // ---------------------------------------------------------------- Prefs & Mapper edge cases
    @Test
    fun prefsDefendsAgainstCorruptedNanAndDefaults() {
        val sp = InMemorySharedPreferences()
        sp.putRawForTest("brightness", Float.NaN)
        sp.putRawForTest("min_brightness", Float.POSITIVE_INFINITY)
        val prefs = Prefs(sp)
        assertEquals(1f, prefs.brightness, eps)
        assertEquals(0f, prefs.minBrightness, eps)
        assertTrue(prefs.minBrightnessWarm)
        assertFalse(prefs.nightEnabled)
    }

    @Test
    fun mapperHandlesFlipsInvalidPositionsZeroWidthAndMissing3SideZones() {
        val topo4 = JSONObject().put("left", 3).put("top", 8).put("right", 3).put("bottom", 9)
        val channels = JSONArray()
            .put(JSONObject().put("channel_id", 0).put("position", JSONObject().put("x", 0.9).put("z", 0.8)))
            .put(JSONObject().put("channel_id", 1).put("position", JSONObject().put("x", 0.0).put("z", -1.0)))
            .put(JSONObject().put("channel_id", 2)) // missing position -> skipped safely
            .put(JSONObject().put("position", JSONObject().put("x", 0.0).put("z", 0.0))) // missing id -> skipped

        val mNormal = Mapper(topo4, channels, mapOf(0 to "R", 1 to "B"), JSONObject(), tvWidthCm = 0, spread = Float.NaN, flipRight = false, flipBottom = false)
        val mFlipped = Mapper(topo4, channels, mapOf(0 to "R", 1 to "B"), JSONObject(), tvWidthCm = 0, spread = 0.45f, flipRight = true, flipBottom = true)
        assertEquals(setOf(0, 1), mNormal.channelIds)
        assertNull(Mapper.stripExtent(JSONObject().put("lengthCm", 200), 0))

        val cols = mapOf(
            ("right" to 2) to floatArrayOf(1f, 0f, 0f),
            ("right" to 0) to floatArrayOf(0f, 0f, 1f),
            ("bottom" to 0) to floatArrayOf(0f, 1f, 0f),
            ("bottom" to 8) to floatArrayOf(1f, 1f, 0f),
        )
        val outN = mNormal.map(cols).getValue(0)
        val outF = mFlipped.map(cols).getValue(0)
        assertTrue("right flip should swap top/bottom weights (normal r=${outN[0]}, flipped r=${outF[0]})", outN[0] > outF[0])

        // 3-sided TV missing top & right zones must never crash
        val topo3 = JSONObject().put("left", 3).put("top", 4).put("right", 3).put("bottom", 0)
        val m3 = Mapper(topo3, channels, emptyMap(), JSONObject(), tvWidthCm = 122)
        val out3 = m3.map(mapOf(("left" to 0) to floatArrayOf(0.5f, 0.2f, 0.1f)))
        assertTrue(out3.getValue(1)[0].isFinite())
    }

    @Test
    fun prefsPreserveHueAndRotateWebTokenAndCodecRoundTrip() {
        val prefs = Prefs(InMemorySharedPreferences())
        assertFalse(prefs.preserveHue)

        val t1 = prefs.webToken
        assertTrue(Regex("^[0-9a-f]{32}$").matches(t1))
        val t2 = prefs.rotateWebToken()
        assertTrue(Regex("^[0-9a-f]{32}$").matches(t2))
        assertFalse("rotated token must differ", t1 == t2)
        assertEquals(t2, prefs.webToken)

        // ConfigCodec exports and imports preserveHue (camelCase & snake_case) without leaking webToken
        prefs.preserveHue = true
        val exported = ConfigCodec.exportJson(prefs).toString()
        assertTrue(exported.contains("\"preserveHue\":true"))
        assertFalse("must never leak rotated token", exported.contains(t2))

        val dst1 = Prefs(InMemorySharedPreferences())
        ConfigCodec.importJson(exported, dst1)
        assertTrue(dst1.preserveHue)

        val dst2 = Prefs(InMemorySharedPreferences())
        val res = ConfigCodec.importJson("""{"preserve_hue": true}""", dst2)
        assertTrue(res.appliedKeys.contains("preserveHue"))
        assertTrue(dst2.preserveHue)
    }

    @Test
    fun concurrentWebTokenInitializationReturnsSingleSharedToken() {
        val sp = InMemorySharedPreferences()
        val prefs = Prefs(sp)
        val gate = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(8)
        val results = java.util.Collections.synchronizedSet(HashSet<String>())
        repeat(8) {
            Thread {
                gate.await()
                results.add(prefs.webToken)
                done.countDown()
            }.start()
        }
        gate.countDown()
        assertTrue(done.await(3, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(1, results.size)
        assertTrue(Regex("^[0-9a-f]{32}$").matches(results.single()))
    }

    @Test
    fun presetsApplyCommitsAllTuningKeysAtomically() {
        val raw = InMemorySharedPreferences()
        val editCount = java.util.concurrent.atomic.AtomicInteger(0)
        val counting = object : android.content.SharedPreferences by raw {
            override fun edit(): android.content.SharedPreferences.Editor {
                val inner = raw.edit()
                return object : android.content.SharedPreferences.Editor by inner {
                    override fun putString(key: String?, value: String?) = apply { inner.putString(key, value) }
                    override fun putInt(key: String?, value: Int) = apply { inner.putInt(key, value) }
                    override fun putLong(key: String?, value: Long) = apply { inner.putLong(key, value) }
                    override fun putFloat(key: String?, value: Float) = apply { inner.putFloat(key, value) }
                    override fun putBoolean(key: String?, value: Boolean) = apply { inner.putBoolean(key, value) }
                    override fun remove(key: String?) = apply { inner.remove(key) }
                    override fun clear() = apply { inner.clear() }
                    override fun apply() {
                        editCount.incrementAndGet()
                        inner.apply()
                    }
                }
            }
        }
        val prefs = Prefs(counting)
        Presets.apply(Presets.find("cinema", null)!!, prefs)
        assertEquals("Presets.apply should issue a single Editor.apply()", 1, editCount.get())
        assertEquals(1.35f, prefs.brightness, eps)
        assertEquals(0.30f, prefs.whiteBrightness, eps)
        assertEquals("cinema", prefs.activePreset)
    }

    @Test
    fun prefsToggleModeRemembersLastActiveModeAndRejectsInvalid() {
        val sp = InMemorySharedPreferences()
        val prefs = Prefs(sp)
        assertEquals("ambilight", prefs.mode)
        assertEquals("ambilight", prefs.lastActiveMode)

        // Default toggle: ambilight -> off -> ambilight
        assertEquals("off", prefs.toggleMode())
        assertEquals("ambilight", prefs.lastActiveMode)
        assertEquals("ambilight", prefs.toggleMode("toggle"))

        // Switch to always, pause, then resume restores always
        assertEquals("always", prefs.toggleMode("always"))
        assertEquals("always", prefs.lastActiveMode)
        assertEquals("off", prefs.toggleMode("pause"))
        assertEquals("always", prefs.toggleMode("resume"))
        assertEquals("off", prefs.toggleMode("off"))
        assertEquals("always", prefs.toggleMode("on"))

        // Explicit mode switch works from off
        assertEquals("off", prefs.toggleMode("off"))
        assertEquals("ambilight", prefs.toggleMode("ambilight"))

        // Corrupted last_active_mode falls back safely to ambilight
        sp.edit().putString("last_active_mode", "bogus").putString("mode", "off").apply()
        assertEquals("ambilight", prefs.lastActiveMode)
        assertEquals("ambilight", prefs.toggleMode("resume"))

        // Invalid action throws without mutating state
        var threw = false
        try { prefs.toggleMode("invalid") } catch (_: IllegalArgumentException) { threw = true }
        assertTrue(threw)
        assertEquals("ambilight", prefs.mode)
    }

    @Test
    fun presetsCycleAdvancesThroughBuiltinsAndCustomAndWraps() {
        val sp = InMemorySharedPreferences()
        val prefs = Prefs(sp)
        prefs.brightness = 1.23f
        val custom = Presets.saveCustom("Match Soir", prefs)
        val all = Presets.all(prefs.customPresets)
        assertTrue(all.size >= 4)
        assertEquals(custom.id, Presets.resolveActivePreset(prefs))

        // Currently on last (custom) -> wraps to first builtin
        val wrapped = Presets.cyclePreset(prefs)
        assertEquals(all.first().id, wrapped.id)
        assertEquals(all.first().id, Presets.resolveActivePreset(prefs))

        // Advance to second builtin
        val second = Presets.cyclePreset(prefs)
        assertEquals(all[1].id, second.id)

        // When sliders diverged (activePreset == null), cycle starts from index 0
        prefs.brightness = 1.49f
        assertEquals(null, Presets.resolveActivePreset(prefs))
        val fromDiverged = Presets.cyclePreset(prefs)
        assertEquals(all.first().id, fromDiverged.id)
    }

    @Test
    fun aesGcmSecretCipherEncryptsDecryptsRejectsTamperAndMigratesPlaintextPrefs() {
        val rawKey = ByteArray(32) { (it * 7 + 3).toByte() }
        val key = javax.crypto.spec.SecretKeySpec(rawKey, "AES")
        val cipher = AesGcmSecretCipher({ key })
        val sp = InMemorySharedPreferences()

        // Seed legacy plaintext secret before enabling encryption
        sp.edit().putString("app_key", "legacy-hue-key").apply()

        val prefs = Prefs(sp, cipher)
        // Transparent read + one-time migration into encrypted form
        assertEquals("legacy-hue-key", prefs.appKey)
        val migratedRaw = sp.getString("app_key", null)!!
        assertTrue("expected encrypted prefix, got $migratedRaw", migratedRaw.startsWith(AesGcmSecretCipher.PREFIX))
        assertFalse("plaintext must no longer be present in SharedPreferences", migratedRaw.contains("legacy-hue-key"))

        // Writing new secrets encrypts them at rest and decrypts accurately
        prefs.clientKey = "0123456789abcdef0123456789abcdef"
        prefs.tvUser = "tv-user-1"
        prefs.tvPass = "tv-pass-1"
        val tok = prefs.webToken
        for (k in listOf("client_key", "tv_user", "tv_pass", "web_token")) {
            val stored = sp.getString(k, null)!!
            assertTrue("expected $k encrypted", stored.startsWith(AesGcmSecretCipher.PREFIX))
        }
        assertEquals("0123456789abcdef0123456789abcdef", prefs.clientKey)
        assertEquals("tv-user-1", prefs.tvUser)
        assertEquals("tv-pass-1", prefs.tvPass)
        assertEquals(tok, prefs.webToken)

        // Tampered ciphertext fails authentication and returns null safely
        assertNull(cipher.decrypt(migratedRaw.dropLast(4) + "AAAA"))
        assertNull(cipher.decrypt("not-encrypted"))

        // Cert pin normalization and reset cleanup
        val validPin = "a".repeat(64)
        prefs.hueCertPin = validPin.uppercase()
        prefs.tvCertPin = "invalid-pin"
        assertEquals(validPin, prefs.hueCertPin)
        assertNull(prefs.tvCertPin)
        prefs.resetHuePairing()
        assertNull(prefs.hueCertPin)
    }

    @Test
    fun presetImportRejectsHostileIdsAndMergeLightPatchEnforcesBounds() {
        val prefs = Prefs(InMemorySharedPreferences())
        val payload = JSONObject().put(
            "customPresets",
            JSONObject()
                .put("u_valid_hdr", JSONObject().put("nameFr", "HDR").put("brightness", 1.2))
                .put("'; rm -rf / #", JSONObject().put("nameFr", "Evil").put("brightness", 1.0))
                .put("../traversal", JSONObject().put("nameFr", "Bad").put("brightness", 1.0))
                .put("u_ok_2", JSONObject().put("nameFr", "OK2").put("brightness", 0.9)),
        )
        ConfigCodec.importJson(payload, prefs)
        val ids = Presets.parseCustom(prefs.customPresets).map { it.id }.toSet()
        assertEquals(setOf("u_valid_hdr", "u_ok_2"), ids)

        // mergeLightPatch caps at MAX_LIGHTS and rejects names > MAX_LIGHT_NAME_LEN
        var lights = JSONObject()
        for (i in 0 until LightControl.MAX_LIGHTS + 10) {
            lights = LightControl.mergeLightPatch(lights, "Light $i", enabled = true, gain = 0.8f)
        }
        assertEquals(LightControl.MAX_LIGHTS, lights.length())
        // Updating an existing light still succeeds when at capacity
        lights = LightControl.mergeLightPatch(lights, "Light 0", enabled = false, gain = 0.5f)
        assertEquals(LightControl.MAX_LIGHTS, lights.length())
        assertFalse(lights.getJSONObject("Light 0").getBoolean("enabled"))
        // Oversized light name ignored
        val over = LightControl.mergeLightPatch(JSONObject(), "X".repeat(LightControl.MAX_LIGHT_NAME_LEN + 1), true, 1f)
        assertEquals(0, over.length())
    }

    @Test
    fun prefsCachesDecryptedSecretsInMemoryAndInvalidatesOnWriteOrReset() {
        val keyBytes = ByteArray(32) { (it + 7).toByte() }
        val inner = AesGcmSecretCipher({ javax.crypto.spec.SecretKeySpec(keyBytes, "AES") })
        val decryptCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val encryptCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val countingCipher = object : SecretCipher {
            override fun encrypt(plaintext: String): String {
                encryptCalls.incrementAndGet()
                return inner.encrypt(plaintext)
            }
            override fun decrypt(ciphertext: String): String? {
                decryptCalls.incrementAndGet()
                return inner.decrypt(ciphertext)
            }
        }
        val sp = InMemorySharedPreferences()
        // Pre-seed encrypted values as if persisted from a previous launch
        sp.edit().putString("tv_user", inner.encrypt("user-a")).putString("tv_pass", inner.encrypt("pass-a")).apply()

        val prefs = Prefs(sp, countingCipher)
        repeat(10) {
            assertEquals("user-a", prefs.tvUser)
            assertEquals("pass-a", prefs.tvPass)
            assertTrue(prefs.tvPaired)
        }
        assertEquals("expected only 2 decrypt calls total (1 per key), got ${decryptCalls.get()}", 2, decryptCalls.get())

        // Writing a new secret updates cache immediately without extra decrypt
        prefs.tvUser = "user-b"
        assertEquals("user-b", prefs.tvUser)
        assertEquals(2, decryptCalls.get())
        assertEquals(1, encryptCalls.get())

        // Reset clears cached values
        prefs.resetTvPairing()
        assertNull(prefs.tvUser)
        assertFalse(prefs.tvPaired)
    }

    // ---------------------------------------------------------------- IntermissionController ("Mode Entracte")
    @Test
    fun intermissionDetectsFrozenFrameIgnoresSlowFadesAndTogglesSmoothly() {
        var nowNs = 1_000_000_000L
        val ctrl = IntermissionController { nowNs }
        val cfg = IntermissionConfig(enabled = true, delaySec = 5, brightness = 0.40f, zone = IntermissionConfig.ZONE_REAR)
        val pausedFrame = mapOf(("left" to 0) to floatArrayOf(0.20f, 0.10f, 0.30f), ("right" to 0) to floatArrayOf(0.10f, 0.25f, 0.15f))
        val positions = mapOf(
            0 to LiveVisualizer.ChannelPos(x = -0.3f, y = 0.95f, z = 0.6f), // TV wall
            1 to LiveVisualizer.ChannelPos(x = 0.3f, y = 0.95f, z = 0.6f),  // TV wall (trailing space)
            2 to LiveVisualizer.ChannelPos(x = -0.3f, y = -0.95f, z = 0.6f), // Rear sofa
            3 to LiveVisualizer.ChannelPos(x = 0.3f, y = -0.95f, z = 0.6f),  // Rear sofa (disabled)
        )
        val names = mapOf(
            0 to "Mur TV amp Gauche",
            1 to trailingLight,
            2 to "Mur canapé Amp Gauche",
            3 to "Mur canapé Amp Droite",
        )
        val overrides = mapOf("Mur canapé Amp Droite" to LightTuning(enabled = false, gain = 1f))
        val baseChannels = mapOf(
            0 to floatArrayOf(0.05f, 0.10f, 0.20f),
            1 to floatArrayOf(0.05f, 0.10f, 0.20f),
            2 to floatArrayOf(0.02f, 0.04f, 0.06f),
            3 to floatArrayOf(0.00f, 0.00f, 0.00f),
        )

        // Initial frame & idle fast-path returns exact reference (zero allocation)
        ctrl.observeFrame(pausedFrame, nowNs)
        assertEquals(0f, ctrl.step(cfg, nowNs), eps)
        assertFalse(ctrl.isActive)
        assertSame(baseChannels, ctrl.applyToChannels(baseChannels, positions, names, overrides, cfg, reuseOutput = true))

        // Slow cumulative fade (0.005/step across 6 seconds) must NOT falsely trigger intermission
        var fadeLevel = 0.20f
        repeat(12) {
            nowNs += 500_000_000L
            fadeLevel += 0.005f
            val slowFrame = mapOf(("left" to 0) to floatArrayOf(fadeLevel, 0.10f, 0.30f), ("right" to 0) to floatArrayOf(0.10f, 0.25f, 0.15f))
            ctrl.observeFrame(slowFrame, nowNs)
            assertEquals(0f, ctrl.step(cfg, nowNs), eps)
            assertFalse(ctrl.isActive)
        }

        // Now freeze picture with minor +/-0.004 compression jitter (< STATIC_EPS) for 5s
        ctrl.observeFrame(pausedFrame, nowNs)
        ctrl.step(cfg, nowNs)
        repeat(10) { i ->
            nowNs += 500_000_000L
            val jitter = if (i % 2 == 0) 0.004f else -0.004f
            val jittered = mapOf(
                ("left" to 0) to floatArrayOf(0.20f + jitter, 0.10f, 0.30f),
                ("right" to 0) to floatArrayOf(0.10f, 0.25f - jitter, 0.15f),
            )
            ctrl.observeFrame(jittered, nowNs)
            ctrl.step(cfg, nowNs)
        }
        // Delay just reached (5.0s); advance 1.5s to complete smooth ramp-in
        repeat(3) {
            nowNs += 500_000_000L
            ctrl.observeFrame(pausedFrame, nowNs)
            ctrl.step(cfg, nowNs)
        }
        assertEquals(1f, ctrl.blend, eps)
        assertTrue(ctrl.isActive)

        // Rear-only mode lights channel 2 (rear enabled), keeps TV wall (0, 1) untouched, keeps disabled rear (3) off
        val out1 = ctrl.applyToChannels(baseChannels, positions, names, overrides, cfg, reuseOutput = true)
        assertEquals(0.05f, out1[0]!![0], eps)
        assertEquals(0.20f, out1[1]!![2], eps)
        assertEquals(0.40f, out1[2]!![0], eps)
        assertEquals(0.40f * 0.72f, out1[2]!![1], eps)
        assertEquals(0.40f * 0.42f, out1[2]!![2], eps)
        assertEquals(0.00f, out1[3]!![0], eps)

        // Reuse output returns same map & array instances on consecutive ticks (zero hot-loop allocation)
        val out2 = ctrl.applyToChannels(baseChannels, positions, names, overrides, cfg, reuseOutput = true)
        assertSame(out1, out2)
        assertSame(out1[2], out2[2])

        // All-lights mode lights TV wall (0, 1) + enabled rear (2), while still keeping disabled (3) off
        val outAll = ctrl.applyToChannels(baseChannels, positions, names, overrides, cfg.copy(zone = IntermissionConfig.ZONE_ALL))
        assertEquals(0.40f, outAll[0]!![0], eps)
        assertEquals(0.40f, outAll[1]!![0], eps)
        assertEquals(0.40f, outAll[2]!![0], eps)
        assertEquals(0.00f, outAll[3]!![0], eps)

        // Toggling intermission OFF (pause button) smoothly ramps back to 0 within 500 ms
        val pausedCfg = cfg.copy(enabled = false)
        nowNs += 250_000_000L
        ctrl.observeFrame(pausedFrame, nowNs)
        val midBlend = ctrl.step(pausedCfg, nowNs)
        assertTrue("expected smooth mid-fade, got $midBlend", midBlend > 0.1f && midBlend < 0.9f)
        nowNs += 300_000_000L
        ctrl.observeFrame(pausedFrame, nowNs)
        assertEquals(0f, ctrl.step(pausedCfg, nowNs), eps)
        assertFalse(ctrl.isActive)

        // Stale reads (> 2.5s without fresh frame) never trigger intermission
        nowNs += 3_000_000_000L
        assertEquals(0f, ctrl.step(cfg, nowNs), eps)
        assertFalse(ctrl.isActive)

        // Playback resuming after intermission fades out quickly
        ctrl.observeFrame(pausedFrame, nowNs)
        ctrl.step(cfg, nowNs)
        repeat(13) {
            nowNs += 500_000_000L
            ctrl.observeFrame(pausedFrame, nowNs)
            ctrl.step(cfg, nowNs)
        }
        assertTrue(ctrl.isActive)
        val movingFrame = mapOf(("left" to 0) to floatArrayOf(0.85f, 0.20f, 0.10f), ("right" to 0) to floatArrayOf(0.10f, 0.80f, 0.40f))
        nowNs += 500_000_000L
        ctrl.observeFrame(movingFrame, nowNs)
        assertEquals(0f, ctrl.step(cfg, nowNs), eps)
        assertFalse(ctrl.isActive)
    }

    @Test
    fun intermissionFallsBackToAllWhenNoRearLightsAndBlendsGradientStrips() {
        var nowNs = 1_000_000_000L
        val ctrl = IntermissionController { nowNs }
        val cfg = IntermissionConfig(enabled = true, delaySec = 3, brightness = 0.50f, zone = IntermissionConfig.ZONE_REAR)
        val frame = mapOf(("top" to 0) to floatArrayOf(0.1f, 0.1f, 0.1f))
        ctrl.observeFrame(frame, nowNs)
        ctrl.step(cfg, nowNs)
        repeat(10) {
            nowNs += 500_000_000L
            ctrl.observeFrame(frame, nowNs)
            ctrl.step(cfg, nowNs)
        }
        assertEquals(1f, ctrl.blend, eps)

        // Only front TV-wall channels exist -> rear mode gracefully falls back to illuminating them
        val frontOnlyPos = mapOf(0 to LiveVisualizer.ChannelPos(-0.8f, 1f, 0f))
        val out = ctrl.applyToChannels(mapOf(0 to floatArrayOf(0f, 0f, 0f)), frontOnlyPos, mapOf(0 to "Play L"), emptyMap(), cfg)
        assertEquals(0.50f, out[0]!![0], eps)
        assertEquals(0.50f * 0.72f, out[0]!![1], eps)

        // Gradient strip behind TV stays untouched when rear lights exist in rear mode, and blends in all mode
        val pts = listOf(floatArrayOf(0f, 0f, 1f), floatArrayOf(0f, 0f, 1f))
        val (en1, p1) = ctrl.applyToGradientLight(enabled = true, points = pts, isRearLight = false, hasAnyRearLight = true, cfg = cfg)
        assertTrue(en1)
        assertSame(pts, p1)

        val (en2, p2) = ctrl.applyToGradientLight(enabled = true, points = pts, isRearLight = false, hasAnyRearLight = true, cfg = cfg.copy(zone = IntermissionConfig.ZONE_ALL))
        assertTrue(en2)
        assertEquals(0.50f, p2[0][0], eps)
        assertEquals(0.50f * 0.42f, p2[0][2], eps)

        // Disabled gradient strip remains disabled
        val (en3, p3) = ctrl.applyToGradientLight(enabled = false, points = pts, isRearLight = true, hasAnyRearLight = true, cfg = cfg)
        assertFalse(en3)
        assertSame(pts, p3)
    }

    @Test
    fun configCodecRoundTripsAndClampsIntermissionSettings() {
        val src = Prefs(InMemorySharedPreferences()).apply {
            intermissionEnabled = true
            intermissionDelaySec = 14
            intermissionBrightness = 0.45f
            intermissionZone = IntermissionConfig.ZONE_ALL
        }
        val exported = ConfigCodec.exportJson(src)
        val im = exported.getJSONObject("intermission")
        assertTrue(im.getBoolean("enabled"))
        assertEquals(14, im.getInt("delaySec"))
        assertEquals(0.45, im.getDouble("brightness"), 1e-4)
        assertEquals("all", im.getString("zone"))

        val dst = Prefs(InMemorySharedPreferences())
        val res = ConfigCodec.importJson(exported, dst)
        assertTrue("intermission.enabled" in res.appliedKeys)
        assertTrue(dst.intermissionEnabled)
        assertEquals(14, dst.intermissionDelaySec)
        assertEquals(0.45f, dst.intermissionBrightness, eps)
        assertEquals("all", dst.intermissionZone)

        // Out-of-range values clamp safely and invalid zone is ignored
        val clamped = JSONObject().put(
            "intermission",
            JSONObject().put("enabled", false).put("delaySec", 999).put("brightness", 2.5).put("zone", "roof"),
        )
        ConfigCodec.importJson(clamped, dst)
        assertFalse(dst.intermissionEnabled)
        assertEquals(IntermissionConfig.MAX_DELAY_SEC, dst.intermissionDelaySec)
        assertEquals(IntermissionConfig.MAX_BRIGHTNESS, dst.intermissionBrightness, eps)
        assertEquals("all", dst.intermissionZone)
    }
}
