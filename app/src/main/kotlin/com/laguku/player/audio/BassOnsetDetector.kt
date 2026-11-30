package com.laguku.player.audio

import java.nio.ByteBuffer
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure, allocation-free bass onset (40-150 Hz) and ambient energy detector.
 *
 * Designed for strictly read-only PCM observation inside the audio rendering pipeline
 * and deterministic JVM unit testing without Android framework dependencies.
 */
class BassOnsetDetector {

    private var cachedSampleRateHz: Int = 0
    private var hpAlpha: Float = 0.9964f
    private var lpAlpha: Float = 0.0211f

    private var hasInitialSample: Boolean = false
    private var prevMono: Float = 0f
    private var hpState: Float = 0f
    private var lpStage1: Float = 0f
    private var lpStage2: Float = 0f

    private var hopSamples: Int = 441
    private var hopBassSq: Double = 0.0
    private var hopFullSq: Double = 0.0
    private var hopCount: Int = 0

    private var shortBassAvg: Float = 0f
    private var longBassAvg: Float = 0f
    private var cooldownRemainingMs: Float = 0f

    @Volatile
    var bassEnergy: Float = 0f
        private set

    @Volatile
    var ambientEnergy: Float = 0f
        private set

    @Volatile
    var beatSequence: Int = 0
        private set

    @Volatile
    var lastBeatStrength: Float = 0f
        private set

    /**
     * Strictly read-only observation of interleaved PCM bytes starting at [buffer.position()]
     * up to [buffer.limit()]. Never mutates position, limit, mark, byte order, or buffer bytes.
     */
    fun processByteBuffer(
        buffer: ByteBuffer,
        isFloatPcm: Boolean,
        channels: Int,
        sampleRateHz: Int
    ) {
        if (channels <= 0 || sampleRateHz <= 0) return
        val bytesPerSample = if (isFloatPcm) 4 else 2
        val frameBytes = channels * bytesPerSample
        if (frameBytes <= 0) return
        val startPos = buffer.position()
        val remaining = buffer.limit() - startPos
        val frameCount = remaining / frameBytes
        if (frameCount <= 0) return

        ensureSampleRateConfig(sampleRateHz)
        val invChannels = 1f / channels

        var byteOffset = startPos
        for (frame in 0 until frameCount) {
            var sum = 0f
            for (ch in 0 until channels) {
                val sample = if (isFloatPcm) {
                    val v = buffer.getFloat(byteOffset)
                    if (v.isFinite()) v.coerceIn(-1f, 1f) else 0f
                } else {
                    buffer.getShort(byteOffset).toFloat() * INV_INT16
                }
                sum += sample
                byteOffset += bytesPerSample
            }
            stepMonoSample(sum * invChannels, sampleRateHz)
        }
    }

    /**
     * Strictly read-only observation of interleaved 16-bit signed PCM frames.
     */
    fun processPcm16(
        samples: ShortArray,
        frameCount: Int,
        channels: Int,
        sampleRateHz: Int
    ) {
        if (frameCount <= 0 || channels <= 0 || sampleRateHz <= 0) return
        val maxFrames = (samples.size / channels).coerceAtMost(frameCount)
        if (maxFrames <= 0) return

        ensureSampleRateConfig(sampleRateHz)
        val invChannels = 1f / channels

        var idx = 0
        for (frame in 0 until maxFrames) {
            var sum = 0f
            for (ch in 0 until channels) {
                sum += samples[idx++].toFloat() * INV_INT16
            }
            stepMonoSample(sum * invChannels, sampleRateHz)
        }
    }

    /**
     * Strictly read-only observation of interleaved normalized float PCM frames (`-1f..1f`).
     */
    fun processPcmFloat(
        samples: FloatArray,
        frameCount: Int,
        channels: Int,
        sampleRateHz: Int
    ) {
        if (frameCount <= 0 || channels <= 0 || sampleRateHz <= 0) return
        val maxFrames = (samples.size / channels).coerceAtMost(frameCount)
        if (maxFrames <= 0) return

        ensureSampleRateConfig(sampleRateHz)
        val invChannels = 1f / channels

        var idx = 0
        for (frame in 0 until maxFrames) {
            var sum = 0f
            for (ch in 0 until channels) {
                val s = samples[idx++]
                sum += if (s.isFinite()) s.coerceIn(-1f, 1f) else 0f
            }
            stepMonoSample(sum * invChannels, sampleRateHz)
        }
    }

    /**
     * Clears filter memory and instantaneous/envelope energies without resetting [beatSequence],
     * preventing false ring spawns when resuming after pause or seek.
     */
    fun resetEnergyState() {
        hasInitialSample = false
        prevMono = 0f
        hpState = 0f
        lpStage1 = 0f
        lpStage2 = 0f
        hopBassSq = 0.0
        hopFullSq = 0.0
        hopCount = 0
        shortBassAvg = 0f
        longBassAvg = 0f
        cooldownRemainingMs = 0f
        bassEnergy = 0f
        ambientEnergy = 0f
        lastBeatStrength = 0f
    }

    /**
     * Packs `(beatSeq[16], beatStrength[16], bassEnergy[16], ambientEnergy[16])` into a 64-bit
     * lock-free telemetry word.
     */
    fun packTelemetryBits(): Long {
        val seqBits = (beatSequence.toLong() and 0xFFFFL) shl 48
        val strengthBits = quantizeUnit(lastBeatStrength) shl 32
        val bassBits = quantizeUnit(bassEnergy) shl 16
        val ambientBits = quantizeUnit(ambientEnergy)
        return seqBits or strengthBits or bassBits or ambientBits
    }

    private fun ensureSampleRateConfig(sampleRateHz: Int) {
        if (sampleRateHz == cachedSampleRateHz) return
        cachedSampleRateHz = sampleRateHz
        hpAlpha = exp(-TWO_PI * DC_BLOCK_CUTOFF_HZ / sampleRateHz.toDouble()).toFloat()
        lpAlpha = (1.0 - exp(-TWO_PI * BASS_LPF_CUTOFF_HZ / sampleRateHz.toDouble())).toFloat()
        hopSamples = (sampleRateHz * HOP_DURATION_SEC).roundToInt().coerceAtLeast(16)
    }

    private fun stepMonoSample(mono: Float, sampleRateHz: Int) {
        if (!hasInitialSample) {
            prevMono = mono
            hpState = 0f
            hasInitialSample = true
        }
        hpState = hpAlpha * (hpState + mono - prevMono)
        prevMono = mono

        lpStage1 += lpAlpha * (hpState - lpStage1)
        lpStage2 += lpAlpha * (lpStage1 - lpStage2)

        val bassSample = lpStage2
        hopBassSq += (bassSample * bassSample).toDouble()
        hopFullSq += (hpState * hpState).toDouble()
        hopCount++

        if (hopCount >= hopSamples) {
            val dtMs = (hopCount * 1000f) / sampleRateHz.toFloat()
            val invCount = 1.0 / hopCount.toDouble()
            val bassRms = sqrt(hopBassSq * invCount).toFloat()
            val fullRms = sqrt(hopFullSq * invCount).toFloat()
            hopBassSq = 0.0
            hopFullSq = 0.0
            hopCount = 0
            evaluateHop(bassRms, fullRms, dtMs)
        }
    }

    private fun evaluateHop(bassRms: Float, fullRms: Float, dtMs: Float) {
        if (cooldownRemainingMs > 0f) {
            cooldownRemainingMs = (cooldownRemainingMs - dtMs).coerceAtLeast(0f)
        }

        val prevLongAvg = longBassAvg
        val prevShortAvg = shortBassAvg

        val adaptiveThreshold = (prevLongAvg * ONSET_RATIO_THRESHOLD)
            .coerceAtLeast(prevLongAvg + MIN_ONSET_EXCESS)
            .coerceAtLeast(MIN_BASS_ENERGY_FLOOR)

        val transientRiseThreshold = prevShortAvg * TRANSIENT_SHORT_RATIO

        if (cooldownRemainingMs <= 0f &&
            bassRms >= adaptiveThreshold &&
            bassRms >= transientRiseThreshold &&
            bassRms >= MIN_BASS_ENERGY_FLOOR
        ) {
            val energyNorm = ((bassRms - MIN_BASS_ENERGY_FLOOR) / STRENGTH_FULL_SCALE)
            val ratioNorm = ((bassRms / prevLongAvg.coerceAtLeast(MIN_BASS_ENERGY_FLOOR)) - 1.25f) / 2.25f
            val strength = (0.72f * energyNorm + 0.28f * ratioNorm).coerceIn(0.18f, 1f)
            lastBeatStrength = strength
            beatSequence = (beatSequence + 1) and 0xFFFF
            cooldownRemainingMs = COOLDOWN_MS
        }

        val shortAlpha = (1.0 - exp(-dtMs / SHORT_AVG_TAU_MS)).toFloat()
        val longAlpha = (1.0 - exp(-dtMs / LONG_AVG_TAU_MS)).toFloat()
        shortBassAvg += shortAlpha * (bassRms - shortBassAvg)
        longBassAvg += longAlpha * (bassRms - longBassAvg)

        val bassTarget = (bassRms / BASS_VISUAL_FULL_SCALE).coerceIn(0f, 1f)
        val bassAlpha = if (bassTarget > bassEnergy) {
            ENERGY_ATTACK_ALPHA
        } else {
            (1.0 - exp(-dtMs / BASS_RELEASE_TAU_MS)).toFloat()
        }
        bassEnergy = (bassEnergy + bassAlpha * (bassTarget - bassEnergy)).coerceIn(0f, 1f)

        val ambientTarget = (fullRms / AMBIENT_VISUAL_FULL_SCALE).coerceIn(0f, 1f)
        val ambientAlpha = if (ambientTarget > ambientEnergy) {
            AMBIENT_ATTACK_ALPHA
        } else {
            (1.0 - exp(-dtMs / AMBIENT_RELEASE_TAU_MS)).toFloat()
        }
        ambientEnergy = (ambientEnergy + ambientAlpha * (ambientTarget - ambientEnergy)).coerceIn(0f, 1f)
    }

    companion object {
        private const val TWO_PI = 2.0 * Math.PI
        private const val INV_INT16 = 1f / 32768f

        private const val DC_BLOCK_CUTOFF_HZ = 25.0
        private const val BASS_LPF_CUTOFF_HZ = 150.0
        private const val HOP_DURATION_SEC = 0.010f

        private const val SHORT_AVG_TAU_MS = 75.0
        private const val LONG_AVG_TAU_MS = 450.0
        private const val BASS_RELEASE_TAU_MS = 105.0
        private const val AMBIENT_RELEASE_TAU_MS = 180.0

        private const val ENERGY_ATTACK_ALPHA = 0.65f
        private const val AMBIENT_ATTACK_ALPHA = 0.28f

        private const val MIN_BASS_ENERGY_FLOOR = 0.032f
        private const val ONSET_RATIO_THRESHOLD = 1.45f
        private const val MIN_ONSET_EXCESS = 0.022f
        private const val TRANSIENT_SHORT_RATIO = 1.15f
        private const val COOLDOWN_MS = 200f

        private const val STRENGTH_FULL_SCALE = 0.38f
        private const val BASS_VISUAL_FULL_SCALE = 0.35f
        private const val AMBIENT_VISUAL_FULL_SCALE = 0.45f

        private fun quantizeUnit(value: Float): Long =
            (value.coerceIn(0f, 1f) * 65535f).roundToInt().toLong() and 0xFFFFL

        fun unpackBeatSeq(bits: Long): Int = ((bits ushr 48) and 0xFFFFL).toInt()

        fun unpackBeatStrength(bits: Long): Float = ((bits ushr 32) and 0xFFFFL).toFloat() / 65535f

        fun unpackBassEnergy(bits: Long): Float = ((bits ushr 16) and 0xFFFFL).toFloat() / 65535f

        fun unpackAmbientEnergy(bits: Long): Float = (bits and 0xFFFFL).toFloat() / 65535f
    }
}
