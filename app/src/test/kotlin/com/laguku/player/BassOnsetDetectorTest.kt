package com.laguku.player.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class BassOnsetDetectorTest {

    private val sampleRate = 48_000
    private val channels = 2

    private fun generateStereoFloatSine(
        durationMs: Int,
        freqHz: Double,
        amplitude: Float,
        sampleRateHz: Int = sampleRate
    ): FloatArray {
        val frames = (sampleRateHz * durationMs) / 1000
        val out = FloatArray(frames * channels)
        for (i in 0 until frames) {
            val s = (sin(2.0 * PI * freqHz * i / sampleRateHz) * amplitude).toFloat()
            out[i * 2] = s
            out[i * 2 + 1] = s
        }
        return out
    }

    private fun generateSilenceFloat(durationMs: Int, sampleRateHz: Int = sampleRate): FloatArray {
        val frames = (sampleRateHz * durationMs) / 1000
        return FloatArray(frames * channels)
    }

    @Test
    fun silenceAndConstantDc_produceZeroBeatsAndZeroEnergy() {
        val silenceDetector = BassOnsetDetector()
        val silence = generateSilenceFloat(1200)
        silenceDetector.processPcmFloat(silence, silence.size / channels, channels, sampleRate)
        assertEquals(0, silenceDetector.beatSequence)
        assertEquals(0f, silenceDetector.bassEnergy, 1e-5f)
        assertEquals(0f, silenceDetector.ambientEnergy, 1e-5f)

        val dcFloatDetector = BassOnsetDetector()
        val dcFloat = FloatArray((sampleRate * 1) * channels) { 0.5f }
        dcFloatDetector.processPcmFloat(dcFloat, dcFloat.size / channels, channels, sampleRate)
        assertEquals(0, dcFloatDetector.beatSequence)
        assertEquals(0f, dcFloatDetector.bassEnergy, 1e-4f)
        assertEquals(0f, dcFloatDetector.ambientEnergy, 1e-4f)

        val dcShortDetector = BassOnsetDetector()
        val dcShort = ShortArray((sampleRate * 1) * channels) { 12_000.toShort() }
        dcShortDetector.processPcm16(dcShort, dcShort.size / channels, channels, sampleRate)
        assertEquals(0, dcShortDetector.beatSequence)
        assertEquals(0f, dcShortDetector.bassEnergy, 1e-4f)
        assertEquals(0f, dcShortDetector.ambientEnergy, 1e-4f)
    }

    @Test
    fun steadyContinuousBassTone_doesNotRetriggerContinuously() {
        val detector = BassOnsetDetector()
        val steadyBass = generateStereoFloatSine(durationMs = 2000, freqHz = 80.0, amplitude = 0.6f)
        detector.processPcmFloat(steadyBass, steadyBass.size / channels, channels, sampleRate)

        assertTrue("Expected at most 1 onset at steady tone start, got ${detector.beatSequence}", detector.beatSequence <= 1)
    }

    @Test
    fun highFrequencySignalWithoutBass_doesNotTriggerBassBeats() {
        val detector = BassOnsetDetector()
        val hiHatBurst = generateStereoFloatSine(durationMs = 150, freqHz = 1800.0, amplitude = 0.65f)
        val gap = generateSilenceFloat(350)

        repeat(3) {
            detector.processPcmFloat(gap, gap.size / channels, channels, sampleRate)
            detector.processPcmFloat(hiHatBurst, hiHatBurst.size / channels, channels, sampleRate)
        }

        assertEquals(0, detector.beatSequence)
        assertTrue("Ambient energy should track mid/high loudness", detector.ambientEnergy > 0.05f)
    }

    @Test
    fun bassKicks60To120Hz_triggerProportionallyToAmplitude() {
        val quietDetector = BassOnsetDetector()
        val loudDetector = BassOnsetDetector()

        val quietGap = generateSilenceFloat(250)
        val quietKick = generateStereoFloatSine(durationMs = 90, freqHz = 80.0, amplitude = 0.16f)
        val loudKick = generateStereoFloatSine(durationMs = 90, freqHz = 80.0, amplitude = 0.85f)

        quietDetector.processPcmFloat(quietGap, quietGap.size / channels, channels, sampleRate)
        quietDetector.processPcmFloat(quietKick, quietKick.size / channels, channels, sampleRate)

        loudDetector.processPcmFloat(quietGap, quietGap.size / channels, channels, sampleRate)
        loudDetector.processPcmFloat(loudKick, loudKick.size / channels, channels, sampleRate)

        assertEquals(1, quietDetector.beatSequence)
        assertEquals(1, loudDetector.beatSequence)
        assertTrue(
            "Stronger kick (${loudDetector.lastBeatStrength}) must exceed weaker kick (${quietDetector.lastBeatStrength})",
            loudDetector.lastBeatStrength > quietDetector.lastBeatStrength + 0.15f
        )
    }

    @Test
    fun rapidBeatsInsideCooldownAreSuppressed_whileSpacedBeatsTrigger() {
        val detector = BassOnsetDetector()
        val kick = generateStereoFloatSine(durationMs = 45, freqHz = 75.0, amplitude = 0.75f)
        val shortGap = generateSilenceFloat(70) // Kick 2 spans 115..160 ms (< 180 ms cooldown)
        val tailGap = generateSilenceFloat(260) // Kick 3 starts at 420 ms (> 220 ms cooldown)

        // Kick 1
        detector.processPcmFloat(kick, kick.size / channels, channels, sampleRate)
        val seqAfterKick1 = detector.beatSequence
        assertEquals(1, seqAfterKick1)

        // Kick 2 strictly inside 180 ms cooldown
        detector.processPcmFloat(shortGap, shortGap.size / channels, channels, sampleRate)
        detector.processPcmFloat(kick, kick.size / channels, channels, sampleRate)
        assertEquals(seqAfterKick1, detector.beatSequence)

        // Kick 3 after cooldown expires and envelope decays
        detector.processPcmFloat(tailGap, tailGap.size / channels, channels, sampleRate)
        detector.processPcmFloat(kick, kick.size / channels, channels, sampleRate)
        assertEquals(2, detector.beatSequence)
    }

    @Test
    fun processByteBuffer_isStrictlyReadOnly_andPackUnpackPreservesTelemetry() {
        val detector16 = BassOnsetDetector()
        val detectorFloat = BassOnsetDetector()

        val kick = generateStereoFloatSine(durationMs = 80, freqHz = 90.0, amplitude = 0.7f)
        val frameCount = kick.size / channels

        // 16-bit PCM ByteBuffer with sentinel bytes outside active slice
        val backing16 = ByteArray(16 + frameCount * channels * 2 + 16) { 0x5A.toByte() }
        val buf16 = ByteBuffer.wrap(backing16).order(ByteOrder.LITTLE_ENDIAN)
        buf16.position(16)
        for (s in kick) {
            val clamped = (s * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            buf16.putShort(clamped)
        }
        val activeEnd16 = buf16.position()
        buf16.position(16)
        buf16.limit(activeEnd16)
        val snapshot16 = backing16.copyOf()

        detector16.processByteBuffer(buf16, isFloatPcm = false, channels = channels, sampleRateHz = sampleRate)
        assertEquals(16, buf16.position())
        assertEquals(activeEnd16, buf16.limit())
        assertArrayEquals(snapshot16, backing16)
        assertEquals(1, detector16.beatSequence)

        // 32-bit float PCM ByteBuffer read-only check
        val backingFloat = ByteArray(12 + kick.size * 4 + 12) { 0x3C.toByte() }
        val bufFloat = ByteBuffer.wrap(backingFloat).order(ByteOrder.LITTLE_ENDIAN)
        bufFloat.position(12)
        for (s in kick) {
            bufFloat.putFloat(s)
        }
        val activeEndFloat = bufFloat.position()
        bufFloat.position(12)
        bufFloat.limit(activeEndFloat)
        val snapshotFloat = backingFloat.copyOf()

        detectorFloat.processByteBuffer(bufFloat, isFloatPcm = true, channels = channels, sampleRateHz = sampleRate)
        assertEquals(12, bufFloat.position())
        assertEquals(activeEndFloat, bufFloat.limit())
        assertArrayEquals(snapshotFloat, backingFloat)
        assertEquals(1, detectorFloat.beatSequence)

        // Lock-free telemetry bit-packing round-trip
        val bits = detector16.packTelemetryBits()
        assertEquals(detector16.beatSequence, BassOnsetDetector.unpackBeatSeq(bits))
        assertEquals(detector16.lastBeatStrength, BassOnsetDetector.unpackBeatStrength(bits), 0.001f)
        assertEquals(detector16.bassEnergy, BassOnsetDetector.unpackBassEnergy(bits), 0.001f)
        assertEquals(detector16.ambientEnergy, BassOnsetDetector.unpackAmbientEnergy(bits), 0.001f)

        // Reset energy state keeps beatSequence monotonic
        val seqBeforeReset = detector16.beatSequence
        detector16.resetEnergyState()
        assertEquals(seqBeforeReset, detector16.beatSequence)
        assertEquals(0f, detector16.bassEnergy, 1e-5f)
        assertEquals(0f, detector16.ambientEnergy, 1e-5f)
        assertEquals(0f, detector16.lastBeatStrength, 1e-5f)
    }
}
