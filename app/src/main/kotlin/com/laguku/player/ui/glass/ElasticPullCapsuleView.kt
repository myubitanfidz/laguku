package com.laguku.player.ui.glass

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.laguku.player.ui.motion.SpringAnimatorHelper
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * Elastic Pull-to-Stretch Capsule with trailing `|||` grip handle, 1:1 rubber-band
 * horizontal elongation, tabular-nums rolling numerals with subtle vertical velocity smear,
 * live preview text, haptic step detents, and damped spring rebound.
 *
 * Uses vibrancy surface fills (no nested LiquidGlassDrawable) so it sits cleanly inside
 * single-surface Liquid Glass bottom sheets without Glass-on-Glass.
 * Zero object allocations inside [onDraw] and [onTouchEvent].
 */
class ElasticPullCapsuleView(context: Context) : View(context) {

    object ElasticPullMath {
        const val RUBBER_BAND_CONSTANT = 0.55f
        const val MAX_MOTION_BLUR_PX = 2.0f
        const val GRIP_FADE_OUT_MS = 180L

        data class StretchState(
            val widthPx: Float,
            val progress: Float,
            val overshootPx: Float
        )

        fun computeRubberBand(
            overshoot: Float,
            dim: Float,
            c: Float = RUBBER_BAND_CONSTANT
        ): Float {
            if (dim <= 0f) return 0f
            return (overshoot * dim * c) / (dim + c * abs(overshoot))
        }

        fun computeElasticWidth(
            dxPx: Float,
            baseWidthPx: Float,
            maxPullPx: Float,
            c: Float = RUBBER_BAND_CONSTANT
        ): StretchState {
            val safeBase = baseWidthPx.coerceAtLeast(1f)
            val safePull = maxPullPx.coerceAtLeast(1f)
            if (dxPx >= 0f) {
                val stretch = if (dxPx <= safePull) {
                    dxPx
                } else {
                    safePull + computeRubberBand(dxPx - safePull, safePull, c)
                }
                return StretchState(
                    widthPx = safeBase + stretch,
                    progress = (dxPx / safePull).coerceIn(0f, 1f),
                    overshootPx = (dxPx - safePull).coerceAtLeast(0f)
                )
            }
            val minW = safeBase * 0.86f
            val damped = computeRubberBand(dxPx, safePull * 0.35f, c)
            return StretchState(
                widthPx = (safeBase + damped).coerceAtLeast(minW),
                progress = 0f,
                overshootPx = 0f
            )
        }

        fun resolveSteppedValue(
            startValue: Float,
            dxPx: Float,
            pixelsPerStep: Float,
            step: Float,
            minValue: Float,
            maxValue: Float
        ): Float {
            val safeStep = step.coerceAtLeast(0.0001f)
            val safePps = pixelsPerStep.coerceAtLeast(1f)
            val raw = startValue + round(dxPx / safePps) * safeStep
            val snappedSteps = round((raw - minValue) / safeStep)
            return (minValue + snappedSteps * safeStep).coerceIn(minValue, maxValue)
        }

        fun computeRollingBlurPx(velocityPxPerSec: Float, reducedMotion: Boolean = false): Float {
            if (reducedMotion) return 0f
            return ((abs(velocityPxPerSec) / 1400f) * MAX_MOTION_BLUR_PX).coerceIn(0f, MAX_MOTION_BLUR_PX)
        }

        fun formatSleepTimerPreview(minutes: Int, nowHour24: Int, nowMinute: Int): String {
            if (minutes <= 0) return "Nonaktif"
            val totalMins = ((nowHour24 * 60 + nowMinute) + minutes) % 1440
            val safeTotal = if (totalMins < 0) totalMins + 1440 else totalMins
            val outH = safeTotal / 60
            val outM = safeTotal % 60
            return String.format(Locale.US, "%d min \u2022 %02d:%02d", minutes, outH, outM)
        }

        fun formatTempoPreview(speed: Float): String {
            val state = when {
                speed < 0.99f -> "Lambat"
                speed > 1.01f -> "Cepat"
                else -> "Normal"
            }
            return String.format(Locale.US, "%.2f\u00D7 \u2022 %s", speed, state)
        }
    }

    var onValuePreviewChanged: ((Float) -> Unit)? = null
    var onValueCommitted: ((Float) -> Unit)? = null
    var onTap: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val capsuleHeightPx = 48f * density
    private val baseWidthPx = 128f * density

    private var minValue = 0f
    private var maxValue = 90f
    private var stepValue = 5f
    private var currentValue = 0f
    private var pixelsPerStepPx = 10f * density
    private var valueFormatter: (Float) -> String = { v -> "${v.roundToInt()}" }
    private var previewFormatter: (Float) -> String = { "" }

    private var cachedValueText = "0"
    private var cachedPrevText = "0"
    private var cachedPreviewText = ""
    private var accentColor = CoverPaletteExtractor.defaultPalette().accentGlow

    private var animatedWidthPx = baseWidthPx
    private var rollOffsetY = 0f
    private var rollBlurPx = 0f
    private var gripAlpha = 0.55f
    private var isActiveVisual = false

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var lastX = 0f
    private var lastTimeMs = 0L
    private var velocityX = 0f
    private var dragStartValue = 0f
    private var hasDragged = false

    private val capsuleRect = RectF()
    private val rimRect = RectF()
    private val capsuleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x22FFFFFF
    }
    private val capsuleAccentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x336BE2C4
    }
    private val capsuleRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = (1.0f * density).coerceAtLeast(1f)
        color = 0x48FFFFFF
    }
    private val gripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = (1.6f * density).coerceAtLeast(1.5f)
        color = 0xFFFFFFFF.toInt()
    }
    private val valueTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15f, resources.displayMetrics)
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.LEFT
    }
    private val valueSmearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = valueTextPaint.textSize
        typeface = valueTextPaint.typeface
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.LEFT
        alpha = 0
    }
    private val previewTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFFFFFF.toInt()
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12.5f, resources.displayMetrics)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.LEFT
    }

    init {
        minimumHeight = capsuleHeightPx.toInt()
        isClickable = true
        isFocusable = true
        updateCachedLabels(currentValue, currentValue)
        syncAccentPaints()
    }

    fun configure(
        minValue: Float,
        maxValue: Float,
        step: Float,
        initialValue: Float,
        pixelsPerStepDp: Float = 9f,
        valueFormatter: (Float) -> String,
        previewFormatter: (Float) -> String
    ) {
        this.minValue = minValue
        this.maxValue = maxOf(minValue + step, maxValue)
        this.stepValue = step.coerceAtLeast(0.0001f)
        this.pixelsPerStepPx = (pixelsPerStepDp * density).coerceAtLeast(4f)
        this.valueFormatter = valueFormatter
        this.previewFormatter = previewFormatter
        setValue(initialValue, notify = false)
    }

    fun setValue(value: Float, notify: Boolean = false) {
        val prev = currentValue
        val clamped = value.coerceIn(minValue, maxValue)
        currentValue = clamped
        isActiveVisual = clamped > minValue + stepValue * 0.25f &&
            !(minValue < 1f && maxValue > 1f && abs(clamped - 1.0f) < 0.01f)
        updateCachedLabels(prev, clamped)
        if (notify) {
            onValuePreviewChanged?.invoke(clamped)
            onValueCommitted?.invoke(clamped)
        }
        invalidate()
    }

    fun getValue(): Float = currentValue

    fun setAccentColor(color: Int) {
        if (accentColor == color) return
        accentColor = color
        syncAccentPaints()
        invalidate()
    }

    private fun syncAccentPaints() {
        capsuleAccentPaint.color = (0x3D shl 24) or (accentColor and 0x00FFFFFF)
    }

    private fun updateCachedLabels(prev: Float, next: Float) {
        cachedPrevText = valueFormatter(prev)
        cachedValueText = valueFormatter(next)
        cachedPreviewText = previewFormatter(next)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredH = (52f * density).toInt()
        val w = resolveSize((280f * density).toInt(), widthMeasureSpec)
        val h = resolveSize(desiredH, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDetachedFromWindow() {
        SpringAnimatorHelper.cancelSpring(this)
        activePointerId = MotionEvent.INVALID_POINTER_ID
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val capH = minOf(capsuleHeightPx, h - 4f * density)
        val top = (h - capH) * 0.5f
        val bottom = top + capH
        val maxAvailW = (w - 8f * density).coerceAtLeast(baseWidthPx)
        val capW = animatedWidthPx.coerceIn(baseWidthPx * 0.84f, maxAvailW)
        val radius = capH * 0.5f

        capsuleRect.set(0f, top, capW, bottom)
        canvas.drawRoundRect(capsuleRect, radius, radius, if (isActiveVisual) capsuleAccentPaint else capsuleFillPaint)

        val halfStroke = capsuleRimPaint.strokeWidth * 0.5f
        rimRect.set(
            capsuleRect.left + halfStroke,
            capsuleRect.top + halfStroke,
            capsuleRect.right - halfStroke,
            capsuleRect.bottom - halfStroke
        )
        canvas.drawRoundRect(rimRect, (radius - halfStroke).coerceAtLeast(0f), (radius - halfStroke).coerceAtLeast(0f), capsuleRimPaint)

        // Rolling numeral with clipped capsule interior and <=2px motion smear
        val textX = 16f * density
        val fm = valueTextPaint.fontMetrics
        val baseTextY = capsuleRect.centerY() - (fm.ascent + fm.descent) * 0.5f

        val clipSave = canvas.save()
        canvas.clipRect(capsuleRect.left + 8f * density, capsuleRect.top, (capsuleRect.right - 26f * density).coerceAtLeast(textX + 8f), capsuleRect.bottom)
        if (abs(rollOffsetY) > 0.4f && rollBlurPx > 0.1f) {
            valueSmearPaint.alpha = (90f * (rollBlurPx / ElasticPullMath.MAX_MOTION_BLUR_PX)).roundToInt().coerceIn(0, 110)
            canvas.drawText(cachedPrevText, textX, baseTextY + rollOffsetY - rollBlurPx * 2.2f, valueSmearPaint)
            canvas.drawText(cachedValueText, textX, baseTextY + rollOffsetY + rollBlurPx, valueSmearPaint)
        }
        canvas.drawText(cachedValueText, textX, baseTextY + rollOffsetY, valueTextPaint)
        canvas.restoreToCount(clipSave)

        // Trailing 3-bar vertical grip handle (|||)
        gripPaint.alpha = (gripAlpha.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        if (gripPaint.alpha > 4) {
            val gripRight = capsuleRect.right - 12f * density
            val barHalfH = 7f * density
            val barGap = 4f * density
            val cy = capsuleRect.centerY()
            for (i in 0 until 3) {
                val gx = gripRight - i * barGap
                canvas.drawLine(gx, cy - barHalfH, gx, cy + barHalfH, gripPaint)
            }
        }

        // Adjacent live preview text (no layout jitter)
        val previewX = capsuleRect.right + 12f * density
        if (previewX < w - 8f * density && cachedPreviewText.isNotEmpty()) {
            val pFm = previewTextPaint.fontMetrics
            val previewY = capsuleRect.centerY() - (pFm.ascent + pFm.descent) * 0.5f
            val pSave = canvas.save()
            canvas.clipRect(previewX, 0f, w, h)
            canvas.drawText(cachedPreviewText, previewX, previewY, previewTextPaint)
            canvas.restoreToCount(pSave)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val nowMs = SystemClock.elapsedRealtime()
        val maxPullPx = ((width - baseWidthPx - 64f * density).coerceAtLeast(72f * density))
            .coerceAtMost(140f * density)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (activePointerId != MotionEvent.INVALID_POINTER_ID) return true
                activePointerId = event.getPointerId(0)
                parent?.requestDisallowInterceptTouchEvent(true)
                SpringAnimatorHelper.cancelSpring(this, CHANNEL_WIDTH)
                SpringAnimatorHelper.cancelSpring(this, CHANNEL_GRIP)
                downX = event.x
                lastX = event.x
                lastTimeMs = nowMs
                velocityX = 0f
                dragStartValue = currentValue
                hasDragged = false
                gripAlpha = 0.95f
                invalidate()
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> return activePointerId != MotionEvent.INVALID_POINTER_ID

            MotionEvent.ACTION_MOVE -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                val pIdx = event.findPointerIndex(activePointerId)
                if (pIdx < 0) return true
                val x = event.getX(pIdx)
                val dx = x - downX
                if (!hasDragged && abs(dx) > touchSlop * 0.45f) {
                    hasDragged = true
                }
                val dtSec = ((nowMs - lastTimeMs).coerceAtLeast(1L)) / 1000f
                val instV = (x - lastX) / dtSec
                velocityX = velocityX * 0.35f + instV * 0.65f
                lastX = x
                lastTimeMs = nowMs

                if (hasDragged) {
                    val stretch = ElasticPullMath.computeElasticWidth(dx, baseWidthPx, maxPullPx)
                    animatedWidthPx = stretch.widthPx
                    val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context)
                    rollBlurPx = ElasticPullMath.computeRollingBlurPx(velocityX, reduced)

                    val nextVal = ElasticPullMath.resolveSteppedValue(
                        startValue = dragStartValue,
                        dxPx = dx,
                        pixelsPerStep = pixelsPerStepPx,
                        step = stepValue,
                        minValue = minValue,
                        maxValue = maxValue
                    )
                    if (abs(nextVal - currentValue) > stepValue * 0.1f) {
                        val goingUp = nextVal > currentValue
                        val prev = currentValue
                        currentValue = nextVal
                        isActiveVisual = nextVal > minValue + stepValue * 0.25f &&
                            !(minValue < 1f && maxValue > 1f && abs(nextVal - 1.0f) < 0.01f)
                        updateCachedLabels(prev, nextVal)
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onValuePreviewChanged?.invoke(nextVal)
                        if (!reduced) {
                            val startRoll = if (goingUp) 10f * density else -10f * density
                            SpringAnimatorHelper.animateSpring(
                                key = this,
                                start = startRoll,
                                target = 0f,
                                stiffness = SpringAnimatorHelper.SPRING_SNAPPY.stiffness,
                                dampingRatio = SpringAnimatorHelper.SPRING_SNAPPY.dampingRatio,
                                valueThreshold = 0.2f,
                                channel = CHANNEL_ROLL,
                                onUpdate = { ry ->
                                    rollOffsetY = ry
                                    invalidate()
                                }
                            )
                        }
                    }
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                activePointerId = MotionEvent.INVALID_POINTER_ID
                parent?.requestDisallowInterceptTouchEvent(false)
                val isCancel = event.actionMasked == MotionEvent.ACTION_CANCEL
                val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context)
                rollBlurPx = 0f
                rollOffsetY = 0f

                if (!hasDragged && !isCancel) {
                    onTap?.invoke()
                } else if (hasDragged && !isCancel) {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onValueCommitted?.invoke(currentValue)
                }

                val settle = if (reduced) SpringAnimatorHelper.SPRING_REDUCED_MOTION else SpringAnimatorHelper.SPRING_BOUNCY
                SpringAnimatorHelper.animateSpring(
                    key = this,
                    start = animatedWidthPx,
                    target = baseWidthPx,
                    stiffness = settle.stiffness,
                    dampingRatio = settle.dampingRatio,
                    valueThreshold = 0.25f,
                    channel = CHANNEL_WIDTH,
                    initialVelocity = if (isCancel) 0f else velocityX * 0.25f,
                    onUpdate = { wPx ->
                        animatedWidthPx = wPx
                        invalidate()
                    }
                )
                val fadeProfile = if (reduced) {
                    SpringAnimatorHelper.SPRING_REDUCED_MOTION
                } else {
                    SpringAnimatorHelper.springFromResponse(ElasticPullMath.GRIP_FADE_OUT_MS.toFloat(), 0.92f)
                }
                SpringAnimatorHelper.animateSpring(
                    key = this,
                    start = gripAlpha,
                    target = 0.55f,
                    stiffness = fadeProfile.stiffness,
                    dampingRatio = fadeProfile.dampingRatio,
                    valueThreshold = 0.01f,
                    channel = CHANNEL_GRIP,
                    onUpdate = { a ->
                        gripAlpha = a.coerceIn(0f, 1f)
                        invalidate()
                    }
                )
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private companion object {
        const val CHANNEL_WIDTH = 51
        const val CHANNEL_ROLL = 52
        const val CHANNEL_GRIP = 53
    }
}
