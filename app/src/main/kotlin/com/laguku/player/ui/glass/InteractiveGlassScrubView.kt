package com.laguku.player.ui.glass

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.laguku.player.model.CoverPalette
import com.laguku.player.ui.motion.SpringAnimatorHelper
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Interactive Liquid Glass pill bar supporting press-hold magnification,
 * 1:1 horizontal finger scrubbing with rubber-band edge damping, dynamic
 * indicator width interpolation, and spring snap-to-slot release.
 *
 * Zero object allocations inside [dispatchDraw] and [onTouchEvent].
 */
class InteractiveGlassScrubView(
    context: Context,
    cornerRadiusDp: Float = 24f,
    rimWidthDp: Float = 0.95f
) : FrameLayout(context) {

    object AbLoopAndTempoMath {
        const val MIN_AB_LOOP_SPAN_MS = 500L
        val SUPPORTED_VOCAL_TEMPOS = floatArrayOf(0.75f, 0.90f, 1.00f, 1.10f, 1.25f)

        fun isValidAbSpan(pointAMs: Long?, pointBMs: Long?, durationMs: Long = Long.MAX_VALUE): Boolean {
            return pointAMs != null &&
                pointBMs != null &&
                pointAMs >= 0L &&
                pointBMs <= durationMs.coerceAtLeast(0L) &&
                pointBMs > pointAMs + MIN_AB_LOOP_SPAN_MS
        }

        fun normalizeAbPoints(pointAMs: Long?, pointBMs: Long?, durationMs: Long): Pair<Long?, Long?> {
            val dur = durationMs.coerceAtLeast(0L)
            val a = pointAMs?.coerceAtLeast(0L)?.let { if (dur > 0L) it.coerceAtMost(dur) else it }
            val b = pointBMs?.coerceAtLeast(0L)?.let { if (dur > 0L) it.coerceAtMost(dur) else it }
            val resolvedB = if (a != null && b != null && b > a + MIN_AB_LOOP_SPAN_MS) b else null
            return a to resolvedB
        }

        fun shouldTriggerLoopJump(positionMs: Long, pointAMs: Long?, pointBMs: Long?): Boolean {
            return pointAMs != null &&
                pointBMs != null &&
                pointBMs > pointAMs + MIN_AB_LOOP_SPAN_MS &&
                positionMs >= pointBMs
        }

        fun normalizeVocalTempo(requested: Float): Float {
            if (!requested.isFinite()) return 1.00f
            var best = SUPPORTED_VOCAL_TEMPOS[2]
            var bestDiff = Float.MAX_VALUE
            for (i in SUPPORTED_VOCAL_TEMPOS.indices) {
                val candidate = SUPPORTED_VOCAL_TEMPOS[i]
                val diff = abs(requested - candidate)
                if (diff < bestDiff) {
                    bestDiff = diff
                    best = candidate
                }
            }
            return best
        }

        fun nextVocalTempo(current: Float): Float {
            val normalized = normalizeVocalTempo(current)
            val idx = SUPPORTED_VOCAL_TEMPOS.indexOfFirst { abs(it - normalized) < 0.01f }
            return if (idx < 0) {
                SUPPORTED_VOCAL_TEMPOS[2]
            } else {
                SUPPORTED_VOCAL_TEMPOS[(idx + 1) % SUPPORTED_VOCAL_TEMPOS.size]
            }
        }

        fun shouldApplyPlaybackParamsImmediately(isPlaying: Boolean): Boolean = isPlaying
    }

    object PartialMaskClipMath {
        data class CapsuleRect(
            val left: Float,
            val top: Float,
            val right: Float,
            val bottom: Float,
            val cornerRadius: Float
        )

        fun computeFullPillRadius(heightPx: Float): Float = heightPx.coerceAtLeast(0f) * 0.5f

        fun computeCapsuleRect(
            centerX: Float,
            capsuleWidth: Float,
            scaleX: Float,
            scaleY: Float,
            viewHeight: Int,
            verticalPaddingPx: Int
        ): CapsuleRect {
            val halfW = (capsuleWidth * scaleX * 0.5f).coerceAtLeast(1f)
            val baseHalfH = ((viewHeight - verticalPaddingPx * 2) * 0.5f).coerceAtLeast(4f)
            val halfH = (baseHalfH * scaleY).coerceAtLeast(1f)
            val cy = viewHeight * 0.5f
            val left = centerX - halfW
            val top = cy - halfH
            val right = centerX + halfW
            val bottom = cy + halfH
            val radius = minOf(right - left, bottom - top) * 0.5f
            return CapsuleRect(left, top, right, bottom, radius)
        }

        fun computeSlotOverlapFraction(
            slotLeft: Float,
            slotRight: Float,
            lensLeft: Float,
            lensRight: Float
        ): Float {
            val width = slotRight - slotLeft
            if (width <= 0f) return 0f
            val overlap = (minOf(slotRight, lensRight) - maxOf(slotLeft, lensLeft)).coerceAtLeast(0f)
            return (overlap / width).coerceIn(0f, 1f)
        }
    }

    object ScrubMath {

        fun computeRubberBand(
            position: Float,
            minBound: Float,
            maxBound: Float,
            maxOvershoot: Float
        ): Float {
            if (minBound >= maxBound) return minBound
            if (position in minBound..maxBound) return position
            val dim = maxOvershoot.coerceAtLeast(1f)
            val bound = if (position < minBound) minBound else maxBound
            val overshoot = position - bound
            val damped = (overshoot * dim * 0.55f) / (dim + 0.55f * abs(overshoot))
            return bound + damped
        }

        fun nearestSlotIndex(centerX: Float, slotCenters: FloatArray): Int {
            if (slotCenters.isEmpty()) return 0
            var bestIdx = 0
            var bestDist = abs(centerX - slotCenters[0])
            for (i in 1 until slotCenters.size) {
                val dist = abs(centerX - slotCenters[i])
                if (dist < bestDist) {
                    bestDist = dist
                    bestIdx = i
                }
            }
            return bestIdx
        }

        fun interpolateSlotWidth(
            centerX: Float,
            slotCenters: FloatArray,
            slotWidths: FloatArray
        ): Float {
            if (slotCenters.isEmpty() || slotWidths.isEmpty()) return 0f
            val count = minOf(slotCenters.size, slotWidths.size)
            if (count == 1 || centerX <= slotCenters[0]) return slotWidths[0]
            if (centerX >= slotCenters[count - 1]) return slotWidths[count - 1]
            for (i in 0 until count - 1) {
                val c0 = slotCenters[i]
                val c1 = slotCenters[i + 1]
                if (centerX in c0..c1) {
                    val span = (c1 - c0).coerceAtLeast(1f)
                    val t = ((centerX - c0) / span).coerceIn(0f, 1f)
                    return slotWidths[i] + (slotWidths[i + 1] - slotWidths[i]) * t
                }
            }
            return slotWidths[count - 1]
        }
    }

    class ScrubDwellController(val dwellDelayMs: Long = DWELL_DELAY_MS) {
        companion object {
            const val DWELL_DELAY_MS = 240L
        }

        var committedIndex: Int = 0
            private set
        var hoveredIndex: Int = 0
            private set
        var dwellCommitted: Boolean = false
            private set
        private var hoveredAtMs: Long = 0L

        fun onTouchDown(initialSelectedIndex: Int) {
            committedIndex = initialSelectedIndex
            hoveredIndex = initialSelectedIndex
            dwellCommitted = false
            hoveredAtMs = 0L
        }

        fun onHoverSlot(index: Int, nowMs: Long): Boolean {
            if (index == hoveredIndex) return false
            hoveredIndex = index
            hoveredAtMs = nowMs
            dwellCommitted = false
            return true
        }

        fun onDwellTimeout(nowMs: Long): Int? {
            if (dwellCommitted || hoveredIndex == committedIndex) return null
            if (nowMs - hoveredAtMs < dwellDelayMs) return null
            committedIndex = hoveredIndex
            dwellCommitted = true
            return hoveredIndex
        }

        fun onTouchUp(targetIndex: Int, isCancel: Boolean): Int? {
            val result = if (isCancel || (dwellCommitted && targetIndex == committedIndex)) {
                null
            } else {
                committedIndex = targetIndex
                targetIndex
            }
            dwellCommitted = false
            hoveredAtMs = 0L
            return result
        }
    }

    var onSlotPreviewChanged: ((Int) -> Unit)? = null
    var onSlotSelected: ((Int) -> Unit)? = null
    var onContinuousProgressChanged: ((Float) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val maxOvershootPx = 14f * density
    private val verticalPaddingPx = (5f * density).toInt()
    private val horizontalPaddingPx = (6f * density).toInt()

    private val containerGlass = LiquidGlassDrawable(
        context,
        cornerRadiusDp,
        rimWidthDp = rimWidthDp.coerceAtLeast(1.05f)
    )
    private val indicatorGlass = LiquidGlassDrawable(
        context,
        (cornerRadiusDp - 6f).coerceAtLeast(14f),
        rimWidthDp = (rimWidthDp * 1.25f).coerceAtLeast(1.15f)
    )
    private val indicatorBounds = Rect()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dwellController = ScrubDwellController()

    private val slotsRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(horizontalPaddingPx, verticalPaddingPx, horizontalPaddingPx, verticalPaddingPx)
    }
    private val accentSlotsRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(horizontalPaddingPx, verticalPaddingPx, horizontalPaddingPx, verticalPaddingPx)
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        visibility = GONE
    }
    private var hasDualMaskLayers: Boolean = false
    private val lensClipPath = Path()
    private val lensClipRect = RectF()

    private var slotCenters = FloatArray(0)
    private var slotWidths = FloatArray(0)
    private var selectedIndex: Int = 0
    private var previewIndex: Int = 0

    private var capsuleCenterX: Float = 0f
    private var capsuleWidth: Float = 0f
    private var capsuleScaleX: Float = 1f
    private var capsuleScaleY: Float = 1f
    private var indicatorInitialized: Boolean = false

    private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var downX: Float = 0f
    private var lastMoveX: Float = 0f
    private var lastMoveTimeMs: Long = 0L
    private var lastVelocityPxPerSec: Float = 0f
    private var isPressedScrub: Boolean = false
    private var hasDragged: Boolean = false
    private var neutralLensMode: Boolean = false

    private var abStartFraction: Float = -1f
    private var abEndFraction: Float = -1f
    private val abMarkerRect = RectF()
    private val abSpanRect = RectF()
    private val abMarkerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xE07CE7FF.toInt()
    }
    private val abSpanPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x267CE7FF
    }

    private val dwellRunnable = Runnable {
        val committed = dwellController.onDwellTimeout(SystemClock.elapsedRealtime()) ?: return@Runnable
        if (committed in slotCenters.indices) {
            selectedIndex = committed
            previewIndex = committed
            indicatorGlass.setSpecularIntensity(1f)
            val haptic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                HapticFeedbackConstants.CONFIRM
            } else {
                HapticFeedbackConstants.CLOCK_TICK
            }
            performHapticFeedback(haptic)
            onSlotSelected?.invoke(committed)
            invalidate()
        }
    }

    init {
        background = containerGlass
        setWillNotDraw(false)
        clipChildren = false
        clipToPadding = false
        containerGlass.setTintProfile(
            baseFraction = DEFAULT_CONTAINER_BASE_FRACTION,
            accentFraction = 0.08f,
            preferAccentGlow = false
        )
        indicatorGlass.setTintProfile(
            baseFraction = DEFAULT_LENS_BASE_FRACTION,
            accentFraction = 0.34f,
            preferAccentGlow = true
        )
        indicatorGlass.setSpecularIntensity(IDLE_LENS_SPECULAR)
        addView(slotsRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(accentSlotsRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun setNeutralLensMode(neutral: Boolean) {
        neutralLensMode = neutral
        if (neutral) {
            containerGlass.setTintProfile(
                baseFraction = DEFAULT_CONTAINER_BASE_FRACTION,
                accentFraction = 0.06f,
                preferAccentGlow = false
            )
            indicatorGlass.setTintProfile(
                baseFraction = DEFAULT_LENS_BASE_FRACTION,
                accentFraction = 0.14f,
                preferAccentGlow = false
            )
        } else {
            containerGlass.setTintProfile(
                baseFraction = DEFAULT_CONTAINER_BASE_FRACTION,
                accentFraction = 0.08f,
                preferAccentGlow = false
            )
            indicatorGlass.setTintProfile(
                baseFraction = DEFAULT_LENS_BASE_FRACTION,
                accentFraction = 0.34f,
                preferAccentGlow = true
            )
        }
        indicatorGlass.setSpecularIntensity(IDLE_LENS_SPECULAR)
        invalidate()
    }

    fun setSlots(views: List<View>) {
        hasDualMaskLayers = false
        accentSlotsRow.removeAllViews()
        accentSlotsRow.visibility = GONE
        slotsRow.removeAllViews()
        slotCenters = FloatArray(views.size)
        slotWidths = FloatArray(views.size)
        for (v in views) {
            slotsRow.addView(v, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        }
        selectedIndex = selectedIndex.coerceIn(0, (views.size - 1).coerceAtLeast(0))
        previewIndex = selectedIndex
        indicatorInitialized = false
        requestLayout()
    }

    /**
     * Enables pixel-accurate partial color masking: [baseViews] render neutral outside the
     * sliding lens pill while [accentViews] render accent-colored strictly inside the lens path.
     */
    fun setSlotPairs(baseViews: List<View>, accentViews: List<View>) {
        val count = minOf(baseViews.size, accentViews.size)
        slotsRow.removeAllViews()
        accentSlotsRow.removeAllViews()
        slotCenters = FloatArray(count)
        slotWidths = FloatArray(count)
        for (i in 0 until count) {
            slotsRow.addView(baseViews[i], LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
            accentSlotsRow.addView(accentViews[i], LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        }
        hasDualMaskLayers = count > 0
        accentSlotsRow.visibility = if (hasDualMaskLayers) VISIBLE else GONE
        selectedIndex = selectedIndex.coerceIn(0, (count - 1).coerceAtLeast(0))
        previewIndex = selectedIndex
        indicatorInitialized = false
        requestLayout()
    }

    fun setPalette(palette: CoverPalette) {
        containerGlass.setPalette(palette)
        indicatorGlass.setPalette(palette)
        containerGlass.setPureLiquidColor(palette.vividPrimary)
        indicatorGlass.setPureLiquidColor(palette.vividPrimary)
        abMarkerPaint.color = (0xE0 shl 24) or (palette.accentGlow and 0x00FFFFFF)
        abSpanPaint.color = (0x26 shl 24) or (palette.accentGlow and 0x00FFFFFF)
        invalidate()
    }

    fun setSampledBackdrop(ambientColor: Int, luminance: Float) {
        containerGlass.setSampledBackdrop(ambientColor, luminance)
        indicatorGlass.setSampledBackdrop(ambientColor, luminance)
    }

    fun setAbLoopMarkers(pointAMs: Long?, pointBMs: Long?, durationMs: Long) {
        if (durationMs <= 0L || pointAMs == null) {
            abStartFraction = -1f
            abEndFraction = -1f
            invalidate()
            return
        }
        abStartFraction = (pointAMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        abEndFraction = if (pointBMs != null && pointBMs > pointAMs + AbLoopAndTempoMath.MIN_AB_LOOP_SPAN_MS) {
            (pointBMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        } else {
            -1f
        }
        invalidate()
    }

    fun setGlassTransparency(level: Float) {
        containerGlass.setContinuousTransparency(level)
        indicatorGlass.setContinuousTransparency(level)
        invalidate()
    }

    fun setAccessibilityFlags(flags: LiquidGlassDrawable.AccessibilityFlags) {
        containerGlass.setAccessibilityFlags(flags)
        indicatorGlass.setAccessibilityFlags(flags)
        invalidate()
    }

    fun getSelectedIndex(): Int = selectedIndex

    fun setSelectedIndex(index: Int, animate: Boolean = true) {
        if (slotCenters.isEmpty()) {
            selectedIndex = index.coerceAtLeast(0)
            previewIndex = selectedIndex
            return
        }
        val target = index.coerceIn(0, slotCenters.lastIndex)
        selectedIndex = target
        previewIndex = target
        moveCapsuleToSlot(target, animate)
    }

    fun isActivelyScrubbing(): Boolean = isPressedScrub

    fun setVisualProgress(progress: Float) {
        if (isPressedScrub || slotCenters.size < 2) return
        val maxIdx = slotCenters.lastIndex
        val p = progress.coerceIn(0f, maxIdx.toFloat())
        val low = p.toInt().coerceIn(0, maxIdx)
        val high = (low + 1).coerceIn(0, maxIdx)
        val frac = (p - low).coerceIn(0f, 1f)
        SpringAnimatorHelper.cancelSpring(this, CHANNEL_CENTER)
        SpringAnimatorHelper.cancelSpring(this, CHANNEL_WIDTH)
        capsuleCenterX = slotCenters[low] + (slotCenters[high] - slotCenters[low]) * frac
        capsuleWidth = slotWidths[low] + (slotWidths[high] - slotWidths[low]) * frac
        indicatorInitialized = true
        invalidate()
    }

    private fun syncPillCornerRadii(viewHeight: Int) {
        if (viewHeight <= 0) return
        containerGlass.setCornerRadius(PartialMaskClipMath.computeFullPillRadius(viewHeight.toFloat()))
        val lensH = (viewHeight - verticalPaddingPx * 2).coerceAtLeast(8)
        indicatorGlass.setCornerRadius(PartialMaskClipMath.computeFullPillRadius(lensH.toFloat()))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        syncPillCornerRadii(h)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        syncPillCornerRadii(height)
        val count = slotsRow.childCount
        if (count <= 0) return
        if (slotCenters.size != count) {
            slotCenters = FloatArray(count)
            slotWidths = FloatArray(count)
        }
        val rowLeft = slotsRow.left.toFloat()
        for (i in 0 until count) {
            val child = slotsRow.getChildAt(i)
            slotCenters[i] = rowLeft + (child.left + child.right) * 0.5f
            slotWidths[i] = (child.right - child.left).toFloat().coerceAtLeast(1f)
        }
        if (!indicatorInitialized && !isPressedScrub) {
            val idx = selectedIndex.coerceIn(0, count - 1)
            capsuleCenterX = slotCenters[idx]
            capsuleWidth = slotWidths[idx]
            indicatorInitialized = true
        } else if (!isPressedScrub && changed) {
            val idx = selectedIndex.coerceIn(0, count - 1)
            capsuleCenterX = slotCenters[idx]
            capsuleWidth = slotWidths[idx]
        }
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        val hasLens = slotCenters.isNotEmpty() && capsuleWidth > 0f && height > 0
        if (hasLens) {
            val halfW = (capsuleWidth * capsuleScaleX * 0.5f).coerceAtLeast(1f)
            val baseHalfH = ((height - verticalPaddingPx * 2) * 0.5f).coerceAtLeast(4f)
            val halfH = (baseHalfH * capsuleScaleY).coerceAtLeast(1f)
            val cy = height * 0.5f
            val l = capsuleCenterX - halfW
            val t = cy - halfH
            val r = capsuleCenterX + halfW
            val b = cy + halfH
            val pillRadius = minOf(r - l, b - t) * 0.5f
            indicatorBounds.set(l.roundToInt(), t.roundToInt(), r.roundToInt(), b.roundToInt())
            indicatorGlass.setCornerRadius(pillRadius)
            indicatorGlass.bounds = indicatorBounds
            indicatorGlass.draw(canvas)

            if (hasDualMaskLayers) {
                lensClipRect.set(l, t, r, b)
                lensClipPath.rewind()
                lensClipPath.addRoundRect(lensClipRect, pillRadius, pillRadius, Path.Direction.CW)
            }
        }
        if (abStartFraction >= 0f && width > horizontalPaddingPx * 2 && height > verticalPaddingPx * 2) {
            val trackLeft = horizontalPaddingPx.toFloat()
            val trackWidth = (width - horizontalPaddingPx * 2).toFloat()
            val markerHalfW = 1.5f * density
            val topY = verticalPaddingPx.toFloat() + 2f * density
            val bottomY = (height - verticalPaddingPx).toFloat() - 2f * density
            val ax = trackLeft + trackWidth * abStartFraction
            if (abEndFraction > abStartFraction) {
                val bx = trackLeft + trackWidth * abEndFraction
                abSpanRect.set(ax, topY, bx, bottomY)
                canvas.drawRoundRect(abSpanRect, markerHalfW, markerHalfW, abSpanPaint)
                abMarkerRect.set(bx - markerHalfW, topY, bx + markerHalfW, bottomY)
                canvas.drawRoundRect(abMarkerRect, markerHalfW, markerHalfW, abMarkerPaint)
            }
            abMarkerRect.set(ax - markerHalfW, topY, ax + markerHalfW, bottomY)
            canvas.drawRoundRect(abMarkerRect, markerHalfW, markerHalfW, abMarkerPaint)
        }
        if (hasDualMaskLayers && hasLens) {
            val drawingTime = drawingTime
            // Outside sliding lens: neutral icons/labels
            val outsideSave = canvas.save()
            canvas.clipOutPath(lensClipPath)
            drawChild(canvas, slotsRow, drawingTime)
            canvas.restoreToCount(outsideSave)

            // Inside sliding lens: pixel-accurate accent icons/labels
            val insideSave = canvas.save()
            canvas.clipPath(lensClipPath)
            drawChild(canvas, accentSlotsRow, drawingTime)
            canvas.restoreToCount(insideSave)
        } else {
            super.dispatchDraw(canvas)
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        return slotCenters.isNotEmpty()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (slotCenters.isEmpty()) return super.onTouchEvent(event)
        val nowMs = SystemClock.elapsedRealtime()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (isPressedScrub) return true
                activePointerId = event.getPointerId(0)
                val x = event.x
                val y = event.y
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = x
                lastMoveX = x
                lastMoveTimeMs = nowMs
                lastVelocityPxPerSec = 0f
                isPressedScrub = true
                hasDragged = false
                previewIndex = selectedIndex
                dwellController.onTouchDown(selectedIndex)
                mainHandler.removeCallbacks(dwellRunnable)
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context)
                indicatorGlass.setTintProfile(
                    baseFraction = DEFAULT_LENS_BASE_FRACTION,
                    accentFraction = if (neutralLensMode) 0.16f else 0.42f,
                    preferAccentGlow = !neutralLensMode
                )
                indicatorGlass.setMotionState(0f, touchActive = true)
                indicatorGlass.setSpecularIntensity(ACTIVE_LENS_SPECULAR)
                indicatorGlass.setFingertipIllumination(x - indicatorBounds.left, y - indicatorBounds.top, 1f)
                containerGlass.setFingertipIllumination(x, y, 0.55f)
                SpringAnimatorHelper.broadcastNeighborLightBleed(this, x, y, active = true)
                if (!reduced) {
                    animateCapsuleScale(
                        SpringAnimatorHelper.GelPhysicsMath.ACTIVE_LIFT_SCALE,
                        SpringAnimatorHelper.GelPhysicsMath.ACTIVE_LIFT_SCALE,
                        bouncy = false
                    )
                }
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // Multi-touch protection: ignore secondary fingers while active drag is running
                return isPressedScrub
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isPressedScrub) return false
                val pIdx = event.findPointerIndex(activePointerId)
                if (pIdx < 0) return true
                val x = event.getX(pIdx)
                val y = event.getY(pIdx)
                val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context)
                val dx = x - downX
                if (!hasDragged && abs(dx) > touchSlop * 0.4f) {
                    hasDragged = true
                }
                indicatorGlass.setFingertipIllumination(x - indicatorBounds.left, y - indicatorBounds.top, 1f)
                containerGlass.setFingertipIllumination(x, y, 0.55f)
                SpringAnimatorHelper.broadcastNeighborLightBleed(this, x, y, active = true)
                if (hasDragged) {
                    SpringAnimatorHelper.cancelSpring(this, CHANNEL_CENTER)
                    SpringAnimatorHelper.cancelSpring(this, CHANNEL_WIDTH)
                    val dtSec = ((nowMs - lastMoveTimeMs).coerceAtLeast(1L)) / 1000f
                    val vx = (x - lastMoveX) / dtSec
                    lastVelocityPxPerSec = lastVelocityPxPerSec * 0.35f + vx * 0.65f
                    lastMoveX = x
                    lastMoveTimeMs = nowMs

                    val firstC = slotCenters[0]
                    val lastC = slotCenters[slotCenters.lastIndex]
                    val clampedCenter = ScrubMath.computeRubberBand(x, firstC, lastC, maxOvershootPx)
                    capsuleCenterX = clampedCenter
                    capsuleWidth = ScrubMath.interpolateSlotWidth(clampedCenter, slotCenters, slotWidths)
                    onContinuousProgressChanged?.invoke(computeContinuousProgress(clampedCenter))
                    indicatorGlass.setMotionState(vx, touchActive = true)
                    val stretch = SpringAnimatorHelper.GelPhysicsMath.computeConstantVolumeStretch(vx, reduced)
                    val squash = SpringAnimatorHelper.GelPhysicsMath.computeConstantVolumeSquash(stretch)
                    indicatorGlass.setGelDeformation(stretch, squash)

                    val hovered = ScrubMath.nearestSlotIndex(clampedCenter, slotCenters)
                    if (dwellController.onHoverSlot(hovered, nowMs)) {
                        previewIndex = hovered
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onSlotPreviewChanged?.invoke(hovered)
                        mainHandler.removeCallbacks(dwellRunnable)
                        if (hovered != selectedIndex) {
                            mainHandler.postDelayed(dwellRunnable, ScrubDwellController.DWELL_DELAY_MS)
                        }
                    }
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (!isPressedScrub) return false
                val upId = event.getPointerId(event.actionIndex)
                if (upId != activePointerId) return true
                // Active finger lifted while secondary finger remained: treat as release
                return finishScrubInteraction(
                    x = event.getX(event.actionIndex),
                    y = event.getY(event.actionIndex),
                    isCancel = false
                )
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!isPressedScrub) return false
                val pIdx = event.findPointerIndex(activePointerId).takeIf { it >= 0 } ?: 0
                return finishScrubInteraction(
                    x = event.getX(pIdx),
                    y = event.getY(pIdx),
                    isCancel = event.actionMasked == MotionEvent.ACTION_CANCEL
                )
            }
        }
        return super.onTouchEvent(event)
    }

    private fun finishScrubInteraction(x: Float, y: Float, isCancel: Boolean): Boolean {
        isPressedScrub = false
        activePointerId = MotionEvent.INVALID_POINTER_ID
        val releaseVx = lastVelocityPxPerSec
        lastVelocityPxPerSec = 0f
        mainHandler.removeCallbacks(dwellRunnable)
        parent?.requestDisallowInterceptTouchEvent(false)
        val prevSelected = selectedIndex
        val target = if (isCancel) {
            selectedIndex
        } else if (hasDragged) {
            val vxPxPerMs = releaseVx / 1000f
            val baseNearest = ScrubMath.nearestSlotIndex(capsuleCenterX, slotCenters)
            if (abs(vxPxPerMs) > FLICK_VELOCITY_PX_PER_MS && baseNearest == prevSelected) {
                val projectedX = capsuleCenterX + ((releaseVx / 1000f) * 0.998f) / (1f - 0.998f) * 0.25f
                val projectedIdx = ScrubMath.nearestSlotIndex(projectedX, slotCenters)
                if (projectedIdx != prevSelected) {
                    projectedIdx
                } else {
                    (prevSelected + if (vxPxPerMs > 0f) 1 else -1).coerceIn(0, slotCenters.lastIndex)
                }
            } else {
                baseNearest
            }
        } else {
            ScrubMath.nearestSlotIndex(x, slotCenters)
        }
        selectedIndex = target
        previewIndex = target
        indicatorGlass.setTintProfile(
            baseFraction = DEFAULT_LENS_BASE_FRACTION,
            accentFraction = if (neutralLensMode) 0.14f else 0.34f,
            preferAccentGlow = !neutralLensMode
        )
        indicatorGlass.setMotionState(0f, touchActive = false)
        indicatorGlass.setSpecularIntensity(IDLE_LENS_SPECULAR)
        indicatorGlass.setGelDeformation(1f, 1f)
        indicatorGlass.setFingertipIllumination(x, y, 0f)
        containerGlass.setFingertipIllumination(x, y, 0f)
        SpringAnimatorHelper.broadcastNeighborLightBleed(this, x, y, active = false)
        animateCapsuleScale(1f, 1f, bouncy = !isCancel && hasDragged)
        moveCapsuleToSlot(target, animate = true, initialVelocityPxPerSec = if (isCancel) 0f else releaseVx)
        val commitIdx = dwellController.onTouchUp(target, isCancel)
        if (!isCancel && target != prevSelected) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        if (commitIdx != null) {
            onSlotSelected?.invoke(commitIdx)
        }
        return true
    }

    fun cancelActiveInteractions() {
        mainHandler.removeCallbacks(dwellRunnable)
        isPressedScrub = false
        activePointerId = MotionEvent.INVALID_POINTER_ID
        lastVelocityPxPerSec = 0f
        hasDragged = false
        SpringAnimatorHelper.cancelSpring(this)
        indicatorGlass.setMotionState(0f, touchActive = false)
        capsuleScaleX = 1f
        capsuleScaleY = 1f
        if (selectedIndex in slotCenters.indices) {
            capsuleCenterX = slotCenters[selectedIndex]
            capsuleWidth = slotWidths[selectedIndex]
        }
        invalidate()
    }

    override fun onDetachedFromWindow() {
        cancelActiveInteractions()
        super.onDetachedFromWindow()
    }

    private fun computeContinuousProgress(centerX: Float): Float {
        val count = slotCenters.size
        if (count <= 1) return 0f
        if (centerX <= slotCenters[0]) return 0f
        if (centerX >= slotCenters[count - 1]) return (count - 1).toFloat()
        for (i in 0 until count - 1) {
            val c0 = slotCenters[i]
            val c1 = slotCenters[i + 1]
            if (centerX in c0..c1) {
                val span = (c1 - c0).coerceAtLeast(1f)
                return i.toFloat() + ((centerX - c0) / span).coerceIn(0f, 1f)
            }
        }
        return (count - 1).toFloat()
    }

    private fun moveCapsuleToSlot(index: Int, animate: Boolean, initialVelocityPxPerSec: Float = 0f) {
        if (index !in slotCenters.indices) return
        val targetX = slotCenters[index]
        val targetW = slotWidths[index]
        val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context)
        if (!animate || !indicatorInitialized || reduced) {
            SpringAnimatorHelper.cancelSpring(this, CHANNEL_CENTER)
            SpringAnimatorHelper.cancelSpring(this, CHANNEL_WIDTH)
            capsuleCenterX = targetX
            capsuleWidth = targetW
            indicatorInitialized = true
            invalidate()
            return
        }
        val profile = SpringAnimatorHelper.SPRING_SNAPPY
        SpringAnimatorHelper.animateSpring(
            key = this,
            start = capsuleCenterX,
            target = targetX,
            stiffness = profile.stiffness,
            dampingRatio = profile.dampingRatio,
            valueThreshold = 0.25f,
            channel = CHANNEL_CENTER,
            initialVelocity = initialVelocityPxPerSec.coerceIn(-2400f, 2400f),
            onUpdate = { x ->
                capsuleCenterX = x
                invalidate()
            }
        )
        SpringAnimatorHelper.animateSpring(
            key = this,
            start = capsuleWidth,
            target = targetW,
            stiffness = profile.stiffness,
            dampingRatio = profile.dampingRatio,
            valueThreshold = 0.25f,
            channel = CHANNEL_WIDTH,
            onUpdate = { w ->
                capsuleWidth = w
                invalidate()
            }
        )
    }

    private fun animateCapsuleScale(targetX: Float, targetY: Float, bouncy: Boolean = false) {
        val profile = when {
            SpringAnimatorHelper.isReducedMotionEnabled(context) -> SpringAnimatorHelper.SPRING_REDUCED_MOTION
            bouncy -> SpringAnimatorHelper.SPRING_BOUNCY
            else -> SpringAnimatorHelper.SPRING_SNAPPY
        }
        SpringAnimatorHelper.animateSpring(
            key = this,
            start = capsuleScaleX,
            target = targetX,
            stiffness = profile.stiffness,
            dampingRatio = profile.dampingRatio,
            channel = CHANNEL_SCALE_X,
            onUpdate = { sx ->
                capsuleScaleX = sx
                invalidate()
            }
        )
        SpringAnimatorHelper.animateSpring(
            key = this,
            start = capsuleScaleY,
            target = targetY,
            stiffness = profile.stiffness,
            dampingRatio = profile.dampingRatio,
            channel = CHANNEL_SCALE_Y,
            onUpdate = { sy ->
                capsuleScaleY = sy
                invalidate()
            }
        )
    }

    companion object {
        const val DEFAULT_CONTAINER_BASE_FRACTION = LiquidGlassDrawable.GlassTokens.DEFAULT_CONTAINER_BASE_FRACTION
        const val DEFAULT_LENS_BASE_FRACTION = LiquidGlassDrawable.GlassTokens.DEFAULT_LENS_BASE_FRACTION
        private const val IDLE_LENS_SPECULAR = 0.38f
        private const val ACTIVE_LENS_SPECULAR = 0.85f
        private const val FLICK_VELOCITY_PX_PER_MS = 0.11f
        private const val CHANNEL_CENTER = 10
        private const val CHANNEL_WIDTH = 11
        private const val CHANNEL_SCALE_X = 12
        private const val CHANNEL_SCALE_Y = 13
    }
}
