package com.laguku.player.ui.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.view.Choreographer
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import com.laguku.player.audio.BassOnsetDetector
import com.laguku.player.model.CoverPalette
import com.laguku.player.ui.glass.CoverPaletteExtractor
import com.laguku.player.ui.motion.SpringAnimatorHelper
import kotlin.math.abs

/**
 * Authentic spinning vinyl turntable (1 rev / 15s = 24 deg/s) using Choreographer
 * delta-time rotation, inertial spin-up/coast-down, concentric vinyl grooves,
 * stationary diagonal specular light sheen, 1:1 center label, metallic spindle,
 * and zero-allocation PCM ripple rings.
 *
 * Uses a 3-layer GPU hardware-layer stack so rotation animates strictly via [View.rotation]
 * without re-drawing grooves or shaders on the CPU every frame.
 */
class VinylDiscVisualizerView(context: Context) : FrameLayout(context) {

    /**
     * Pure JVM-testable vinyl turntable rotation physics with inertial spin-up,
     * smooth coast-to-stop preserving exact stopping angle, and Reduce Motion freeze.
     */
    class TurntablePhysics(
        private val targetDegPerSec: Float = TARGET_DEG_PER_SEC,
        private val inertiaUpSeconds: Float = INERTIA_UP_SECONDS,
        private val inertiaDownSeconds: Float = INERTIA_DOWN_SECONDS
    ) {
        var discAngleDeg: Float = 0f
            private set
        var currentSpeedDegPerSec: Float = 0f
            private set

        fun step(dtSec: Float, isPlaying: Boolean, reducedMotion: Boolean): Boolean {
            if (reducedMotion) {
                currentSpeedDegPerSec = 0f
                return false
            }
            if (dtSec <= 0f) return isPlaying || currentSpeedDegPerSec > COAST_STOP_EPSILON
            val targetSpeed = if (isPlaying) targetDegPerSec else 0f
            val inertiaSeconds = if (isPlaying) inertiaUpSeconds else inertiaDownSeconds
            val inertiaRate = (dtSec / inertiaSeconds).coerceIn(0f, 1f)
            currentSpeedDegPerSec += (targetSpeed - currentSpeedDegPerSec) * inertiaRate
            if (!isPlaying && currentSpeedDegPerSec <= COAST_STOP_EPSILON) {
                currentSpeedDegPerSec = 0f
                return false
            }
            discAngleDeg = (discAngleDeg + currentSpeedDegPerSec * dtSec) % 360f
            return true
        }

        fun stopSpeedOnly() {
            currentSpeedDegPerSec = 0f
        }
    }

    var onNext: (() -> Unit)? = null
    var onPrevious: (() -> Unit)? = null
    var onSeekDeltaMs: ((Long) -> Unit)? = null
    var onCollapse: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var palette: CoverPalette = CoverPaletteExtractor.defaultPalette()

    private var discBitmap: Bitmap? = null
    private var discShader: BitmapShader? = null
    private val shaderMatrix = Matrix()

    private var defaultCoverBitmap: Bitmap? = null
    private var defaultCoverShader: BitmapShader? = null
    private val defaultArtPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val defaultShaderMatrix = Matrix()

    private var isPlaying: Boolean = false
    private var isHostActive: Boolean = true
    private var isModeActive: Boolean = true
    private val turntablePhysics = TurntablePhysics()
    private var lastFrameNs: Long = 0L
    private var choreographerRunning: Boolean = false

    private var targetVisualizerLevel: Float = 0f
    private var smoothedVisualizerLevel: Float = 0f

    private var telemetryProvider: (() -> Long)? = null
    private var lastObservedBeatSeq: Int = 0
    private var hasObservedTelemetrySeq: Boolean = false
    private var smoothedBassEnergy: Float = 0f
    private var smoothedAmbientEnergy: Float = 0f

    private class BeatWaveRing {
        var active: Boolean = false
        var progress: Float = 0f
        var strength: Float = 0f
        var durationSec: Float = 0.68f
    }

    // Pre-allocated Paints and geometry caches (zero allocations in onDraw)
    private val vinylBasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF0E0E11.toInt()
    }
    private val vinylGroovePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.9f * density
    }
    private val vinylRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
        color = 0x3DFFFFFF
    }
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val labelFallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val labelRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        color = 0x52FFFFFF
    }
    private val centerHolePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF090B10.toInt()
    }
    private val spindleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        color = 0x88D8DEE9.toInt()
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val backlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val backlightColors = IntArray(3)
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val beatRings = Array(MAX_BEAT_RINGS) { BeatWaveRing() }
    private var nextRingSlot: Int = 0
    private var activeRingCount: Int = 0
    private val grooveRadii = FloatArray(GROOVE_COUNT)

    private var cachedDiscRadius = 0f
    private var cachedLabelRadius = 0f
    private var cachedSpindleRadius = 0f
    private var cachedMaxAvail = 0f

    private val rippleLayer = RippleOverlayView(context)
    private val platterView = VinylPlatterView(context)
    private val sheenLayer = VinylSheenView(context)

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!shouldKeepAnimating()) {
                stopLoop()
                return
            }
            val dtSec = if (lastFrameNs == 0L) {
                1f / 60f
            } else {
                ((frameTimeNanos - lastFrameNs).coerceIn(1_000_000L, 32_000_000L)) / 1_000_000_000f
            }
            lastFrameNs = frameTimeNanos

            // Exempt platter GPU rotation from ANIMATOR_DURATION_SCALE == 0f (e.g. MIUI Battery Saver)
            // while still halting when paused, off the Disk tab, or in background/onStop().
            val reducedMotion = SpringAnimatorHelper.isReducedMotionEnabled(context)
            val spinning = turntablePhysics.step(dtSec, isPlaying, reducedMotion = false)

            platterView.rotation = turntablePhysics.discAngleDeg

            val prevVis = smoothedVisualizerLevel
            val prevBacklight = (smoothedAmbientEnergy * 0.58f + smoothedBassEnergy * 0.42f).coerceIn(0f, 1f)
            val prevRingCount = activeRingCount

            val telemetryBits = telemetryProvider?.invoke() ?: 0L
            val seq = BassOnsetDetector.unpackBeatSeq(telemetryBits)
            val beatStrength = BassOnsetDetector.unpackBeatStrength(telemetryBits)
            val rawBass = BassOnsetDetector.unpackBassEnergy(telemetryBits)
            val rawAmbient = BassOnsetDetector.unpackAmbientEnergy(telemetryBits)

            if (hasObservedTelemetrySeq) {
                if (seq != lastObservedBeatSeq && isPlaying && !reducedMotion) {
                    spawnBeatRing(beatStrength)
                }
            } else {
                hasObservedTelemetrySeq = true
            }
            lastObservedBeatSeq = seq

            if (isPlaying) {
                smoothedVisualizerLevel += (targetVisualizerLevel - smoothedVisualizerLevel) * 0.25f
                val effectiveAmbient = maxOf(rawAmbient, targetVisualizerLevel * 0.65f)
                val ambientAlpha = (dtSec * 8f).coerceIn(0.05f, 0.40f)
                val bassAlpha = (dtSec * 14f).coerceIn(0.08f, 0.55f)
                smoothedAmbientEnergy += (effectiveAmbient - smoothedAmbientEnergy) * ambientAlpha
                smoothedBassEnergy += (rawBass - smoothedBassEnergy) * bassAlpha
            } else {
                val decay = (1f - dtSec * 6f).coerceIn(0f, 1f)
                smoothedVisualizerLevel *= decay
                smoothedAmbientEnergy *= decay
                smoothedBassEnergy *= decay
            }

            var ringsLeft = 0
            if (!reducedMotion) {
                for (i in beatRings.indices) {
                    val ring = beatRings[i]
                    if (!ring.active) continue
                    ring.progress += dtSec / ring.durationSec
                    if (ring.progress >= 1f) {
                        ring.active = false
                        ring.progress = 1f
                    } else {
                        ringsLeft++
                    }
                }
            } else if (activeRingCount > 0) {
                clearBeatRings()
            }
            activeRingCount = ringsLeft

            val nowBacklight = (smoothedAmbientEnergy * 0.58f + smoothedBassEnergy * 0.42f).coerceIn(0f, 1f)
            if (activeRingCount > 0 || prevRingCount > 0 || nowBacklight > 0.01f || prevBacklight > 0.01f || smoothedVisualizerLevel > 0.01f || prevVis > 0.01f) {
                rippleLayer.invalidate()
            }

            if (!spinning && !isPlaying && !hasActiveBeatVisuals()) {
                smoothedVisualizerLevel = 0f
                smoothedAmbientEnergy = 0f
                smoothedBassEnergy = 0f
                if (prevBacklight > 0.01f || prevRingCount > 0 || prevVis > 0.01f) {
                    rippleLayer.invalidate()
                }
                stopLoop()
                return
            }

            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (width <= 0) return false
            val delta = if (e.x < width * 0.5f) -10_000L else 10_000L
            onSeekDeltaMs?.invoke(delta)
            return true
        }
    })

    init {
        isClickable = true
        clipChildren = false
        clipToPadding = false
        addView(rippleLayer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(platterView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(sheenLayer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun setPalette(newPalette: CoverPalette) {
        if (palette == newPalette) return
        palette = newPalette
        rebuildBacklightShader()
        platterView.invalidate()
        if (hasActiveBeatVisuals()) {
            rippleLayer.invalidate()
        }
    }

    fun animateTrackTransition(direction: Int) {
        if (direction == 0 || SpringAnimatorHelper.isReducedMotionEnabled(context)) return
        val dir = direction.coerceIn(-1, 1)
        SpringAnimatorHelper.springReveal(
            this,
            fromTranslationX = dir * 36f * density,
            fromScale = 0.94f
        )
    }

    fun setCoverArtwork(bitmap: Bitmap?) {
        discBitmap = bitmap?.takeIf { !it.isRecycled }
        discShader = discBitmap?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
        artPaint.shader = discShader
        updateShaderMatrix()
        platterView.invalidate()
    }

    fun setPlaying(playing: Boolean) {
        this.isPlaying = playing
        updateLoopState()
    }

    fun setHostActive(active: Boolean) {
        isHostActive = active
        updateLoopState()
    }

    fun setModeActive(active: Boolean) {
        isModeActive = active
        updateLoopState()
    }

    fun getDiscAngleDeg(): Float = turntablePhysics.discAngleDeg

    fun getCurrentSpeedDegPerSec(): Float = turntablePhysics.currentSpeedDegPerSec

    fun setTelemetryProvider(provider: (() -> Long)?) {
        telemetryProvider = provider
        hasObservedTelemetrySeq = false
        if (provider == null) {
            clearBeatRings()
            smoothedBassEnergy = 0f
            smoothedAmbientEnergy = 0f
            rippleLayer.invalidate()
        }
    }

    fun setVisualizerLevel(level: Float) {
        targetVisualizerLevel = level.coerceIn(0f, 1f)
        if (!isPlaying || !isHostActive || !isModeActive || visibility != VISIBLE) {
            smoothedVisualizerLevel = 0f
        } else if (targetVisualizerLevel > 0.01f && !choreographerRunning) {
            updateLoopState()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        cachedMaxAvail = minOf(w, h) * 0.5f
        cachedDiscRadius = cachedMaxAvail * 0.80f
        cachedLabelRadius = cachedDiscRadius * 0.46f
        cachedSpindleRadius = cachedDiscRadius * 0.075f

        val grooveStart = cachedLabelRadius * 1.09f
        val grooveEnd = cachedDiscRadius * 0.96f
        val span = (grooveEnd - grooveStart).coerceAtLeast(1f)
        for (i in 0 until GROOVE_COUNT) {
            val frac = i.toFloat() / (GROOVE_COUNT - 1).coerceAtLeast(1)
            grooveRadii[i] = grooveStart + span * frac
        }

        platterView.pivotX = w * 0.5f
        platterView.pivotY = h * 0.5f
        platterView.rotation = turntablePhysics.discAngleDeg

        sheenPaint.shader = SweepGradient(0f, 0f, SHEEN_COLORS, SHEEN_POSITIONS)
        rebuildBacklightShader()
        ensureDefaultCover()
        updateShaderMatrix()
        platterView.invalidate()
        sheenLayer.invalidate()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        updateLoopState()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateLoopState()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateLoopState()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateLoopState()
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        super.onDetachedFromWindow()
    }

    private fun shouldKeepAnimating(): Boolean {
        return isHostActive &&
            isModeActive &&
            isAttachedToWindow &&
            visibility == VISIBLE &&
            isShown &&
            (isPlaying || turntablePhysics.currentSpeedDegPerSec > COAST_STOP_EPSILON || hasActiveBeatVisuals())
    }

    private fun hasActiveBeatVisuals(): Boolean {
        return activeRingCount > 0 ||
            smoothedBassEnergy > 0.01f ||
            smoothedAmbientEnergy > 0.01f ||
            smoothedVisualizerLevel > 0.01f
    }

    private fun spawnBeatRing(strength: Float) {
        val clamped = strength.coerceIn(0.18f, 1f)
        var chosen: BeatWaveRing? = null
        for (i in beatRings.indices) {
            if (!beatRings[i].active) {
                chosen = beatRings[i]
                break
            }
        }
        if (chosen == null) {
            chosen = beatRings[nextRingSlot]
            nextRingSlot = (nextRingSlot + 1) % beatRings.size
        }
        chosen.active = true
        chosen.progress = 0f
        chosen.strength = clamped
        chosen.durationSec = 0.62f + clamped * 0.14f
        if (activeRingCount < beatRings.size) {
            activeRingCount++
        }
    }

    private fun clearBeatRings() {
        for (i in beatRings.indices) {
            beatRings[i].active = false
            beatRings[i].progress = 0f
        }
        activeRingCount = 0
    }

    private fun rebuildBacklightShader() {
        val radius = cachedMaxAvail
        if (radius <= 1f) {
            backlightPaint.shader = null
            return
        }
        val rgb = palette.accentGlow and 0x00FFFFFF
        backlightColors[0] = (0x9E shl 24) or rgb
        backlightColors[1] = (0x44 shl 24) or rgb
        backlightColors[2] = rgb
        backlightPaint.shader = RadialGradient(
            0f,
            0f,
            radius,
            backlightColors,
            BACKLIGHT_STOPS,
            Shader.TileMode.CLAMP
        )
    }

    private fun updateLoopState() {
        if (shouldKeepAnimating()) {
            startLoop()
        } else {
            stopLoop()
            if (!isHostActive || !isModeActive || visibility != VISIBLE) {
                turntablePhysics.stopSpeedOnly()
                hasObservedTelemetrySeq = false
                if (hasActiveBeatVisuals()) {
                    smoothedVisualizerLevel = 0f
                    smoothedBassEnergy = 0f
                    smoothedAmbientEnergy = 0f
                    clearBeatRings()
                    rippleLayer.invalidate()
                }
            }
        }
    }

    private fun startLoop() {
        if (choreographerRunning) return
        choreographerRunning = true
        lastFrameNs = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun stopLoop() {
        if (choreographerRunning) {
            runCatching { Choreographer.getInstance().removeFrameCallback(frameCallback) }
            choreographerRunning = false
            lastFrameNs = 0L
        }
    }

    private fun ensureDefaultCover() {
        if (defaultCoverShader != null) return
        val bmp = CoverPaletteExtractor.renderDefaultCoverBitmap(context, 192) ?: return
        defaultCoverBitmap = bmp
        val shader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        defaultCoverShader = shader
        defaultArtPaint.shader = shader
    }

    private fun updateShaderMatrix() {
        updateMatrixFor(discBitmap, discShader, shaderMatrix)
        updateMatrixFor(defaultCoverBitmap, defaultCoverShader, defaultShaderMatrix)
    }

    private fun updateMatrixFor(bmp: Bitmap?, shader: BitmapShader?, matrix: Matrix) {
        if (bmp == null || shader == null || cachedLabelRadius <= 0f) return
        val diameter = cachedLabelRadius * 2f
        val bw = bmp.width.toFloat().coerceAtLeast(1f)
        val bh = bmp.height.toFloat().coerceAtLeast(1f)
        val scale = maxOf(diameter / bw, diameter / bh)
        val dx = -bw * scale * 0.5f
        val dy = -bh * scale * 0.5f
        matrix.reset()
        matrix.setScale(scale, scale)
        matrix.postTranslate(dx, dy)
        shader.setLocalMatrix(matrix)
    }

    private inner class RippleOverlayView(context: Context) : View(context) {
        init {
            isClickable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        override fun onDraw(canvas: Canvas) {
            if (width <= 0 || height <= 0 || cachedDiscRadius <= 0f) return
            val cx = width * 0.5f
            val cy = height * 0.5f

            // 1. Soft backlight aura responding to ambientEnergy + bassEnergy
            val backlightPulse = (smoothedAmbientEnergy * 0.58f + smoothedBassEnergy * 0.42f).coerceIn(0f, 1f)
            if (backlightPulse > 0.01f && backlightPaint.shader != null && cachedMaxAvail > 1f) {
                val glowScale = 0.86f + backlightPulse * 0.14f
                val alphaInt = ((0.22f + backlightPulse * 0.78f) * backlightPulse * 185f).toInt().coerceIn(0, 175)
                if (alphaInt > 0) {
                    backlightPaint.alpha = alphaInt
                    canvas.save()
                    canvas.translate(cx, cy)
                    canvas.scale(glowScale, glowScale)
                    canvas.drawCircle(0f, 0f, cachedMaxAvail, backlightPaint)
                    canvas.restore()
                }
            }

            // 2. Real-time beat-triggered decelerating wave rings (zero allocations)
            if (activeRingCount <= 0) return
            val discRadius = cachedDiscRadius
            val maxRippleExpand = cachedMaxAvail - discRadius
            if (maxRippleExpand <= 2f) return

            val accent = palette.accentGlow
            val ar = (accent ushr 16) and 0xFF
            val ag = (accent ushr 8) and 0xFF
            val ab = accent and 0xFF
            val baseR = 232
            val baseG = 238
            val baseB = 248

            for (i in beatRings.indices) {
                val ring = beatRings[i]
                if (!ring.active) continue
                val p = ring.progress.coerceIn(0f, 1f)
                val oneMinusP = 1f - p
                val easeOut = 1f - oneMinusP * oneMinusP * oneMinusP
                val radius = discRadius + easeOut * maxRippleExpand * (0.52f + 0.48f * ring.strength)
                val fadeIn = (p / 0.08f).coerceAtMost(1f)
                val alphaFrac = fadeIn * oneMinusP * oneMinusP
                val peakAlpha = 70f + ring.strength * 140f
                val alpha = (alphaFrac * peakAlpha).toInt().coerceIn(0, 215)
                if (alpha <= 0) continue

                val tintMix = (0.45f + ring.strength * 0.55f).coerceIn(0f, 1f)
                val rCol = (baseR + (ar - baseR) * tintMix).toInt().coerceIn(0, 255)
                val gCol = (baseG + (ag - baseG) * tintMix).toInt().coerceIn(0, 255)
                val bCol = (baseB + (ab - baseB) * tintMix).toInt().coerceIn(0, 255)
                ripplePaint.color = (alpha shl 24) or (rCol shl 16) or (gCol shl 8) or bCol
                ripplePaint.strokeWidth = (1.15f + ring.strength * 2.05f) * density * (1f - p * 0.35f)
                canvas.drawCircle(cx, cy, radius, ripplePaint)
            }
        }
    }

    private inner class VinylPlatterView(context: Context) : View(context) {
        init {
            isClickable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            setLayerType(LAYER_TYPE_HARDWARE, null)
        }

        override fun onDraw(canvas: Canvas) {
            if (width <= 0 || height <= 0 || cachedDiscRadius <= 0f) return
            val cx = width * 0.5f
            val cy = height * 0.5f
            val discRadius = cachedDiscRadius

            canvas.save()
            canvas.translate(cx, cy)

            canvas.drawCircle(0f, 0f, discRadius, vinylBasePaint)
            for (i in 0 until GROOVE_COUNT) {
                vinylGroovePaint.color = if (i % 3 == 0) 0x16FFFFFF else 0x0BFFFFFF
                canvas.drawCircle(0f, 0f, grooveRadii[i], vinylGroovePaint)
            }
            canvas.drawCircle(0f, 0f, discRadius - vinylRimPaint.strokeWidth * 0.5f, vinylRimPaint)

            val labelRadius = cachedLabelRadius
            if (discShader != null) {
                canvas.drawCircle(0f, 0f, labelRadius, artPaint)
            } else if (defaultCoverShader != null) {
                canvas.drawCircle(0f, 0f, labelRadius, defaultArtPaint)
            } else {
                labelFallbackPaint.color = (0xFF shl 24) or (palette.glassTint and 0x00FFFFFF)
                canvas.drawCircle(0f, 0f, labelRadius, labelFallbackPaint)
            }
            canvas.drawCircle(0f, 0f, labelRadius, labelRimPaint)

            canvas.drawCircle(0f, 0f, cachedSpindleRadius, centerHolePaint)
            canvas.drawCircle(0f, 0f, cachedSpindleRadius, spindleRingPaint)
            canvas.restore()
        }
    }

    private inner class VinylSheenView(context: Context) : View(context) {
        init {
            isClickable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            setLayerType(LAYER_TYPE_HARDWARE, null)
        }

        override fun onDraw(canvas: Canvas) {
            if (width <= 0 || height <= 0 || cachedDiscRadius <= 0f || sheenPaint.shader == null) return
            val cx = width * 0.5f
            val cy = height * 0.5f
            canvas.save()
            canvas.translate(cx, cy)
            canvas.rotate(-35f)
            canvas.drawCircle(0f, 0f, cachedDiscRadius, sheenPaint)
            canvas.restore()
        }
    }

    private var downY: Float = 0f
    private var downX: Float = 0f
    private var collapseTriggered: Boolean = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                collapseTriggered = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!collapseTriggered) {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (dy > touchSlop * 5f && dy > abs(dx) * 1.4f) {
                        collapseTriggered = true
                        onCollapse?.invoke()
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                collapseTriggered = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    companion object {
        internal const val TARGET_DEG_PER_SEC = 24f // 360 deg / 15s
        private const val INERTIA_UP_SECONDS = 0.45f
        private const val INERTIA_DOWN_SECONDS = 0.65f
        private const val COAST_STOP_EPSILON = 0.15f
        private const val GROOVE_COUNT = 16
        private const val MAX_BEAT_RINGS = 4

        private val BACKLIGHT_STOPS = floatArrayOf(0.45f, 0.76f, 1.0f)

        private val SHEEN_COLORS = intArrayOf(
            0x00FFFFFF,
            0x20FFFFFF,
            0x00FFFFFF,
            0x00FFFFFF,
            0x1CFFFFFF,
            0x00FFFFFF
        )
        private val SHEEN_POSITIONS = floatArrayOf(0.0f, 0.12f, 0.24f, 0.50f, 0.62f, 0.74f)
    }
}
