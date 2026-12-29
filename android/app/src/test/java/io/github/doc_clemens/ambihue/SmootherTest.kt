package io.github.doc_clemens.ambihue

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmootherTest {
    private val eps = 1e-4f

    @Test
    fun pureWhiteUsesWhiteBrightness() {
        val s = Smoother()
        val out = s.step(
            target = mapOf(0 to floatArrayOf(1f, 1f, 1f)),
            tauMs = 0,
            brightness = 1.35f,
            saturation = 1.35f,
            sceneCut = 0.35f,
            gamma = 1.6f,
            whiteBrightness = 0.30f,
        )
        val c = out.getValue(0)
        assertEquals(0.30f, c[0], eps)
        assertEquals(0.30f, c[1], eps)
        assertEquals(0.30f, c[2], eps)
    }

    @Test
    fun pureSaturatedBlueKeepsFullOutput() {
        val s = Smoother()
        val out = s.step(
            target = mapOf(0 to floatArrayOf(0f, 0f, 1f)),
            tauMs = 0,
            brightness = 1.35f,
            saturation = 1.35f,
            sceneCut = 0.35f,
            gamma = 1.6f,
            whiteBrightness = 0.30f,
        )
        val c = out.getValue(0)
        assertEquals(0f, c[0], eps)
        assertEquals(0f, c[1], eps)
        assertEquals(1f, c[2], eps)
    }

    @Test
    fun pastelTransitionsSmoothlyWithoutHueInversion() {
        val s = Smoother()
        val out = s.step(
            target = mapOf(0 to floatArrayOf(1f, 0.85f, 0.85f)),
            tauMs = 0,
            brightness = 1.35f,
            saturation = 1.35f,
            sceneCut = 0.35f,
            gamma = 1.6f,
            whiteBrightness = 0.30f,
        )
        val c = out.getValue(0)
        for (v in c) {
            assertTrue("finite", v.isFinite())
            assertTrue("range 0..1: $v", v in 0f..1f)
        }
        assertTrue("red > green (${c[0]} > ${c[1]})", c[0] > c[1])
        assertEquals(c[1], c[2], eps)
    }

    @Test
    fun pureBlackHasNoNaN() {
        val s = Smoother()
        val out = s.step(
            target = mapOf(0 to floatArrayOf(0f, 0f, 0f)),
            tauMs = 0,
            brightness = 1.35f,
            saturation = 1.35f,
            sceneCut = 0.35f,
            gamma = 1.6f,
            whiteBrightness = 0.30f,
        )
        val c = out.getValue(0)
        assertEquals(0f, c[0], eps)
        assertEquals(0f, c[1], eps)
        assertEquals(0f, c[2], eps)
    }

    @Test
    fun defensiveBoundsHandleExtremeInputsAndEmptyMap() {
        val s = Smoother()
        val emptyOut = s.step(
            target = emptyMap(),
            tauMs = 0,
            brightness = 0f,
            saturation = 0f,
            sceneCut = 0f,
            gamma = 0f,
            whiteBrightness = 0f,
        )
        assertTrue(emptyOut.isEmpty())

        val out = s.step(
            target = mapOf(1 to floatArrayOf(0.5f, 0.25f, 0.75f)),
            tauMs = 0,
            brightness = 0f,
            saturation = 0f,
            sceneCut = 0f,
            gamma = 0f,
            whiteBrightness = 0f,
        )
        val c = out.getValue(1)
        for (v in c) {
            assertTrue("finite", v.isFinite())
            assertTrue("range 0..1: $v", v in 0f..1f)
        }
        assertEquals(0f, c[0], eps)
        assertEquals(0f, c[1], eps)
        assertEquals(0f, c[2], eps)
    }

    @Test
    fun sceneCutConvergesFasterThanNormalFade() {
        val sFast = Smoother()
        val sSlow = Smoother()
        sFast.step(mapOf(0 to floatArrayOf(0f, 0f, 0f)), tauMs = 1000, brightness = 1f, saturation = 1f, sceneCut = 0.2f)
        sSlow.step(mapOf(0 to floatArrayOf(0f, 0f, 0f)), tauMs = 1000, brightness = 1f, saturation = 1f, sceneCut = 0.9f)
        Thread.sleep(25)
        val fastVal = sFast.step(mapOf(0 to floatArrayOf(0.8f, 0.8f, 0.8f)), tauMs = 1000, brightness = 1f, saturation = 1f, sceneCut = 0.2f).getValue(0)[0]
        val slowVal = sSlow.step(mapOf(0 to floatArrayOf(0.8f, 0.8f, 0.8f)), tauMs = 1000, brightness = 1f, saturation = 1f, sceneCut = 0.9f).getValue(0)[0]
        assertTrue("scene cut ($fastVal) should converge faster than normal fade ($slowVal)", fastVal > slowVal)
    }

    @Test
    fun deterministicClockComputesExactExponentialStep() {
        var nowNs = 0L
        val s = Smoother { nowNs }
        val init = s.step(mapOf(0 to floatArrayOf(0f, 0f, 0f)), tauMs = 200, brightness = 1f, saturation = 1f)
        assertEquals(0f, init.getValue(0)[0], eps)

        // Advance exactly 1 time constant (200 ms): output should move (1 - 1/e) ≈ 0.63212 toward 1.0
        nowNs = 200_000_000L
        val step1 = s.step(mapOf(0 to floatArrayOf(1f, 1f, 1f)), tauMs = 200, brightness = 1f, saturation = 1f, sceneCut = 2f)
        val expected = (1.0 - Math.exp(-1.0)).toFloat()
        assertEquals(expected, step1.getValue(0)[0], 1e-3f)

        // Backwards clock jump must be clamped to dt = 0 (no NaN, no overshoot)
        nowNs = 100_000_000L
        val stepBack = s.step(mapOf(0 to floatArrayOf(0f, 0f, 0f)), tauMs = 200, brightness = 1f, saturation = 1f, sceneCut = 2f)
        assertEquals(expected, stepBack.getValue(0)[0], 1e-3f)
    }

    @Test
    fun nanInfinityAndShortTargetArraysAreSanitized() {
        val now = 1_000_000L
        val s = Smoother { now }
        val out = s.step(
            target = mapOf(
                0 to floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY),
                1 to floatArrayOf(0.5f),
                2 to floatArrayOf(),
            ),
            tauMs = -50,
            brightness = Float.NaN,
            saturation = Float.POSITIVE_INFINITY,
            sceneCut = Float.NaN,
            gamma = Float.NEGATIVE_INFINITY,
            whiteBrightness = Float.NaN,
            minBrightness = Float.NaN,
        )
        for (id in 0..2) {
            val c = out.getValue(id)
            assertEquals(3, c.size)
            for (v in c) {
                assertTrue("id=$id value must be finite: $v", v.isFinite())
                assertTrue("id=$id value must be in 0..1: $v", v in 0f..1f)
            }
        }
        assertEquals(0.5f, out.getValue(1)[0], eps)
        assertEquals(0f, out.getValue(1)[1], eps)
        assertEquals(0f, out.getValue(1)[2], eps)
    }

    @Test
    fun oledFloorZeroIsExactNoOp() {
        val s = Smoother { 0L }
        val out = s.step(
            target = mapOf(0 to floatArrayOf(0f, 0f, 0f)),
            tauMs = 0,
            brightness = 1f,
            saturation = 1f,
            minBrightness = 0f,
            minBrightnessWarm = true,
        )
        val c = out.getValue(0)
        assertEquals(0f, c[0], eps)
        assertEquals(0f, c[1], eps)
        assertEquals(0f, c[2], eps)
    }

    @Test
    fun oledFloorWarmAndNeutralLiftBlackCorrectly() {
        val s = Smoother { 0L }
        val warm = s.step(
            target = mapOf(0 to floatArrayOf(0f, 0f, 0f)),
            tauMs = 0,
            brightness = 1f,
            saturation = 1f,
            minBrightness = 0.05f,
            minBrightnessWarm = true,
        ).getValue(0)
        assertEquals(0.05f, warm[0], eps)
        assertEquals(0.05f * 0.72f, warm[1], eps)
        assertEquals(0.05f * 0.42f, warm[2], eps)

        val neutral = s.step(
            target = mapOf(0 to floatArrayOf(0f, 0f, 0f)),
            tauMs = 0,
            brightness = 1f,
            saturation = 1f,
            minBrightness = 0.05f,
            minBrightnessWarm = false,
        ).getValue(0)
        assertEquals(0.05f, neutral[0], eps)
        assertEquals(0.05f, neutral[1], eps)
        assertEquals(0.05f, neutral[2], eps)
    }

    @Test
    fun oledFloorIsContinuousAtThresholdAndPreservesBrightColours() {
        val s = Smoother { 0L }
        val below = s.step(
            target = mapOf(0 to floatArrayOf(0.0499f, 0f, 0f)),
            tauMs = 0,
            brightness = 1f,
            saturation = 1f,
            minBrightness = 0.05f,
            minBrightnessWarm = true,
        ).getValue(0)
        val at = s.step(
            target = mapOf(0 to floatArrayOf(0.05f, 0f, 0f)),
            tauMs = 0,
            brightness = 1f,
            saturation = 1f,
            minBrightness = 0.05f,
            minBrightnessWarm = true,
        ).getValue(0)
        assertEquals(at[0], below[0], 1e-3f)
        assertEquals(at[1], below[1], 1e-3f)
        assertEquals(at[2], below[2], 1e-3f)

        val bright = s.step(
            target = mapOf(0 to floatArrayOf(0f, 0.2f, 0.9f)),
            tauMs = 0,
            brightness = 1f,
            saturation = 1f,
            minBrightness = 0.05f,
            minBrightnessWarm = true,
        ).getValue(0)
        assertEquals(0f, bright[0], eps)
        assertEquals(0.2f, bright[1], eps)
        assertEquals(0.9f, bright[2], eps)
    }

    @Test
    fun oledFloorClampsExtremeValues() {
        val s = Smoother { 0L }
        val clamped = s.step(
            target = mapOf(0 to floatArrayOf(0f, 0f, 0f)),
            tauMs = 0,
            brightness = 1f,
            saturation = 1f,
            minBrightness = 0.9f,
            minBrightnessWarm = false,
        ).getValue(0)
        assertEquals(0.25f, clamped[0], eps)
        assertEquals(0.25f, clamped[1], eps)
        assertEquals(0.25f, clamped[2], eps)
    }

    @Test
    fun preserveHueKeepsColorRatioOnBrightColorsAbove100Percent() {
        val sOff = Smoother { 0L }
        val sOn = Smoother { 0L }
        val orange = mapOf(0 to floatArrayOf(0.9f, 0.4f, 0f))

        val off = sOff.step(
            target = orange,
            tauMs = 0,
            brightness = 1.35f,
            saturation = 1f,
            gamma = 1f,
            whiteBrightness = 1.35f,
            preserveHue = false,
        ).getValue(0)
        val on = sOn.step(
            target = orange,
            tauMs = 0,
            brightness = 1.35f,
            saturation = 1f,
            gamma = 1f,
            whiteBrightness = 1.35f,
            preserveHue = true,
        ).getValue(0)

        // Without preserveHue, red clips to 1.0 while green boosts -> hue drifts toward yellow
        assertEquals(1f, off[0], eps)
        assertEquals(0.4f * 1.35f, off[1], eps)

        // With preserveHue, gain caps at 1 / 0.9 so R:G ratio stays 0.9:0.4 = 2.25
        assertEquals(1f, on[0], eps)
        assertEquals(0.4f / 0.9f, on[1], eps)
        assertEquals(0f, on[2], eps)
        assertEquals(0.9f / 0.4f, on[0] / on[1], 1e-3f)
        assertTrue("preserveHue should prevent yellow drift (${on[1]} < ${off[1]})", on[1] < off[1])
    }

    @Test
    fun preserveHueMatchesBaselineForDimColorsBlackAndLowWhiteGain() {
        val sOff = Smoother { 0L }
        val sOn = Smoother { 0L }

        // Dim non-clipping color: 0.5 * 1.35 = 0.675 <= 1.0 -> identical output
        val dim = mapOf(0 to floatArrayOf(0.5f, 0.2f, 0f))
        val dimOff = sOff.step(dim, tauMs = 0, brightness = 1.35f, saturation = 1f, gamma = 1f, whiteBrightness = 1.35f, preserveHue = false).getValue(0)
        val dimOn = sOn.step(dim, tauMs = 0, brightness = 1.35f, saturation = 1f, gamma = 1f, whiteBrightness = 1.35f, preserveHue = true).getValue(0)
        for (i in 0..2) assertEquals(dimOff[i], dimOn[i], eps)

        // Pure black: no NaN / division by zero
        val black = sOn.step(mapOf(0 to floatArrayOf(0f, 0f, 0f)), tauMs = 0, brightness = 1.5f, saturation = 1f, gamma = 1f, whiteBrightness = 1.5f, preserveHue = true).getValue(0)
        for (v in black) {
            assertTrue("finite", v.isFinite())
            assertEquals(0f, v, eps)
        }

        // Pure white with whiteBrightness = 0.30 (rawGain <= 1f): unaffected by preserveHue
        val white = sOn.step(mapOf(0 to floatArrayOf(1f, 1f, 1f)), tauMs = 0, brightness = 1.35f, saturation = 1.35f, gamma = 1.6f, whiteBrightness = 0.30f, preserveHue = true).getValue(0)
        for (v in white) assertEquals(0.30f, v, eps)
    }

    @Test
    fun consecutiveStepsDoNotMutatePreviouslyReturnedArrays() {
        var nowNs = 0L
        val s = Smoother { nowNs }
        val out1 = s.step(mapOf(0 to floatArrayOf(1f, 0f, 0f)), tauMs = 200, brightness = 1f, saturation = 1f)
        val snap1 = out1.getValue(0).copyOf()

        nowNs = 200_000_000L
        val out2 = s.step(mapOf(0 to floatArrayOf(0f, 0f, 1f)), tauMs = 200, brightness = 1f, saturation = 1f)
        val after1 = out1.getValue(0)
        assertEquals(snap1[0], after1[0], eps)
        assertEquals(snap1[1], after1[1], eps)
        assertEquals(snap1[2], after1[2], eps)
        assertTrue("second step should move blue > 0", out2.getValue(0)[2] > 0.5f)
    }

    @Test
    fun reuseOutputReusesBuffersAndMatchesFreshAllocationOutput() {
        val topo = org.json.JSONObject().put("left", 3).put("top", 4).put("right", 3).put("bottom", 0)
        val channels = org.json.JSONArray()
            .put(org.json.JSONObject().put("channel_id", 0).put("position", org.json.JSONObject().put("x", -0.8).put("z", -0.8)))
            .put(org.json.JSONObject().put("channel_id", 1).put("position", org.json.JSONObject().put("x", 0.8).put("z", 0.6)))
        val mapper = Mapper(topo, channels, mapOf(0 to "L", 1 to "R"), org.json.JSONObject(), tvWidthCm = 122)
        val cols = mapOf(
            ("left" to 0) to floatArrayOf(1f, 0.2f, 0.1f),
            ("left" to 1) to floatArrayOf(0.8f, 0.3f, 0.1f),
            ("top" to 0) to floatArrayOf(0.2f, 0.8f, 0.4f),
            ("top" to 3) to floatArrayOf(0.1f, 0.4f, 0.9f),
            ("right" to 0) to floatArrayOf(0.1f, 0.2f, 1f),
            ("right" to 1) to floatArrayOf(0.2f, 0.3f, 0.9f),
        )
        val fresh = mapper.map(cols, reuseOutput = false)
        val r1 = mapper.map(cols, reuseOutput = true)
        val r2 = mapper.map(cols, reuseOutput = true)
        assertTrue("Mapper reuseOutput should return same map instance", r1 === r2)
        assertTrue("Mapper reuseOutput should reuse FloatArray instance", r1.getValue(0) === r2.getValue(0))
        for (id in fresh.keys) {
            for (c in 0..2) assertEquals(fresh.getValue(id)[c], r2.getValue(id)[c], eps)
        }

        val s = Smoother { 1_000_000L }
        val sr1 = s.step(r2, tauMs = 0, brightness = 1.2f, saturation = 1.1f, reuseOutput = true)
        val sr2 = s.step(r2, tauMs = 0, brightness = 1.2f, saturation = 1.1f, reuseOutput = true)
        assertTrue("Smoother reuseOutput should return same map instance", sr1 === sr2)
        assertTrue("Smoother reuseOutput should reuse FloatArray instance", sr1.getValue(0) === sr2.getValue(0))
    }
}
