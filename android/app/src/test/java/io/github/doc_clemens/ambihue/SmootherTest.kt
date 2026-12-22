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
}
