package com.laguku.player.ui.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.util.LruCache
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import com.laguku.player.model.ChapterMarker
import com.laguku.player.model.CoverPalette
import com.laguku.player.ui.glass.CoverPaletteExtractor
import com.laguku.player.ui.motion.SpringAnimatorHelper
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Minimalist Apple Music full-capsule seek slider with elastic press thickening (~5dp -> ~11dp),
 * edge rubber-band stretch resistance, AB-loop range highlight, chapter micro-markers,
 * and zero allocations inside [onDraw] / [onTouchEvent].
 */
class WaveformPillSeekBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /**
     * Pure JVM-testable geometry and rubber-band math for the full-capsule Apple Music slider.
     */
    object CapsuleSliderMath {
        const val IDLE_RAIL_HEIGHT_DP = 5f
        const val ACTIVE_RAIL_HEIGHT_DP = 11f
        const val MAX_RUBBER_BAND_DP = 8f
        const val IDLE_TRACK_COLOR = 0x38FFFFFF
        const val IDLE_FILL_COLOR = 0xE6FFFFFF.toInt()
        const val ACTIVE_FILL_COLOR = 0xFFFFFFFF.toInt()

        fun computeRailHeightPx(dragProgress: Float, density: Float): Float {
            val d = density.coerceAtLeast(1f)
            val p = dragProgress.coerceIn(0f, 1.35f)
            return (IDLE_RAIL_HEIGHT_DP + (ACTIVE_RAIL_HEIGHT_DP - IDLE_RAIL_HEIGHT_DP) * p) * d
        }

        fun computeRubberBandOvershootPx(rawOvershootPx: Float, maxStretchPx: Float): Float {
            if (rawOvershootPx == 0f || maxStretchPx <= 0f) return 0f
            val sign = if (rawOvershootPx < 0f) -1f else 1f
            val mag = abs(rawOvershootPx)
            val resisted = maxStretchPx * (1f - 1f / (1f + mag / (maxStretchPx * 2f)))
            return sign * resisted.coerceIn(0f, maxStretchPx)
        }

        fun computeFillColor(dragProgress: Float): Int {
            val p = dragProgress.coerceIn(0f, 1f)
            val alpha = (0xE6 + ((0xFF - 0xE6) * p).toInt()).coerceIn(0xE6, 0xFF)
            return (alpha shl 24) or 0x00FFFFFF
        }
    }

    object ElasticThumbMath {
        const val ACTIVE_LIFT_SCALE = 1.08f
        const val VELOCITY_STRETCH_SENSITIVITY = 0.00035f
        const val MAX_STRETCH_X = 1.24f

        fun computeStretchX(vxPxPerSec: Float, reducedMotion: Boolean = false): Float {
            if (reducedMotion) return 1f
            return (1f + abs(vxPxPerSec) * VELOCITY_STRETCH_SENSITIVITY).coerceIn(1f, MAX_STRETCH_X)
        }

        fun computeSquashY(stretchX: Float): Float {
            val s = stretchX.coerceAtLeast(1f)
            return (1f / sqrt(s)).coerceIn(0.80f, 1f)
        }
    }

    object WaveformMath {

        fun normalizeAmplitudes(raw: FloatArray, minHeight: Float = 0.16f): FloatArray {
            if (raw.isEmpty()) return FloatArray(0)
            val floor = minHeight.coerceIn(0.05f, 0.9f)
            var peak = 0.0001f
            for (v in raw) {
                val av = abs(v)
                if (av > peak) peak = av
            }
            val out = FloatArray(raw.size)
            val span = 1f - floor
            for (i in raw.indices) {
                val norm = (abs(raw[i]) / peak).coerceIn(0f, 1f)
                out[i] = (floor + span * norm).coerceIn(floor, 1f)
            }
            return out
        }

        fun generateDeterministicProfile(seedKey: String, barCount: Int = WAVEFORM_BAR_COUNT): FloatArray {
            val count = barCount.coerceAtLeast(1)
            val out = FloatArray(count)
            var state = seedKey.hashCode().toLong() xor 0x5DEECE66DL
            if (state == 0L) state = 0x13579BDF2468ACEL
            for (i in 0 until count) {
                state = (state * 6364136223846793005L + 1442695040888963407L)
                val unit = ((state ushr 33) and 0xFFFFL).toFloat() / 65535f
                val contour = 0.30f + 0.45f * kotlin.math.sin((i.toFloat() / count) * Math.PI).toFloat()
                out[i] = (0.20f + 0.80f * (contour * 0.55f + unit * 0.45f)).coerceIn(0.18f, 1f)
            }
            return out
        }
    }

    private val density = resources.displayMetrics.density
    private val labelTextSizePx = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP,
        12f,
        resources.displayMetrics
    )

    private val sliderZoneHeightPx = 22f * density
    private val horizontalPadPx = 4f * density
    private val labelTopGapPx = 6f * density
    private val maxRubberBandPx = CapsuleSliderMath.MAX_RUBBER_BAND_DP * density

    private var accentColor: Int = CoverPaletteExtractor.defaultPalette().accentGlow

    private var durationMs: Long = 0L
    private var positionMs: Long = 0L
    private var scrubPositionMs: Long = 0L
    private var isScrubbing: Boolean = false

    private val waveformBars = FloatArray(WAVEFORM_BAR_COUNT) { 0.32f }
    private var abStartMs: Long? = null
    private var abEndMs: Long? = null
    private var chapters: List<ChapterMarker> = emptyList()

    private var onSeekListener: ((Long) -> Unit)? = null
    private var onScrubPreviewListener: ((Long, Boolean) -> Unit)? = null

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = CapsuleSliderMath.IDLE_TRACK_COLOR
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = CapsuleSliderMath.IDLE_FILL_COLOR
    }
    private val abRangePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = (accentColor and 0x00FFFFFF) or 0x66000000
    }
    private val abTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = accentColor or 0xFF000000.toInt()
    }
    private val chapterTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x99FFFFFF.toInt()
    }
    private val elapsedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFFFFFF.toInt()
        textSize = labelTextSizePx
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.LEFT
    }
    private val remainingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x8FFFFFFF.toInt()
        textSize = labelTextSizePx
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.RIGHT
    }

    private val trackRect = RectF()
    private val fillRect = RectF()
    private val abRect = RectF()
    private val tickRect = RectF()
    private val capsuleClipPath = Path()

    private var dragVisualProgress: Float = 0f
    private var rubberBandOvershootPx: Float = 0f
    private var releaseStartDragProgress: Float = 0f
    private var releaseStartOvershootPx: Float = 0f

    private val elapsedChars = CharArray(12)
    private var elapsedLen = 0
    private var lastElapsedSec = Long.MIN_VALUE

    private val remainingChars = CharArray(12)
    private var remainingLen = 0
    private var lastRemainingSec = Long.MIN_VALUE

    init {
        isClickable = true
        updateTimeBuffers(force = true)
    }

    fun setPalette(palette: CoverPalette) {
        accentColor = palette.accentGlow
        abRangePaint.color = (accentColor and 0x00FFFFFF) or 0x66000000
        abTickPaint.color = accentColor or 0xFF000000.toInt()
        invalidate()
    }

    fun setTrackKey(trackKey: String) {
        val cached = waveformCache.get(trackKey)
        if (cached != null) {
            setWaveform(cached)
        } else {
            val fallback = WaveformMath.generateDeterministicProfile(trackKey, WAVEFORM_BAR_COUNT)
            setWaveform(fallback)
        }
    }

    fun setPosition(posMs: Long, durMs: Long) {
        val safeDur = durMs.coerceAtLeast(0L)
        val safePos = if (safeDur > 0L) posMs.coerceIn(0L, safeDur) else posMs.coerceAtLeast(0L)
        durationMs = safeDur
        positionMs = safePos
        if (!isScrubbing) {
            updateTimeBuffers(force = false)
            invalidate()
        }
    }

    fun setOnSeekListener(listener: ((Long) -> Unit)?) {
        onSeekListener = listener
    }

    fun setOnScrubPreviewListener(listener: ((Long, Boolean) -> Unit)?) {
        onScrubPreviewListener = listener
    }

    fun setWaveform(bars: FloatArray?) {
        if (bars == null || bars.isEmpty()) {
            val fallback = WaveformMath.generateDeterministicProfile("laguku_default", WAVEFORM_BAR_COUNT)
            for (i in 0 until WAVEFORM_BAR_COUNT) {
                waveformBars[i] = fallback[i]
            }
        } else {
            val n = minOf(WAVEFORM_BAR_COUNT, bars.size)
            for (i in 0 until WAVEFORM_BAR_COUNT) {
                waveformBars[i] = if (i < n) bars[i].coerceIn(0.16f, 1f) else 0.2f
            }
        }
        invalidate()
    }

    fun setAbLoop(startMs: Long?, endMs: Long?) {
        abStartMs = startMs
        abEndMs = endMs
        invalidate()
    }

    fun setChapters(items: List<ChapterMarker>) {
        chapters = items
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredWidth = suggestedMinimumWidth + paddingLeft + paddingRight
        val textMetrics = elapsedPaint.fontMetrics
        val textHeight = textMetrics.descent - textMetrics.ascent
        val desiredHeight = (paddingTop + paddingBottom +
            sliderZoneHeightPx + labelTopGapPx + textHeight + 2f * density).toInt()
        setMeasuredDimension(
            resolveSize(desiredWidth, widthMeasureSpec),
            resolveSize(desiredHeight, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val baseLeft = paddingLeft + horizontalPadPx
        val baseRight = (width - paddingRight - horizontalPadPx).coerceAtLeast(baseLeft + 1f)
        val baseWidth = baseRight - baseLeft

        val zoneTop = paddingTop.toFloat()
        val zoneBottom = zoneTop + sliderZoneHeightPx
        val centerY = (zoneTop + zoneBottom) * 0.5f

        val shownPos = if (isScrubbing) scrubPositionMs else positionMs
        val fraction = if (durationMs > 0L) {
            (shownPos.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }

        // Subtle horizontal rubber-band shift at start/end boundaries while dragging
        val overshoot = rubberBandOvershootPx
        val drawLeft = if (overshoot < 0f) baseLeft + overshoot else baseLeft + overshoot * 0.28f
        val drawRight = if (overshoot > 0f) baseRight + overshoot else baseRight + overshoot * 0.28f
        val drawWidth = (drawRight - drawLeft).coerceAtLeast(1f)

        val railH = CapsuleSliderMath.computeRailHeightPx(dragVisualProgress, density)
        val railRadius = railH * 0.5f
        val railTop = centerY - railRadius
        val railBottom = centerY + railRadius

        trackRect.set(drawLeft, railTop, drawRight, railBottom)
        canvas.drawRoundRect(trackRect, railRadius, railRadius, trackPaint)

        capsuleClipPath.rewind()
        capsuleClipPath.addRoundRect(trackRect, railRadius, railRadius, Path.Direction.CW)
        val clipSave = canvas.save()
        canvas.clipPath(capsuleClipPath)

        // A-B Loop range highlight along the capsule rail
        val aMs = abStartMs
        if (durationMs > 0L && aMs != null) {
            val ax = drawLeft + drawWidth * (aMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
            val bMs = abEndMs
            val tickW = 2f * density
            if (bMs != null && bMs > aMs) {
                val bx = drawLeft + drawWidth * (bMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                abRect.set(ax, railTop, bx, railBottom)
                canvas.drawRect(abRect, abRangePaint)
                tickRect.set(ax - tickW * 0.5f, railTop, ax + tickW * 0.5f, railBottom)
                canvas.drawRect(tickRect, abTickPaint)
                tickRect.set(bx - tickW * 0.5f, railTop, bx + tickW * 0.5f, railBottom)
                canvas.drawRect(tickRect, abTickPaint)
            } else {
                tickRect.set(ax - tickW * 0.5f, railTop, ax + tickW * 0.5f, railBottom)
                canvas.drawRect(tickRect, abTickPaint)
            }
        }

        // Apple Music capsule progress fill (zero thumb knob)
        if (fraction > 0f || durationMs > 0L) {
            val fillEnd = (drawLeft + drawWidth * fraction).coerceIn(drawLeft, drawRight)
            if (fillEnd > drawLeft + 0.5f) {
                fillPaint.color = CapsuleSliderMath.computeFillColor(dragVisualProgress)
                fillRect.set(drawLeft, railTop, fillEnd, railBottom)
                canvas.drawRoundRect(fillRect, railRadius, railRadius, fillPaint)
            }
        }

        // Chapter micro-markers along the capsule rail
        if (durationMs > 0L && chapters.isNotEmpty() && baseWidth > 16f) {
            val dotR = (railH * 0.22f).coerceIn(1.3f * density, 2.2f * density)
            for (i in chapters.indices) {
                val cf = (chapters[i].startMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                val cx = drawLeft + drawWidth * cf
                canvas.drawCircle(cx, centerY, dotR, chapterTickPaint)
            }
        }

        canvas.restoreToCount(clipSave)

        val baselineY = zoneBottom + labelTopGapPx - elapsedPaint.fontMetrics.ascent
        if (elapsedLen > 0) {
            canvas.drawText(elapsedChars, 0, elapsedLen, baseLeft, baselineY, elapsedPaint)
        }
        if (remainingLen > 0) {
            canvas.drawText(remainingChars, 0, remainingLen, baseRight, baselineY, remainingPaint)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || durationMs <= 0L) return super.onTouchEvent(event)
        val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                SpringAnimatorHelper.cancelSpring(this, CHANNEL_SLIDER_EXPAND)
                isScrubbing = true
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                animateSliderDrag(targetDrag = if (reduced) 1f else 1f, bouncy = false, reduced = reduced)
                updateScrubAndRubberBand(event.x, reduced)
                updateTimeBuffers(force = true)
                onScrubPreviewListener?.invoke(scrubPositionMs, true)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isScrubbing) {
                    updateScrubAndRubberBand(event.x, reduced)
                    updateTimeBuffers(force = false)
                    onScrubPreviewListener?.invoke(scrubPositionMs, true)
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_UP -> {
                if (isScrubbing) {
                    scrubPositionMs = xToPositionMs(event.x)
                    positionMs = scrubPositionMs
                    isScrubbing = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    reboundSliderOnRelease(reduced)
                    updateTimeBuffers(force = true)
                    onScrubPreviewListener?.invoke(scrubPositionMs, false)
                    onSeekListener?.invoke(scrubPositionMs)
                    performClick()
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                if (isScrubbing) {
                    isScrubbing = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    reboundSliderOnRelease(reduced)
                    updateTimeBuffers(force = true)
                    onScrubPreviewListener?.invoke(positionMs, false)
                    invalidate()
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    fun cancelActiveAnimations() {
        SpringAnimatorHelper.cancelSpring(this, CHANNEL_SLIDER_EXPAND)
        dragVisualProgress = 0f
        rubberBandOvershootPx = 0f
        invalidate()
    }

    override fun onDetachedFromWindow() {
        cancelActiveAnimations()
        super.onDetachedFromWindow()
    }

    private fun updateScrubAndRubberBand(rawX: Float, reduced: Boolean) {
        val left = paddingLeft + horizontalPadPx
        val right = (width - paddingRight - horizontalPadPx).coerceAtLeast(left + 1f)
        scrubPositionMs = xToPositionMs(rawX)
        if (reduced) {
            rubberBandOvershootPx = 0f
            return
        }
        rubberBandOvershootPx = when {
            rawX < left -> CapsuleSliderMath.computeRubberBandOvershootPx(rawX - left, maxRubberBandPx)
            rawX > right -> CapsuleSliderMath.computeRubberBandOvershootPx(rawX - right, maxRubberBandPx)
            else -> 0f
        }
    }

    private fun animateSliderDrag(targetDrag: Float, bouncy: Boolean, reduced: Boolean) {
        val profile = when {
            reduced -> SpringAnimatorHelper.SPRING_REDUCED_MOTION
            bouncy -> SpringAnimatorHelper.SPRING_BOUNCY
            else -> SpringAnimatorHelper.SPRING_SNAPPY
        }
        SpringAnimatorHelper.animateSpring(
            key = this,
            start = dragVisualProgress,
            target = targetDrag,
            stiffness = profile.stiffness,
            dampingRatio = profile.dampingRatio,
            channel = CHANNEL_SLIDER_EXPAND,
            onUpdate = { p ->
                dragVisualProgress = p
                invalidate()
            }
        )
    }

    private fun reboundSliderOnRelease(reduced: Boolean) {
        SpringAnimatorHelper.cancelSpring(this, CHANNEL_SLIDER_EXPAND)
        if (reduced) {
            dragVisualProgress = 0f
            rubberBandOvershootPx = 0f
            invalidate()
            return
        }
        releaseStartDragProgress = dragVisualProgress.coerceAtLeast(0.01f)
        releaseStartOvershootPx = rubberBandOvershootPx
        val profile = SpringAnimatorHelper.SPRING_BOUNCY
        SpringAnimatorHelper.animateSpring(
            key = this,
            start = 1f,
            target = 0f,
            stiffness = profile.stiffness,
            dampingRatio = profile.dampingRatio,
            channel = CHANNEL_SLIDER_EXPAND,
            onUpdate = { factor ->
                dragVisualProgress = (releaseStartDragProgress * factor).coerceAtLeast(0f)
                rubberBandOvershootPx = releaseStartOvershootPx * factor
                invalidate()
            }
        )
    }

    override fun performClick(): Boolean = super.performClick()

    private fun xToPositionMs(x: Float): Long {
        val left = paddingLeft + horizontalPadPx
        val right = (width - paddingRight - horizontalPadPx).coerceAtLeast(left + 1f)
        val fraction = ((x - left) / (right - left)).coerceIn(0f, 1f)
        return (fraction * durationMs.toFloat()).roundToLong().coerceIn(0L, durationMs)
    }

    private fun updateTimeBuffers(force: Boolean) {
        val shownMs = if (isScrubbing) scrubPositionMs else positionMs
        val elapsedSec = (shownMs / 1000L).coerceAtLeast(0L)
        val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
        val remainingSec = (totalSec - elapsedSec).coerceAtLeast(0L)

        if (force || elapsedSec != lastElapsedSec) {
            lastElapsedSec = elapsedSec
            elapsedLen = formatDurationInto(elapsedSec, negativePrefix = false, out = elapsedChars)
        }
        if (force || remainingSec != lastRemainingSec) {
            lastRemainingSec = remainingSec
            remainingLen = formatDurationInto(remainingSec, negativePrefix = true, out = remainingChars)
        }
    }

    private fun formatDurationInto(totalSeconds: Long, negativePrefix: Boolean, out: CharArray): Int {
        var idx = 0
        if (negativePrefix) out[idx++] = '-'
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L

        if (hours > 0L) {
            idx = writeInt(hours, pad2 = false, out = out, startIdx = idx)
            out[idx++] = ':'
            idx = writeInt(minutes, pad2 = true, out = out, startIdx = idx)
        } else {
            idx = writeInt(minutes, pad2 = false, out = out, startIdx = idx)
        }
        out[idx++] = ':'
        idx = writeInt(seconds, pad2 = true, out = out, startIdx = idx)
        return idx
    }

    private fun writeInt(value: Long, pad2: Boolean, out: CharArray, startIdx: Int): Int {
        var idx = startIdx
        val v = value.coerceAtLeast(0L)
        if (pad2 && v < 10L) {
            out[idx++] = '0'
            out[idx++] = ('0'.code + v.toInt()).toChar()
            return idx
        }
        if (v == 0L) {
            out[idx++] = '0'
            return idx
        }
        var divisor = 1L
        while (v / divisor >= 10L) divisor *= 10L
        while (divisor > 0L && idx < out.size) {
            val digit = ((v / divisor) % 10L).toInt()
            out[idx++] = ('0'.code + digit).toChar()
            divisor /= 10L
        }
        return idx
    }

    companion object {
        const val WAVEFORM_BAR_COUNT = 48
        private const val CHANNEL_SLIDER_EXPAND = 51
        private val waveformCache = LruCache<String, FloatArray>(64)

        /**
         * Extracts normalized pill waveform bars off the main thread and caches per URI/path.
         * Falls back cleanly to a deterministic profile if file reading fails.
         */
        fun extractWaveformBars(
            file: File,
            cacheKey: String = file.absolutePath,
            barCount: Int = WAVEFORM_BAR_COUNT
        ): FloatArray {
            val key = "$cacheKey|${file.length()}"
            waveformCache.get(key)?.let { return it }

            val len = if (file.isFile && file.canRead()) file.length() else 0L
            if (len < 1024L) {
                return WaveformMath.generateDeterministicProfile(cacheKey, barCount).also {
                    waveformCache.put(key, it)
                }
            }

            val raw = FloatArray(barCount)
            val chunk = ByteArray(1024)
            var extracted = false
            runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    val dataStart = minOf(4096L, len / 10L)
                    val usable = (len - dataStart).coerceAtLeast(1024L)
                    for (i in 0 until barCount) {
                        val pos = dataStart + (usable * i) / barCount
                        raf.seek(pos.coerceIn(0L, (len - 1024L).coerceAtLeast(0L)))
                        val read = raf.read(chunk)
                        if (read > 1) {
                            var acc = 0f
                            var j = 0
                            while (j + 1 < read) {
                                val sample = ((chunk[j + 1].toInt() shl 8) or (chunk[j].toInt() and 0xFF)).toFloat()
                                acc += abs(sample)
                                j += 4
                            }
                            raw[i] = acc / (read / 4f).coerceAtLeast(1f)
                        }
                    }
                    extracted = true
                }
            }

            val result = if (extracted) {
                WaveformMath.normalizeAmplitudes(raw, minHeight = 0.16f)
            } else {
                WaveformMath.generateDeterministicProfile(cacheKey, barCount)
            }
            waveformCache.put(key, result)
            return result
        }
    }
}
