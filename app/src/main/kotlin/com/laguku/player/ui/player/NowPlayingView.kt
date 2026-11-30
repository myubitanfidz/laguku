package com.laguku.player.ui.player

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Choreographer
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.laguku.player.R
import com.laguku.player.audio.AudioEngine
import com.laguku.player.data.PlaybackStateStore
import com.laguku.player.lyrics.LrcParser
import com.laguku.player.metadata.SongDisplayFormatter
import com.laguku.player.model.AudioQualityInfo
import com.laguku.player.model.CoverPalette
import com.laguku.player.model.LosslessAuditStatus
import com.laguku.player.model.LyricLine
import com.laguku.player.model.LyricSource
import com.laguku.player.model.ParsedLyrics
import com.laguku.player.model.RepeatMode
import com.laguku.player.model.Track
import com.laguku.player.ui.glass.CoverPaletteExtractor
import com.laguku.player.ui.glass.InteractiveGlassScrubView
import com.laguku.player.ui.glass.LiquidGlassDrawable
import com.laguku.player.ui.motion.LiquidGlassPressAnimator
import com.laguku.player.ui.motion.PageMotionSpec
import com.laguku.player.ui.motion.SpringAnimatorHelper
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Full Now Playing screen following the Bottom-Half Thumb-Zone Layout & Progressive Disclosure:
 * - Top 50% (Display-Only): passive album title, quality + Lossless Auditor badge, active output route,
 *   and 3 display modes (Sampul 1:1 / Disk Vinyl + PCM Ring Visualizer / Lirik Multi-Baris Adaptif).
 * - Bottom 50% (Control Dock):
 *   1) Title, artist, Favorit & Antrean (>= 48dp)
 *   2) SeekCapsuleView (glass waveform, AB-loop indicator, chapter ticks, tabular timestamps)
 *   3) 5 Transport Controls
 *   4) Interactive 3-Mode Glass Scrub Pill (Sampul / Disk / Lirik) + Single Utility Menu Trigger.
 */
@SuppressLint("ViewConstructor")
class NowPlayingView(
    context: Context,
    private val onCollapse: () -> Unit
) : FrameLayout(context) {

    enum class DisplayMode { FULL_COVER, VINYL_DISC, LYRICS_FOCUS }

    object PlayDragMath {
        const val DRAG_THRESHOLD_DP = 44f
        const val MAX_OFFSET_DP = 58f

        fun computeRubberBandOffset(rawDxPx: Float, thresholdPx: Float, maxOffsetPx: Float): Float {
            if (thresholdPx <= 0f || maxOffsetPx <= 0f) return 0f
            val sign = if (rawDxPx >= 0f) 1f else -1f
            val absDx = abs(rawDxPx)
            val baseAtThreshold = thresholdPx * 0.85f
            if (absDx <= thresholdPx) {
                return rawDxPx * 0.85f
            }
            val extra = absDx - thresholdPx
            val headroom = (maxOffsetPx - baseAtThreshold).coerceAtLeast(1f)
            val dampedExtra = headroom * (extra / (extra + headroom * 1.4f))
            return sign * (baseAtThreshold + dampedExtra)
        }

        fun resolveDragDirection(rawDxPx: Float, thresholdPx: Float): Int {
            return when {
                rawDxPx >= thresholdPx -> 1
                rawDxPx <= -thresholdPx -> -1
                else -> 0
            }
        }
    }

    class PlayLoupeController(val dwellDelayMs: Long = DWELL_DELAY_MS) {
        companion object {
            const val DWELL_DELAY_MS = 280L
        }

        data class DragUpdate(
            val loupeOffsetX: Float,
            val direction: Int,
            val thresholdCrossed: Boolean,
            val scheduleDwell: Boolean,
            val cancelDwell: Boolean
        )

        val iconTranslationX: Float = 0f
        var loupeTranslationX: Float = 0f
            private set
        var activeDirection: Int = 0
            private set
        var dwellTriggered: Boolean = false
            private set
        private var enteredZoneAtMs: Long = 0L

        fun onTouchDown() {
            loupeTranslationX = 0f
            activeDirection = 0
            dwellTriggered = false
            enteredZoneAtMs = 0L
        }

        fun onDragMove(
            rawDxPx: Float,
            thresholdPx: Float,
            maxOffsetPx: Float,
            nowMs: Long
        ): DragUpdate {
            val offset = PlayDragMath.computeRubberBandOffset(rawDxPx, thresholdPx, maxOffsetPx)
            val newDir = PlayDragMath.resolveDragDirection(rawDxPx, thresholdPx)
            val prevDir = activeDirection
            loupeTranslationX = offset
            activeDirection = newDir

            val thresholdCrossed = newDir != 0 && newDir != prevDir
            val cancelDwell = newDir == 0 && prevDir != 0
            val scheduleDwell = newDir != 0 && newDir != prevDir
            if (scheduleDwell) {
                enteredZoneAtMs = nowMs
                dwellTriggered = false
            } else if (newDir == 0) {
                enteredZoneAtMs = 0L
            }
            return DragUpdate(offset, newDir, thresholdCrossed, scheduleDwell, cancelDwell)
        }

        fun onDwellTimeout(nowMs: Long): Int {
            if (activeDirection == 0 || dwellTriggered) return 0
            if (nowMs - enteredZoneAtMs < dwellDelayMs) return 0
            dwellTriggered = true
            return activeDirection
        }

        fun onTouchUp(wasDragging: Boolean, isCancel: Boolean): Int {
            val triggerDir = if (!isCancel && wasDragging && activeDirection != 0 && !dwellTriggered) {
                activeDirection
            } else {
                0
            }
            onTouchDown()
            return triggerDir
        }
    }

    /**
     * Stateful release-commit controller for center artwork/vinyl horizontal swipe.
     * Moves [translationX] with rubber-band damping during ACTION_MOVE and evaluates
     * track navigation exclusively on ACTION_UP (or resets cleanly on ACTION_CANCEL).
     * Zero object allocations per frame.
     */
    class HorizontalSwipeCommitController {
        enum class GestureState { IDLE, HORIZONTAL_DRAG, VERTICAL_COLLAPSE }

        var state: GestureState = GestureState.IDLE
            private set
        var translationX: Float = 0f
            private set
        var committedDirection: Int = 0
            private set
        var thresholdCrossedThisMove: Boolean = false
            private set
        var isPastThreshold: Boolean = false
            private set

        private var downX: Float = 0f
        private var downY: Float = 0f
        private var lastX: Float = 0f
        private var lastTimeMs: Long = 0L
        private var velocityX: Float = 0f

        fun onDown(x: Float, y: Float, nowMs: Long) {
            state = GestureState.IDLE
            translationX = 0f
            committedDirection = 0
            thresholdCrossedThisMove = false
            isPastThreshold = false
            downX = x
            downY = y
            lastX = x
            lastTimeMs = nowMs
            velocityX = 0f
        }

        fun onMove(
            x: Float,
            y: Float,
            nowMs: Long,
            touchSlopPx: Float,
            swipeThresholdPx: Float,
            maxOffsetPx: Float
        ): Boolean {
            thresholdCrossedThisMove = false
            if (state == GestureState.VERTICAL_COLLAPSE) return false
            val dx = x - downX
            val dy = y - downY

            if (state == GestureState.IDLE) {
                if (dy > touchSlopPx * 5f && dy > abs(dx) * 1.4f) {
                    state = GestureState.VERTICAL_COLLAPSE
                    translationX = 0f
                    isPastThreshold = false
                    return true
                }
                if (abs(dx) > touchSlopPx && abs(dx) > abs(dy) * 1.2f) {
                    state = GestureState.HORIZONTAL_DRAG
                }
            }

            if (state == GestureState.HORIZONTAL_DRAG) {
                val dtSec = (nowMs - lastTimeMs).coerceAtLeast(1L) / 1000f
                velocityX = (x - lastX) / dtSec
                lastX = x
                lastTimeMs = nowMs
                translationX = computeCalibratedOffset(dx, swipeThresholdPx, maxOffsetPx)
                val nowPast = abs(dx) >= swipeThresholdPx
                thresholdCrossedThisMove = nowPast && !isPastThreshold
                isPastThreshold = nowPast
            }
            return false
        }

        fun onRelease(
            x: Float,
            isCancel: Boolean,
            swipeThresholdPx: Float,
            flingVelocityPxPerSec: Float = FLING_VELOCITY_THRESHOLD_PX_SEC
        ): Int {
            val wasDrag = state == GestureState.HORIZONTAL_DRAG
            val dir = if (!isCancel && wasDrag) {
                resolveReleaseDirection(x - downX, velocityX, swipeThresholdPx, flingVelocityPxPerSec)
            } else {
                0
            }
            committedDirection = dir
            state = GestureState.IDLE
            translationX = 0f
            thresholdCrossedThisMove = false
            isPastThreshold = false
            return dir
        }

        companion object {
            const val SWIPE_THRESHOLD_DP = PageMotionSpec.SWIPE_COMMIT_THRESHOLD_DP
            const val RUBBER_BAND_RESISTANCE = PageMotionSpec.SWIPE_RUBBER_BAND_RESISTANCE
            const val COMMIT_ON_RELEASE_ONLY = PageMotionSpec.COMMIT_ON_RELEASE_ONLY
            const val MAX_SWIPE_OFFSET_DP = 96f
            const val FLING_VELOCITY_THRESHOLD_PX_SEC = 650f

            fun computeCalibratedOffset(
                rawDxPx: Float,
                thresholdPx: Float,
                maxOffsetPx: Float,
                resistance: Float = RUBBER_BAND_RESISTANCE
            ): Float {
                if (thresholdPx <= 0f || maxOffsetPx <= 0f) return 0f
                val r = resistance.coerceIn(0.05f, 1f)
                val sign = if (rawDxPx >= 0f) 1f else -1f
                val absDx = abs(rawDxPx)
                val baseAtThreshold = thresholdPx * r
                if (absDx <= thresholdPx) {
                    return rawDxPx * r
                }
                val extra = absDx - thresholdPx
                val headroom = (maxOffsetPx - baseAtThreshold).coerceAtLeast(1f)
                val dampedExtra = headroom * (extra / (extra + headroom * 1.4f))
                return sign * (baseAtThreshold + dampedExtra)
            }

            fun resolveReleaseDirection(
                finalDxPx: Float,
                velocityXPxPerSec: Float,
                thresholdPx: Float,
                flingVelocityPxPerSec: Float = FLING_VELOCITY_THRESHOLD_PX_SEC
            ): Int {
                if (finalDxPx <= -thresholdPx) return 1
                if (finalDxPx >= thresholdPx) return -1
                if (abs(finalDxPx) >= thresholdPx * 0.45f && finalDxPx * velocityXPxPerSec > 0f) {
                    if (velocityXPxPerSec <= -flingVelocityPxPerSec) return 1
                    if (velocityXPxPerSec >= flingVelocityPxPerSec) return -1
                }
                return 0
            }
        }
    }

    class LyricTunerState(initialExpanded: Boolean = false) {
        var isExpanded: Boolean = initialExpanded
            private set

        fun toggle(): Boolean {
            isExpanded = !isExpanded
            return isExpanded
        }

        fun expand() {
            isExpanded = true
        }

        fun collapse() {
            isExpanded = false
        }

        fun onSavePressed() {
            isExpanded = false
        }

        fun onEnterLyricsMode() {
            isExpanded = false
        }
    }

    /**
     * Pure JVM-testable 2-layer seamless grabber controller for 1:1 pull-down fullscreen lyrics.
     */
    class LyricsFullscreenGrabberController {
        data class ReleaseDecision(
            val targetFullscreen: Boolean,
            val wasTap: Boolean,
            val velocityProgressPerSec: Float
        )

        var isFullscreen: Boolean = false
            private set
        var isTouched: Boolean = false
            private set
        var progress: Float = 0f
            private set

        private var downRawY: Float = 0f
        private var lastRawY: Float = 0f
        private var lastMoveTimeMs: Long = 0L
        private var velocityPxPerMs: Float = 0f
        private var startProgress: Float = 0f
        private var hasDragged: Boolean = false

        fun onTouchDown(rawY: Float, nowMs: Long) {
            isTouched = true
            hasDragged = false
            downRawY = rawY
            lastRawY = rawY
            lastMoveTimeMs = nowMs
            velocityPxPerMs = 0f
            startProgress = progress
        }

        fun onTouchMove(
            rawY: Float,
            nowMs: Long,
            travelDistancePx: Float,
            touchSlopPx: Float
        ): Float {
            if (!isTouched) return progress
            val dy = rawY - downRawY
            if (!hasDragged && abs(dy) > touchSlopPx * 0.4f) {
                hasDragged = true
            }
            val dtMs = (nowMs - lastMoveTimeMs).coerceAtLeast(1L).toFloat()
            val instV = (rawY - lastRawY) / dtMs
            velocityPxPerMs = velocityPxPerMs * 0.35f + instV * 0.65f
            lastRawY = rawY
            lastMoveTimeMs = nowMs
            if (hasDragged) {
                val safeTravel = travelDistancePx.coerceAtLeast(1f)
                progress = (startProgress + dy / safeTravel).coerceIn(0f, 1f)
            }
            return progress
        }

        fun onTouchRelease(
            rawY: Float,
            isCancel: Boolean,
            travelDistancePx: Float
        ): ReleaseDecision {
            val wasDrag = hasDragged
            val safeTravel = travelDistancePx.coerceAtLeast(1f)
            val vPxPerMs = velocityPxPerMs
            isTouched = false
            hasDragged = false
            velocityPxPerMs = 0f

            if (isCancel) {
                return ReleaseDecision(
                    targetFullscreen = isFullscreen,
                    wasTap = false,
                    velocityProgressPerSec = 0f
                )
            }
            if (!wasDrag) {
                val nextFullscreen = if (isFullscreen) false else false
                val wasTap = isFullscreen
                if (wasTap) {
                    isFullscreen = false
                }
                return ReleaseDecision(
                    targetFullscreen = nextFullscreen,
                    wasTap = wasTap,
                    velocityProgressPerSec = 0f
                )
            }

            val target = when {
                vPxPerMs > FLICK_VELOCITY_PX_PER_MS -> true
                vPxPerMs < -FLICK_VELOCITY_PX_PER_MS -> false
                isFullscreen -> progress > (1f - COMMIT_DISTANCE_FRACTION)
                else -> progress >= COMMIT_DISTANCE_FRACTION
            }
            isFullscreen = target
            val velProgressPerSec = ((vPxPerMs * 1000f) / safeTravel).coerceIn(-6f, 6f)
            return ReleaseDecision(
                targetFullscreen = target,
                wasTap = false,
                velocityProgressPerSec = velProgressPerSec
            )
        }

        fun setFullscreen(fullscreen: Boolean) {
            isFullscreen = fullscreen
            progress = if (fullscreen) 1f else 0f
        }

        fun setProgressDirect(value: Float) {
            progress = value.coerceIn(0f, 1f)
        }

        fun currentGlassAlpha(): Float = if (isTouched) ACTIVE_GLASS_ALPHA else IDLE_GLASS_ALPHA

        fun currentBarColor(): Int = if (isTouched) ACTIVE_BAR_COLOR else IDLE_BAR_COLOR

        companion object {
            const val IDLE_GLASS_ALPHA = 0f
            const val ACTIVE_GLASS_ALPHA = 1f
            const val IDLE_BAR_COLOR = 0x1AFFFFFF
            const val ACTIVE_BAR_COLOR = 0xCCFFFFFF.toInt()
            const val MIN_TOUCH_HEIGHT_DP = 44f
            const val COMMIT_DISTANCE_FRACTION = 0.32f
            const val FLICK_VELOCITY_PX_PER_MS = 0.11f
        }
    }

    class ManualScrollPauseController(
        val resumeDelayMs: Long = LyricMotionSpec.MANUAL_SCROLL_PAUSE_MS
    ) {
        var isPaused: Boolean = false
            private set
        var isDragging: Boolean = false
            private set
        var releaseElapsedMs: Long = -1L
            private set

        fun onDragStarted() {
            isPaused = true
            isDragging = true
            releaseElapsedMs = -1L
        }

        fun onDragReleased(nowElapsedMs: Long) {
            if (!isPaused) return
            isDragging = false
            releaseElapsedMs = nowElapsedMs
        }

        fun shouldAutoResume(nowElapsedMs: Long): Boolean {
            if (!isPaused || isDragging || releaseElapsedMs < 0L) return false
            return (nowElapsedMs - releaseElapsedMs) >= resumeDelayMs
        }

        fun onLineTapSeek() {
            isPaused = false
            isDragging = false
            releaseElapsedMs = -1L
        }

        fun onResumed() {
            isPaused = false
            isDragging = false
            releaseElapsedMs = -1L
        }
    }

    object LyricsMorphSpec {
        const val MINI_COVER_SIZE_DP = 44f
        const val MINI_COVER_CORNER_RADIUS_DP = 10f
        const val MINI_TITLE_SIZE_SP = 16f
        const val MINI_ARTIST_SIZE_SP = 13f
        const val MINI_ARTIST_ALPHA = 0.68f
        const val MORPH_RESPONSE_MS = 340f
        const val MORPH_DAMPING_FRACTION = 0.88f
        const val LYRICS_VIEWPORT_TARGET_FRACTION = 0.70f

        data class ModeChromeState(
            val showMiniHeader: Boolean,
            val showPassiveHeader: Boolean,
            val showDockTrackRow: Boolean,
            val showSecondaryDockRow: Boolean,
            val showCenterCover: Boolean,
            val showVinylDisc: Boolean,
            val showLyricsStage: Boolean
        )

        fun resolveChromeState(mode: DisplayMode, zenMode: Boolean = false): ModeChromeState {
            return when (mode) {
                DisplayMode.LYRICS_FOCUS -> ModeChromeState(
                    showMiniHeader = !zenMode,
                    showPassiveHeader = false,
                    showDockTrackRow = false,
                    showSecondaryDockRow = false,
                    showCenterCover = false,
                    showVinylDisc = false,
                    showLyricsStage = true
                )
                DisplayMode.FULL_COVER -> ModeChromeState(
                    showMiniHeader = false,
                    showPassiveHeader = !zenMode,
                    showDockTrackRow = !zenMode,
                    showSecondaryDockRow = !zenMode,
                    showCenterCover = true,
                    showVinylDisc = false,
                    showLyricsStage = false
                )
                DisplayMode.VINYL_DISC -> ModeChromeState(
                    showMiniHeader = false,
                    showPassiveHeader = !zenMode,
                    showDockTrackRow = !zenMode,
                    showSecondaryDockRow = !zenMode,
                    showCenterCover = false,
                    showVinylDisc = true,
                    showLyricsStage = false
                )
            }
        }

        fun computeEdgeDissolutionAlphas(
            scrollOffsetPx: Int,
            maxScrollRangePx: Int,
            fadeZonePx: Float,
            hasLines: Boolean
        ): Pair<Float, Float> {
            if (!hasLines || fadeZonePx <= 0f) return 0f to 0f
            val clampedOffset = scrollOffsetPx.coerceAtLeast(0)
            val topAlpha = (clampedOffset.toFloat() / fadeZonePx).coerceIn(0f, 1f)
            val remaining = (maxScrollRangePx - clampedOffset).coerceAtLeast(0)
            val bottomAlpha = (remaining.toFloat() / fadeZonePx).coerceIn(0f, 1f)
            return topAlpha to bottomAlpha
        }
    }

    /**
     * Pure JVM-testable 2-phase (Track + Momentum Release) horizontal mode slide controller
     * for Sampul (0) <-> Disk (1) <-> Lirik (2) with Apple rubber-band edge resistance,
     * exponential momentum projection (0.998), flick threshold (> 0.11 px/ms), and multi-touch lock.
     */
    class ModeSlideController {
        data class ReleaseResult(
            val targetModeIndex: Int,
            val initialVelocityProgressPerSec: Float,
            val modeChanged: Boolean
        )

        var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
            private set
        var isDragging: Boolean = false
            private set
        var currentProgress: Float = 0f
            private set

        private var startProgress: Float = 0f
        private var startModeIndex: Int = 0
        private var downX: Float = 0f
        private var downY: Float = 0f
        private var lastX: Float = 0f
        private var lastTimeMs: Long = 0L
        private var velocityPxPerMs: Float = 0f
        private var horizontalLocked: Boolean = false
        private var verticalRejected: Boolean = false

        fun onDown(pointerId: Int, x: Float, y: Float, initialProgress: Float, nowMs: Long) {
            if (activePointerId != MotionEvent.INVALID_POINTER_ID) return
            activePointerId = pointerId
            isDragging = false
            horizontalLocked = false
            verticalRejected = false
            startProgress = initialProgress.coerceIn(0f, 2f)
            startModeIndex = startProgress.roundToInt().coerceIn(0, 2)
            currentProgress = startProgress
            downX = x
            downY = y
            lastX = x
            lastTimeMs = nowMs
            velocityPxPerMs = 0f
        }

        fun onMove(
            pointerId: Int,
            x: Float,
            y: Float,
            pageWidthPx: Float,
            touchSlopPx: Float,
            nowMs: Long
        ): Float {
            if (pointerId != activePointerId || verticalRejected) return currentProgress
            val dx = x - downX
            val dy = y - downY

            if (!horizontalLocked) {
                if (abs(dy) > touchSlopPx && abs(dy) > abs(dx) * 1.15f) {
                    verticalRejected = true
                    return currentProgress
                }
                if (abs(dx) > touchSlopPx && abs(dx) > abs(dy) * 1.35f) {
                    horizontalLocked = true
                    isDragging = true
                    lastX = x
                    lastTimeMs = nowMs
                }
            }

            if (horizontalLocked) {
                val safeW = pageWidthPx.coerceAtLeast(1f)
                val dtMs = (nowMs - lastTimeMs).coerceAtLeast(1L).toFloat()
                val instV = (x - lastX) / dtMs
                velocityPxPerMs = velocityPxPerMs * 0.35f + instV * 0.65f
                lastX = x
                lastTimeMs = nowMs

                val rawProgress = startProgress - (dx / safeW)
                currentProgress = computeRubberBandProgress(rawProgress, minProgress = 0f, maxProgress = 2f, dim = 1f)
            }
            return currentProgress
        }

        fun onRelease(pointerId: Int, pageWidthPx: Float, isCancel: Boolean): ReleaseResult {
            if (pointerId != activePointerId) {
                return ReleaseResult(startModeIndex, 0f, false)
            }
            val wasDrag = isDragging
            val finalProgress = currentProgress
            val vPxPerMs = velocityPxPerMs
            val startIdx = startModeIndex
            val safeW = pageWidthPx.coerceAtLeast(1f)
            reset()

            if (isCancel || !wasDrag) {
                return ReleaseResult(startIdx, 0f, false)
            }

            val progressDelta = finalProgress - startIdx.toFloat()
            val projectedDeltaPx = projectMomentumPx(vPxPerMs * 1000f)
            val projectedProgress = finalProgress - (projectedDeltaPx / safeW).coerceIn(-1.2f, 1.2f)

            val targetIdx = when {
                abs(vPxPerMs) > FLICK_VELOCITY_THRESHOLD_PX_PER_MS -> {
                    if (vPxPerMs < 0f) {
                        maxOf(startIdx + 1, projectedProgress.roundToInt()).coerceIn(0, 2)
                    } else {
                        minOf(startIdx - 1, projectedProgress.roundToInt()).coerceIn(0, 2)
                    }
                }
                abs(progressDelta) >= DISTANCE_COMMIT_FRACTION -> {
                    if (progressDelta > 0f) {
                        maxOf(startIdx + 1, finalProgress.roundToInt()).coerceIn(0, 2)
                    } else {
                        minOf(startIdx - 1, finalProgress.roundToInt()).coerceIn(0, 2)
                    }
                }
                else -> finalProgress.roundToInt().coerceIn(0, 2)
            }
            val velProgressPerSec = (-vPxPerMs * 1000f / safeW).coerceIn(-8f, 8f)
            return ReleaseResult(
                targetModeIndex = targetIdx,
                initialVelocityProgressPerSec = velProgressPerSec,
                modeChanged = targetIdx != startIdx
            )
        }

        fun reset() {
            activePointerId = MotionEvent.INVALID_POINTER_ID
            isDragging = false
            horizontalLocked = false
            verticalRejected = false
            velocityPxPerMs = 0f
        }

        companion object {
            const val RUBBER_BAND_CONSTANT = 0.55f
            const val DECELERATION_RATE = 0.998f
            const val FLICK_VELOCITY_THRESHOLD_PX_PER_MS = 0.11f
            const val DISTANCE_COMMIT_FRACTION = 0.35f

            fun computeRubberBandProgress(
                rawProgress: Float,
                minProgress: Float = 0f,
                maxProgress: Float = 2f,
                dim: Float = 1f
            ): Float {
                if (rawProgress in minProgress..maxProgress) return rawProgress
                val safeDim = dim.coerceAtLeast(0.1f)
                val bound = if (rawProgress < minProgress) minProgress else maxProgress
                val overshoot = rawProgress - bound
                val damped = (overshoot * safeDim * RUBBER_BAND_CONSTANT) /
                    (safeDim + RUBBER_BAND_CONSTANT * abs(overshoot))
                return bound + damped
            }

            fun projectMomentumPx(
                velocityPxPerSec: Float,
                decelerationRate: Float = DECELERATION_RATE
            ): Float {
                val d = decelerationRate.coerceIn(0.90f, 0.9995f)
                return ((velocityPxPerSec / 1000f) * d) / (1f - d)
            }
        }
    }

    /**
     * Pure JVM-testable 1:1 vertical swipe-down-to-dismiss controller for Now Playing.
     * Tracks a single pointer, guards horizontal/upward drags and blocked UI zones,
     * and evaluates commit thresholds via [SpringAnimatorHelper.SwipeDismissMath].
     */
    class SwipeDownDismissController {
        enum class State { IDLE, TRACKING_CANDIDATE, DRAGGING, REJECTED }

        data class ReleaseDecision(
            val shouldDismiss: Boolean,
            val wasDragging: Boolean,
            val velocityYPxPerSec: Float
        )

        var state: State = State.IDLE
            private set
        var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
            private set
        var translationY: Float = 0f
            private set

        private var downX: Float = 0f
        private var downY: Float = 0f
        private var startTranslationY: Float = 0f

        val isDragging: Boolean
            get() = state == State.DRAGGING

        fun onDown(
            pointerId: Int,
            rawX: Float,
            rawY: Float,
            eligible: Boolean,
            currentTranslationY: Float = 0f
        ) {
            if (activePointerId != MotionEvent.INVALID_POINTER_ID) return
            activePointerId = pointerId
            downX = rawX
            downY = rawY
            startTranslationY = currentTranslationY.coerceAtLeast(0f)
            translationY = startTranslationY
            state = if (eligible) State.TRACKING_CANDIDATE else State.REJECTED
        }

        fun onMove(
            pointerId: Int,
            rawX: Float,
            rawY: Float,
            touchSlopPx: Float
        ): Boolean {
            if (pointerId != activePointerId) return false
            if (state == State.IDLE || state == State.REJECTED) return false

            val dx = rawX - downX
            val dy = rawY - downY

            if (state == State.TRACKING_CANDIDATE) {
                val absDx = abs(dx)
                val absDy = abs(dy)
                if (dy > touchSlopPx && dy > absDx * HORIZONTAL_RATIO_GUARD) {
                    state = State.DRAGGING
                } else if ((absDx > touchSlopPx && absDx >= absDy) || (dy < -touchSlopPx && absDy > absDx)) {
                    state = State.REJECTED
                    return false
                } else {
                    return false
                }
            }

            if (state == State.DRAGGING) {
                translationY = (startTranslationY + dy).coerceAtLeast(0f)
                return true
            }
            return false
        }

        fun onRelease(
            pointerId: Int,
            velocityYPxPerSec: Float,
            containerHeightPx: Float,
            isCancel: Boolean
        ): ReleaseDecision {
            if (pointerId != activePointerId) {
                return ReleaseDecision(shouldDismiss = false, wasDragging = false, velocityYPxPerSec = 0f)
            }
            val wasDrag = state == State.DRAGGING
            val finalDy = translationY
            val thresholdPx = containerHeightPx * DISMISS_HEIGHT_FRACTION
            val dismiss = !isCancel &&
                wasDrag &&
                thresholdPx > 0f &&
                SpringAnimatorHelper.SwipeDismissMath.shouldDismissWithMomentum(
                    dragDyPx = finalDy,
                    velocityYPxPerSec = velocityYPxPerSec,
                    thresholdPx = thresholdPx
                )
            reset()
            return ReleaseDecision(
                shouldDismiss = dismiss,
                wasDragging = wasDrag,
                velocityYPxPerSec = if (isCancel) 0f else velocityYPxPerSec
            )
        }

        fun reset() {
            activePointerId = MotionEvent.INVALID_POINTER_ID
            state = State.IDLE
            translationY = 0f
            startTranslationY = 0f
            downX = 0f
            downY = 0f
        }

        companion object {
            const val DISMISS_HEIGHT_FRACTION = 0.22f
            const val HORIZONTAL_RATIO_GUARD = 1.25f

            fun isZoneEligible(
                isModalOpen: Boolean,
                isZenMode: Boolean,
                localDownY: Float,
                topInsetPx: Float,
                isLyricsMode: Boolean,
                inBlockedControl: Boolean,
                inBottomDock: Boolean,
                inLyricsList: Boolean,
                lyricsCanScrollUp: Boolean
            ): Boolean {
                if (isModalOpen || isZenMode) return false
                if (localDownY < topInsetPx) return false
                if (inBlockedControl || inBottomDock) return false
                if (isLyricsMode && inLyricsList && lyricsCanScrollUp) return false
                return true
            }
        }
    }

    object LyricsHeaderLayoutMath {
        const val HEADER_TOP_GAP_DP = 8f
        const val MINI_COVER_SIZE_DP = LyricsMorphSpec.MINI_COVER_SIZE_DP
        const val LIST_TOP_GAP_DP = 10f
        const val MINI_COVER_META_GAP_DP = 12f

        data class LyricsHeaderGeometry(
            val lyricsHeaderTopY: Float,
            val miniCoverCenterY: Float,
            val lyricsListTopY: Float,
            val lyricsContainerTopOffsetPx: Float
        )

        fun computeGeometry(
            topHeaderBottomPx: Float,
            stageFrameTopPx: Float,
            density: Float
        ): LyricsHeaderGeometry {
            val d = density.coerceAtLeast(1f)
            val headerTopY = topHeaderBottomPx + HEADER_TOP_GAP_DP * d
            val miniCoverPx = MINI_COVER_SIZE_DP * d
            val miniCenterY = headerTopY + miniCoverPx * 0.5f
            val listTopY = headerTopY + miniCoverPx + LIST_TOP_GAP_DP * d
            val containerOffset = (listTopY - stageFrameTopPx).coerceAtLeast(0f)
            return LyricsHeaderGeometry(
                lyricsHeaderTopY = headerTopY,
                miniCoverCenterY = miniCenterY,
                lyricsListTopY = listTopY,
                lyricsContainerTopOffsetPx = containerOffset
            )
        }
    }

    object ContinuousModeMorphMath {
        data class MorphState(
            val progress: Float,
            val coverCornerRadiusDp: Float,
            val coverScale: Float,
            val coverTx: Float,
            val coverTy: Float,
            val coverContentAlpha: Float,
            val discHoleAlpha: Float,
            val vinylLayerAlpha: Float,
            val coverAuraAlpha: Float,
            val metadataTx: Float,
            val metadataTy: Float,
            val metadataScale: Float,
            val passiveHeaderAlpha: Float,
            val favQueueAlpha: Float,
            val lyricsAlpha: Float,
            val lyricsScale: Float
        )

        fun evaluate(
            modeProgress: Float,
            coverSizeDp: Float,
            coverToMiniDx: Float,
            coverToMiniDy: Float,
            metaToMiniDx: Float,
            metaToMiniDy: Float
        ): MorphState {
            val p = modeProgress.coerceIn(0f, 2f)
            val t1 = p.coerceIn(0f, 1f)
            val t2 = (p - 1f).coerceIn(0f, 1f)
            val s1 = t1 * t1 * (3f - 2f * t1)
            val s2 = t2 * t2 * (3f - 2f * t2)
            val safeCoverDp = coverSizeDp.coerceAtLeast(LyricsMorphSpec.MINI_COVER_SIZE_DP)
            val discRadiusDp = safeCoverDp * 0.5f
            val miniScale = (LyricsMorphSpec.MINI_COVER_SIZE_DP / safeCoverDp).coerceIn(0.12f, 1f)

            val cornerDp = if (p <= 1f) {
                20f + (discRadiusDp - 20f) * t1
            } else {
                discRadiusDp + (LyricsMorphSpec.MINI_COVER_CORNER_RADIUS_DP - discRadiusDp) * t2
            }
            val coverScale = 1f + (miniScale - 1f) * t2
            val coverTx = coverToMiniDx * t2
            val coverTy = coverToMiniDy * t2

            val discHoleAlpha = if (p <= 1f) s1 else (1f - s2)
            val vinylLayerAlpha = discHoleAlpha
            // Cross-materialize: fade static cover out as spinning VinylDiscVisualizerView takes over at p=1.0,
            // then re-materialize the single cover seamlessly into the 44dp mini cover at p=2.0.
            val coverContentAlpha = if (p <= 1f) {
                val u = ((p - 0.22f) / 0.56f).coerceIn(0f, 1f)
                1f - u * u * (3f - 2f * u)
            } else {
                val u = ((p - 1.18f) / 0.50f).coerceIn(0f, 1f)
                u * u * (3f - 2f * u)
            }
            val coverAuraAlpha = if (p <= 1f) 1f - 0.40f * t1 else 0.60f * (1f - t2)

            val metadataTx = metaToMiniDx * t2
            val metadataTy = metaToMiniDy * t2
            val metadataScale = 1f + (0.89f - 1f) * t2
            val passiveAlpha = 1f - s2
            val favQueueAlpha = 1f - s2
            val lyricsAlpha = s2
            val lyricsScale = 0.94f + 0.06f * t2

            return MorphState(
                progress = p,
                coverCornerRadiusDp = cornerDp,
                coverScale = coverScale,
                coverTx = coverTx,
                coverTy = coverTy,
                coverContentAlpha = coverContentAlpha,
                discHoleAlpha = discHoleAlpha,
                vinylLayerAlpha = vinylLayerAlpha,
                coverAuraAlpha = coverAuraAlpha,
                metadataTx = metadataTx,
                metadataTy = metadataTy,
                metadataScale = metadataScale,
                passiveHeaderAlpha = passiveAlpha,
                favQueueAlpha = favQueueAlpha,
                lyricsAlpha = lyricsAlpha,
                lyricsScale = lyricsScale
            )
        }
    }

    object MetadataGlassSpec {
        const val CORNER_RADIUS_DP = 18f
        const val RIM_WIDTH_DP = 1.0f
        const val TITLE_SIZE_SP = 18f
        const val ARTIST_SIZE_SP = 14f
        const val ARTIST_ALPHA = 0.72f
        const val ARTIST_TEXT_COLOR = 0xB8FFFFFF.toInt() // white @ 0.72; view alpha is animated on track change
    }

    object UtilityPopoverSpec {
        const val INITIAL_SCALE = 0.92f
        const val SPRING_RESPONSE_MS = 340f
        const val SPRING_DAMPING_RATIO = 0.88f
        const val OUT_SPEED_MULTIPLIER = 1.22f
        const val IN_TRIGGER_FADE_WINDOW = 0.30f
        const val OUT_CONTENT_FADE_WINDOW = 0.35f
        const val USES_INNER_GLASS = false
        val CONTROLS = listOf("AUDIO_LAB", "SLEEP_TIMER", "AMOLED_MODE", "AB_LOOP", "PLAYBACK_SPEED")

        fun computeOutSpringProfile(): SpringAnimatorHelper.SpringProfile =
            SpringAnimatorHelper.springFromResponse(
                responseMs = SPRING_RESPONSE_MS / OUT_SPEED_MULTIPLIER,
                dampingFraction = SPRING_DAMPING_RATIO
            )

        fun computeInTriggerIconAlpha(openProgress: Float): Float =
            1f - (openProgress.coerceIn(0f, 1f) / IN_TRIGGER_FADE_WINDOW).coerceIn(0f, 1f)

        fun computeInContentAlpha(openProgress: Float): Float =
            ((openProgress.coerceIn(0f, 1f) - 0.15f) / 0.55f).coerceIn(0f, 1f)

        fun computeOutContentAlpha(closeProgress: Float): Float =
            1f - (closeProgress.coerceIn(0f, 1f) / OUT_CONTENT_FADE_WINDOW).coerceIn(0f, 1f)

        fun computeTriggerMorphAlpha(openProgress: Float): Float =
            1f - (openProgress.coerceIn(0f, 1f) / 0.25f).coerceIn(0f, 1f)

        fun shouldOpenUpwardFromTrigger(mode: DisplayMode): Boolean =
            mode != DisplayMode.LYRICS_FOCUS
    }

    class UtilityMenuState {
        var isOpen: Boolean = false
            private set

        fun open() {
            isOpen = true
        }

        fun close() {
            isOpen = false
        }

        companion object {
            fun hasActiveIndicator(
                dspActive: Boolean,
                timerActive: Boolean,
                amoledEnabled: Boolean,
                abLoopActive: Boolean = false,
                customTempoActive: Boolean = false
            ): Boolean = dspActive || timerActive || amoledEnabled || abLoopActive || customTempoActive
        }
    }

    object CoverAuraMath {
        const val HALO_SCALE = PageMotionSpec.COVER_AURA_SCALE_MULTIPLIER
        val STOPS = floatArrayOf(0f, 0.50f, 0.78f, 1f)
        val ALPHAS = PageMotionSpec.COVER_AURA_ALPHA_STOPS

        fun haloRadius(coverSizePx: Float): Float = coverSizePx * HALO_SCALE * 0.5f

        fun auraCanvasSizePx(coverSizePx: Float): Int =
            ceil(coverSizePx * (HALO_SCALE + 0.04f)).toInt().coerceAtLeast(1)

        fun alphaAt(t: Float): Float {
            val clamped = t.coerceIn(0f, 1f)
            for (i in 0 until STOPS.size - 1) {
                val s0 = STOPS[i]
                val s1 = STOPS[i + 1]
                if (clamped <= s1) {
                    val frac = if (s1 > s0) (clamped - s0) / (s1 - s0) else 0f
                    return ALPHAS[i] + (ALPHAS[i + 1] - ALPHAS[i]) * frac
                }
            }
            return ALPHAS.last()
        }

        fun gradientColors(): IntArray = IntArray(ALPHAS.size) { i ->
            val alphaByte = (ALPHAS[i] * 255f).roundToInt().coerceIn(0, 255)
            (alphaByte shl 24) or 0xFFFFFF
        }

        fun auraPaintAlpha(amoledProgress: Float): Int =
            ((1f - amoledProgress.coerceIn(0f, 1f)) * 255f).roundToInt()
    }

    object AmbientMeshMath {
        const val MESH_CYCLE_SECONDS = 20f
        const val MIN_TEXT_CONTRAST_RATIO = 7.0
        const val DIAGONAL_COVERAGE_MULTIPLIER = 1.15
        private const val TWO_PI = (2.0 * PI).toFloat()

        /**
         * Returns the square side length (in px) guaranteed to cover a [viewportW] x [viewportH]
         * screen at every rotation angle 0..360° with headroom (1.15x diagonal).
         */
        fun computeRotatingLayerSidePx(viewportW: Int, viewportH: Int): Int {
            if (viewportW <= 0 || viewportH <= 0) return 0
            return ceil(hypot(viewportW.toDouble(), viewportH.toDouble()) * DIAGONAL_COVERAGE_MULTIPLIER).toInt()
        }

        data class MeshPalette(
            val baseColor: Int,
            val primaryBlob: Int,
            val secondaryBlob: Int,
            val tertiaryBlob: Int,
            val averageLuminance: Float
        )

        fun defaultMeshPalette(): MeshPalette {
            return MeshPalette(
                baseColor = 0xFF080A10.toInt(),
                primaryBlob = 0xFF1A2A44.toInt(),
                secondaryBlob = 0xFF14353D.toInt(),
                tertiaryBlob = 0xFF241E3A.toInt(),
                averageLuminance = 0.04f
            )
        }

        fun fromCoverPalette(palette: CoverPalette): MeshPalette {
            val lum = max(
                computeRelativeLuminance(palette.deepBackdrop),
                computeRelativeLuminance(palette.glassTint)
            ).toFloat().coerceIn(0f, 1f)
            return MeshPalette(
                baseColor = palette.deepBackdrop,
                primaryBlob = palette.glassTint,
                secondaryBlob = darkenColor(palette.accentGlow, 0.34f),
                tertiaryBlob = blendColors(palette.deepBackdrop, palette.accentGlow, 0.22f),
                averageLuminance = lum
            )
        }

        fun extractMeshPaletteFromPixels(pixels: IntArray): MeshPalette {
            if (pixels.isEmpty()) return defaultMeshPalette()
            val counts = IntArray(4096)
            val sumR = LongArray(4096)
            val sumG = LongArray(4096)
            val sumB = LongArray(4096)

            var validCount = 0
            var lumSum = 0.0
            for (px in pixels) {
                val a = (px ushr 24) and 0xFF
                if (a < 128) continue
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val bin = ((r ushr 4) shl 8) or ((g ushr 4) shl 4) or (b ushr 4)
                counts[bin]++
                sumR[bin] += r.toLong()
                sumG[bin] += g.toLong()
                sumB[bin] += b.toLong()
                lumSum += (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0
                validCount++
            }
            if (validCount == 0) return defaultMeshPalette()

            val avgLum = (lumSum / validCount).toFloat().coerceIn(0f, 1f)
            val pickedColors = IntArray(3)
            val pickedScores = FloatArray(3) { -1f }

            for (slot in 0 until 3) {
                var bestScore = -1f
                var bestColor = 0
                for (bin in 0 until 4096) {
                    val count = counts[bin]
                    if (count == 0) continue
                    val r = (sumR[bin] / count).toInt().coerceIn(0, 255)
                    val g = (sumG[bin] / count).toInt().coerceIn(0, 255)
                    val b = (sumB[bin] / count).toInt().coerceIn(0, 255)
                    val color = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

                    val maxC = max(r, max(g, b))
                    val minC = min(r, min(g, b))
                    val chromaWeight = 0.45f + ((maxC - minC) / 255f) * 1.8f
                    val score = count.toFloat() * chromaWeight
                    if (score <= bestScore) continue

                    var tooClose = false
                    for (prev in 0 until slot) {
                        if (pickedScores[prev] >= 0f && colorDistanceSq(color, pickedColors[prev]) < 52 * 52) {
                            tooClose = true
                            break
                        }
                    }
                    if (!tooClose) {
                        bestScore = score
                        bestColor = color
                    }
                }
                if (bestScore > 0f) {
                    pickedColors[slot] = bestColor
                    pickedScores[slot] = bestScore
                }
            }

            val defaults = defaultMeshPalette()
            if (pickedScores[0] <= 0f) return defaults.copy(averageLuminance = avgLum)

            val c1 = pickedColors[0]
            val c2 = if (pickedScores[1] > 0f) pickedColors[1] else blendColors(c1, defaults.secondaryBlob, 0.45f)
            val c3 = if (pickedScores[2] > 0f) pickedColors[2] else blendColors(c1, defaults.tertiaryBlob, 0.55f)
            val base = darkenColor(c1, 0.22f)

            return MeshPalette(
                baseColor = base,
                primaryBlob = c1,
                secondaryBlob = c2,
                tertiaryBlob = c3,
                averageLuminance = avgLum
            )
        }

        fun computeBlobCenterAndRadius(
            blobIndex: Int,
            phaseRad: Float,
            width: Float,
            height: Float,
            outTransform: FloatArray
        ) {
            val dim = max(width, height).coerceAtLeast(1f)
            val p = ((phaseRad % TWO_PI) + TWO_PI) % TWO_PI
            when (blobIndex) {
                0 -> {
                    outTransform[0] = width * (0.28f + 0.16f * cos(p))
                    outTransform[1] = height * (0.24f + 0.14f * sin(p))
                    outTransform[2] = dim * (0.68f + 0.05f * sin(p))
                }
                1 -> {
                    outTransform[0] = width * (0.74f + 0.16f * sin(p + 2.1f))
                    outTransform[1] = height * (0.48f + 0.16f * cos(p + 1.1f))
                    outTransform[2] = dim * (0.62f + 0.05f * cos(p))
                }
                2 -> {
                    outTransform[0] = width * (0.46f + 0.18f * cos(p + 4.2f))
                    outTransform[1] = height * (0.78f + 0.14f * sin(p + 3.4f))
                    outTransform[2] = dim * (0.64f + 0.05f * sin(p * 2f))
                }
                else -> {
                    outTransform[0] = width * (0.62f + 0.14f * sin(p + 0.8f))
                    outTransform[1] = height * (0.28f + 0.14f * cos(p + 2.4f))
                    outTransform[2] = dim * (0.54f + 0.04f * cos(p * 2f))
                }
            }
        }

        fun computeRelativeLuminance(argb: Int): Double {
            fun linearize(channel: Int): Double {
                val c = (channel and 0xFF) / 255.0
                return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
            }
            val r = linearize((argb ushr 16) and 0xFF)
            val g = linearize((argb ushr 8) and 0xFF)
            val b = linearize(argb and 0xFF)
            return 0.2126 * r + 0.7152 * g + 0.0722 * b
        }

        fun computeContrastRatio(fgArgb: Int, bgArgb: Int): Double {
            val l1 = computeRelativeLuminance(fgArgb)
            val l2 = computeRelativeLuminance(bgArgb)
            val lighter = max(l1, l2)
            val darker = min(l1, l2)
            return (lighter + 0.05) / (darker + 0.05)
        }

        fun blendColorOverBlack(colorArgb: Int, blackVeilAlpha: Float): Int {
            val keep = (1f - blackVeilAlpha.coerceIn(0f, 1f))
            val r = (((colorArgb ushr 16) and 0xFF) * keep).roundToInt().coerceIn(0, 255)
            val g = (((colorArgb ushr 8) and 0xFF) * keep).roundToInt().coerceIn(0, 255)
            val b = ((colorArgb and 0xFF) * keep).roundToInt().coerceIn(0, 255)
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        fun computeAdaptiveVeilAlpha(
            averageLuminance: Float,
            primaryBlob: Int,
            secondaryBlob: Int,
            tertiaryBlob: Int
        ): Float {
            val peakChannel = max(
                (averageLuminance.coerceIn(0f, 1f) * 255f).roundToInt(),
                max(maxChannel(primaryBlob), max(maxChannel(secondaryBlob), maxChannel(tertiaryBlob)))
            )
            var peakColor = when {
                maxChannel(primaryBlob) >= peakChannel -> primaryBlob
                maxChannel(secondaryBlob) >= peakChannel -> secondaryBlob
                maxChannel(tertiaryBlob) >= peakChannel -> tertiaryBlob
                else -> (0xFF shl 24) or (peakChannel shl 16) or (peakChannel shl 8) or peakChannel
            }
            val lumChannel = (averageLuminance.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
            val avgGray = (0xFF shl 24) or (lumChannel shl 16) or (lumChannel shl 8) or lumChannel
            if (computeRelativeLuminance(avgGray) > computeRelativeLuminance(peakColor)) {
                peakColor = avgGray
            }

            var alpha = (0.28f + averageLuminance.coerceIn(0f, 1f) * 0.42f).coerceIn(0.28f, 0.78f)
            while (alpha < 0.85f &&
                computeContrastRatio(0xFFFFFFFF.toInt(), blendColorOverBlack(peakColor, alpha)) < MIN_TEXT_CONTRAST_RATIO
            ) {
                alpha = (alpha + 0.02f).coerceAtMost(0.85f)
            }
            return alpha
        }

        fun shouldAnimateAmbient(
            isPlaying: Boolean,
            isPlayerVisible: Boolean,
            isHostActive: Boolean,
            amoledEnabled: Boolean,
            animatorDurationScale: Float
        ): Boolean {
            return isPlaying && isPlayerVisible && isHostActive && !amoledEnabled && animatorDurationScale > 0f
        }

        fun shouldAnimateWordSweep(
            isPlaying: Boolean,
            isPlayerVisible: Boolean,
            isHostActive: Boolean,
            mode: DisplayMode,
            synced: Boolean,
            animatorDurationScale: Float
        ): Boolean {
            return isPlaying &&
                isPlayerVisible &&
                isHostActive &&
                mode == DisplayMode.LYRICS_FOCUS &&
                synced &&
                LyricMotionSpec.WORD_SWEEP_ENABLED &&
                animatorDurationScale > 0f
        }

        private fun maxChannel(argb: Int): Int {
            return max((argb ushr 16) and 0xFF, max((argb ushr 8) and 0xFF, argb and 0xFF))
        }

        private fun colorDistanceSq(a: Int, b: Int): Int {
            val dr = ((a ushr 16) and 0xFF) - ((b ushr 16) and 0xFF)
            val dg = ((a ushr 8) and 0xFF) - ((b ushr 8) and 0xFF)
            val db = (a and 0xFF) - (b and 0xFF)
            return dr * dr + dg * dg + db * db
        }

        private fun darkenColor(argb: Int, factor: Float): Int {
            val r = (((argb ushr 16) and 0xFF) * factor).roundToInt().coerceIn(0, 255)
            val g = (((argb ushr 8) and 0xFF) * factor).roundToInt().coerceIn(0, 255)
            val b = ((argb and 0xFF) * factor).roundToInt().coerceIn(0, 255)
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        private fun blendColors(c1: Int, c2: Int, ratio: Float): Int {
            val t = ratio.coerceIn(0f, 1f)
            val inv = 1f - t
            val r = (((c1 ushr 16) and 0xFF) * inv + ((c2 ushr 16) and 0xFF) * t).roundToInt().coerceIn(0, 255)
            val g = (((c1 ushr 8) and 0xFF) * inv + ((c2 ushr 8) and 0xFF) * t).roundToInt().coerceIn(0, 255)
            val b = ((c1 and 0xFF) * inv + (c2 and 0xFF) * t).roundToInt().coerceIn(0, 255)
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    var onOpenAudioLab: (() -> Unit)? = null
    var onToggleAmoled: (() -> Unit)? = null
    var onSaveLyricOffset: ((Track, Long) -> Unit)? = null
    var onLiveLyricOffsetChanged: ((Track, Long) -> Unit)? = null
    var onLyricHighlightChanged: ((Float) -> Unit)? = null
    var onSaveLyricSettings: ((Track, Long, Float) -> Unit)? = null
    var onSearchOnlineLyrics: ((Track) -> Unit)? = null
    var onOpenTapToSync: ((Track, String?) -> Unit)? = null
    var onShareLyricQuote: ((Track, List<LyricLine>) -> Unit)? = null
    var onVisualizerDemandChanged: ((Boolean) -> Unit)? = null
    var onSetAbPointA: (() -> Unit)? = null
    var onSetAbPointB: (() -> Unit)? = null
    var onClearAbLoop: (() -> Unit)? = null
    var onVocalTempoSelected: ((Float) -> Unit)? = null
    var onSleepTimerUpdated: ((Long) -> Unit)? = null
    var onSwipeDismissActiveChanged: ((Boolean) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val maxFlingVelocityPxPerSec = ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val favoritePaths = HashSet(prefs.getStringSet(KEY_FAVORITES, emptySet()).orEmpty())

    private var audioEngine: AudioEngine? = null
    private var currentQueue: List<Track> = emptyList()
    private var palette: CoverPalette = CoverPaletteExtractor.defaultPalette()
    private var displayMode: DisplayMode = DisplayMode.FULL_COVER
    private var parsedLyrics: ParsedLyrics = ParsedLyrics(emptyList(), isSynced = false)
    private var manualScrollPaused: Boolean = false
    private val manualScrollController = ManualScrollPauseController()
    private var sleepTimerEndElapsedMs: Long = 0L
    private var currentAbStartMs: Long? = null
    private var currentAbEndMs: Long? = null
    private var currentDurationKnownMs: Long = 0L
    private var currentVocalTempo: Float = 1.00f

    private var userLyricOffsetMs: Long = 0L
    private var btLyricOffsetMs: Long = 0L
    private var lyricHighlightFraction: Float = PlaybackStateStore.LYRIC_ANCHOR_OPTIMAL
    private val lyricTunerState = LyricTunerState()
    private var pendingInitialLyricSnap: Boolean = false
    private var plainLyricsFallback: String? = null

    private var currentAuditStatus: LosslessAuditStatus = LosslessAuditStatus.NOT_APPLICABLE
    private var currentQualityInfo: AudioQualityInfo = AudioQualityInfo()
    private var amoledEnabled: Boolean = false
    private var amoledProgress: Float = 0f
    private var zenModeActive: Boolean = false
    private var hostActive: Boolean = true
    private var playerVisible: Boolean = false
    private var isPlayingState: Boolean = false
    private var pendingTrackDirection: Int = 0
    private var lastAnimatedTrackPath: String? = null

    private var playDragDownRawX: Float = 0f
    private var playDragDownRawY: Float = 0f
    private var lastPlayDragRawX: Float = 0f
    private var lastPlayDragTimeMs: Long = 0L
    private var isPlayDragging: Boolean = false
    private val playLoupeController = PlayLoupeController()
    private val playDragThresholdPx: Float = PlayDragMath.DRAG_THRESHOLD_DP * density
    private val playDragMaxOffsetPx: Float = PlayDragMath.MAX_OFFSET_DP * density
    private val coverSwipeController = HorizontalSwipeCommitController()
    private val coverSwipeThresholdPx: Float = HorizontalSwipeCommitController.SWIPE_THRESHOLD_DP * density
    private val coverSwipeMaxOffsetPx: Float = HorizontalSwipeCommitController.MAX_SWIPE_OFFSET_DP * density
    private var coverSwipePointerId: Int = MotionEvent.INVALID_POINTER_ID
    private val modeSlideController = ModeSlideController()
    private val swipeDismissController = SwipeDownDismissController()
    private var swipeVelocityTracker: VelocityTracker? = null
    private var swipeDismissDragNotified: Boolean = false
    private var lastAppliedLyricsTopOffsetPx: Int = -1
    private var reduceMotionFlag: Boolean = false
    private var lastMiniCoverTopYInContent: Float = 0f
    private var lastMiniCoverLeftXInContent: Float = 0f

    private var topInsetPx: Int = 0
    private var bottomInsetPx: Int = 0
    private var modeProgress: Float = 0f
    private var currentCoverCornerRadiusPx: Float = 20f * density
    private val anchorPosA = IntArray(2)
    private val anchorPosB = IntArray(2)
    private val anchorPosUtility = IntArray(2)
    private val anchorPosStage = IntArray(2)
    private val hitTestLoc = IntArray(2)

    private val ambientMeshView = AmbientMeshBackdropView(context)
    private val contentColumn = FrameLayout(context)

    // Top 50% Display-Only Area (100% clean top space + passive popover info block)
    private val topDisplayZone = LinearLayout(context)
    private val popoverTrackInfoBlock = LinearLayout(context)
    private val albumTitleView = TextView(context)
    private val qualityBadgeRow = LinearLayout(context)
    private val losslessDotView = View(context)
    private val losslessDotBg = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(0xFF30D158.toInt())
    }
    private val qualityBadgeView = TextView(context)
    private val routeBadgeView = TextView(context)

    private val stageFrame = FrameLayout(context)
    private val coverContainer = FrameLayout(context)
    private val coverAuraView = CoverAuraView(context)
    private val coverCard = FrameLayout(context)
    private val coverPlaceholder = ImageView(context)
    private val coverImage = ImageView(context)
    private val discCenterOverlay = DiscCenterOverlayView(context)

    private val vinylDiscView = VinylDiscVisualizerView(context)

    private val lyricsContainer = FrameLayout(context)
    private val lyricsRecycler = LyricsMaskRecyclerView(context)
    private val bottomLyricOverlay = LinearLayout(context)
    private val lyricsGrabberController = LyricsFullscreenGrabberController()
    private val lyricsGrabberView = LyricsFullscreenGrabberView(context)
    private var lyricsFullscreenProgress: Float = 0f
    private var lastDockControlsHeightPx: Int = 0
    private val lyricsEmptyContainer = LinearLayout(context)
    private val lyricsEmptyView = TextView(context)
    private val lyricsFetchStatusView = TextView(context)
    private val searchOnlineBtn = TextView(context)
    private val searchOnlineGlass = LiquidGlassDrawable(context, 16f)
    private val tapToSyncEmptyBtn = TextView(context)
    private val tapToSyncEmptyGlass = LiquidGlassDrawable(context, 16f)
    private val returnToActivePill = TextView(context)
    private val returnPillGlass = LiquidGlassDrawable(context, 20f)

    // Collapsible Lyric Tuner (accessed via top-right ••• menu -> spring-expanded offset + anchor panel)
    private val lyricTunerPanel = LinearLayout(context)
    private val lyricTunerPanelGlass = LiquidGlassDrawable(context, 18f)
    private val lyricSourceBadgeTv = TextView(context)
    private val offsetRow = LinearLayout(context)
    private val offsetMinusBtn = TextView(context)
    private val offsetValueTv = TextView(context)
    private val offsetPlusBtn = TextView(context)
    private val offsetSaveBtn = TextView(context)
    private val offsetSaveBg = GradientDrawable().apply { cornerRadius = 14f * resources.displayMetrics.density }
    private val anchorRow = LinearLayout(context)
    private val anchorTopBtn = TextView(context)
    private val anchorOptimalBtn = TextView(context)
    private val anchorCenterBtn = TextView(context)
    private val anchorTopBg = GradientDrawable().apply { cornerRadius = 12f * resources.displayMetrics.density }
    private val anchorOptimalBg = GradientDrawable().apply { cornerRadius = 12f * resources.displayMetrics.density }
    private val anchorCenterBg = GradientDrawable().apply { cornerRadius = 12f * resources.displayMetrics.density }
    private val tunerEditBtn = TextView(context)
    private val tunerEditBg = GradientDrawable().apply { cornerRadius = 12f * resources.displayMetrics.density }

    private val lyricQuoteBar = LinearLayout(context)
    private val lyricQuoteGlass = LiquidGlassDrawable(context, 18f)
    private val shareQuoteBtn = TextView(context)
    private val cancelQuoteBtn = TextView(context)

    private lateinit var lyricsAdapter: LyricsRecyclerAdapter

    // Bottom 50% Control Dock
    private val bottomControlDock = LinearLayout(context)
    private val collapsibleDockControls = LinearLayout(context)

    // Dock Row 1: Track info + Favorit + Antrean (zero dark box behind metadata)
    private val dockTrackRow = LinearLayout(context)
    private val metadataBlock = LinearLayout(context)
    private val trackTitleView = TextView(context)
    private val trackArtistView = TextView(context)
    private val favoriteButton = ImageButton(context)
    private val queueButton = ImageButton(context)
    private val dockUtilitySpacer = View(context)

    // Dock Row 2: WaveformPillSeekBarView
    private val seekWaveformView = WaveformPillSeekBarView(context)

    // Dock Row 3: 5 Transport Controls + Detached Play Glass Loupe
    private val transportHost = FrameLayout(context)
    private val playLoupeView = View(context)
    private val shuffleButton = ImageButton(context)
    private val prevButton = ImageButton(context)
    private val playPauseButton = ImageButton(context)
    private val playPauseGlass = LiquidGlassDrawable(context, 32f)
    private val nextButton = ImageButton(context)
    private val repeatButton = ImageButton(context)

    // Dock Row 4: Full-width Interactive 3-Mode Scrub Pill (Sampul / Disk / Lirik)
    private val bottomModeRow = LinearLayout(context)
    private val modeScrubPill = InteractiveGlassScrubView(context, 24f)
    private val modeSlotViews = ArrayList<ModeSlotView>(3)
    private val accentModeSlotViews = ArrayList<ModeSlotView>(3)

    // Single-Action 5A Micro Glass Utility Trigger + Origin-Aware Inline Popover
    private val utilityTrigger = FrameLayout(context)
    private val utilityTriggerPill = FrameLayout(context)
    private val utilityTriggerIcon = ImageView(context)
    private val utilityTriggerGlass = LiquidGlassDrawable(context, 16f, rimWidthDp = 0.65f)
    private val utilityDotView = View(context)
    private val utilityDotBg = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val utilityMenuState = UtilityMenuState()
    private val utilityPopoverScrim = FrameLayout(context)
    private val utilityPopoverCard = LinearLayout(context)
    private val utilityPopoverContent = LinearLayout(context)
    private val utilityPopoverGlass = LiquidGlassDrawable(context, 20f, rimWidthDp = MetadataGlassSpec.RIM_WIDTH_DP)
    private var popoverMaxHeightPx: Int = (resources.displayMetrics.heightPixels * 0.65f).toInt()
    private var popoverLabStatusTv: TextView? = null
    private var popoverLyricOffsetStatusTv: TextView? = null
    private var popoverTimerStatusTv: TextView? = null
    private var popoverAmoledStatusTv: TextView? = null
    private var popoverAbSetATv: TextView? = null
    private var popoverAbSetBTv: TextView? = null
    private var popoverAbResetTv: TextView? = null
    private var popoverSpeedValueTv: TextView? = null
    private val popoverTimerChips = ArrayList<Pair<Int, TextView>>(4)

    // Modal Overlays (Sleep Timer, Antrean/Queue)
    private val modalBackdrop = FrameLayout(context)
    private val modalCard = LinearLayout(context)
    private val modalCardGlass = LiquidGlassDrawable(context, 22f)
    private val modalTitleView = TextView(context)
    private val modalBody = LinearLayout(context)
    private val modalActionsRow = LinearLayout(context)

    private val autoResumeRunnable = Runnable {
        resumeLyricsAutoScroll(scrollNow = true)
    }

    private val sleepDisplayTicker = object : Runnable {
        override fun run() {
            if (sleepTimerEndElapsedMs > 0L) {
                val rem = sleepTimerEndElapsedMs - SystemClock.elapsedRealtime()
                if (rem <= 0L) {
                    sleepTimerEndElapsedMs = 0L
                    updateSecondaryPillStates()
                } else {
                    updateSecondaryPillStates()
                    mainHandler.postDelayed(this, 10_000L)
                }
            }
        }
    }

    init {
        setBackgroundColor(0xFF000000.toInt())
        isClickable = true
        isFocusable = true
        clipChildren = false
        clipToPadding = false
        buildUi()
        applyPalette(palette)
        setDisplayMode(DisplayMode.FULL_COVER, animate = false, syncScrub = true)
    }

    fun applySystemInsets(topPx: Int, bottomPx: Int) {
        topInsetPx = topPx
        bottomInsetPx = bottomPx
        contentColumn.setPadding(
            dp(20),
            topInsetPx + dp(10),
            dp(20),
            bottomInsetPx + dp(14)
        )
        if (utilityPopoverScrim.visibility == View.VISIBLE) {
            positionUtilityPopoverCard()
        }
    }

    fun attachEngine(engine: AudioEngine?) {
        audioEngine = engine
        vinylDiscView.setTelemetryProvider(engine?.let { eng -> { eng.getVisualizerTelemetryBits() } })
        if (engine != null) {
            onTrackChanged(engine.getCurrentTrack())
            onQualityChanged(engine.getCurrentQuality())
            setLosslessAuditStatus(engine.getLosslessAuditStatus())
            setAbLoop(engine.getAbLoop().first, engine.getAbLoop().second)
            setVocalTempoDisplay(engine.getDspConfig().speed)
            onPlaybackStateChanged(engine.isPlaying())
            onPositionUpdated(engine.getCurrentPositionMs(), engine.getDurationMs())
            updateShuffleAndRepeatState()
            updateSecondaryPillStates()
        }
    }

    fun getAudioLabAnchorView(): View = utilityTrigger

    fun getTapToSyncAnchorView(): View = when {
        lyricTunerPanel.visibility == View.VISIBLE -> lyricTunerPanel
        lyricsEmptyContainer.visibility == View.VISIBLE -> tapToSyncEmptyBtn
        else -> utilityTrigger
    }

    fun isLyricsFullscreen(): Boolean = lyricsGrabberController.isFullscreen

    fun exitLyricsFullscreen(animate: Boolean = true) {
        if (!lyricsGrabberController.isFullscreen && lyricsFullscreenProgress <= 0.001f) return
        setLyricsFullscreenState(fullscreen = false, animate = animate)
    }

    fun setHostActive(active: Boolean) {
        hostActive = active
        vinylDiscView.setHostActive(active)
        if (!active) {
            modeSlideController.reset()
            swipeDismissController.reset()
            swipeVelocityTracker?.clear()
            coverSwipePointerId = MotionEvent.INVALID_POINTER_ID
            modeScrubPill.cancelActiveInteractions()
            seekWaveformView.cancelActiveAnimations()
            SpringAnimatorHelper.cancelSpring(this, CHANNEL_MODE_MORPH)
            SpringAnimatorHelper.cancelSpring(this, CHANNEL_LYRICS_FULLSCREEN)
            SpringAnimatorHelper.cancelSpring(this, CHANNEL_SWIPE_DISMISS)
            if (translationY != 0f) {
                translationY = 0f
            }
            notifySwipeDismissDragActive(false)
            SpringAnimatorHelper.cancelSpring(utilityPopoverCard, CHANNEL_POPOVER)
            utilityTrigger.alpha = 1f
            utilityTriggerIcon.alpha = 1f
            utilityTriggerIcon.rotation = 0f
            utilityPopoverContent.alpha = 1f
            SpringAnimatorHelper.cancelSpring(playLoupeView)
            SpringAnimatorHelper.cancelSpring(coverCard, CHANNEL_COVER_DRAG)
            playLoupeView.translationX = 0f
            coverCard.translationX = 0f
            playLoupeView.scaleX = 1f
            playLoupeView.scaleY = 1f
            playPauseGlass.setMotionState(0f, touchActive = false)
            prevButton.scaleX = 1f
            prevButton.scaleY = 1f
            nextButton.scaleX = 1f
            nextButton.scaleY = 1f
        }
        syncAnimationLifecycleGates()
        onVisualizerDemandChanged?.invoke(isVisualizerDemanded())
    }

    fun setPlayerVisible(visible: Boolean) {
        if (playerVisible == visible) return
        playerVisible = visible
        syncAnimationLifecycleGates()
        onVisualizerDemandChanged?.invoke(isVisualizerDemanded())
    }

    fun setAmbientMeshPalette(meshPalette: AmbientMeshMath.MeshPalette) {
        ambientMeshView.setMeshPalette(meshPalette)
    }

    fun setBackdropMicroTexture(bitmap: Bitmap?) {
        ambientMeshView.setMicroTextures(bitmap, null)
    }

    fun setBackdropMicroTextures(baseBitmap: Bitmap?, featheredOverlayBitmap: Bitmap?) {
        ambientMeshView.setMicroTextures(baseBitmap, featheredOverlayBitmap)
    }

    private fun readAnimatorDurationScale(): Float {
        return runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1.0f
            )
        }.getOrDefault(1.0f)
    }

    private fun syncAnimationLifecycleGates() {
        val attached = isAttachedToWindow
        val durationScale = if (reduceMotionFlag) 0f else readAnimatorDurationScale()
        val meshActive = AmbientMeshMath.shouldAnimateAmbient(
            isPlaying = isPlayingState,
            isPlayerVisible = playerVisible,
            isHostActive = hostActive && attached,
            amoledEnabled = amoledEnabled,
            animatorDurationScale = durationScale
        )
        ambientMeshView.setAnimationActive(meshActive)
        vinylDiscView.setModeActive(
            playerVisible && (displayMode == DisplayMode.VINYL_DISC || modeProgress in 0.35f..1.65f)
        )

        if (::lyricsAdapter.isInitialized) {
            lyricsAdapter.setHostActive(hostActive && attached && durationScale > 0f)
            val sweepActive = AmbientMeshMath.shouldAnimateWordSweep(
                isPlaying = isPlayingState,
                isPlayerVisible = playerVisible,
                isHostActive = hostActive && attached,
                mode = displayMode,
                synced = parsedLyrics.isSynced,
                animatorDurationScale = durationScale
            )
            lyricsAdapter.setPlaybackActive(sweepActive)
            lyricsAdapter.setLyricsModeActive(displayMode == DisplayMode.LYRICS_FOCUS && playerVisible)
        }
    }

    fun isVisualizerDemanded(): Boolean =
        hostActive && (displayMode == DisplayMode.VINYL_DISC || modeProgress in 0.35f..1.65f)

    fun setVisualizerLevel(level: Float) {
        if ((displayMode == DisplayMode.VINYL_DISC || modeProgress in 0.35f..1.65f) && hostActive) {
            vinylDiscView.setVisualizerLevel(level)
        }
    }

    fun setOutputRouteLabel(label: String) {
        if (label.isBlank()) {
            routeBadgeView.visibility = View.GONE
        } else {
            routeBadgeView.text = label
            routeBadgeView.visibility = View.VISIBLE
        }
    }

    fun setLosslessAuditStatus(status: LosslessAuditStatus) {
        currentAuditStatus = status
        renderQualityBadge()
    }

    fun setWaveform(bars: FloatArray?) {
        seekWaveformView.setWaveform(bars)
    }

    fun setAbLoop(startMs: Long?, endMs: Long?) {
        currentAbStartMs = startMs
        currentAbEndMs = endMs
        seekWaveformView.setAbLoop(startMs, endMs)
        modeScrubPill.setAbLoopMarkers(startMs, endMs, currentDurationKnownMs)
        updateAbAndTempoUi()
    }

    fun setVocalTempoDisplay(speed: Float) {
        currentVocalTempo = InteractiveGlassScrubView.AbLoopAndTempoMath.normalizeVocalTempo(speed)
        updateAbAndTempoUi()
    }

    fun syncSleepTimerEnd(endElapsedMs: Long) {
        mainHandler.removeCallbacks(sleepDisplayTicker)
        sleepTimerEndElapsedMs = endElapsedMs.coerceAtLeast(0L)
        if (sleepTimerEndElapsedMs > SystemClock.elapsedRealtime()) {
            mainHandler.post(sleepDisplayTicker)
        } else {
            sleepTimerEndElapsedMs = 0L
        }
        updateSecondaryPillStates()
    }

    fun setLyricOffsets(userOffsetMs: Long, btOffsetMs: Long) {
        userLyricOffsetMs = userOffsetMs
        btLyricOffsetMs = btOffsetMs
        updateLyricOffsetDisplay()
        val pos = audioEngine?.getCurrentPositionMs() ?: 0L
        updateActiveLyricForPosition(pos, forceScroll = false)
    }

    fun setLyricHighlightFraction(fraction: Float) {
        lyricHighlightFraction = fraction.coerceIn(0.20f, 0.60f)
        lyricsAdapter.setHighlightFraction(lyricHighlightFraction)
        updateHighlightAnchorButtons()
        applyLyricsViewportPadding(lyricsRecycler.height)
        val active = lyricsAdapter.getActiveIndex()
        if (displayMode == DisplayMode.LYRICS_FOCUS && !manualScrollPaused && lyricsAdapter.getLines().isNotEmpty()) {
            if (active >= 0) {
                lyricsAdapter.scrollToActiveLine(lyricsRecycler, active, animated = false)
            } else {
                lyricsAdapter.snapToInitialAnchor(lyricsRecycler)
            }
        }
    }

    fun setAmoledMode(enabled: Boolean, animate: Boolean = true) {
        amoledEnabled = enabled
        val target = if (enabled) 1f else 0f
        if (!animate || SpringAnimatorHelper.isReducedMotionEnabled(context)) {
            SpringAnimatorHelper.cancelSpring(this, CHANNEL_AMOLED)
            applyAmoledProgressToGlass(target)
        } else {
            SpringAnimatorHelper.animateSpring(
                key = this,
                start = amoledProgress,
                target = target,
                stiffness = SpringAnimatorHelper.AmoledTransitionMath.AMOLED_STIFFNESS,
                dampingRatio = SpringAnimatorHelper.AmoledTransitionMath.AMOLED_DAMPING_RATIO,
                channel = CHANNEL_AMOLED,
                onUpdate = { p -> applyAmoledProgressToGlass(p) }
            )
        }
        syncAnimationLifecycleGates()
        updateSecondaryPillStates()
    }

    private fun applyAmoledProgressToGlass(progress: Float) {
        amoledProgress = progress.coerceIn(0f, 1f)
        ambientMeshView.setAmoledProgress(amoledProgress)
        coverAuraView.setAmoledProgress(amoledProgress)
        returnPillGlass.setAmoledProgress(amoledProgress)
        lyricTunerPanelGlass.setAmoledProgress(amoledProgress)
        searchOnlineGlass.setAmoledProgress(amoledProgress)
        tapToSyncEmptyGlass.setAmoledProgress(amoledProgress)
        lyricQuoteGlass.setAmoledProgress(amoledProgress)
        playPauseGlass.setAmoledProgress(amoledProgress)
        lyricsGrabberView.setAmoledProgress(amoledProgress)
        utilityTriggerGlass.setAmoledProgress(amoledProgress)
        utilityPopoverGlass.setAmoledProgress(amoledProgress)
        modalCardGlass.setAmoledProgress(amoledProgress)
        modeScrubPill.invalidate()
    }

    fun isZenMode(): Boolean = zenModeActive

    fun exitZenMode() {
        if (zenModeActive) setZenMode(false)
    }

    fun setQueueSnapshot(tracks: List<Track>) {
        currentQueue = tracks
    }

    fun setPalette(newPalette: CoverPalette) {
        palette = newPalette
        applyPalette(newPalette)
    }

    fun setGlassTransparency(level: Float) {
        returnPillGlass.setContinuousTransparency(level)
        lyricTunerPanelGlass.setContinuousTransparency(level)
        searchOnlineGlass.setContinuousTransparency(level)
        tapToSyncEmptyGlass.setContinuousTransparency(level)
        lyricQuoteGlass.setContinuousTransparency(level)
        playPauseGlass.setContinuousTransparency(level)
        lyricsGrabberView.setGlassTransparency(level)
        utilityTriggerGlass.setContinuousTransparency(level)
        utilityPopoverGlass.setContinuousTransparency(level)
        modalCardGlass.setContinuousTransparency(level)
        modeScrubPill.setGlassTransparency(level)
    }

    fun setAccessibilityFlags(flags: LiquidGlassDrawable.AccessibilityFlags) {
        if (reduceMotionFlag != flags.reduceMotion) {
            reduceMotionFlag = flags.reduceMotion
            syncAnimationLifecycleGates()
        }
        returnPillGlass.setAccessibilityFlags(flags)
        lyricTunerPanelGlass.setAccessibilityFlags(flags)
        searchOnlineGlass.setAccessibilityFlags(flags)
        tapToSyncEmptyGlass.setAccessibilityFlags(flags)
        lyricQuoteGlass.setAccessibilityFlags(flags)
        playPauseGlass.setAccessibilityFlags(flags)
        lyricsGrabberView.setAccessibilityFlags(flags)
        utilityTriggerGlass.setAccessibilityFlags(flags)
        utilityPopoverGlass.setAccessibilityFlags(flags)
        modalCardGlass.setAccessibilityFlags(flags)
        modeScrubPill.setAccessibilityFlags(flags)
    }

    fun setCoverArtwork(bitmap: Bitmap?) {
        vinylDiscView.setCoverArtwork(bitmap)
        if (bitmap != null && !bitmap.isRecycled) {
            coverImage.setImageBitmap(bitmap)
            coverImage.visibility = View.VISIBLE
            coverPlaceholder.visibility = View.GONE
        } else {
            coverImage.setImageBitmap(null)
            coverImage.visibility = View.GONE
            coverPlaceholder.visibility = View.VISIBLE
        }
    }

    fun setLyrics(parsed: ParsedLyrics) {
        parsedLyrics = parsed
        lyricsAdapter.cancelScrollAnimation(lyricsRecycler)
        lyricsAdapter.submitLyrics(parsed)
        manualScrollPaused = false
        pendingInitialLyricSnap = parsed.lines.isNotEmpty()
        mainHandler.removeCallbacks(autoResumeRunnable)
        returnToActivePill.visibility = View.GONE
        lyricsEmptyContainer.visibility = if (parsed.lines.isEmpty()) View.VISIBLE else View.GONE
        lyricTunerState.onEnterLyricsMode()
        updateLyricSourceBadge(parsed.source)
        updateLyricTunerVisibility(animate = false)
        lyricQuoteBar.visibility = View.GONE
        updateLyricOffsetDisplay()
        updateHighlightAnchorButtons()

        val currentPos = audioEngine?.getCurrentPositionMs() ?: 0L
        updateActiveLyricForPosition(currentPos, forceScroll = true)
        lyricsAdapter.updatePlaybackPosition((currentPos + userLyricOffsetMs + btLyricOffsetMs).coerceAtLeast(0L))
        syncAnimationLifecycleGates()

        if (parsed.lines.isNotEmpty() && lyricsRecycler.height > 0) {
            applyLyricsViewportPadding(lyricsRecycler.height)
            pendingInitialLyricSnap = false
            lyricsRecycler.post {
                lyricsAdapter.snapToInitialAnchor(lyricsRecycler)
            }
        }
    }

    private fun applyLyricsViewportPadding(viewportHeight: Int) {
        if (viewportHeight <= 0) return
        val (padTop, padBottom) = LyricsRecyclerAdapter.LyricWindowMath.computeAnchorPadding(
            viewportHeight = viewportHeight,
            anchorFraction = lyricHighlightFraction
        )
        if (lyricsRecycler.paddingTop != padTop || lyricsRecycler.paddingBottom != padBottom) {
            lyricsRecycler.setPadding(0, padTop, 0, padBottom)
        }
    }

    private fun updateLyricSourceBadge(source: LyricSource) {
        if (source == LyricSource.NONE || source.label.isBlank()) {
            lyricSourceBadgeTv.visibility = View.GONE
        } else {
            lyricSourceBadgeTv.text = context.getString(R.string.lyric_source_fmt, source.label)
            lyricSourceBadgeTv.visibility = View.VISIBLE
        }
    }

    fun setPlainLyricsFallback(text: String?) {
        plainLyricsFallback = text?.takeIf { it.isNotBlank() }
    }

    fun setLyricFetchStatus(message: String?, isLoading: Boolean = false) {
        searchOnlineBtn.isEnabled = !isLoading
        searchOnlineBtn.alpha = if (isLoading) 0.55f else 1f
        if (message.isNullOrBlank()) {
            lyricsFetchStatusView.text = ""
            lyricsFetchStatusView.visibility = View.GONE
        } else {
            lyricsFetchStatusView.text = message
            lyricsFetchStatusView.visibility = View.VISIBLE
        }
    }

    fun onTrackChanged(track: Track?) {
        if (track == null) {
            pendingTrackDirection = 0
            lastAnimatedTrackPath = null
            plainLyricsFallback = null
            setLyricFetchStatus(null, isLoading = false)
            albumTitleView.text = context.getString(R.string.app_name)
            trackTitleView.text = context.getString(R.string.unknown_title)
            trackArtistView.text = context.getString(R.string.unknown_artist)
            currentQualityInfo = AudioQualityInfo()
            currentAuditStatus = LosslessAuditStatus.NOT_APPLICABLE
            qualityBadgeRow.visibility = View.GONE
            qualityBadgeView.visibility = View.GONE
            seekWaveformView.setChapters(emptyList())
            seekWaveformView.setWaveform(null)
            seekWaveformView.setAbLoop(null, null)
            currentDurationKnownMs = 0L
            currentAbStartMs = null
            currentAbEndMs = null
            modeScrubPill.setAbLoopMarkers(null, null, 0L)
            updateAbAndTempoUi()
            setCoverArtwork(null)
            setLyrics(ParsedLyrics(emptyList(), isSynced = false))
            updateFavoriteButton(null)
            return
        }
        val dir = pendingTrackDirection
        pendingTrackDirection = 0
        val trackChanged = track.path != lastAnimatedTrackPath
        lastAnimatedTrackPath = track.path

        plainLyricsFallback = null
        setLyricFetchStatus(null, isLoading = false)
        val titleStr = SongDisplayFormatter.formatTitle(
            track.title,
            track.artist,
            context.getString(R.string.unknown_title)
        )
        val artistStr = SongDisplayFormatter.formatArtist(
            track.artist,
            context.getString(R.string.unknown_artist)
        )
        albumTitleView.text = track.album.ifBlank { context.getString(R.string.unknown_album) }
        trackTitleView.text = titleStr
        trackArtistView.text = artistStr
        seekWaveformView.setChapters(track.chapters)
        seekWaveformView.setTrackKey(track.contentUri.ifBlank { track.path })
        currentDurationKnownMs = track.durationMs
        modeScrubPill.setAbLoopMarkers(currentAbStartMs, currentAbEndMs, currentDurationKnownMs)
        onQualityChanged(track.quality)
        updateFavoriteButton(track)
        updateShuffleAndRepeatState()

        if (trackChanged && dir != 0) {
            animateDirectionalTrackChange(dir)
        }
    }

    private fun triggerTrackNavigation(direction: Int) {
        pendingTrackDirection = direction.coerceIn(-1, 1)
        if (pendingTrackDirection > 0) {
            audioEngine?.next()
        } else if (pendingTrackDirection < 0) {
            audioEngine?.previous()
        }
    }

    private fun animateDirectionalTrackChange(direction: Int) {
        if (SpringAnimatorHelper.isReducedMotionEnabled(context)) return
        val dir = direction.coerceIn(-1, 1)
        if (displayMode == DisplayMode.FULL_COVER) {
            SpringAnimatorHelper.springReveal(
                coverCard,
                fromTranslationX = dir * dp(32).toFloat(),
                fromScale = 0.94f
            )
        } else if (displayMode == DisplayMode.VINYL_DISC) {
            vinylDiscView.animateTrackTransition(dir)
        }

        SpringAnimatorHelper.springReveal(
            albumTitleView,
            fromTranslationX = dir * dp(18).toFloat(),
            fromScale = 1f
        )
        SpringAnimatorHelper.springReveal(
            trackTitleView,
            fromTranslationX = dir * dp(26).toFloat(),
            fromScale = 1f
        )

        val artistStartX = dir * dp(38).toFloat()
        SpringAnimatorHelper.cancelSpring(trackArtistView, CHANNEL_ARTIST_SLIDE)
        trackArtistView.alpha = 0f
        trackArtistView.translationX = artistStartX
        SpringAnimatorHelper.animateSpring(
            key = trackArtistView,
            start = 0f,
            target = 1f,
            stiffness = 320f,
            dampingRatio = 0.84f,
            channel = CHANNEL_ARTIST_SLIDE,
            onUpdate = { p ->
                trackArtistView.alpha = p.coerceIn(0f, 1f)
                trackArtistView.translationX = artistStartX * (1f - p)
            }
        )
    }

    fun onPlaybackStateChanged(isPlaying: Boolean) {
        isPlayingState = isPlaying
        playPauseButton.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        vinylDiscView.setPlaying(isPlaying)
        syncAnimationLifecycleGates()
    }

    fun onPositionUpdated(positionMs: Long, durationMs: Long) {
        if (durationMs > 0L && durationMs != currentDurationKnownMs) {
            currentDurationKnownMs = durationMs
            modeScrubPill.setAbLoopMarkers(currentAbStartMs, currentAbEndMs, durationMs)
        }
        seekWaveformView.setPosition(positionMs, durationMs)
        updateActiveLyricForPosition(positionMs, forceScroll = false)
        val effectivePosMs = (positionMs + userLyricOffsetMs + btLyricOffsetMs).coerceAtLeast(0L)
        lyricsAdapter.updatePlaybackPosition(effectivePosMs)
    }

    fun onQualityChanged(quality: AudioQualityInfo) {
        currentQualityInfo = quality
        renderQualityBadge()
    }

    private fun renderQualityBadge() {
        val base = currentQualityInfo.formatBadge()
        if (base.isBlank()) {
            qualityBadgeRow.visibility = View.GONE
            qualityBadgeView.visibility = View.GONE
            losslessDotView.visibility = View.GONE
            return
        }
        val suffix = when (currentAuditStatus) {
            LosslessAuditStatus.GENUINE_LOSSLESS -> " \u00B7 Asli"
            LosslessAuditStatus.SUSPECTED_UPSCALE -> " \u00B7 Upscale?"
            else -> ""
        }
        when (currentAuditStatus) {
            LosslessAuditStatus.GENUINE_LOSSLESS -> {
                losslessDotBg.setColor(0xFF30D158.toInt())
                losslessDotView.visibility = View.VISIBLE
            }
            LosslessAuditStatus.SUSPECTED_UPSCALE -> {
                losslessDotBg.setColor(0xFFFFD60A.toInt())
                losslessDotView.visibility = View.VISIBLE
            }
            else -> {
                losslessDotView.visibility = View.GONE
            }
        }
        qualityBadgeView.text = base + suffix
        qualityBadgeRow.visibility = View.VISIBLE
        qualityBadgeView.visibility = View.VISIBLE
    }

    fun isModalOpen(): Boolean =
        modalBackdrop.visibility == View.VISIBLE || utilityPopoverScrim.visibility == View.VISIBLE

    fun closeModal() {
        if (utilityPopoverScrim.visibility == View.VISIBLE) {
            closeUtilitiesMenu()
            return
        }
        utilityMenuState.close()
        if (modalBackdrop.visibility != View.VISIBLE) return
        SpringAnimatorHelper.springDismiss(modalCard, toTranslationY = dp(24).toFloat(), toScale = 0.96f)
        SpringAnimatorHelper.springDismiss(modalBackdrop, toScale = 1f) {
            modalBody.removeAllViews()
            modalActionsRow.removeAllViews()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimationLifecycleGates()
    }

    override fun onDetachedFromWindow() {
        modeSlideController.reset()
        swipeDismissController.reset()
        swipeVelocityTracker?.recycle()
        swipeVelocityTracker = null
        swipeDismissDragNotified = false
        coverSwipePointerId = MotionEvent.INVALID_POINTER_ID
        mainHandler.removeCallbacks(autoResumeRunnable)
        mainHandler.removeCallbacks(sleepDisplayTicker)
        ambientMeshView.setAnimationActive(false)
        lyricsAdapter.setHostActive(false)
        lyricsAdapter.cancelScrollAnimation(lyricsRecycler)
        SpringAnimatorHelper.cancelSpring(this, CHANNEL_MODE_MORPH)
        SpringAnimatorHelper.cancelSpring(this, CHANNEL_LYRICS_FULLSCREEN)
        SpringAnimatorHelper.cancelSpring(this, CHANNEL_SWIPE_DISMISS)
        translationY = 0f
        SpringAnimatorHelper.cancelSpring(this, CHANNEL_AMOLED)
        SpringAnimatorHelper.cancelSpring(utilityPopoverCard, CHANNEL_POPOVER)
        utilityTrigger.alpha = 1f
        utilityTrigger.isEnabled = true
        utilityTriggerPill.alpha = 1f
        utilityTriggerPill.scaleX = 1f
        utilityTriggerPill.scaleY = 1f
        utilityTriggerPill.translationY = 0f
        utilityTriggerIcon.alpha = 1f
        utilityTriggerIcon.rotation = 0f
        utilityPopoverContent.alpha = 1f
        SpringAnimatorHelper.cancelSpring(playLoupeView)
        SpringAnimatorHelper.cancelSpring(coverCard, CHANNEL_COVER_DRAG)
        SpringAnimatorHelper.cancelSpring(playPauseButton, CHANNEL_PLAY_DRAG)
        SpringAnimatorHelper.cancelSpring(trackArtistView, CHANNEL_ARTIST_SLIDE)
        vinylDiscView.setHostActive(false)
        super.onDetachedFromWindow()
    }

    private fun buildUi() {
        addView(ambientMeshView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        contentColumn.clipChildren = false
        contentColumn.clipToPadding = false
        contentColumn.setPadding(dp(20), dp(12), dp(20), dp(16))
        addView(contentColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        buildTopDisplayZone()
        contentColumn.addView(
            topDisplayZone,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )

        buildBottomControlDock()
        contentColumn.addView(
            bottomControlDock,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )

        contentColumn.addView(
            utilityTrigger,
            LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END)
        )

        lyricsGrabberView.apply {
            visibility = View.GONE
            alpha = 0f
            contentDescription = context.getString(R.string.cd_lyrics_fullscreen_grabber)
        }
        contentColumn.addView(
            lyricsGrabberView,
            LayoutParams(LayoutParams.MATCH_PARENT, dp(44), Gravity.BOTTOM)
        )

        bottomControlDock.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val dockH = bottomControlDock.height
            val controlsH = collapsibleDockControls.height
            if (dockH > 0) {
                val stageBottomMargin = dockH + dp(10)
                val coverLp = coverContainer.layoutParams as? LayoutParams
                if (coverLp != null && coverLp.bottomMargin != stageBottomMargin) {
                    coverLp.bottomMargin = stageBottomMargin
                    coverContainer.layoutParams = coverLp
                }
                val vinylLp = vinylDiscView.layoutParams as? LayoutParams
                if (vinylLp != null && vinylLp.bottomMargin != stageBottomMargin) {
                    vinylLp.bottomMargin = stageBottomMargin
                    vinylDiscView.layoutParams = vinylLp
                }
            }
            if (controlsH > 0 && controlsH != lastDockControlsHeightPx) {
                lastDockControlsHeightPx = controlsH
                applyLyricsFullscreenProgress(lyricsFullscreenProgress)
            }
        }

        buildUtilityPopoverOverlay()
        buildModalOverlay()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildTopDisplayZone() {
        topDisplayZone.orientation = LinearLayout.VERTICAL
        topDisplayZone.gravity = Gravity.CENTER_HORIZONTAL
        topDisplayZone.clipChildren = false
        topDisplayZone.clipToPadding = false

        // Passive 3-line track info block hosted at the top of the ••• utility popover
        popoverTrackInfoBlock.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            background = null
            setPadding(dp(6), dp(2), dp(6), dp(10))
        }
        albumTitleView.apply {
            setTextColor(0xF2FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.START
        }
        qualityBadgeView.apply {
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            background = null
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.START
        }
        losslessDotView.apply {
            background = losslessDotBg
            visibility = View.GONE
        }
        qualityBadgeRow.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                losslessDotView,
                LinearLayout.LayoutParams(dp(6), dp(6)).apply {
                    marginEnd = dp(6)
                }
            )
            addView(qualityBadgeView, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        }
        routeBadgeView.apply {
            setTextColor(0x99FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.START
            visibility = View.GONE
        }
        popoverTrackInfoBlock.addView(
            albumTitleView,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )
        popoverTrackInfoBlock.addView(
            qualityBadgeRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            }
        )
        popoverTrackInfoBlock.addView(
            routeBadgeView,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(3)
            }
        )

        val triggerOutline = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val r = minOf(view.width, view.height) * 0.5f
                outline.setRoundRect(0, 0, view.width, view.height, r)
            }
        }
        utilityTriggerGlass.setRimIntensity(0.28f)
        utilityTriggerPill.apply {
            background = utilityTriggerGlass
            elevation = 0f
            outlineProvider = triggerOutline
            clipToOutline = true
        }
        utilityTrigger.apply {
            background = null
            elevation = 0f
            clipChildren = false
            clipToPadding = false
            contentDescription = context.getString(R.string.cd_utility_menu)
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT, utilityTriggerGlass)
            setOnClickListener {
                if (utilityPopoverScrim.visibility == View.VISIBLE) {
                    closeUtilitiesMenu()
                } else {
                    showUtilitiesMenu()
                }
            }
        }
        utilityTriggerIcon.apply {
            setImageResource(R.drawable.ic_more_horiz)
            imageTintList = ColorStateList.valueOf(0xCCFFFFFF.toInt())
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        }
        utilityDotView.apply {
            background = utilityDotBg
            visibility = View.GONE
        }
        utilityTriggerPill.addView(utilityTriggerIcon, LayoutParams(dp(16), dp(16), Gravity.CENTER))
        utilityTriggerPill.addView(
            utilityDotView,
            LayoutParams(dp(5), dp(5), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(5)
                marginEnd = dp(5)
            }
        )
        utilityTrigger.addView(utilityTriggerPill, LayoutParams(dp(32), dp(32), Gravity.CENTER))

        buildCenterStage()
        topDisplayZone.addView(
            stageFrame,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(6)
                bottomMargin = dp(10)
            }
        )

        coverContainer.setOnTouchListener { v, event ->
            // In Lyrics mode, tap on the lowered 44dp mini-cover returns cleanly to Cover mode
            if (modeProgress > 1.5f) {
                if (event.actionMasked == MotionEvent.ACTION_DOWN && isPointInsideView(coverCard, event.rawX, event.rawY)) {
                    return@setOnTouchListener true
                }
                if (event.actionMasked == MotionEvent.ACTION_UP && isPointInsideView(coverCard, event.rawX, event.rawY)) {
                    setDisplayMode(DisplayMode.FULL_COVER, animate = true, syncScrub = true)
                    return@setOnTouchListener true
                }
                return@setOnTouchListener false
            }
            // In Disk mode, cover is transparent/non-blocking so VinylDiscVisualizerView & mode slide own touches
            if (modeProgress > 0.35f) return@setOnTouchListener false
            val nowMs = SystemClock.elapsedRealtime()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!isPointInsideView(coverCard, event.rawX, event.rawY)) {
                        return@setOnTouchListener false
                    }
                    coverSwipePointerId = event.getPointerId(0)
                    SpringAnimatorHelper.cancelSpring(coverCard, CHANNEL_COVER_DRAG)
                    coverSwipeController.onDown(event.rawX, event.rawY, nowMs)
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN -> coverSwipePointerId != MotionEvent.INVALID_POINTER_ID
                MotionEvent.ACTION_MOVE -> {
                    if (coverSwipePointerId == MotionEvent.INVALID_POINTER_ID) return@setOnTouchListener false
                    val pIdx = event.findPointerIndex(coverSwipePointerId)
                    if (pIdx < 0) return@setOnTouchListener true
                    val rawX = event.getX(pIdx) + (event.rawX - event.x)
                    val rawY = event.getY(pIdx) + (event.rawY - event.y)
                    val prevState = coverSwipeController.state
                    val collapse = coverSwipeController.onMove(
                        x = rawX,
                        y = rawY,
                        nowMs = nowMs,
                        touchSlopPx = touchSlop.toFloat(),
                        swipeThresholdPx = coverSwipeThresholdPx,
                        maxOffsetPx = coverSwipeMaxOffsetPx
                    )
                    if (collapse) {
                        coverSwipePointerId = MotionEvent.INVALID_POINTER_ID
                        coverCard.translationX = 0f
                        return@setOnTouchListener false
                    }
                    if (coverSwipeController.state == HorizontalSwipeCommitController.GestureState.HORIZONTAL_DRAG) {
                        if (prevState != HorizontalSwipeCommitController.GestureState.HORIZONTAL_DRAG) {
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                        if (coverSwipeController.thresholdCrossedThisMove) {
                            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                        coverCard.translationX = coverSwipeController.translationX
                        return@setOnTouchListener true
                    }
                    false
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val upId = event.getPointerId(event.actionIndex)
                    if (upId != coverSwipePointerId) return@setOnTouchListener true
                    val rawX = event.getX(event.actionIndex) + (event.rawX - event.x)
                    finishCoverSwipe(v, rawX, isCancel = false)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (coverSwipePointerId == MotionEvent.INVALID_POINTER_ID) return@setOnTouchListener false
                    val pIdx = event.findPointerIndex(coverSwipePointerId).takeIf { it >= 0 } ?: 0
                    val rawX = event.getX(pIdx) + (event.rawX - event.x)
                    finishCoverSwipe(v, rawX, isCancel = event.actionMasked == MotionEvent.ACTION_CANCEL)
                }
                else -> false
            }
        }
    }

    private fun finishCoverSwipe(v: View, rawX: Float, isCancel: Boolean): Boolean {
        coverSwipePointerId = MotionEvent.INVALID_POINTER_ID
        v.parent?.requestDisallowInterceptTouchEvent(false)
        val wasHorizontal = coverSwipeController.state == HorizontalSwipeCommitController.GestureState.HORIZONTAL_DRAG
        val triggerDir = coverSwipeController.onRelease(
            x = rawX,
            isCancel = isCancel,
            swipeThresholdPx = coverSwipeThresholdPx
        )
        if (wasHorizontal) {
            val profile = if (SpringAnimatorHelper.isReducedMotionEnabled(context)) {
                SpringAnimatorHelper.SPRING_REDUCED_MOTION
            } else {
                SpringAnimatorHelper.SPRING_BOUNCY
            }
            SpringAnimatorHelper.animateSpring(
                key = coverCard,
                start = coverCard.translationX,
                target = 0f,
                stiffness = profile.stiffness,
                dampingRatio = profile.dampingRatio,
                valueThreshold = 0.25f,
                channel = CHANNEL_COVER_DRAG,
                onUpdate = { tx -> coverCard.translationX = tx }
            )
        } else {
            coverCard.translationX = 0f
        }
        if (triggerDir != 0) {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            triggerTrackNavigation(triggerDir)
        }
        return wasHorizontal
    }

    private fun isPointInsideView(view: View, rawX: Float, rawY: Float): Boolean {
        if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) return false
        view.getLocationOnScreen(hitTestLoc)
        val sx = view.scaleX
        val sy = view.scaleY
        val w = view.width * sx
        val h = view.height * sy
        val left = hitTestLoc[0].toFloat()
        val top = hitTestLoc[1].toFloat()
        return rawX >= left && rawX <= left + w && rawY >= top && rawY <= top + h
    }

    private fun notifySwipeDismissDragActive(active: Boolean) {
        if (swipeDismissDragNotified == active) return
        swipeDismissDragNotified = active
        onSwipeDismissActiveChanged?.invoke(active)
    }

    private fun recordSwipeVelocitySample(event: MotionEvent) {
        val vt = swipeVelocityTracker ?: return
        val tx = translationX
        val ty = translationY
        if (tx != 0f || ty != 0f) {
            event.offsetLocation(tx, ty)
            vt.addMovement(event)
            event.offsetLocation(-tx, -ty)
        } else {
            vt.addMovement(event)
        }
    }

    private fun handleSwipeDismissMove(ev: MotionEvent): Boolean {
        val swipePid = swipeDismissController.activePointerId
        if (swipePid == MotionEvent.INVALID_POINTER_ID) return false
        if (!swipeDismissController.isDragging &&
            (modeSlideController.isDragging ||
                swipeDismissController.state != SwipeDownDismissController.State.TRACKING_CANDIDATE)
        ) {
            return false
        }
        recordSwipeVelocitySample(ev)
        val sIdx = ev.findPointerIndex(swipePid)
        if (sIdx < 0) return false
        val pRawX = ev.getX(sIdx) + (ev.rawX - ev.x)
        val pRawY = ev.getY(sIdx) + (ev.rawY - ev.y)
        if (swipeDismissController.onMove(swipePid, pRawX, pRawY, touchSlop.toFloat())) {
            modeSlideController.reset()
            notifySwipeDismissDragActive(true)
            translationY = swipeDismissController.translationY
            return true
        }
        return false
    }

    private fun handleModeSlideMove(ev: MotionEvent, nowMs: Long): Boolean {
        val modePid = modeSlideController.activePointerId
        if (modePid == MotionEvent.INVALID_POINTER_ID) return false
        val pIdx = ev.findPointerIndex(modePid)
        if (pIdx < 0) return false
        val pageW = (width.takeIf { it > 0 } ?: 1).toFloat()
        val nextP = modeSlideController.onMove(
            pointerId = modePid,
            x = ev.getX(pIdx),
            y = ev.getY(pIdx),
            pageWidthPx = pageW,
            touchSlopPx = touchSlop.toFloat(),
            nowMs = nowMs
        )
        if (modeSlideController.isDragging) {
            swipeDismissController.reset()
            swipeVelocityTracker?.clear()
            applyModeProgress(nextP)
            return true
        }
        return false
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (isModalOpen() || zenModeActive) {
            modeSlideController.reset()
            swipeDismissController.reset()
            swipeVelocityTracker?.clear()
            return super.onInterceptTouchEvent(ev)
        }
        val nowMs = SystemClock.elapsedRealtime()
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val rawX = ev.rawX
                val rawY = ev.rawY
                val inBlockedControl = isPointInsideView(utilityTrigger, rawX, rawY) ||
                    isPointInsideView(seekWaveformView, rawX, rawY) ||
                    isPointInsideView(modeScrubPill, rawX, rawY) ||
                    isPointInsideView(lyricsGrabberView, rawX, rawY) ||
                    isPointInsideView(lyricTunerPanel, rawX, rawY) ||
                    isPointInsideView(returnToActivePill, rawX, rawY) ||
                    isPointInsideView(lyricQuoteBar, rawX, rawY)
                val isLyricsMode = displayMode == DisplayMode.LYRICS_FOCUS ||
                    (lyricsContainer.visibility == View.VISIBLE && lyricsContainer.alpha > 0.5f)
                val inBottomDock = isPointInsideView(collapsibleDockControls, rawX, rawY) ||
                    (!isLyricsMode && isPointInsideView(dockTrackRow, rawX, rawY))
                val inLyricsList = isLyricsMode && isPointInsideView(lyricsContainer, rawX, rawY)
                val lyricsCanScrollUp = inLyricsList &&
                    lyricsRecycler.visibility == View.VISIBLE &&
                    lyricsRecycler.canScrollVertically(-1)

                val dismissEligible = SwipeDownDismissController.isZoneEligible(
                    isModalOpen = false,
                    isZenMode = false,
                    localDownY = ev.y + translationY,
                    topInsetPx = topInsetPx.toFloat(),
                    isLyricsMode = isLyricsMode,
                    inBlockedControl = inBlockedControl,
                    inBottomDock = inBottomDock,
                    inLyricsList = inLyricsList,
                    lyricsCanScrollUp = lyricsCanScrollUp
                )
                if (dismissEligible) {
                    SpringAnimatorHelper.cancelSpring(this, CHANNEL_SWIPE_DISMISS)
                    val vt = swipeVelocityTracker ?: VelocityTracker.obtain().also { swipeVelocityTracker = it }
                    vt.clear()
                } else {
                    swipeVelocityTracker?.clear()
                }
                swipeDismissController.reset()
                swipeDismissController.onDown(
                    pointerId = ev.getPointerId(0),
                    rawX = rawX,
                    rawY = rawY,
                    eligible = dismissEligible,
                    currentTranslationY = translationY
                )
                if (dismissEligible) {
                    recordSwipeVelocitySample(ev)
                }

                // Never hijack bottom dock (seekbar, play loupe, scrub pill), grabber, top-right utility trigger, or lyric tuner
                if (inBlockedControl ||
                    inBottomDock ||
                    translationY > 0.5f ||
                    (displayMode == DisplayMode.FULL_COVER && modeProgress < 0.35f && isPointInsideView(coverCard, rawX, rawY))
                ) {
                    modeSlideController.reset()
                    return false
                }
                SpringAnimatorHelper.cancelSpring(this, CHANNEL_MODE_MORPH)
                modeSlideController.reset()
                modeSlideController.onDown(ev.getPointerId(0), ev.x, ev.y, modeProgress, nowMs)
                return false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                return swipeDismissController.isDragging || modeSlideController.isDragging
            }
            MotionEvent.ACTION_MOVE -> {
                if (swipeDismissController.isDragging || modeSlideController.isDragging) return true
                if (handleSwipeDismissMove(ev)) return true
                return handleModeSlideMove(ev, nowMs)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val caughtMidFlight = translationY > 0.5f && swipeDismissController.activePointerId != MotionEvent.INVALID_POINTER_ID
                swipeDismissController.reset()
                swipeVelocityTracker?.clear()
                modeSlideController.reset()
                if (caughtMidFlight) {
                    snapBackSwipeDismiss(velocityY = 0f, isCancel = ev.actionMasked == MotionEvent.ACTION_CANCEL)
                }
                return false
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val swipePid = swipeDismissController.activePointerId
        val modePid = modeSlideController.activePointerId
        if (swipePid == MotionEvent.INVALID_POINTER_ID && modePid == MotionEvent.INVALID_POINTER_ID) {
            return super.onTouchEvent(event)
        }
        val nowMs = SystemClock.elapsedRealtime()
        val pageW = (width.takeIf { it > 0 } ?: 1).toFloat()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_POINTER_DOWN -> return true
            MotionEvent.ACTION_MOVE -> {
                if (!handleSwipeDismissMove(event)) {
                    handleModeSlideMove(event, nowMs)
                }
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val upId = event.getPointerId(event.actionIndex)
                if (swipeDismissController.isDragging && upId == swipePid) {
                    finishSwipeDismissRelease(upId, isCancel = false)
                    return true
                }
                if (modeSlideController.isDragging && upId == modePid) {
                    commitModeSlideRelease(upId, pageW, isCancel = false)
                    swipeDismissController.reset()
                    swipeVelocityTracker?.clear()
                    return true
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val isCancel = event.actionMasked == MotionEvent.ACTION_CANCEL
                if (swipeDismissController.isDragging || translationY > 0.5f) {
                    finishSwipeDismissRelease(swipePid, isCancel = isCancel)
                    return true
                }
                if (modeSlideController.isDragging) {
                    commitModeSlideRelease(modePid, pageW, isCancel = isCancel)
                } else {
                    modeSlideController.reset()
                }
                swipeDismissController.reset()
                swipeVelocityTracker?.clear()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun finishSwipeDismissRelease(pointerId: Int, isCancel: Boolean) {
        var velocityY = 0f
        if (!isCancel && pointerId != MotionEvent.INVALID_POINTER_ID) {
            swipeVelocityTracker?.let { vt ->
                vt.computeCurrentVelocity(1000, maxFlingVelocityPxPerSec)
                velocityY = vt.getYVelocity(pointerId)
            }
        }
        val decision = swipeDismissController.onRelease(
            pointerId = pointerId,
            velocityYPxPerSec = velocityY,
            containerHeightPx = height.toFloat(),
            isCancel = isCancel
        )
        swipeVelocityTracker?.clear()
        modeSlideController.reset()

        if (decision.shouldDismiss) {
            completeSwipeDismissAnimation(decision.velocityYPxPerSec)
        } else {
            snapBackSwipeDismiss(decision.velocityYPxPerSec, isCancel)
        }
    }

    private fun completeSwipeDismissAnimation(velocityYPxPerSec: Float) {
        val exitY = height.toFloat().coerceAtLeast(1f)
        val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context) || reduceMotionFlag
        if (reduced || !hostActive) {
            SpringAnimatorHelper.cancelSpring(this, CHANNEL_SWIPE_DISMISS)
            translationY = exitY
            onCollapse()
            translationY = 0f
            notifySwipeDismissDragActive(false)
            return
        }
        SpringAnimatorHelper.animateSpring(
            key = this,
            start = translationY,
            target = exitY,
            stiffness = SWIPE_DISMISS_EXIT_SPRING.stiffness,
            dampingRatio = SWIPE_DISMISS_EXIT_SPRING.dampingRatio,
            valueThreshold = 2f,
            channel = CHANNEL_SWIPE_DISMISS,
            initialVelocity = velocityYPxPerSec.coerceAtLeast(0f),
            onUpdate = { ty -> translationY = ty.coerceAtLeast(0f) },
            onEnd = {
                onCollapse()
                translationY = 0f
                notifySwipeDismissDragActive(false)
            }
        )
    }

    private fun snapBackSwipeDismiss(velocityY: Float, isCancel: Boolean) {
        val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context) || reduceMotionFlag
        if (reduced || !hostActive || translationY <= 0.5f) {
            SpringAnimatorHelper.cancelSpring(this, CHANNEL_SWIPE_DISMISS)
            translationY = 0f
            notifySwipeDismissDragActive(false)
            return
        }
        val snapProfile = SpringAnimatorHelper.SPRING_SNAPPY
        SpringAnimatorHelper.animateSpring(
            key = this,
            start = translationY,
            target = 0f,
            stiffness = snapProfile.stiffness,
            dampingRatio = snapProfile.dampingRatio,
            valueThreshold = 0.5f,
            channel = CHANNEL_SWIPE_DISMISS,
            initialVelocity = if (isCancel) 0f else velocityY,
            onUpdate = { ty -> translationY = ty.coerceAtLeast(0f) },
            onEnd = {
                translationY = 0f
                notifySwipeDismissDragActive(false)
            }
        )
    }

    private fun commitModeSlideRelease(pointerId: Int, pageWidthPx: Float, isCancel: Boolean) {
        val result = modeSlideController.onRelease(pointerId, pageWidthPx, isCancel)
        val targetMode = DisplayMode.entries.getOrElse(result.targetModeIndex) { DisplayMode.FULL_COVER }
        if (!isCancel && result.modeChanged) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        setDisplayMode(
            mode = targetMode,
            animate = true,
            syncScrub = true,
            initialVelocity = if (isCancel) 0f else result.initialVelocityProgressPerSec
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildCenterStage() {
        val coverOutlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val maxR = minOf(view.width, view.height) * 0.5f
                val r = currentCoverCornerRadiusPx.coerceIn(0f, maxR)
                outline.setRoundRect(0, 0, view.width, view.height, r)
            }
        }
        stageFrame.apply {
            clipChildren = false
            clipToPadding = false
        }
        coverContainer.apply {
            background = null
            elevation = 0f
            setPadding(0, 0, 0, 0)
            clipChildren = false
            clipToPadding = false
        }
        coverCard.apply {
            background = null
            elevation = 0f
            setPadding(0, 0, 0, 0)
            clipChildren = false
            clipToPadding = false
            clipToOutline = false
        }
        coverPlaceholder.apply {
            background = null
            setImageResource(R.drawable.ic_default_album_cover)
            imageTintList = null
            scaleType = ImageView.ScaleType.CENTER_CROP
            setPadding(0, 0, 0, 0)
            outlineProvider = coverOutlineProvider
            clipToOutline = true
        }
        coverImage.apply {
            background = null
            scaleType = ImageView.ScaleType.CENTER_CROP
            outlineProvider = coverOutlineProvider
            clipToOutline = true
            visibility = View.GONE
        }
        coverCard.addView(coverPlaceholder, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        coverCard.addView(coverImage, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        coverCard.addView(discCenterOverlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        coverContainer.addView(coverAuraView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
        coverContainer.addView(coverCard, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
        coverContainer.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val avail = minOf(v.width, v.height)
            if (avail > 0) {
                if (coverCard.layoutParams.width != avail || coverCard.layoutParams.height != avail) {
                    coverCard.layoutParams = (coverCard.layoutParams as LayoutParams).apply {
                        width = avail
                        height = avail
                        gravity = Gravity.CENTER
                    }
                }
                val auraDim = CoverAuraMath.auraCanvasSizePx(avail.toFloat())
                if (coverAuraView.layoutParams.width != auraDim || coverAuraView.layoutParams.height != auraDim) {
                    coverAuraView.layoutParams = (coverAuraView.layoutParams as LayoutParams).apply {
                        width = auraDim
                        height = auraDim
                        gravity = Gravity.CENTER
                    }
                }
                coverAuraView.setCoverSizePx(avail.toFloat())
            }
        }

        vinylDiscView.apply {
            visibility = View.GONE
            onNext = { triggerTrackNavigation(1) }
            onPrevious = { triggerTrackNavigation(-1) }
            onSeekDeltaMs = { delta ->
                val eng = audioEngine
                if (eng != null) {
                    val target = (eng.getCurrentPositionMs() + delta).coerceIn(0L, eng.getDurationMs().coerceAtLeast(0L))
                    eng.seekTo(target)
                }
            }
        }

        lyricsAdapter = LyricsRecyclerAdapter(
            onLineTap = { line, pos ->
                if (zenModeActive) {
                    setZenMode(false)
                } else if (parsedLyrics.isSynced || line.timestampMs > 0L) {
                    audioEngine?.seekTo(line.timestampMs)
                    manualScrollController.onLineTapSeek()
                    resumeLyricsAutoScroll(scrollNow = false)
                    lyricsAdapter.setActiveIndex(pos, lyricsRecycler, autoScroll = true)
                    lyricsAdapter.updatePlaybackPosition(line.timestampMs)
                }
            },
            onSelectionChanged = { selected ->
                if (selected.isEmpty()) {
                    SpringAnimatorHelper.springDismiss(lyricQuoteBar, toTranslationY = dp(8).toFloat(), toScale = 0.96f)
                } else {
                    shareQuoteBtn.text = if (selected.size == 1) {
                        context.getString(R.string.share_quote_card_label)
                    } else {
                        context.getString(R.string.share_card_fmt, selected.size)
                    }
                    if (lyricQuoteBar.visibility != View.VISIBLE) {
                        SpringAnimatorHelper.springReveal(lyricQuoteBar, fromTranslationY = dp(10).toFloat(), fromScale = 0.96f)
                    }
                }
            }
        )

        val zenGestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (displayMode == DisplayMode.LYRICS_FOCUS && !lyricsAdapter.isSelectionActive()) {
                    setZenMode(!zenModeActive)
                    return true
                }
                return false
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (zenModeActive) {
                    setZenMode(false)
                    return true
                }
                return false
            }
        })

        val defaultFadePx = dp(48)
        lyricsRecycler.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = lyricsAdapter
            itemAnimator = null
            clipToPadding = false
            isVerticalFadingEdgeEnabled = false
            addOnLayoutChangeListener { rv, _, top, _, bottom, _, _, _, _ ->
                val h = bottom - top
                if (h > 0) {
                    applyLyricsViewportPadding(h)
                    lyricsAdapter.setViewportMargins(
                        topPx = (h * 0.14f).toInt(),
                        bottomPx = dp(64),
                        defaultFadeLengthPx = defaultFadePx
                    )
                    val recycler = rv as LyricsMaskRecyclerView
                    val maxRange = (recycler.computeVerticalScrollRange() - h).coerceAtLeast(0)
                    val (topAlpha, bottomAlpha) = LyricsMorphSpec.computeEdgeDissolutionAlphas(
                        scrollOffsetPx = recycler.computeVerticalScrollOffset(),
                        maxScrollRangePx = maxRange,
                        fadeZonePx = defaultFadePx.toFloat(),
                        hasLines = lyricsAdapter.itemCount > 0
                    )
                    recycler.setEdgeDissolutionStrengths(topAlpha, bottomAlpha)
                    lyricsAdapter.refreshVisibleBlurEffects(recycler)
                    if (pendingInitialLyricSnap && lyricsAdapter.getLines().isNotEmpty()) {
                        pendingInitialLyricSnap = false
                        rv.post {
                            lyricsAdapter.snapToInitialAnchor(recycler)
                        }
                    }
                }
            }
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    val maxRange = (recyclerView.computeVerticalScrollRange() - recyclerView.height).coerceAtLeast(0)
                    val (topAlpha, bottomAlpha) = LyricsMorphSpec.computeEdgeDissolutionAlphas(
                        scrollOffsetPx = recyclerView.computeVerticalScrollOffset(),
                        maxScrollRangePx = maxRange,
                        fadeZonePx = defaultFadePx.toFloat(),
                        hasLines = lyricsAdapter.itemCount > 0
                    )
                    (recyclerView as? LyricsMaskRecyclerView)?.setEdgeDissolutionStrengths(topAlpha, bottomAlpha)
                    lyricsAdapter.refreshVisibleBlurEffects(recyclerView)
                }

                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_DRAGGING && parsedLyrics.isSynced && parsedLyrics.lines.isNotEmpty()) {
                        lyricsAdapter.cancelScrollAnimation(recyclerView)
                        manualScrollController.onDragStarted()
                        mainHandler.removeCallbacks(autoResumeRunnable)
                        pauseLyricsAutoScroll()
                    } else if ((newState == RecyclerView.SCROLL_STATE_IDLE || newState == RecyclerView.SCROLL_STATE_SETTLING) && manualScrollPaused) {
                        manualScrollController.onDragReleased(SystemClock.elapsedRealtime())
                        scheduleAutoResume()
                    }
                }
            })
            setOnTouchListener { _, ev ->
                zenGestureDetector.onTouchEvent(ev)
                if ((ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) && manualScrollPaused) {
                    manualScrollController.onDragReleased(SystemClock.elapsedRealtime())
                    scheduleAutoResume()
                }
                false
            }
        }

        lyricsEmptyContainer.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(16), dp(20), dp(16))
            visibility = View.VISIBLE
            setOnTouchListener { _, ev ->
                zenGestureDetector.onTouchEvent(ev)
                true
            }
        }
        lyricsEmptyView.apply {
            text = context.getString(R.string.no_lyrics_available)
            setTextColor(0x99FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            gravity = Gravity.CENTER
        }
        lyricsFetchStatusView.apply {
            setTextColor(0xB3FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        val emptyActionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        searchOnlineBtn.apply {
            text = context.getString(R.string.lyrics_search_online)
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = searchOnlineGlass
            minimumHeight = dp(48)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(10), dp(18), dp(10))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            setOnClickListener {
                val t = audioEngine?.getCurrentTrack() ?: return@setOnClickListener
                onSearchOnlineLyrics?.invoke(t)
            }
        }
        tapToSyncEmptyBtn.apply {
            text = context.getString(R.string.lyrics_create_offline)
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = tapToSyncEmptyGlass
            minimumHeight = dp(48)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(10), dp(18), dp(10))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            setOnClickListener {
                val t = audioEngine?.getCurrentTrack() ?: return@setOnClickListener
                onOpenTapToSync?.invoke(t, plainLyricsFallback)
            }
        }
        emptyActionsRow.addView(
            searchOnlineBtn,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = dp(10) }
        )
        emptyActionsRow.addView(
            tapToSyncEmptyBtn,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(48))
        )
        lyricsEmptyContainer.addView(lyricsEmptyView)
        lyricsEmptyContainer.addView(lyricsFetchStatusView)
        lyricsEmptyContainer.addView(
            emptyActionsRow,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16)
            }
        )

        returnToActivePill.apply {
            text = context.getString(R.string.return_to_active_lyric)
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = returnPillGlass
            setPadding(dp(18), dp(10), dp(18), dp(10))
            elevation = 8f * density
            visibility = View.GONE
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            setOnClickListener { resumeLyricsAutoScroll(scrollNow = true) }
        }

        // Expandable Lyric Tuner Panel (2 neat rows: Offset+Source, Anchor+Ubah+Simpan)
        lyricTunerPanel.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = lyricTunerPanelGlass
            setPadding(dp(10), dp(8), dp(10), dp(8))
            elevation = 10f * density
            visibility = View.GONE
        }

        lyricSourceBadgeTv.apply {
            setTextColor(0xB8FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(dp(6), 0, dp(2), 0)
            visibility = View.GONE
        }

        offsetRow.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        configureCompactPillBtn(offsetMinusBtn, "-0.1s") { adjustLyricOffset(-100L) }
        offsetValueTv.apply {
            setTextColor(0xE6FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            fontFeatureSettings = "tnum"
            maxLines = 1
            setPadding(dp(6), 0, dp(6), 0)
        }
        configureCompactPillBtn(offsetPlusBtn, "+0.1s") { adjustLyricOffset(100L) }
        offsetRow.addView(offsetMinusBtn)
        offsetRow.addView(offsetValueTv)
        offsetRow.addView(offsetPlusBtn)
        offsetRow.addView(lyricSourceBadgeTv, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        anchorRow.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        configureAnchorPillBtn(anchorTopBtn, anchorTopBg, "28%") {
            setLyricHighlightFraction(PlaybackStateStore.LYRIC_ANCHOR_TOP)
            onLyricHighlightChanged?.invoke(lyricHighlightFraction)
        }
        configureAnchorPillBtn(anchorOptimalBtn, anchorOptimalBg, "36%") {
            setLyricHighlightFraction(PlaybackStateStore.LYRIC_ANCHOR_OPTIMAL)
            onLyricHighlightChanged?.invoke(lyricHighlightFraction)
        }
        configureAnchorPillBtn(anchorCenterBtn, anchorCenterBg, "48%") {
            setLyricHighlightFraction(PlaybackStateStore.LYRIC_ANCHOR_CENTER)
            onLyricHighlightChanged?.invoke(lyricHighlightFraction)
        }
        configureAnchorPillBtn(tunerEditBtn, tunerEditBg, "Ubah") {
            val t = audioEngine?.getCurrentTrack() ?: return@configureAnchorPillBtn
            val options = arrayOf(
                context.getString(R.string.lyrics_replace_online),
                context.getString(R.string.lyrics_resync_offline)
            )
            android.app.AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
                .setItems(options) { _, which ->
                    lyricTunerState.collapse()
                    updateLyricTunerVisibility(animate = true)
                    if (which == 0) {
                        onSearchOnlineLyrics?.invoke(t)
                    } else {
                        val currentText = parsedLyrics.lines.joinToString("\n") { it.text }
                        onOpenTapToSync?.invoke(t, currentText.ifBlank { plainLyricsFallback })
                    }
                }
                .show()
        }
        offsetSaveBtn.apply {
            text = context.getString(R.string.lyric_offset_save)
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = offsetSaveBg
            minimumHeight = dp(44)
            minWidth = dp(68)
            maxLines = 1
            ellipsize = null
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            setOnClickListener {
                val t = audioEngine?.getCurrentTrack()
                if (t != null) {
                    onSaveLyricOffset?.invoke(t, userLyricOffsetMs)
                    onSaveLyricSettings?.invoke(t, userLyricOffsetMs, lyricHighlightFraction)
                }
                onLyricHighlightChanged?.invoke(lyricHighlightFraction)
                lyricTunerState.onSavePressed()
                updateLyricTunerVisibility(animate = true)
            }
        }
        val anchorSpacing = dp(5)
        anchorRow.addView(anchorTopBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = anchorSpacing })
        anchorRow.addView(anchorOptimalBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = anchorSpacing })
        anchorRow.addView(anchorCenterBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = anchorSpacing })
        anchorRow.addView(tunerEditBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = anchorSpacing })
        anchorRow.addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))
        anchorRow.addView(offsetSaveBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        lyricTunerPanel.addView(offsetRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        lyricTunerPanel.addView(
            anchorRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        )

        // Lyric Quote Share Bar
        lyricQuoteBar.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = lyricQuoteGlass
            setPadding(dp(10), dp(4), dp(10), dp(4))
            visibility = View.GONE
        }
        configureCompactPillBtn(shareQuoteBtn, context.getString(R.string.share_quote_card_label)) {
            val t = audioEngine?.getCurrentTrack() ?: return@configureCompactPillBtn
            val selected = lyricsAdapter.getSelectedLines()
            if (selected.isNotEmpty()) {
                onShareLyricQuote?.invoke(t, selected)
                lyricsAdapter.clearSelection()
            }
        }
        configureCompactPillBtn(cancelQuoteBtn, context.getString(R.string.cancel_label)) {
            lyricsAdapter.clearSelection()
        }
        lyricQuoteBar.addView(shareQuoteBtn)
        lyricQuoteBar.addView(cancelQuoteBtn)

        bottomLyricOverlay.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        bottomLyricOverlay.addView(
            returnToActivePill,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) }
        )
        bottomLyricOverlay.addView(
            lyricQuoteBar,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) }
        )
        bottomLyricOverlay.addView(
            lyricTunerPanel,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )

        lyricsContainer.addView(lyricsRecycler, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        lyricsContainer.addView(lyricsEmptyContainer, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        lyricsContainer.addView(
            bottomLyricOverlay,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
                bottomMargin = dp(6)
            }
        )

        stageFrame.addView(vinylDiscView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        stageFrame.addView(lyricsContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        stageFrame.addView(coverContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun configureCompactPillBtn(tv: TextView, label: String, onClick: () -> Unit) {
        tv.apply {
            text = label
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            minimumWidth = dp(44)
            minimumHeight = dp(44)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            setOnClickListener { onClick() }
        }
    }

    private fun configureAnchorPillBtn(
        tv: TextView,
        bg: GradientDrawable,
        label: String,
        onClick: () -> Unit
    ) {
        tv.apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            background = bg
            minimumWidth = dp(44)
            minimumHeight = dp(44)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(10), dp(4))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            setOnClickListener { onClick() }
        }
    }

    private fun updateHighlightAnchorButtons() {
        val activeTint = (0x59 shl 24) or (palette.accentGlow and 0x00FFFFFF)
        val inactiveTint = 0x1EFFFFFF
        fun styleAnchor(tv: TextView, bg: GradientDrawable, active: Boolean) {
            bg.setColor(if (active) activeTint else inactiveTint)
            tv.setTextColor(if (active) 0xFFFFFFFF.toInt() else 0xB3FFFFFF.toInt())
        }
        styleAnchor(anchorTopBtn, anchorTopBg, abs(lyricHighlightFraction - PlaybackStateStore.LYRIC_ANCHOR_TOP) < 0.03f)
        styleAnchor(anchorOptimalBtn, anchorOptimalBg, abs(lyricHighlightFraction - PlaybackStateStore.LYRIC_ANCHOR_OPTIMAL) < 0.03f)
        styleAnchor(anchorCenterBtn, anchorCenterBg, abs(lyricHighlightFraction - PlaybackStateStore.LYRIC_ANCHOR_CENTER) < 0.03f)
    }

    private fun updateLyricTunerVisibility(animate: Boolean) {
        val hasLines = parsedLyrics.lines.isNotEmpty()
        if (!hasLines || zenModeActive) {
            if (animate) {
                SpringAnimatorHelper.springDismiss(lyricTunerPanel, toTranslationY = dp(10).toFloat(), toScale = 0.94f)
            } else {
                SpringAnimatorHelper.cancelSpring(lyricTunerPanel)
                lyricTunerPanel.visibility = View.GONE
            }
            return
        }

        val syncVisibility = if (parsedLyrics.isSynced) View.VISIBLE else View.GONE
        offsetMinusBtn.visibility = syncVisibility
        offsetValueTv.visibility = syncVisibility
        offsetPlusBtn.visibility = syncVisibility
        offsetRow.visibility = if (parsedLyrics.isSynced || lyricSourceBadgeTv.visibility == View.VISIBLE) View.VISIBLE else View.GONE
        anchorTopBtn.visibility = syncVisibility
        anchorOptimalBtn.visibility = syncVisibility
        anchorCenterBtn.visibility = syncVisibility
        anchorRow.visibility = View.VISIBLE

        if (lyricTunerState.isExpanded) {
            if (animate) {
                SpringAnimatorHelper.springReveal(
                    lyricTunerPanel,
                    fromTranslationY = dp(10).toFloat(),
                    fromScale = 0.94f
                )
            } else {
                lyricTunerPanel.visibility = View.VISIBLE
                lyricTunerPanel.alpha = 1f
                lyricTunerPanel.scaleX = 1f
                lyricTunerPanel.scaleY = 1f
                lyricTunerPanel.translationY = 0f
            }
        } else {
            if (animate) {
                SpringAnimatorHelper.springDismiss(
                    lyricTunerPanel,
                    toTranslationY = dp(10).toFloat(),
                    toScale = 0.94f
                )
            } else {
                lyricTunerPanel.visibility = View.GONE
                lyricTunerPanel.alpha = 1f
                lyricTunerPanel.scaleX = 1f
                lyricTunerPanel.scaleY = 1f
                lyricTunerPanel.translationY = 0f
            }
        }
    }

    private fun adjustLyricOffset(deltaMs: Long) {
        userLyricOffsetMs = (userLyricOffsetMs + deltaMs).coerceIn(-30_000L, 30_000L)
        updateLyricOffsetDisplay()
        val track = audioEngine?.getCurrentTrack()
        if (track != null) {
            onLiveLyricOffsetChanged?.invoke(track, userLyricOffsetMs)
        }
        val pos = audioEngine?.getCurrentPositionMs() ?: 0L
        updateActiveLyricForPosition(pos, forceScroll = true)
    }

    private fun updateLyricOffsetDisplay() {
        val sec = userLyricOffsetMs / 1000.0
        val sign = if (userLyricOffsetMs > 0L) "+" else ""
        val userLabel = String.format(java.util.Locale.US, "%s%.1fs", sign, sec)
        offsetValueTv.text = if (btLyricOffsetMs != 0L) "$userLabel (BT ${btLyricOffsetMs}ms)" else userLabel
    }

    private fun setZenMode(enabled: Boolean) {
        zenModeActive = enabled
        utilityTrigger.isEnabled = !enabled
        if (enabled) {
            SpringAnimatorHelper.springDismiss(utilityTriggerPill, toTranslationY = -dp(8).toFloat(), toScale = 0.92f)
            SpringAnimatorHelper.springDismiss(bottomControlDock, toTranslationY = dp(18).toFloat(), toScale = 0.98f)
        } else {
            SpringAnimatorHelper.springReveal(utilityTriggerPill, fromTranslationY = -dp(8).toFloat(), fromScale = 0.92f)
            SpringAnimatorHelper.springReveal(bottomControlDock, fromTranslationY = dp(18).toFloat(), fromScale = 0.98f)
        }
        updateLyricTunerVisibility(animate = true)
    }

    private fun buildBottomControlDock() {
        bottomControlDock.orientation = LinearLayout.VERTICAL
        bottomControlDock.clipChildren = false
        bottomControlDock.clipToPadding = false
        bottomControlDock.setPadding(0, dp(4), 0, 0)

        // Dock 1: Track Title & Artist (zero opaque/glass box) + Favorit & Antrean (>= 48dp touch targets)
        dockTrackRow.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = null
        }
        metadataBlock.apply {
            orientation = LinearLayout.VERTICAL
            background = null
            elevation = 0f
            setPadding(0, dp(2), dp(8), dp(2))
        }
        trackTitleView.apply {
            background = null
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MetadataGlassSpec.TITLE_SIZE_SP)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        trackArtistView.apply {
            background = null
            setTextColor(MetadataGlassSpec.ARTIST_TEXT_COLOR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MetadataGlassSpec.ARTIST_SIZE_SP)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        metadataBlock.addView(trackTitleView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        metadataBlock.addView(
            trackArtistView,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            }
        )

        favoriteButton.apply {
            setImageResource(R.drawable.ic_favorite_border)
            background = null
            imageTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            contentDescription = context.getString(R.string.cd_favorite)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(12), dp(12), dp(12), dp(12))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            setOnClickListener { toggleCurrentFavorite() }
        }
        queueButton.apply {
            setImageResource(R.drawable.ic_queue)
            background = null
            imageTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            contentDescription = context.getString(R.string.cd_queue)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(12), dp(12), dp(12), dp(12))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            setOnClickListener { showQueueOverlay() }
        }

        dockTrackRow.addView(metadataBlock, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        })
        dockTrackRow.addView(queueButton, LinearLayout.LayoutParams(dp(48), dp(48)).apply {
            marginEnd = dp(2)
        })
        dockTrackRow.addView(favoriteButton, LinearLayout.LayoutParams(dp(48), dp(48)).apply {
            marginEnd = dp(2)
        })
        dockUtilitySpacer.visibility = View.INVISIBLE
        dockTrackRow.addView(dockUtilitySpacer, LinearLayout.LayoutParams(dp(48), dp(48)))
        bottomControlDock.addView(
            dockTrackRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        )

        // Dock 2: WaveformPillSeekBarView (inside collapsibleDockControls for 1:1 fullscreen lyrics pull-down)
        collapsibleDockControls.apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        seekWaveformView.setOnSeekListener { posMs ->
            audioEngine?.seekTo(posMs)
        }
        collapsibleDockControls.addView(
            seekWaveformView,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        )

        // Dock 3: Main Transport Controls (>= 48dp touch targets) with detached sliding Play glass loupe
        transportHost.apply {
            clipChildren = false
            clipToPadding = false
        }
        playLoupeView.apply {
            background = playPauseGlass
        }
        transportHost.addView(playLoupeView, LayoutParams(dp(64), dp(64), Gravity.CENTER))

        val controlsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            clipChildren = false
            clipToPadding = false
        }
        shuffleButton.apply {
            setImageResource(R.drawable.ic_shuffle)
            background = null
            contentDescription = context.getString(R.string.cd_shuffle)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            setOnClickListener {
                val eng = audioEngine ?: return@setOnClickListener
                eng.setShuffle(!eng.isShuffleEnabled())
                updateShuffleAndRepeatState()
            }
        }
        prevButton.apply {
            setImageResource(R.drawable.ic_prev)
            background = null
            imageTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            contentDescription = context.getString(R.string.cd_previous)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            setOnClickListener { triggerTrackNavigation(-1) }
        }
        playPauseGlass.setTintProfile(baseFraction = 0.25f, accentFraction = 0.85f, preferAccentGlow = true)
        playPauseButton.apply {
            setImageResource(R.drawable.ic_play)
            background = null
            foreground = null
            imageTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            contentDescription = context.getString(R.string.cd_play_pause)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(18), dp(18), dp(18), dp(18))
            setOnClickListener { audioEngine?.togglePlayPause() }
            setOnTouchListener { v, event ->
                val nowMs = SystemClock.elapsedRealtime()
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        playDragDownRawX = event.rawX
                        playDragDownRawY = event.rawY
                        lastPlayDragRawX = event.rawX
                        lastPlayDragTimeMs = nowMs
                        isPlayDragging = false
                        playLoupeController.onTouchDown()
                        SpringAnimatorHelper.cancelSpring(playLoupeView, CHANNEL_PLAY_DRAG)
                        val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context)
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        animatePlayLoupeDeform(
                            targetScaleX = if (reduced) 1f else LiquidGlassPressAnimator.COMPACT_PRESS_SCALE_X,
                            targetScaleY = if (reduced) 1f else LiquidGlassPressAnimator.COMPACT_PRESS_SCALE_Y,
                            bouncy = false,
                            pressPhase = true
                        )
                        playPauseGlass.setMotionState(0f, touchActive = true)
                        playPauseGlass.setPressState(1f, event.x, event.y)
                        playPauseGlass.setFingertipIllumination(event.x, event.y, 1f)
                        SpringAnimatorHelper.broadcastNeighborLightBleed(playLoupeView, event.x, event.y, active = true)
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - playDragDownRawX
                        val dy = event.rawY - playDragDownRawY
                        val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context)
                        playPauseGlass.setPressTouchPosition(event.x, event.y)
                        playPauseGlass.setFingertipIllumination(event.x, event.y, 1f)
                        SpringAnimatorHelper.broadcastNeighborLightBleed(playLoupeView, event.x, event.y, active = true)
                        if (!isPlayDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                            if (abs(dx) >= abs(dy)) {
                                isPlayDragging = true
                                val lift = if (reduced) 1f else SpringAnimatorHelper.GelPhysicsMath.ACTIVE_LIFT_SCALE
                                animatePlayLoupeDeform(lift, lift, bouncy = false, pressPhase = false)
                            } else {
                                v.parent?.requestDisallowInterceptTouchEvent(false)
                            }
                        }
                        if (isPlayDragging) {
                            val dtSec = ((nowMs - lastPlayDragTimeMs).coerceAtLeast(1L)) / 1000f
                            val vx = (event.rawX - lastPlayDragRawX) / dtSec
                            lastPlayDragRawX = event.rawX
                            lastPlayDragTimeMs = nowMs

                            val buttonDistance = if (dx >= 0f) {
                                ((nextButton.left + nextButton.right) * 0.5f - (v.left + v.right) * 0.5f)
                            } else {
                                ((v.left + v.right) * 0.5f - (prevButton.left + prevButton.right) * 0.5f)
                            }.coerceAtLeast(playDragMaxOffsetPx)

                            val update = playLoupeController.onDragMove(
                                rawDxPx = dx,
                                thresholdPx = playDragThresholdPx,
                                maxOffsetPx = buttonDistance,
                                nowMs = nowMs
                            )
                            // Keep Play icon locked at 0f; slide only the glass loupe
                            v.translationX = playLoupeController.iconTranslationX
                            playLoupeView.translationX = update.loupeOffsetX
                            playPauseGlass.setMotionState(vx, touchActive = true)
                            val stretch = SpringAnimatorHelper.GelPhysicsMath.computeConstantVolumeStretch(vx, reduced)
                            val squash = SpringAnimatorHelper.GelPhysicsMath.computeConstantVolumeSquash(stretch)
                            playPauseGlass.setGelDeformation(stretch, squash)
                            updateTransportTargetHighlight(update.direction)

                            if (update.thresholdCrossed) {
                                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        val isCancel = event.actionMasked == MotionEvent.ACTION_CANCEL
                        val wasDrag = isPlayDragging
                        isPlayDragging = false
                        updateTransportTargetHighlight(0)
                        playPauseGlass.setMotionState(0f, touchActive = false)
                        playPauseGlass.setPressState(0f, event.x, event.y)
                        playPauseGlass.setGelDeformation(1f, 1f)
                        playPauseGlass.setFingertipIllumination(event.x, event.y, 0f)
                        SpringAnimatorHelper.broadcastNeighborLightBleed(playLoupeView, event.x, event.y, active = false)
                        animatePlayLoupeDeform(1f, 1f, bouncy = wasDrag && !isCancel, pressPhase = false)

                        val triggerDir = playLoupeController.onTouchUp(wasDrag, isCancel)
                        v.translationX = playLoupeController.iconTranslationX

                        if (wasDrag) {
                            val releaseProfile = if (SpringAnimatorHelper.isReducedMotionEnabled(context)) {
                                SpringAnimatorHelper.SPRING_REDUCED_MOTION
                            } else {
                                SpringAnimatorHelper.SPRING_BOUNCY
                            }
                            SpringAnimatorHelper.animateSpring(
                                key = playLoupeView,
                                start = playLoupeView.translationX,
                                target = 0f,
                                stiffness = releaseProfile.stiffness,
                                dampingRatio = releaseProfile.dampingRatio,
                                valueThreshold = 0.25f,
                                channel = CHANNEL_PLAY_DRAG,
                                onUpdate = { tx -> playLoupeView.translationX = tx }
                            )
                            if (triggerDir != 0) {
                                triggerTrackNavigation(triggerDir)
                            }
                        } else if (!isCancel) {
                            v.performClick()
                        }
                        true
                    }
                    else -> false
                }
            }
        }
        nextButton.apply {
            setImageResource(R.drawable.ic_next)
            background = null
            imageTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            contentDescription = context.getString(R.string.cd_next)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            setOnClickListener { triggerTrackNavigation(1) }
        }
        repeatButton.apply {
            setImageResource(R.drawable.ic_repeat)
            background = null
            contentDescription = context.getString(R.string.cd_repeat)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            setOnClickListener {
                audioEngine?.cycleRepeatMode()
                updateShuffleAndRepeatState()
            }
        }

        controlsRow.addView(shuffleButton, LinearLayout.LayoutParams(0, dp(52), 1f))
        controlsRow.addView(prevButton, LinearLayout.LayoutParams(0, dp(52), 1f))
        controlsRow.addView(playPauseButton, LinearLayout.LayoutParams(dp(64), dp(64)).apply {
            marginStart = dp(10)
            marginEnd = dp(10)
        })
        controlsRow.addView(nextButton, LinearLayout.LayoutParams(0, dp(52), 1f))
        controlsRow.addView(repeatButton, LinearLayout.LayoutParams(0, dp(52), 1f))

        transportHost.addView(controlsRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        collapsibleDockControls.addView(
            transportHost,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        )

        // Dock 4: Full-Width Interactive 3-Mode Glass Scrub Pill (Sampul / Disk / Lirik)
        val modes = listOf(
            Triple(DisplayMode.FULL_COVER, R.string.mode_cover_short, R.drawable.ic_music_note),
            Triple(DisplayMode.VINYL_DISC, R.string.mode_disc_short, R.drawable.ic_disc),
            Triple(DisplayMode.LYRICS_FOCUS, R.string.mode_lyrics_short, R.drawable.ic_lyrics)
        )
        modeSlotViews.clear()
        accentModeSlotViews.clear()
        for ((mode, labelRes, iconRes) in modes) {
            val label = context.getString(labelRes)
            modeSlotViews.add(ModeSlotView(context, mode, label, iconRes, interactive = false))
            accentModeSlotViews.add(ModeSlotView(context, mode, label, iconRes, interactive = false))
        }
        modeScrubPill.foreground = null
        modeScrubPill.setNeutralLensMode(true)
        modeScrubPill.setSlotPairs(modeSlotViews, accentModeSlotViews)
        modeScrubPill.onContinuousProgressChanged = { p ->
            SpringAnimatorHelper.cancelSpring(this, CHANNEL_MODE_MORPH)
            applyModeProgress(p)
        }
        modeScrubPill.onSlotPreviewChanged = null
        modeScrubPill.onSlotSelected = { idx ->
            val mode = modeSlotViews.getOrNull(idx)?.mode
            if (mode != null) {
                setDisplayMode(mode, animate = true, syncScrub = false)
            }
            for (slot in modeSlotViews) {
                slot.setSelectedState(false, palette)
            }
            for (slot in accentModeSlotViews) {
                slot.setSelectedState(true, palette)
            }
        }

        bottomModeRow.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        bottomModeRow.addView(
            modeScrubPill,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(48))
        )
        collapsibleDockControls.addView(
            bottomModeRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )
        bottomControlDock.addView(
            collapsibleDockControls,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )
    }

    private fun updateAbAndTempoUi() {
        updateSecondaryPillStates()
        refreshUtilityPopoverLiveState()
    }

    private fun buildModalOverlay() {
        modalBackdrop.apply {
            setBackgroundColor(0x9905070B.toInt())
            visibility = View.GONE
            isClickable = true
            setOnClickListener { closeModal() }
        }

        modalCard.apply {
            orientation = LinearLayout.VERTICAL
            background = modalCardGlass
            setPadding(dp(20), dp(12), dp(20), dp(16))
            elevation = 20f * density
            isClickable = true
        }
        val modalGrabber = View(context).apply {
            background = GradientDrawable().apply {
                setColor(0x55FFFFFF)
                cornerRadius = 2f * density
            }
        }

        modalTitleView.apply {
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        }
        modalBody.orientation = LinearLayout.VERTICAL
        modalActionsRow.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }

        modalCard.addView(modalGrabber, LinearLayout.LayoutParams(dp(36), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(12)
        })
        modalCard.addView(modalTitleView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        SpringAnimatorHelper.attachSwipeToDismiss(modalGrabber, modalCard) { closeModal() }
        SpringAnimatorHelper.attachSwipeToDismiss(modalTitleView, modalCard) { closeModal() }
        modalCard.addView(
            modalBody,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(14)
                bottomMargin = dp(14)
            }
        )
        modalCard.addView(modalActionsRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        modalBackdrop.addView(
            modalCard,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
                marginStart = dp(16)
                marginEnd = dp(16)
                bottomMargin = dp(24)
            }
        )
        addView(modalBackdrop, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (coverCard.width > 0) {
            applyModeProgress(modeProgress)
        }
    }

    private fun offsetInContentColumn(view: View, out: IntArray) {
        var x = 0
        var y = 0
        var cur: View? = view
        while (cur != null && cur !== contentColumn) {
            x += cur.left
            y += cur.top
            cur = cur.parent as? View
        }
        out[0] = x
        out[1] = y
    }

    private fun applyModeProgress(progress: Float) {
        val p = progress.coerceIn(0f, 2f)
        modeProgress = p

        val coverW = coverCard.width
        val coverSizeDp = if (coverW > 0) coverW / density else 260f
        var coverToMiniDx = 0f
        var coverToMiniDy = 0f
        var metaToMiniDx = 0f
        var metaToMiniDy = 0f

        if (coverW > 0 && dockTrackRow.width > 0 && metadataBlock.width > 0) {
            offsetInContentColumn(dockTrackRow, anchorPosUtility)
            offsetInContentColumn(stageFrame, anchorPosStage)
            val topHeaderBottomY = (contentColumn.paddingTop + dp(8)).toFloat()
            val stageTopY = anchorPosStage[1].toFloat()
            val headerGeom = LyricsHeaderLayoutMath.computeGeometry(
                topHeaderBottomPx = topHeaderBottomY,
                stageFrameTopPx = stageTopY,
                density = density
            )
            val desiredLyricsTopMargin = headerGeom.lyricsContainerTopOffsetPx.roundToInt()
            if (desiredLyricsTopMargin != lastAppliedLyricsTopOffsetPx) {
                lastAppliedLyricsTopOffsetPx = desiredLyricsTopMargin
                val lp = lyricsContainer.layoutParams as? LayoutParams
                if (lp != null && lp.topMargin != desiredLyricsTopMargin) {
                    lp.topMargin = desiredLyricsTopMargin
                    lyricsContainer.layoutParams = lp
                }
            }

            val miniLeftX = (anchorPosUtility[0] - bottomControlDock.translationX).toFloat()
            lastMiniCoverLeftXInContent = miniLeftX
            lastMiniCoverTopYInContent = headerGeom.lyricsHeaderTopY
            val miniCenterX = miniLeftX + dp(22).toFloat()
            val miniCenterY = headerGeom.miniCoverCenterY

            offsetInContentColumn(coverCard, anchorPosA)
            val coverRestCx = anchorPosA[0] + coverCard.width * 0.5f
            val coverRestCy = anchorPosA[1] + coverCard.height * 0.5f
            coverToMiniDx = miniCenterX - coverRestCx
            coverToMiniDy = miniCenterY - coverRestCy

            metadataBlock.pivotX = 0f
            metadataBlock.pivotY = metadataBlock.height * 0.5f
            offsetInContentColumn(metadataBlock, anchorPosB)
            val miniMetaX = miniLeftX + (LyricsHeaderLayoutMath.MINI_COVER_SIZE_DP + LyricsHeaderLayoutMath.MINI_COVER_META_GAP_DP) * density
            val miniMetaCy = miniCenterY
            val metaRestX = anchorPosB[0].toFloat()
            val metaRestCy = anchorPosB[1] + metadataBlock.height * 0.5f
            metaToMiniDx = miniMetaX - metaRestX
            metaToMiniDy = miniMetaCy - metaRestCy
        }

        val state = ContinuousModeMorphMath.evaluate(
            modeProgress = p,
            coverSizeDp = coverSizeDp,
            coverToMiniDx = coverToMiniDx,
            coverToMiniDy = coverToMiniDy,
            metaToMiniDx = metaToMiniDx,
            metaToMiniDy = metaToMiniDy
        )

        val showCover = state.coverContentAlpha > 0.01f
        val showAura = state.coverAuraAlpha > 0.01f
        coverContainer.visibility = if (showCover || showAura) View.VISIBLE else View.INVISIBLE
        coverContainer.alpha = 1f
        coverCard.visibility = if (showCover) View.VISIBLE else View.INVISIBLE
        coverCard.alpha = state.coverContentAlpha
        coverCard.scaleX = state.coverScale
        coverCard.scaleY = state.coverScale
        coverCard.translationX = state.coverTx
        coverCard.translationY = state.coverTy

        val visualRadiusPx = state.coverCornerRadiusDp * density
        val nextOutlineRadiusPx = visualRadiusPx / state.coverScale.coerceAtLeast(0.15f)
        if (abs(nextOutlineRadiusPx - currentCoverCornerRadiusPx) >= 0.4f) {
            currentCoverCornerRadiusPx = nextOutlineRadiusPx
            coverImage.invalidateOutline()
            coverPlaceholder.invalidateOutline()
        }

        discCenterOverlay.setOverlayAlpha(state.discHoleAlpha * state.coverContentAlpha)
        coverAuraView.visibility = if (showAura) View.VISIBLE else View.INVISIBLE
        coverAuraView.alpha = state.coverAuraAlpha

        val showVinyl = state.vinylLayerAlpha > 0.01f || (p in 0.35f..1.65f)
        if (showVinyl) {
            if (vinylDiscView.visibility != View.VISIBLE) {
                vinylDiscView.visibility = View.VISIBLE
            }
            vinylDiscView.alpha = state.vinylLayerAlpha
            val vinylScale = 0.94f + 0.06f * state.vinylLayerAlpha
            vinylDiscView.scaleX = vinylScale
            vinylDiscView.scaleY = vinylScale
        } else if (vinylDiscView.visibility != View.GONE) {
            vinylDiscView.visibility = View.GONE
            vinylDiscView.alpha = 0f
        }
        vinylDiscView.setModeActive(playerVisible && showVinyl)

        metadataBlock.translationX = state.metadataTx
        metadataBlock.translationY = state.metadataTy
        metadataBlock.scaleX = state.metadataScale
        metadataBlock.scaleY = state.metadataScale

        val showFavQueue = state.favQueueAlpha > 0.01f
        favoriteButton.visibility = if (showFavQueue) View.VISIBLE else View.INVISIBLE
        favoriteButton.alpha = state.favQueueAlpha
        favoriteButton.isEnabled = state.favQueueAlpha > 0.5f
        queueButton.visibility = if (showFavQueue) View.VISIBLE else View.INVISIBLE
        queueButton.alpha = state.favQueueAlpha
        queueButton.isEnabled = state.favQueueAlpha > 0.5f
        if (dockUtilitySpacer.width > 0 && utilityTrigger.width > 0) {
            offsetInContentColumn(dockUtilitySpacer, anchorPosUtility)
            val dockSpacerX = anchorPosUtility[0].toFloat() - bottomControlDock.translationX
            val dockSpacerY = anchorPosUtility[1].toFloat() - bottomControlDock.translationY
            utilityTrigger.translationX = dockSpacerX - utilityTrigger.left.toFloat()
            utilityTrigger.translationY = (dockSpacerY - utilityTrigger.top.toFloat()) + metadataBlock.translationY
        }

        val showLyrics = state.lyricsAlpha > 0.01f
        lyricsContainer.visibility = if (showLyrics) View.VISIBLE else View.GONE
        lyricsContainer.alpha = state.lyricsAlpha
        lyricsContainer.scaleX = state.lyricsScale
        lyricsContainer.scaleY = state.lyricsScale

        val grabberAlpha = ((p - 1.35f) / 0.65f).coerceIn(0f, 1f)
        if (grabberAlpha > 0.01f && !zenModeActive) {
            if (lyricsGrabberView.visibility != View.VISIBLE) {
                lyricsGrabberView.visibility = View.VISIBLE
            }
            lyricsGrabberView.alpha = grabberAlpha
        } else if (lyricsGrabberView.visibility != View.GONE) {
            lyricsGrabberView.visibility = View.GONE
            lyricsGrabberView.alpha = 0f
        }

        if (!modeScrubPill.isActivelyScrubbing()) {
            modeScrubPill.setVisualProgress(p)
        }
    }

    private fun setDisplayMode(
        mode: DisplayMode,
        animate: Boolean,
        syncScrub: Boolean = true,
        initialVelocity: Float = 0f
    ) {
        displayMode = mode
        if (syncScrub) {
            modeScrubPill.setSelectedIndex(mode.ordinal, animate = animate)
        }
        if (mode != DisplayMode.LYRICS_FOCUS) {
            if (zenModeActive) setZenMode(false)
            if (lyricsGrabberController.isFullscreen || lyricsFullscreenProgress > 0.001f) {
                setLyricsFullscreenState(fullscreen = false, animate = animate)
            }
        }

        val targetProgress = mode.ordinal.toFloat()
        SpringAnimatorHelper.cancelSpring(this, CHANNEL_MODE_MORPH)
        val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context)
        if (!animate || !hostActive || reduced) {
            applyModeProgress(targetProgress)
        } else {
            val smooth = SpringAnimatorHelper.SPRING_SMOOTH
            SpringAnimatorHelper.animateSpring(
                key = this,
                start = modeProgress,
                target = targetProgress,
                stiffness = smooth.stiffness,
                dampingRatio = smooth.dampingRatio,
                valueThreshold = 0.002f,
                channel = CHANNEL_MODE_MORPH,
                initialVelocity = initialVelocity,
                onUpdate = { p -> applyModeProgress(p) },
                onEnd = { applyModeProgress(targetProgress) }
            )
        }

        if (::lyricsAdapter.isInitialized) {
            lyricsAdapter.setLyricsModeActive(mode == DisplayMode.LYRICS_FOCUS)
        }
        if (mode == DisplayMode.LYRICS_FOCUS) {
            lyricTunerState.onEnterLyricsMode()
            updateLyricTunerVisibility(animate = false)
            applyLyricsFullscreenProgress(lyricsFullscreenProgress)
            if (!manualScrollPaused && lyricsAdapter.getLines().isNotEmpty()) {
                lyricsRecycler.post {
                    applyLyricsViewportPadding(lyricsRecycler.height)
                    val active = lyricsAdapter.getActiveIndex()
                    if (active >= 0) {
                        lyricsAdapter.scrollToActiveLine(lyricsRecycler, active, animated = false)
                    } else {
                        lyricsAdapter.snapToInitialAnchor(lyricsRecycler)
                    }
                }
            }
        }
        syncAnimationLifecycleGates()
        onVisualizerDemandChanged?.invoke(isVisualizerDemanded())
        updateSecondaryPillStates()
    }

    private fun resolveGrabberTravelPx(): Float {
        val h = collapsibleDockControls.height.toFloat()
        return if (h > 0f) h else dp(180).toFloat()
    }

    private fun applyLyricsFullscreenProgress(progress: Float) {
        val p = progress.coerceIn(0f, 1f)
        lyricsFullscreenProgress = p
        lyricsGrabberController.setProgressDirect(p)
        val travelPx = resolveGrabberTravelPx()
        val dockSlideDownPx = (travelPx + bottomInsetPx + dp(20)) * p
        collapsibleDockControls.translationY = dockSlideDownPx
        collapsibleDockControls.alpha = (1f - p * 1.15f).coerceIn(0f, 1f)
        collapsibleDockControls.visibility = if (p >= 0.995f) View.INVISIBLE else View.VISIBLE

        lyricsGrabberView.translationY = -travelPx * (1f - p)

        val grabberH = (lyricsGrabberView.height.takeIf { it > 0 } ?: dp(44)).toFloat()
        val dockGapPx = dp(10).toFloat()
        val bottomClip = ((travelPx * (1f - p)) + grabberH - dockGapPx).coerceAtLeast(0f)
        lyricsRecycler.setBottomClipOffsetPx(bottomClip)
        bottomLyricOverlay.translationY = -bottomClip
    }

    private fun setLyricsFullscreenState(
        fullscreen: Boolean,
        animate: Boolean = true,
        initialVelocity: Float = 0f
    ) {
        lyricsGrabberController.setFullscreen(fullscreen)
        val target = if (fullscreen) 1f else 0f
        SpringAnimatorHelper.cancelSpring(this, CHANNEL_LYRICS_FULLSCREEN)
        val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context)
        if (!animate || !hostActive || reduced) {
            applyLyricsFullscreenProgress(target)
        } else {
            val snappy = SpringAnimatorHelper.SPRING_SNAPPY
            SpringAnimatorHelper.animateSpring(
                key = this,
                start = lyricsFullscreenProgress,
                target = target,
                stiffness = snappy.stiffness,
                dampingRatio = snappy.dampingRatio,
                valueThreshold = 0.002f,
                channel = CHANNEL_LYRICS_FULLSCREEN,
                initialVelocity = initialVelocity,
                onUpdate = { p -> applyLyricsFullscreenProgress(p) },
                onEnd = { applyLyricsFullscreenProgress(target) }
            )
        }
    }

    private fun toggleCurrentFavorite() {
        val track = audioEngine?.getCurrentTrack() ?: return
        val key = track.path.ifBlank { "id:${track.id}" }
        if (favoritePaths.contains(key)) {
            favoritePaths.remove(key)
        } else {
            favoritePaths.add(key)
        }
        prefs.edit().putStringSet(KEY_FAVORITES, HashSet(favoritePaths)).apply()
        updateFavoriteButton(track)
    }

    private fun updateFavoriteButton(track: Track?) {
        val key = track?.let { it.path.ifBlank { "id:${it.id}" } }
        val isFav = key != null && favoritePaths.contains(key)
        favoriteButton.setImageResource(if (isFav) R.drawable.ic_favorite else R.drawable.ic_favorite_border)
        favoriteButton.imageTintList = ColorStateList.valueOf(
            if (isFav) palette.accentGlow else 0xCCFFFFFF.toInt()
        )
    }

    private fun updateActiveLyricForPosition(positionMs: Long, forceScroll: Boolean) {
        if (!parsedLyrics.isSynced || parsedLyrics.lines.isEmpty()) return
        val newIndex = LrcParser.findActiveLineIndex(
            parsedLyrics.lines,
            positionMs,
            userOffsetMs = userLyricOffsetMs,
            bluetoothLatencyOffsetMs = btLyricOffsetMs
        )
        val shouldScroll = !manualScrollPaused && (displayMode == DisplayMode.LYRICS_FOCUS || forceScroll)
        lyricsAdapter.setActiveIndex(newIndex, lyricsRecycler, autoScroll = shouldScroll)
    }

    private fun pauseLyricsAutoScroll() {
        manualScrollPaused = true
        manualScrollController.onDragStarted()
        if (returnToActivePill.visibility != View.VISIBLE) {
            SpringAnimatorHelper.springReveal(returnToActivePill, fromTranslationY = dp(8).toFloat(), fromScale = 0.94f)
        }
    }

    private fun scheduleAutoResume() {
        mainHandler.removeCallbacks(autoResumeRunnable)
        mainHandler.postDelayed(autoResumeRunnable, AUTO_RESUME_DELAY_MS)
    }

    private fun resumeLyricsAutoScroll(scrollNow: Boolean) {
        mainHandler.removeCallbacks(autoResumeRunnable)
        manualScrollPaused = false
        manualScrollController.onResumed()
        SpringAnimatorHelper.springDismiss(returnToActivePill, toTranslationY = dp(8).toFloat(), toScale = 0.94f)
        if (scrollNow) {
            val idx = lyricsAdapter.getActiveIndex()
            if (idx >= 0) {
                lyricsAdapter.scrollToActiveLine(lyricsRecycler, idx, animated = true)
            }
        }
    }

    private fun updateShuffleAndRepeatState() {
        val eng = audioEngine
        val shuffled = eng?.isShuffleEnabled() == true
        val repeat = eng?.getRepeatMode() ?: RepeatMode.OFF

        shuffleButton.imageTintList = ColorStateList.valueOf(
            if (shuffled) palette.accentGlow else 0x80FFFFFF.toInt()
        )
        repeatButton.setImageResource(
            if (repeat == RepeatMode.ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat
        )
        repeatButton.imageTintList = ColorStateList.valueOf(
            if (repeat == RepeatMode.OFF) 0x80FFFFFF.toInt() else palette.accentGlow
        )
    }

    private fun updateSecondaryPillStates() {
        for (slot in modeSlotViews) {
            slot.setSelectedState(false, palette)
        }
        for (slot in accentModeSlotViews) {
            slot.setSelectedState(true, palette)
        }

        val dspActive = audioEngine?.isTenBandEqEnabled() == true ||
            (audioEngine?.getDspConfig()?.crossfeedLevel ?: 0f) > 0.01f
        val remMs = sleepTimerEndElapsedMs - SystemClock.elapsedRealtime()
        val timerActive = remMs > 0L
        val abActive = currentAbStartMs != null || currentAbEndMs != null
        val tempoCustom = abs(currentVocalTempo - 1.00f) > 0.01f
        val anyActive = UtilityMenuState.hasActiveIndicator(
            dspActive = dspActive,
            timerActive = timerActive,
            amoledEnabled = amoledEnabled,
            abLoopActive = abActive,
            customTempoActive = tempoCustom
        )
        utilityTriggerGlass.setTintProfile(
            baseFraction = if (anyActive) 0.22f else 0.14f,
            accentFraction = if (anyActive) 0.24f else 0.08f,
            preferAccentGlow = anyActive
        )
        utilityTriggerIcon.imageTintList = ColorStateList.valueOf(
            if (anyActive) palette.accentGlow else 0xCCFFFFFF.toInt()
        )
        utilityDotBg.setColor(palette.accentGlow)
        utilityDotView.visibility = if (anyActive) View.VISIBLE else View.GONE
        refreshUtilityPopoverLiveState()
    }

    private fun applyPalette(newPalette: CoverPalette) {
        ambientMeshView.setMeshPalette(AmbientMeshMath.fromCoverPalette(newPalette))
        ambientMeshView.setAccentGlowColor(newPalette.accentGlow)
        coverAuraView.setAuraColor(newPalette.accentGlow)
        vinylDiscView.setPalette(newPalette)
        returnPillGlass.setPalette(newPalette)
        returnPillGlass.setTintProfile(baseFraction = 0.65f, accentFraction = 0.25f, preferAccentGlow = true)
        lyricTunerPanelGlass.setPalette(newPalette)
        lyricTunerPanelGlass.setTintProfile(baseFraction = 0.78f, accentFraction = 0.18f)
        searchOnlineGlass.setPalette(newPalette)
        searchOnlineGlass.setTintProfile(baseFraction = 0.35f, accentFraction = 0.48f, preferAccentGlow = true)
        tapToSyncEmptyGlass.setPalette(newPalette)
        tapToSyncEmptyGlass.setTintProfile(baseFraction = 0.56f, accentFraction = 0.18f)
        lyricQuoteGlass.setPalette(newPalette)
        lyricQuoteGlass.setTintProfile(baseFraction = 0.72f, accentFraction = 0.35f, preferAccentGlow = true)
        playPauseGlass.setPalette(newPalette)
        modeScrubPill.setPalette(newPalette)
        lyricsGrabberView.setPalette(newPalette)
        utilityTriggerGlass.setPalette(newPalette)
        utilityTriggerGlass.setPureLiquidColor(newPalette.vividPrimary)
        utilityPopoverGlass.setPalette(newPalette)
        utilityPopoverGlass.setPureLiquidColor(newPalette.vividPrimary)
        utilityPopoverGlass.setSurfaceScale(LiquidGlassDrawable.GlassSurfaceScale.LARGE)
        utilityPopoverGlass.setTintProfile(baseFraction = 0.84f, accentFraction = 0.16f)
        lyricTunerPanelGlass.setSurfaceScale(LiquidGlassDrawable.GlassSurfaceScale.LARGE)
        modalCardGlass.setPalette(newPalette)
        modalCardGlass.setSurfaceScale(LiquidGlassDrawable.GlassSurfaceScale.LARGE)
        modalCardGlass.setTintProfile(baseFraction = 0.85f, accentFraction = 0.15f)
        seekWaveformView.setPalette(newPalette)
        lyricsAdapter.setPalette(newPalette)
        tunerEditBg.setColor(0x1EFFFFFF)
        tunerEditBtn.setTextColor(0xE6FFFFFF.toInt())
        offsetSaveBg.setColor((0x66 shl 24) or (newPalette.accentGlow and 0x00FFFFFF))
        updateHighlightAnchorButtons()
        updateFavoriteButton(audioEngine?.getCurrentTrack())
        updateShuffleAndRepeatState()
        updateSecondaryPillStates()
    }

    private fun revealModal(
        stiffness: Float = SpringAnimatorHelper.SPRING_STIFFNESS,
        dampingRatio: Float = SpringAnimatorHelper.SPRING_DAMPING_RATIO
    ) {
        SpringAnimatorHelper.springReveal(modalBackdrop, fromScale = 1f)
        SpringAnimatorHelper.springReveal(
            modalCard,
            fromTranslationY = dp(28).toFloat(),
            fromScale = 0.96f,
            stiffness = stiffness,
            dampingRatio = dampingRatio
        )
    }

    private fun buildUtilityPopoverOverlay() {
        utilityPopoverScrim.apply {
            setBackgroundColor(0x3305070B)
            visibility = View.GONE
            isClickable = true
            setOnClickListener { closeUtilitiesMenu() }
        }
        val cardOutline = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, 20f * density)
            }
        }
        utilityPopoverCard.apply {
            orientation = LinearLayout.VERTICAL
            background = utilityPopoverGlass
            elevation = 0f
            outlineProvider = cardOutline
            clipToOutline = true
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isClickable = true
        }
        utilityPopoverContent.apply {
            orientation = LinearLayout.VERTICAL
            removeAllViews()
        }
        popoverTimerChips.clear()

        // 0. Passive track info block (album, lossless quality + auditor dot, output route)
        utilityPopoverContent.addView(
            popoverTrackInfoBlock,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )
        utilityPopoverContent.addView(createPopoverHairline())

        // 1. Audio Lab row (transparent row inside single glass popover - no glass-on-glass)
        val (labRow, labStatusTv) = createUtilityRow(
            iconRes = R.drawable.ic_equalizer,
            label = context.getString(R.string.audio_lab_short),
            status = context.getString(R.string.eq_disabled),
            active = false
        ) {
            closeUtilitiesMenu()
            onOpenAudioLab?.invoke()
        }
        popoverLabStatusTv = labStatusTv
        utilityPopoverContent.addView(labRow)
        utilityPopoverContent.addView(createPopoverHairline())

        // 1b. Lyric Settings / Offset + Online Search + Tap-to-Sync (centralized from removed inline buttons)
        val (lyricTunerRow, lyricOffsetStatusTv) = createUtilityRow(
            iconRes = R.drawable.ic_tune,
            label = context.getString(R.string.menu_lyric_tuner),
            status = "0.0s",
            active = false
        ) {
            closeUtilitiesMenu()
            if (displayMode != DisplayMode.LYRICS_FOCUS) {
                setDisplayMode(DisplayMode.LYRICS_FOCUS, animate = true, syncScrub = true)
            }
            if (parsedLyrics.lines.isNotEmpty()) {
                lyricTunerState.toggle()
                updateLyricTunerVisibility(animate = true)
            } else {
                android.widget.Toast.makeText(context, R.string.no_lyrics_available, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        popoverLyricOffsetStatusTv = lyricOffsetStatusTv
        utilityPopoverContent.addView(lyricTunerRow)
        utilityPopoverContent.addView(createPopoverHairline())

        val (onlineLyricRow, _) = createUtilityRow(
            iconRes = R.drawable.ic_search,
            label = context.getString(R.string.menu_search_online_lyrics),
            status = "",
            active = false
        ) {
            closeUtilitiesMenu()
            if (displayMode != DisplayMode.LYRICS_FOCUS) {
                setDisplayMode(DisplayMode.LYRICS_FOCUS, animate = true, syncScrub = true)
            }
            val t = audioEngine?.getCurrentTrack() ?: return@createUtilityRow
            onSearchOnlineLyrics?.invoke(t)
        }
        utilityPopoverContent.addView(onlineLyricRow)
        utilityPopoverContent.addView(createPopoverHairline())

        val (tapSyncRow, _) = createUtilityRow(
            iconRes = R.drawable.ic_lyrics,
            label = context.getString(R.string.menu_tap_to_sync),
            status = "",
            active = false
        ) {
            closeUtilitiesMenu()
            val t = audioEngine?.getCurrentTrack() ?: return@createUtilityRow
            val currentText = parsedLyrics.lines.joinToString("\n") { it.text }
            onOpenTapToSync?.invoke(t, currentText.ifBlank { plainLyricsFallback })
        }
        utilityPopoverContent.addView(tapSyncRow)
        utilityPopoverContent.addView(createPopoverHairline())

        // 2. Sleep Timer section (status + inline duration chips)
        val timerHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(8), dp(4), dp(4))
        }
        val timerIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_timer)
            imageTintList = ColorStateList.valueOf(0xE6FFFFFF.toInt())
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        }
        val timerLabel = TextView(context).apply {
            text = context.getString(R.string.timer_title)
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val timerStatusTv = TextView(context).apply {
            setTextColor(0xB8FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            fontFeatureSettings = "tnum"
        }
        popoverTimerStatusTv = timerStatusTv
        timerHeader.addView(timerIcon, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) })
        timerHeader.addView(timerLabel, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        timerHeader.addView(timerStatusTv)
        utilityPopoverContent.addView(timerHeader)

        val timerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(8))
        }
        val timerDurations = listOf(0 to "Off", 15 to "15m", 30 to "30m", 60 to "60m")
        for ((idx, pair) in timerDurations.withIndex()) {
            val (minutes, chipLabel) = pair
            val chip = createPopoverInlineChip(chipLabel) {
                val eng = audioEngine
                mainHandler.removeCallbacks(sleepDisplayTicker)
                if (minutes <= 0) {
                    sleepTimerEndElapsedMs = 0L
                    eng?.cancelSleepTimer()
                } else {
                    val durationMs = minutes * 60_000L
                    sleepTimerEndElapsedMs = SystemClock.elapsedRealtime() + durationMs
                    eng?.startSleepTimer(durationMs)
                    mainHandler.post(sleepDisplayTicker)
                }
                onSleepTimerUpdated?.invoke(sleepTimerEndElapsedMs)
                updateSecondaryPillStates()
            }
            popoverTimerChips.add(minutes to chip)
            timerRow.addView(
                chip,
                LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                    if (idx < timerDurations.lastIndex) marginEnd = dp(4)
                }
            )
        }
        utilityPopoverContent.addView(timerRow)
        utilityPopoverContent.addView(createPopoverHairline())

        // 3. AMOLED Mode toggle row
        val (amoledRow, amoledStatusTv) = createUtilityRow(
            iconRes = R.drawable.ic_night,
            label = context.getString(R.string.shortcut_amoled_short),
            status = context.getString(R.string.eq_disabled),
            active = amoledEnabled
        ) {
            onToggleAmoled?.invoke()
            refreshUtilityPopoverLiveState()
        }
        popoverAmoledStatusTv = amoledStatusTv
        utilityPopoverContent.addView(amoledRow)
        utilityPopoverContent.addView(createPopoverHairline())

        // 4. A-B Loop inline row
        val abTitle = TextView(context).apply {
            text = context.getString(R.string.ab_loop_title)
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(4), dp(8), dp(4), dp(4))
        }
        utilityPopoverContent.addView(abTitle)
        val abRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(8))
        }
        val setABtn = createPopoverInlineChip(context.getString(R.string.ab_point_a_label)) {
            onSetAbPointA?.invoke()
            refreshUtilityPopoverLiveState()
        }
        val setBBtn = createPopoverInlineChip(context.getString(R.string.ab_point_b_label)) {
            onSetAbPointB?.invoke()
            refreshUtilityPopoverLiveState()
        }
        val resetAbBtn = createPopoverInlineChip(context.getString(R.string.ab_reset_label)) {
            onClearAbLoop?.invoke()
            refreshUtilityPopoverLiveState()
        }
        popoverAbSetATv = setABtn
        popoverAbSetBTv = setBBtn
        popoverAbResetTv = resetAbBtn
        abRow.addView(setABtn, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(4) })
        abRow.addView(setBBtn, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(4) })
        abRow.addView(resetAbBtn, LinearLayout.LayoutParams(0, dp(40), 1f))
        utilityPopoverContent.addView(abRow)
        utilityPopoverContent.addView(createPopoverHairline())

        // 5. Playback Speed inline row
        val speedRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(4), dp(6), dp(4), dp(2))
        }
        val speedLabel = TextView(context).apply {
            text = context.getString(R.string.playback_speed_label)
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val speedDownBtn = createPopoverInlineChip("-") { stepPopoverVocalTempo(-1) }
        val speedValTv = createPopoverInlineChip("1.00x") {
            val next = InteractiveGlassScrubView.AbLoopAndTempoMath.nextVocalTempo(currentVocalTempo)
            applyPopoverVocalTempo(next)
        }
        val speedUpBtn = createPopoverInlineChip("+") { stepPopoverVocalTempo(1) }
        popoverSpeedValueTv = speedValTv
        speedRow.addView(speedLabel, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        speedRow.addView(speedDownBtn, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(4) })
        speedRow.addView(speedValTv, LinearLayout.LayoutParams(dp(56), dp(40)).apply { marginEnd = dp(4) })
        speedRow.addView(speedUpBtn, LinearLayout.LayoutParams(dp(40), dp(40)))
        utilityPopoverContent.addView(speedRow)
        utilityPopoverContent.addView(createPopoverHairline())

        // 6. Queue & Share Lyric Quote quick rows
        val (queueRow, _) = createUtilityRow(
            iconRes = R.drawable.ic_queue,
            label = context.getString(R.string.queue_title),
            status = "",
            active = false
        ) {
            closeUtilitiesMenu()
            showQueueOverlay()
        }
        utilityPopoverContent.addView(queueRow)
        utilityPopoverContent.addView(createPopoverHairline())

        val (shareRow, _) = createUtilityRow(
            iconRes = R.drawable.ic_share,
            label = context.getString(R.string.share_quote_card_label),
            status = "",
            active = false
        ) {
            closeUtilitiesMenu()
            val t = audioEngine?.getCurrentTrack() ?: return@createUtilityRow
            val selected = lyricsAdapter.getSelectedLines().ifEmpty {
                val lines = lyricsAdapter.getLines()
                val activeIdx = lyricsAdapter.getActiveIndex().coerceIn(0, (lines.size - 1).coerceAtLeast(0))
                if (lines.isNotEmpty()) listOf(lines[activeIdx]) else emptyList()
            }
            if (selected.isNotEmpty()) {
                onShareLyricQuote?.invoke(t, selected)
            } else {
                android.widget.Toast.makeText(context, R.string.no_lyrics_available, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        utilityPopoverContent.addView(shareRow)

        val popoverScroll = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val fallbackMaxH = (resources.displayMetrics.heightPixels * 0.68f).toInt()
                val maxH = if (popoverMaxHeightPx > 0) {
                    popoverMaxHeightPx.coerceAtMost(fallbackMaxH)
                } else {
                    fallbackMaxH
                }
                val clampedHSpec = MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, clampedHSpec)
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(
                utilityPopoverContent,
                ViewGroup.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            )
        }
        utilityPopoverCard.addView(
            popoverScroll,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )

        utilityPopoverScrim.addView(
            utilityPopoverCard,
            LayoutParams(dp(288), LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                topMargin = topInsetPx + dp(60)
                marginEnd = dp(16)
            }
        )
        addView(utilityPopoverScrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun createPopoverHairline(): View {
        val h = (0.5f * density).toInt().coerceAtLeast(1)
        return View(context).apply {
            setBackgroundColor(LiquidGlassDrawable.LayerTokens.DARK_HAIRLINE)
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, h).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
        }
    }

    private fun createPopoverInlineChip(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(0xE6FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            background = null
            setPadding(dp(6), dp(4), dp(6), dp(4))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            setOnClickListener { onClick() }
        }
    }

    private fun stepPopoverVocalTempo(deltaIndex: Int) {
        val tempos = InteractiveGlassScrubView.AbLoopAndTempoMath.SUPPORTED_VOCAL_TEMPOS
        val cur = InteractiveGlassScrubView.AbLoopAndTempoMath.normalizeVocalTempo(currentVocalTempo)
        val idx = tempos.indexOfFirst { abs(it - cur) < 0.01f }.coerceAtLeast(0)
        val nextIdx = (idx + deltaIndex).coerceIn(0, tempos.lastIndex)
        applyPopoverVocalTempo(tempos[nextIdx])
    }

    private fun applyPopoverVocalTempo(speed: Float) {
        currentVocalTempo = InteractiveGlassScrubView.AbLoopAndTempoMath.normalizeVocalTempo(speed)
        updateSecondaryPillStates()
        onVocalTempoSelected?.invoke(currentVocalTempo)
    }

    private fun refreshUtilityPopoverLiveState() {
        val dspActive = audioEngine?.isTenBandEqEnabled() == true ||
            (audioEngine?.getDspConfig()?.crossfeedLevel ?: 0f) > 0.01f
        popoverLabStatusTv?.apply {
            text = context.getString(if (dspActive) R.string.eq_enabled else R.string.eq_disabled)
            setTextColor(if (dspActive) palette.accentGlow else 0xB8FFFFFF.toInt())
        }
        popoverLyricOffsetStatusTv?.apply {
            val sec = userLyricOffsetMs / 1000.0
            val sign = if (userLyricOffsetMs > 0L) "+" else ""
            text = String.format(java.util.Locale.US, "%s%.1fs", sign, sec)
            setTextColor(if (userLyricOffsetMs != 0L) palette.accentGlow else 0xB8FFFFFF.toInt())
        }

        val remMs = sleepTimerEndElapsedMs - SystemClock.elapsedRealtime()
        val timerActive = remMs > 0L
        popoverTimerStatusTv?.apply {
            text = if (timerActive) {
                context.getString(R.string.timer_active_fmt, ceil(remMs / 60_000.0).toInt().coerceAtLeast(1))
            } else {
                context.getString(R.string.timer_off)
            }
            setTextColor(if (timerActive) palette.accentGlow else 0xB8FFFFFF.toInt())
        }
        for ((minutes, chip) in popoverTimerChips) {
            val isOffSelected = minutes == 0 && !timerActive
            chip.setTextColor(if (isOffSelected) palette.accentGlow else 0xE6FFFFFF.toInt())
        }

        popoverAmoledStatusTv?.apply {
            text = context.getString(if (amoledEnabled) R.string.eq_enabled else R.string.eq_disabled)
            setTextColor(if (amoledEnabled) palette.accentGlow else 0xB8FFFFFF.toInt())
        }

        val hasA = currentAbStartMs != null
        val hasB = InteractiveGlassScrubView.AbLoopAndTempoMath.isValidAbSpan(
            currentAbStartMs,
            currentAbEndMs,
            currentDurationKnownMs.coerceAtLeast(Long.MAX_VALUE / 2)
        )
        val hasAnyAb = hasA || currentAbEndMs != null
        popoverAbSetATv?.setTextColor(if (hasA) palette.accentGlow else 0xE6FFFFFF.toInt())
        popoverAbSetBTv?.setTextColor(if (hasB) palette.accentGlow else 0xE6FFFFFF.toInt())
        popoverAbResetTv?.apply {
            isEnabled = hasAnyAb
            setTextColor(if (hasAnyAb) 0xFFFFFFFF.toInt() else 0x66FFFFFF)
        }

        val tempoCustom = abs(currentVocalTempo - 1.00f) > 0.01f
        popoverSpeedValueTv?.apply {
            text = context.getString(
                R.string.vocal_tempo_fmt,
                String.format(java.util.Locale.US, "%.2f", currentVocalTempo)
            )
            setTextColor(if (tempoCustom) palette.accentGlow else 0xE6FFFFFF.toInt())
        }
    }

    private fun positionUtilityPopoverCard(
        openUpward: Boolean = UtilityPopoverSpec.shouldOpenUpwardFromTrigger(displayMode)
    ): Float {
        val scrimW = utilityPopoverScrim.width.takeIf { it > 0 }
            ?: width.takeIf { it > 0 }
            ?: resources.displayMetrics.widthPixels
        val scrimH = utilityPopoverScrim.height.takeIf { it > 0 }
            ?: height.takeIf { it > 0 }
            ?: resources.displayMetrics.heightPixels
        val topSafe = topInsetPx + dp(12)
        val bottomSafe = dp(16)
        val gap = dp(8)

        val triggerPos = anchorPosUtility
        utilityTrigger.getLocationInWindow(triggerPos)
        val tx = triggerPos[0]
        val ty = triggerPos[1]
        utilityPopoverScrim.getLocationInWindow(triggerPos)
        val relLeft = (tx - triggerPos[0]).toFloat()
        val relTop = (ty - triggerPos[1]).toFloat()
        val triggerW = (utilityTrigger.width.takeIf { it > 0 } ?: dp(48)).toFloat()
        val triggerH = (utilityTrigger.height.takeIf { it > 0 } ?: dp(48)).toFloat()
        val pillTop = relTop + dp(8)
        val pillBottom = relTop + triggerH - dp(8)
        val pillRight = relLeft + triggerW - dp(8)
        val marginEnd = (scrimW - pillRight).roundToInt().coerceAtLeast(dp(12))

        popoverMaxHeightPx = if (openUpward) {
            (pillTop - gap - topSafe).roundToInt().coerceAtLeast(dp(180))
        } else {
            (scrimH - (pillBottom + gap) - bottomSafe).roundToInt().coerceAtLeast(dp(180))
        }

        val lp = (utilityPopoverCard.layoutParams as? LayoutParams)
            ?: LayoutParams(dp(288), LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END)
        utilityPopoverCard.measure(
            MeasureSpec.makeMeasureSpec(dp(288), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(scrimH, MeasureSpec.AT_MOST)
        )
        val cardW = utilityPopoverCard.measuredWidth.toFloat()
        val cardH = utilityPopoverCard.measuredHeight.toFloat()
        val maxTop = (scrimH - cardH - bottomSafe).roundToInt().coerceAtLeast(topSafe)
        lp.marginEnd = marginEnd
        lp.topMargin = if (openUpward) {
            (pillTop - gap - cardH).roundToInt().coerceIn(topSafe, maxTop)
        } else {
            (pillBottom + gap).roundToInt().coerceIn(topSafe, maxTop)
        }
        utilityPopoverCard.layoutParams = lp
        utilityPopoverCard.pivotX = (cardW - dp(16)).coerceAtLeast(0f)
        utilityPopoverCard.pivotY = if (openUpward) cardH else 0f
        return cardH
    }

    private fun showUtilitiesMenu() {
        refreshUtilityPopoverLiveState()
        utilityMenuState.open()
        SpringAnimatorHelper.cancelSpring(utilityPopoverCard, CHANNEL_POPOVER)
        utilityPopoverScrim.visibility = View.VISIBLE
        val openUpward = UtilityPopoverSpec.shouldOpenUpwardFromTrigger(displayMode)
        positionUtilityPopoverCard(openUpward)

        val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context)
        if (!hostActive || reduced) {
            utilityPopoverScrim.alpha = 1f
            utilityPopoverCard.alpha = 1f
            utilityPopoverCard.scaleX = 1f
            utilityPopoverCard.scaleY = 1f
            utilityPopoverContent.alpha = 1f
            utilityTrigger.alpha = 0f
            utilityTriggerIcon.alpha = 0f
            utilityTriggerIcon.rotation = 45f
            utilityPopoverGlass.setMaterializationProgress(1f)
            return
        }
        val fromScale = UtilityPopoverSpec.INITIAL_SCALE
        utilityPopoverScrim.alpha = 0f
        utilityPopoverCard.alpha = 1f
        utilityPopoverCard.scaleX = fromScale
        utilityPopoverCard.scaleY = fromScale
        utilityPopoverContent.alpha = 0f
        utilityPopoverGlass.setMaterializationProgress(0.05f)
        val smooth = SpringAnimatorHelper.SPRING_SMOOTH
        SpringAnimatorHelper.animateSpring(
            key = utilityPopoverCard,
            start = 0f,
            target = 1f,
            stiffness = smooth.stiffness,
            dampingRatio = smooth.dampingRatio,
            channel = CHANNEL_POPOVER,
            onUpdate = { p ->
                val clamped = p.coerceIn(0f, 1f)
                val s = fromScale + (1f - fromScale) * p
                utilityPopoverCard.scaleX = s
                utilityPopoverCard.scaleY = s
                utilityPopoverScrim.alpha = clamped
                utilityPopoverGlass.setMaterializationProgress(clamped.coerceAtLeast(0.05f))
                utilityTriggerIcon.alpha = UtilityPopoverSpec.computeInTriggerIconAlpha(clamped)
                utilityTriggerIcon.rotation = 45f * (1f - utilityTriggerIcon.alpha)
                utilityTrigger.alpha = UtilityPopoverSpec.computeTriggerMorphAlpha(clamped)
                utilityPopoverContent.alpha = UtilityPopoverSpec.computeInContentAlpha(clamped)
            },
            onEnd = {
                utilityPopoverGlass.setMaterializationProgress(1f)
                utilityPopoverCard.alpha = 1f
                utilityPopoverContent.alpha = 1f
                utilityPopoverScrim.alpha = 1f
                utilityTrigger.alpha = 0f
                utilityTriggerIcon.alpha = 0f
                utilityTriggerIcon.rotation = 45f
            }
        )
    }

    private fun closeUtilitiesMenu() {
        utilityMenuState.close()
        if (utilityPopoverScrim.visibility != View.VISIBLE) return
        SpringAnimatorHelper.cancelSpring(utilityPopoverCard, CHANNEL_POPOVER)
        val openUpward = UtilityPopoverSpec.shouldOpenUpwardFromTrigger(displayMode)
        val cardW = (utilityPopoverCard.width.takeIf { it > 0 } ?: utilityPopoverCard.measuredWidth.takeIf { it > 0 } ?: dp(288)).toFloat()
        val cardH = (utilityPopoverCard.height.takeIf { it > 0 } ?: utilityPopoverCard.measuredHeight).toFloat()
        utilityPopoverCard.pivotX = (cardW - dp(16)).coerceAtLeast(0f)
        utilityPopoverCard.pivotY = if (openUpward) cardH else 0f

        val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context)
        if (!hostActive || reduced) {
            utilityPopoverScrim.visibility = View.GONE
            utilityPopoverCard.scaleX = 1f
            utilityPopoverCard.scaleY = 1f
            utilityPopoverCard.alpha = 1f
            utilityPopoverContent.alpha = 1f
            utilityTrigger.alpha = 1f
            utilityTriggerIcon.alpha = 1f
            utilityTriggerIcon.rotation = 0f
            utilityPopoverGlass.setMaterializationProgress(1f)
            return
        }
        val toScale = UtilityPopoverSpec.INITIAL_SCALE
        val startScale = utilityPopoverCard.scaleX
        val outSpring = UtilityPopoverSpec.computeOutSpringProfile()
        SpringAnimatorHelper.animateSpring(
            key = utilityPopoverCard,
            start = 0f,
            target = 1f,
            stiffness = outSpring.stiffness,
            dampingRatio = outSpring.dampingRatio,
            channel = CHANNEL_POPOVER,
            onUpdate = { p ->
                val clamped = p.coerceIn(0f, 1f)
                val s = startScale + (toScale - startScale) * p
                utilityPopoverCard.scaleX = s
                utilityPopoverCard.scaleY = s
                utilityPopoverContent.alpha = UtilityPopoverSpec.computeOutContentAlpha(clamped)
                utilityPopoverScrim.alpha = 1f - clamped
                utilityPopoverGlass.setMaterializationProgress((1f - clamped).coerceAtLeast(0.05f))
                val triggerReveal = ((clamped - 0.55f) / 0.45f).coerceIn(0f, 1f)
                utilityTrigger.alpha = triggerReveal
                utilityTriggerIcon.alpha = triggerReveal
                utilityTriggerIcon.rotation = 45f * (1f - triggerReveal)
            },
            onEnd = {
                utilityPopoverScrim.visibility = View.GONE
                utilityPopoverCard.scaleX = 1f
                utilityPopoverCard.scaleY = 1f
                utilityPopoverCard.alpha = 1f
                utilityPopoverContent.alpha = 1f
                utilityPopoverScrim.alpha = 1f
                utilityTrigger.alpha = 1f
                utilityTriggerIcon.alpha = 1f
                utilityTriggerIcon.rotation = 0f
                utilityPopoverGlass.setMaterializationProgress(1f)
            }
        )
    }

    private fun createUtilityRow(
        iconRes: Int,
        label: String,
        status: String,
        active: Boolean,
        onClick: () -> Unit
    ): Pair<View, TextView> {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(4), dp(8), dp(4), dp(8))
            background = null
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.WIDE)
            setOnClickListener { onClick() }
        }
        val icon = ImageView(context).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(if (active) palette.accentGlow else 0xE6FFFFFF.toInt())
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        }
        val labelTv = TextView(context).apply {
            text = label
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val statusTv = TextView(context).apply {
            text = status
            setTextColor(if (active) palette.accentGlow else 0xB8FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
        }
        row.addView(icon, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) })
        row.addView(labelTv, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        row.addView(statusTv, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        return row to statusTv
    }

    private fun showQueueOverlay() {
        utilityMenuState.close()
        modalBody.removeAllViews()
        modalActionsRow.removeAllViews()
        modalTitleView.text = context.getString(R.string.queue_title)

        val eng = audioEngine
        val liveQueue = eng?.getQueue()?.takeIf { it.isNotEmpty() } ?: currentQueue
        val activeIdx = eng?.getCurrentQueueIndex() ?: -1

        if (liveQueue.isEmpty()) {
            val emptyTv = TextView(context).apply {
                text = context.getString(R.string.queue_empty)
                setTextColor(0xA3FFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            }
            modalBody.addView(emptyTv)
        } else {
            val queueRv = RecyclerView(context).apply {
                layoutManager = LinearLayoutManager(context)
                itemAnimator = null
            }
            lateinit var qAdapter: QueueOverlayAdapter
            qAdapter = QueueOverlayAdapter(
                items = liveQueue.toMutableList(),
                activeIndex = activeIdx,
                palette = palette,
                onSelect = { idx ->
                    eng?.playTrack(idx)
                    closeModal()
                },
                onMoveUp = { idx ->
                    if (idx > 0 && eng != null) {
                        eng.moveQueueItem(idx, idx - 1)
                        qAdapter.replaceItems(eng.getQueue(), eng.getCurrentQueueIndex())
                    }
                },
                onMoveDown = { idx ->
                    if (eng != null && idx < qAdapter.itemCount - 1) {
                        eng.moveQueueItem(idx, idx + 1)
                        qAdapter.replaceItems(eng.getQueue(), eng.getCurrentQueueIndex())
                    }
                },
                onRemove = { idx ->
                    if (eng != null) {
                        eng.removeQueueItem(idx)
                        qAdapter.replaceItems(eng.getQueue(), eng.getCurrentQueueIndex())
                    }
                }
            )
            queueRv.adapter = qAdapter
            val maxH = (resources.displayMetrics.heightPixels * 0.44f).toInt()
            modalBody.addView(queueRv, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, maxH))
        }

        modalActionsRow.addView(createModalActionButton(context.getString(R.string.eq_close)) { closeModal() })
        revealModal()
    }

    private fun createModalActionButton(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            minimumHeight = dp(48)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(0x26FFFFFF)
                cornerRadius = 14f * density
            }
            setPadding(dp(16), dp(10), dp(16), dp(10))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            }
        }
    }

    private fun animatePlayLoupeDeform(
        targetScaleX: Float,
        targetScaleY: Float,
        bouncy: Boolean = false,
        pressPhase: Boolean = false
    ) {
        val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context)
        val stiffness = when {
            reduced -> SpringAnimatorHelper.SPRING_REDUCED_MOTION.stiffness
            pressPhase -> LiquidGlassPressAnimator.PRESS_STIFFNESS
            bouncy -> SpringAnimatorHelper.SPRING_BOUNCY.stiffness
            else -> LiquidGlassPressAnimator.RELEASE_STIFFNESS
        }
        val dampingRatio = when {
            reduced -> SpringAnimatorHelper.SPRING_REDUCED_MOTION.dampingRatio
            pressPhase -> LiquidGlassPressAnimator.PRESS_DAMPING_RATIO
            bouncy -> SpringAnimatorHelper.SPRING_BOUNCY.dampingRatio
            else -> LiquidGlassPressAnimator.RELEASE_DAMPING_RATIO
        }
        SpringAnimatorHelper.animateSpring(
            key = playLoupeView,
            start = playLoupeView.scaleX,
            target = targetScaleX,
            stiffness = stiffness,
            dampingRatio = dampingRatio,
            channel = 0,
            onUpdate = { sx -> playLoupeView.scaleX = sx }
        )
        SpringAnimatorHelper.animateSpring(
            key = playLoupeView,
            start = playLoupeView.scaleY,
            target = targetScaleY,
            stiffness = stiffness,
            dampingRatio = dampingRatio,
            channel = CHANNEL_PLAY_SCALE_Y,
            onUpdate = { sy -> playLoupeView.scaleY = sy }
        )
    }

    private fun updateTransportTargetHighlight(direction: Int) {
        val prevScale = if (direction < 0) 1.08f else 1f
        val nextScale = if (direction > 0) 1.08f else 1f
        if (prevButton.scaleX != prevScale) {
            SpringAnimatorHelper.springScale(prevButton, prevScale)
        }
        if (nextButton.scaleX != nextScale) {
            SpringAnimatorHelper.springScale(nextButton, nextScale)
        }
        prevButton.imageTintList = ColorStateList.valueOf(
            if (direction < 0) palette.accentGlow else 0xFFFFFFFF.toInt()
        )
        nextButton.imageTintList = ColorStateList.valueOf(
            if (direction > 0) palette.accentGlow else 0xFFFFFFFF.toInt()
        )
    }

    private fun dp(value: Int): Int = (value * density).toInt()

    private class ModeSlotView(
        context: Context,
        val mode: DisplayMode,
        label: String,
        iconRes: Int,
        interactive: Boolean = true
    ) : LinearLayout(context) {

        private val density = resources.displayMetrics.density
        private val iconView = ImageView(context)
        private val labelView = TextView(context)

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            minimumHeight = (36 * density).toInt()
            setPadding((6 * density).toInt(), (4 * density).toInt(), (6 * density).toInt(), (4 * density).toInt())

            iconView.setImageResource(iconRes)
            labelView.apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding((5 * density).toInt(), 0, 0, 0)
            }

            addView(iconView, LayoutParams((15 * density).toInt(), (15 * density).toInt()))
            addView(labelView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            if (interactive) {
                LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            }
        }

        fun setSelectedState(selected: Boolean, palette: CoverPalette) {
            if (selected) {
                iconView.imageTintList = ColorStateList.valueOf(palette.accentGlow)
                labelView.setTextColor(0xFFFFFFFF.toInt())
            } else {
                iconView.imageTintList = ColorStateList.valueOf(0x99FFFFFF.toInt())
                labelView.setTextColor(0x99FFFFFF.toInt())
            }
        }
    }

    private class QueueOverlayAdapter(
        private var items: MutableList<Track>,
        private var activeIndex: Int,
        private val palette: CoverPalette,
        private val onSelect: (Int) -> Unit,
        private val onMoveUp: (Int) -> Unit,
        private val onMoveDown: (Int) -> Unit,
        private val onRemove: (Int) -> Unit
    ) : RecyclerView.Adapter<QueueOverlayAdapter.VH>() {

        fun replaceItems(newItems: List<Track>, newActiveIndex: Int) {
            items = newItems.toMutableList()
            activeIndex = newActiveIndex
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val density = ctx.resources.displayMetrics.density
            val dp = { v: Int -> (v * density).toInt() }
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                minimumHeight = dp(48)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(8), dp(8), dp(8))
                background = GradientDrawable().apply {
                    setColor(0x1AFFFFFF)
                    setStroke((0.5f * density).toInt().coerceAtLeast(1), LiquidGlassDrawable.LayerTokens.DARK_HAIRLINE)
                    cornerRadius = 14f * density
                }
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            val textCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            val title = TextView(ctx).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = TYPEFACE_MEDIUM
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val artist = TextView(ctx).apply {
                setTextColor(0xA3FFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(title)
            textCol.addView(artist)

            fun makeMiniBtn(label: String): TextView = TextView(ctx).apply {
                text = label
                setTextColor(0xCCFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
                minimumWidth = dp(44)
                minimumHeight = dp(44)
                setPadding(dp(4), dp(4), dp(4), dp(4))
            }
            val upBtn = makeMiniBtn("\u2191")
            val downBtn = makeMiniBtn("\u2193")
            val delBtn = makeMiniBtn("\u2715")

            row.addView(textCol, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            row.addView(upBtn)
            row.addView(downBtn)
            row.addView(delBtn)

            val holder = VH(row, title, artist, upBtn, downBtn, delBtn)
            LiquidGlassPressAnimator.attach(textCol, LiquidGlassPressAnimator.PressStyle.WIDE)
            LiquidGlassPressAnimator.attach(upBtn, LiquidGlassPressAnimator.PressStyle.COMPACT)
            LiquidGlassPressAnimator.attach(downBtn, LiquidGlassPressAnimator.PressStyle.COMPACT)
            LiquidGlassPressAnimator.attach(delBtn, LiquidGlassPressAnimator.PressStyle.COMPACT)
            textCol.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos in items.indices) onSelect(pos)
            }
            upBtn.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos in items.indices) onMoveUp(pos)
            }
            downBtn.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos in items.indices) onMoveDown(pos)
            }
            delBtn.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos in items.indices) onRemove(pos)
            }
            return holder
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val track = items[position]
            val isCurrent = position == activeIndex
            holder.title.text = SongDisplayFormatter.formatTitle(track.title, track.artist)
            holder.title.setTextColor(if (isCurrent) palette.accentGlow else 0xFFFFFFFF.toInt())
            holder.artist.text = SongDisplayFormatter.formatArtist(track.artist)
        }

        class VH(
            itemView: View,
            val title: TextView,
            val artist: TextView,
            val upBtn: TextView,
            val downBtn: TextView,
            val delBtn: TextView
        ) : RecyclerView.ViewHolder(itemView)

        private companion object {
            val TYPEFACE_MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    }

    private class AmbientMeshBackdropView(context: Context) : FrameLayout(context) {
        private var meshPalette = AmbientMeshMath.defaultMeshPalette()
        private var opaqueBaseColor: Int = (0xFF shl 24) or (CoverPaletteExtractor.defaultPalette().deepBackdrop and 0x00FFFFFF)
        private var veilAlpha: Float = AmbientMeshMath.computeAdaptiveVeilAlpha(
            meshPalette.averageLuminance,
            meshPalette.primaryBlob,
            meshPalette.secondaryBlob,
            meshPalette.tertiaryBlob
        )
        private var amoledProgress: Float = 0f
        private var animationActive: Boolean = false
        private var accentGlowColor: Int = CoverPaletteExtractor.defaultPalette().accentGlow

        private var primaryAngleDeg: Float = 0f
        private var secondaryAngleDeg: Float = 180f
        private var lastFrameNs: Long = 0L
        private var choreographerRunning: Boolean = false

        private var currentBaseTexture: Bitmap? = null
        private var currentOverlayTexture: Bitmap? = null
        private var fallbackBaseTexture: Bitmap? = null
        private var fallbackOverlayTexture: Bitmap? = null
        private val fallbackPixels = IntArray(64 * 64)
        private val fallbackCanvas = Canvas()
        private val fallbackBasePaint = Paint()
        private val fallbackBlobPaints = Array(4) { Paint(Paint.ANTI_ALIAS_FLAG).apply { isDither = true } }
        private val fallbackBlobShaders = arrayOfNulls<RadialGradient>(4)
        private val fallbackBlobMatrices = Array(4) { Matrix() }
        private val fallbackScratch = FloatArray(3)

        private val layerPrimary = BackdropLayerView(context).apply {
            alpha = 1f
        }
        private val layerSecondary = BackdropLayerView(context).apply {
            alpha = 0.78f
            rotation = secondaryAngleDeg
        }
        private val scrimOverlayView = ScrimDitherOverlayView(context)

        private val frameCallback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (!shouldRunLoop()) {
                    stopRotationLoop()
                    return
                }
                val dtSec = if (lastFrameNs == 0L) {
                    1f / 60f
                } else {
                    ((frameTimeNanos - lastFrameNs).coerceIn(1_000_000L, 48_000_000L)) / 1_000_000_000f
                }
                lastFrameNs = frameTimeNanos

                primaryAngleDeg = (primaryAngleDeg + PRIMARY_DEG_PER_SEC * dtSec + 360f) % 360f
                secondaryAngleDeg = (secondaryAngleDeg + SECONDARY_DEG_PER_SEC * dtSec + 360f) % 360f
                layerPrimary.rotation = primaryAngleDeg
                layerSecondary.rotation = secondaryAngleDeg

                Choreographer.getInstance().postFrameCallback(this)
            }
        }

        init {
            clipChildren = false
            clipToPadding = false
            outlineProvider = ViewOutlineProvider.BOUNDS
            clipToOutline = true
            setBackgroundColor(opaqueBaseColor)
            addView(layerPrimary, LayoutParams(LAYER_SURFACE_PX, LAYER_SURFACE_PX))
            addView(layerSecondary, LayoutParams(LAYER_SURFACE_PX, LAYER_SURFACE_PX))
            addView(scrimOverlayView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            setMeshPalette(meshPalette)
        }

        fun setMicroTextures(baseBitmap: Bitmap?, featheredOverlayBitmap: Bitmap?) {
            val validBase = baseBitmap?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
            val validOverlay = featheredOverlayBitmap?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
            val prevBase = currentBaseTexture
            val prevOverlay = currentOverlayTexture
            currentBaseTexture = validBase
            currentOverlayTexture = validOverlay

            if (validBase != null) {
                layerPrimary.setBitmap(validBase)
                layerSecondary.setBitmap(validOverlay ?: ensureFallbackOverlay())
            } else {
                layerPrimary.setBitmap(ensureFallbackBase())
                layerSecondary.setBitmap(ensureFallbackOverlay())
            }
            if (prevBase != null && prevBase !== validBase && prevBase !== validOverlay && !prevBase.isRecycled) {
                prevBase.recycle()
            }
            if (prevOverlay != null && prevOverlay !== validOverlay && prevOverlay !== validBase && !prevOverlay.isRecycled) {
                prevOverlay.recycle()
            }
        }

        fun setAccentGlowColor(color: Int) {
            val opaque = (0xFF shl 24) or (color and 0x00FFFFFF)
            if (accentGlowColor == opaque) return
            accentGlowColor = opaque
            rebuildBlobShader(3, opaque, 0x98)
            if (currentBaseTexture == null || currentOverlayTexture == null) {
                rebuildFallbackTextures()
                if (currentBaseTexture == null) {
                    layerPrimary.setBitmap(fallbackBaseTexture)
                }
                if (currentOverlayTexture == null) {
                    layerSecondary.setBitmap(fallbackOverlayTexture)
                }
            }
        }

        fun setMeshPalette(palette: AmbientMeshMath.MeshPalette) {
            meshPalette = palette
            opaqueBaseColor = (0xFF shl 24) or (palette.baseColor and 0x00FFFFFF)
            fallbackBasePaint.color = opaqueBaseColor
            setBackgroundColor(if (amoledProgress >= 0.999f) 0xFF000000.toInt() else opaqueBaseColor)
            veilAlpha = AmbientMeshMath.computeAdaptiveVeilAlpha(
                palette.averageLuminance,
                palette.primaryBlob,
                palette.secondaryBlob,
                palette.tertiaryBlob
            )
            scrimOverlayView.setVeilAlpha(veilAlpha)
            rebuildBlobShader(0, palette.primaryBlob, 0xD8)
            rebuildBlobShader(1, palette.secondaryBlob, 0xC4)
            rebuildBlobShader(2, palette.tertiaryBlob, 0xB4)
            rebuildBlobShader(3, accentGlowColor, 0x98)
            if (currentBaseTexture == null || currentOverlayTexture == null) {
                rebuildFallbackTextures()
                if (currentBaseTexture == null) {
                    layerPrimary.setBitmap(fallbackBaseTexture)
                }
                if (currentOverlayTexture == null) {
                    layerSecondary.setBitmap(fallbackOverlayTexture)
                }
            }
        }

        private fun rebuildBlobShader(idx: Int, rgbColor: Int, centerAlpha: Int) {
            val cCenter = ((centerAlpha.coerceIn(0, 255)) shl 24) or (rgbColor and 0x00FFFFFF)
            val cMid = (((centerAlpha * 0.45f).toInt().coerceIn(0, 255)) shl 24) or (rgbColor and 0x00FFFFFF)
            val cEdge = rgbColor and 0x00FFFFFF
            val gradient = RadialGradient(
                0f,
                0f,
                1f,
                intArrayOf(cCenter, cMid, cEdge),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )
            fallbackBlobShaders[idx] = gradient
            fallbackBlobPaints[idx].shader = gradient
        }

        private fun ensureFallbackBase(): Bitmap {
            val existing = fallbackBaseTexture
            if (existing != null && !existing.isRecycled) return existing
            rebuildFallbackTextures()
            return fallbackBaseTexture!!
        }

        private fun ensureFallbackOverlay(): Bitmap {
            val existing = fallbackOverlayTexture
            if (existing != null && !existing.isRecycled) return existing
            rebuildFallbackTextures()
            return fallbackOverlayTexture!!
        }

        private fun rebuildFallbackTextures() {
            val size = 64
            var baseBmp = fallbackBaseTexture
            if (baseBmp == null || baseBmp.isRecycled) {
                baseBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                fallbackBaseTexture = baseBmp
            }
            var overlayBmp = fallbackOverlayTexture
            if (overlayBmp == null || overlayBmp.isRecycled) {
                overlayBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                fallbackOverlayTexture = overlayBmp
            }
            fallbackCanvas.setBitmap(baseBmp)
            val s = size.toFloat()
            fallbackCanvas.drawRect(0f, 0f, s, s, fallbackBasePaint)
            for (i in 0 until 4) {
                val shader = fallbackBlobShaders[i] ?: continue
                AmbientMeshMath.computeBlobCenterAndRadius(i, 0f, s, s, fallbackScratch)
                val cx = fallbackScratch[0]
                val cy = fallbackScratch[1]
                val radius = fallbackScratch[2]
                fallbackBlobMatrices[i].setScale(radius, radius)
                fallbackBlobMatrices[i].postTranslate(cx, cy)
                shader.setLocalMatrix(fallbackBlobMatrices[i])
                fallbackCanvas.drawCircle(cx, cy, radius, fallbackBlobPaints[i])
            }
            baseBmp.getPixels(fallbackPixels, 0, size, 0, 0, size, size)
            val boosted = com.laguku.player.ui.glass.StackBlur.boostVibrancePixels(fallbackPixels, 1.55f)
            val pass1 = com.laguku.player.ui.glass.StackBlur.blurPixels(boosted, size, size, 18)
            val blurred = com.laguku.player.ui.glass.StackBlur.blurPixels(pass1, size, size, 14)
            for (i in blurred.indices) {
                blurred[i] = (0xFF shl 24) or (blurred[i] and 0x00FFFFFF)
            }
            baseBmp.setPixels(blurred, 0, size, 0, 0, size, size)
            val feathered = com.laguku.player.ui.glass.StackBlur.applyRadialAlphaFeather(blurred, size)
            overlayBmp.setPixels(feathered, 0, size, 0, 0, size, size)
            layerPrimary.invalidate()
            layerSecondary.invalidate()
        }

        fun setAmoledProgress(progress: Float) {
            val clamped = progress.coerceIn(0f, 1f)
            if (amoledProgress == clamped) return
            amoledProgress = clamped
            val hideLayers = clamped >= 0.999f
            setBackgroundColor(if (hideLayers) 0xFF000000.toInt() else opaqueBaseColor)
            val vis = if (hideLayers) GONE else VISIBLE
            if (layerPrimary.visibility != vis) {
                layerPrimary.visibility = vis
                layerSecondary.visibility = vis
            }
            scrimOverlayView.setAmoledProgress(clamped)
            updateLoopState()
        }

        fun setAnimationActive(active: Boolean) {
            if (animationActive == active) return
            animationActive = active
            updateLoopState()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(0)
            val h = MeasureSpec.getSize(heightMeasureSpec).coerceAtLeast(0)
            setMeasuredDimension(
                resolveSize(w, widthMeasureSpec),
                resolveSize(h, heightMeasureSpec)
            )
            val surfaceSpec = MeasureSpec.makeMeasureSpec(LAYER_SURFACE_PX, MeasureSpec.EXACTLY)
            layerPrimary.measure(surfaceSpec, surfaceSpec)
            layerSecondary.measure(surfaceSpec, surfaceSpec)
            scrimOverlayView.measure(
                MeasureSpec.makeMeasureSpec(measuredWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(measuredHeight, MeasureSpec.EXACTLY)
            )
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            val w = right - left
            val h = bottom - top
            if (w <= 0 || h <= 0) return

            val baseSidePx = AmbientMeshMath.computeRotatingLayerSidePx(w, h)
            val overlaySidePx = ceil(baseSidePx * 1.06).toInt()
            val halfSurface = LAYER_SURFACE_PX / 2
            val cx = w / 2
            val cy = h / 2

            layerPrimary.layout(cx - halfSurface, cy - halfSurface, cx + halfSurface, cy + halfSurface)
            layerPrimary.pivotX = LAYER_SURFACE_PX * 0.5f
            layerPrimary.pivotY = LAYER_SURFACE_PX * 0.5f
            val baseScale = (baseSidePx.toFloat() / LAYER_SURFACE_PX).coerceAtLeast(1f)
            layerPrimary.scaleX = baseScale
            layerPrimary.scaleY = baseScale

            layerSecondary.layout(cx - halfSurface, cy - halfSurface, cx + halfSurface, cy + halfSurface)
            layerSecondary.pivotX = LAYER_SURFACE_PX * 0.5f
            layerSecondary.pivotY = LAYER_SURFACE_PX * 0.5f
            val overlayScale = (overlaySidePx.toFloat() / LAYER_SURFACE_PX).coerceAtLeast(1f)
            layerSecondary.scaleX = -overlayScale
            layerSecondary.scaleY = overlayScale

            scrimOverlayView.layout(0, 0, w, h)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            updateLoopState()
        }

        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            updateLoopState()
        }

        override fun onDetachedFromWindow() {
            animationActive = false
            stopRotationLoop()
            layerPrimary.setBitmap(null)
            layerSecondary.setBitmap(null)
            currentBaseTexture?.takeIf { !it.isRecycled }?.recycle()
            currentBaseTexture = null
            currentOverlayTexture?.takeIf { !it.isRecycled }?.recycle()
            currentOverlayTexture = null
            fallbackBaseTexture?.takeIf { !it.isRecycled }?.recycle()
            fallbackBaseTexture = null
            fallbackOverlayTexture?.takeIf { !it.isRecycled }?.recycle()
            fallbackOverlayTexture = null
            super.onDetachedFromWindow()
        }

        private fun shouldRunLoop(): Boolean {
            return animationActive &&
                amoledProgress < 0.999f &&
                isAttachedToWindow &&
                visibility == VISIBLE &&
                isShown
        }

        private fun updateLoopState() {
            if (shouldRunLoop()) {
                startRotationLoop()
            } else {
                stopRotationLoop()
            }
        }

        private fun startRotationLoop() {
            if (choreographerRunning) return
            choreographerRunning = true
            lastFrameNs = 0L
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }

        private fun stopRotationLoop() {
            if (choreographerRunning) {
                runCatching { Choreographer.getInstance().removeFrameCallback(frameCallback) }
                choreographerRunning = false
                lastFrameNs = 0L
            }
        }

        private class BackdropLayerView(context: Context) : View(context) {
            private var layerBitmap: Bitmap? = null
            private val dstRect = RectF()
            private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                isFilterBitmap = true
            }

            init {
                isClickable = false
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                setLayerType(LAYER_TYPE_HARDWARE, null)
            }

            fun setBitmap(bitmap: Bitmap?) {
                layerBitmap = bitmap?.takeIf { !it.isRecycled }
                invalidate()
            }

            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                dstRect.set(0f, 0f, w.toFloat(), h.toFloat())
            }

            override fun onDraw(canvas: Canvas) {
                val bmp = layerBitmap ?: return
                if (!bmp.isRecycled && dstRect.width() > 0f && dstRect.height() > 0f) {
                    canvas.drawBitmap(bmp, null, dstRect, bitmapPaint)
                }
            }
        }

        private class ScrimDitherOverlayView(context: Context) : View(context) {
            private var veilAlpha: Float = 0.25f
            private var amoledProgress: Float = 0f
            private val scrimPaint = Paint()
            private val amoledPaint = Paint().apply { color = 0xFF000000.toInt() }
            private val ditherBitmap: Bitmap = createMicroDitherBitmap()
            private val ditherShader = BitmapShader(ditherBitmap, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
            private val ditherPaint = Paint().apply {
                shader = ditherShader
                alpha = 7
            }

            init {
                isClickable = false
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }

            fun setVeilAlpha(value: Float) {
                val clamped = value.coerceIn(0f, 1f)
                if (abs(veilAlpha - clamped) < 0.004f) return
                veilAlpha = clamped
                rebuildScrimShader(width, height)
                invalidate()
            }

            fun setAmoledProgress(progress: Float) {
                val clamped = progress.coerceIn(0f, 1f)
                if (amoledProgress == clamped) return
                amoledProgress = clamped
                invalidate()
            }

            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                rebuildScrimShader(w, h)
            }

            private fun rebuildScrimShader(w: Int, h: Int) {
                if (w <= 0 || h <= 0) return
                val topAlpha = ((0.30f + veilAlpha * 0.45f).coerceIn(0.24f, 0.85f) * 255f).roundToInt()
                val midLowAlpha = ((0.16f + veilAlpha * 0.34f).coerceIn(0.14f, 0.70f) * 255f).roundToInt()
                val midDockAlpha = ((0.28f + veilAlpha * 0.38f).coerceIn(0.24f, 0.78f) * 255f).roundToInt()
                val bottomAlpha = ((0.52f + veilAlpha * 0.36f).coerceIn(0.45f, 0.90f) * 255f).roundToInt()
                scrimPaint.shader = LinearGradient(
                    0f,
                    0f,
                    0f,
                    h.toFloat(),
                    intArrayOf(
                        topAlpha shl 24,
                        midLowAlpha shl 24,
                        midDockAlpha shl 24,
                        bottomAlpha shl 24
                    ),
                    floatArrayOf(0f, 0.36f, 0.62f, 1f),
                    Shader.TileMode.CLAMP
                )
            }

            override fun onDraw(canvas: Canvas) {
                val w = width.toFloat()
                val h = height.toFloat()
                if (w <= 0f || h <= 0f) return
                if (amoledProgress >= 0.999f) {
                    canvas.drawColor(0xFF000000.toInt())
                    return
                }
                if (scrimPaint.shader == null) {
                    rebuildScrimShader(width, height)
                }
                canvas.drawRect(0f, 0f, w, h, scrimPaint)
                canvas.drawRect(0f, 0f, w, h, ditherPaint)
                if (amoledProgress > 0.002f) {
                    amoledPaint.alpha = (amoledProgress * 255f).roundToInt().coerceIn(0, 255)
                    canvas.drawRect(0f, 0f, w, h, amoledPaint)
                }
            }

            override fun onDetachedFromWindow() {
                ditherPaint.shader = null
                if (!ditherBitmap.isRecycled) {
                    ditherBitmap.recycle()
                }
                super.onDetachedFromWindow()
            }

            private fun createMicroDitherBitmap(): Bitmap {
                val size = 64
                val pix = IntArray(size * size)
                var state = 0x13579BDF2468ACE1L
                for (i in pix.indices) {
                    state = state * 6364136223846793005L + 1442695040888963407L
                    val v = ((state ushr 56) and 0xFFL).toInt()
                    pix[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                }
                return Bitmap.createBitmap(pix, size, size, Bitmap.Config.ARGB_8888)
            }
        }

        private companion object {
            const val LAYER_SURFACE_PX = 128
            const val PRIMARY_DEG_PER_SEC = -7.2f // 50s counter-clockwise per revolution
            const val SECONDARY_DEG_PER_SEC = 6.0f // 60s clockwise per revolution
        }
    }

    private class DiscCenterOverlayView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private var overlayAlpha: Float = 0f
        private val groovePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.0f * density
            color = 0x22FFFFFF
        }
        private val holePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFF0A0C11.toInt()
        }
        private val spindleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.0f * density
            color = 0xB8E0E6F0.toInt()
        }

        init {
            isClickable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            alpha = 0f
            visibility = GONE
        }

        fun setOverlayAlpha(value: Float) {
            val clamped = value.coerceIn(0f, 1f)
            if (abs(overlayAlpha - clamped) < 0.004f) return
            overlayAlpha = clamped
            alpha = clamped
            visibility = if (clamped > 0.01f) VISIBLE else GONE
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (overlayAlpha <= 0.01f || width <= 0 || height <= 0) return
            val cx = width * 0.5f
            val cy = height * 0.5f
            val r = min(width, height) * 0.5f
            canvas.drawCircle(cx, cy, r * 0.88f, groovePaint)
            canvas.drawCircle(cx, cy, r * 0.66f, groovePaint)
            val holeR = (r * 0.09f).coerceAtLeast(6f * density)
            canvas.drawCircle(cx, cy, holeR, holePaint)
            canvas.drawCircle(cx, cy, holeR, spindleRingPaint)
        }
    }

    private class CoverAuraView(context: Context) : View(context) {
        private val radialShader = RadialGradient(
            0f,
            0f,
            1f,
            CoverAuraMath.gradientColors(),
            CoverAuraMath.STOPS,
            Shader.TileMode.CLAMP
        )
        private val shaderMatrix = Matrix()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = radialShader
        }
        private var cx: Float = 0f
        private var cy: Float = 0f
        private var radius: Float = 0f
        private var coverSizePx: Float = 0f
        private var auraColor: Int = 0

        init {
            isClickable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            setAuraColor(CoverPaletteExtractor.defaultPalette().accentGlow)
        }

        fun setAuraColor(color: Int) {
            val opaque = color or 0xFF000000.toInt()
            if (auraColor == opaque) return
            auraColor = opaque
            paint.colorFilter = PorterDuffColorFilter(opaque, PorterDuff.Mode.SRC_IN)
            invalidate()
        }

        fun setAmoledProgress(progress: Float) {
            val nextAlpha = CoverAuraMath.auraPaintAlpha(progress)
            if (paint.alpha == nextAlpha) return
            paint.alpha = nextAlpha
            invalidate()
        }

        fun setCoverSizePx(sizePx: Float) {
            if (sizePx <= 0f || coverSizePx == sizePx) return
            coverSizePx = sizePx
            updateHaloGeometry(width, height)
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            updateHaloGeometry(w, h)
        }

        private fun updateHaloGeometry(w: Int, h: Int) {
            if (w <= 0 || h <= 0) return
            val effectiveCover = if (coverSizePx > 0f) {
                coverSizePx
            } else {
                min(w, h) / CoverAuraMath.HALO_SCALE
            }
            radius = CoverAuraMath.haloRadius(effectiveCover)
            cx = w * 0.5f
            cy = h * 0.5f
            if (radius > 0f) {
                shaderMatrix.setScale(radius, radius)
                shaderMatrix.postTranslate(cx, cy)
                radialShader.setLocalMatrix(shaderMatrix)
            }
        }

        override fun onDraw(canvas: Canvas) {
            if (paint.alpha == 0 || radius <= 0f) return
            canvas.drawCircle(cx, cy, radius, paint)
        }
    }

    private class LyricsMaskRecyclerView(context: Context) : RecyclerView(context) {
        private var topDissolutionStrength: Float = 0f
        private var bottomDissolutionStrength: Float = 0f
        private var bottomClipOffsetPx: Float = 0f
        private val topFadePx: Float = 52f * resources.displayMetrics.density
        private val bottomFadePx: Float = 60f * resources.displayMetrics.density
        private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
        }
        private val topGradient = LinearGradient(
            0f, 0f, 0f, 1f,
            0xFFFFFFFF.toInt(), 0x00FFFFFF,
            Shader.TileMode.CLAMP
        )
        private val bottomGradient = LinearGradient(
            0f, 0f, 0f, 1f,
            0x00FFFFFF, 0xFFFFFFFF.toInt(),
            Shader.TileMode.CLAMP
        )
        private val topMatrix = Matrix()
        private val bottomMatrix = Matrix()

        init {
            setLayerType(LAYER_TYPE_HARDWARE, null)
        }

        fun setBottomClipOffsetPx(offsetPx: Float) {
            val clamped = offsetPx.coerceAtLeast(0f)
            if (abs(bottomClipOffsetPx - clamped) < 0.25f) return
            bottomClipOffsetPx = clamped
            invalidate()
        }

        fun setEdgeDissolutionStrengths(topStrength: Float, bottomStrength: Float) {
            val topClamped = topStrength.coerceIn(0f, 1f)
            val bottomClamped = bottomStrength.coerceIn(0f, 1f)
            if (topDissolutionStrength == topClamped && bottomDissolutionStrength == bottomClamped) return
            topDissolutionStrength = topClamped
            bottomDissolutionStrength = bottomClamped
            invalidate()
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN && bottomClipOffsetPx > 0f) {
                val visibleBottom = (height - bottomClipOffsetPx).coerceAtLeast(0f)
                if (ev.y > visibleBottom) return false
            }
            return super.dispatchTouchEvent(ev)
        }

        override fun dispatchDraw(canvas: Canvas) {
            val w = width
            val h = height
            if (w <= 0 || h <= 0) {
                super.dispatchDraw(canvas)
                return
            }
            val visibleBottom = (h - bottomClipOffsetPx).coerceIn(0f, h.toFloat())
            val saveCount = if (bottomClipOffsetPx > 0.5f) {
                canvas.save().also {
                    canvas.clipRect(0f, 0f, w.toFloat(), visibleBottom)
                }
            } else {
                -1
            }

            super.dispatchDraw(canvas)

            if (topDissolutionStrength > 0.01f && visibleBottom > 2f) {
                val bandH = topFadePx.coerceAtMost(visibleBottom * 0.25f)
                topMatrix.setScale(1f, bandH)
                topGradient.setLocalMatrix(topMatrix)
                maskPaint.shader = topGradient
                maskPaint.alpha = (topDissolutionStrength * 255f).toInt().coerceIn(0, 255)
                canvas.drawRect(0f, 0f, w.toFloat(), bandH, maskPaint)
            }
            if ((bottomDissolutionStrength > 0.01f || bottomClipOffsetPx > 0.5f) && visibleBottom > 2f) {
                val bandH = bottomFadePx.coerceAtMost(visibleBottom * 0.28f)
                val y0 = visibleBottom - bandH
                val effectiveStrength = if (bottomClipOffsetPx > 0.5f) {
                    max(bottomDissolutionStrength, 0.85f)
                } else {
                    bottomDissolutionStrength
                }
                bottomMatrix.setScale(1f, bandH)
                bottomMatrix.postTranslate(0f, y0)
                bottomGradient.setLocalMatrix(bottomMatrix)
                maskPaint.shader = bottomGradient
                maskPaint.alpha = (effectiveStrength * 255f).toInt().coerceIn(0, 255)
                canvas.drawRect(0f, y0, w.toFloat(), visibleBottom, maskPaint)
            }
            if (saveCount >= 0) {
                canvas.restoreToCount(saveCount)
            }
        }
    }

    private inner class LyricsFullscreenGrabberView(context: Context) : View(context) {
        private val capsuleWidthPx = 68f * density
        private val capsuleHeightPx = 18f * density
        private val barWidthPx = 40f * density
        private val barHeightPx = 4f * density
        private val barRadiusPx = barHeightPx * 0.5f
        private val capsuleGlass = LiquidGlassDrawable(
            context = context,
            cornerRadiusDp = 9f,
            rimWidthDp = 0.9f
        ).apply {
            setTintProfile(baseFraction = 0.42f, accentFraction = 0.16f, preferAccentGlow = false)
        }
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = LyricsFullscreenGrabberController.IDLE_BAR_COLOR
        }
        private val barRect = RectF()
        private var highlightFraction: Float = 0f

        init {
            isClickable = true
            isFocusable = true
            capsuleGlass.alpha = 0
        }

        fun setPalette(newPalette: CoverPalette) {
            capsuleGlass.setPalette(newPalette)
            capsuleGlass.setPureLiquidColor(newPalette.vividPrimary)
            invalidate()
        }

        fun setGlassTransparency(level: Float) {
            capsuleGlass.setContinuousTransparency(level)
            invalidate()
        }

        fun setAccessibilityFlags(flags: LiquidGlassDrawable.AccessibilityFlags) {
            capsuleGlass.setAccessibilityFlags(flags)
            invalidate()
        }

        fun setAmoledProgress(progress: Float) {
            capsuleGlass.setAmoledProgress(progress)
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w <= 0 || h <= 0) return
            val cx = w * 0.5f
            val cy = h * 0.5f
            val capHalfW = capsuleWidthPx * 0.5f
            val capHalfH = capsuleHeightPx * 0.5f
            capsuleGlass.setBounds(
                (cx - capHalfW).roundToInt(),
                (cy - capHalfH).roundToInt(),
                (cx + capHalfW).roundToInt(),
                (cy + capHalfH).roundToInt()
            )
            val barHalfW = barWidthPx * 0.5f
            val barHalfH = barHeightPx * 0.5f
            barRect.set(cx - barHalfW, cy - barHalfH, cx + barHalfW, cy + barHalfH)
        }

        private fun applyHighlightFraction(value: Float) {
            highlightFraction = value.coerceIn(0f, 1f)
            capsuleGlass.alpha = (highlightFraction * 255f).roundToInt().coerceIn(0, 255)
            invalidate()
        }

        private fun animateHighlight(target: Float) {
            val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context)
            if (reduced || !hostActive) {
                SpringAnimatorHelper.cancelSpring(this, CHANNEL_GRABBER_GLOW)
                applyHighlightFraction(target)
                return
            }
            val snappy = SpringAnimatorHelper.SPRING_SNAPPY
            SpringAnimatorHelper.animateSpring(
                key = this,
                start = highlightFraction,
                target = target.coerceIn(0f, 1f),
                stiffness = snappy.stiffness,
                dampingRatio = snappy.dampingRatio,
                channel = CHANNEL_GRABBER_GLOW,
                onUpdate = { v -> applyHighlightFraction(v) }
            )
        }

        override fun onDetachedFromWindow() {
            SpringAnimatorHelper.cancelSpring(this, CHANNEL_GRABBER_GLOW)
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            if (width <= 0 || height <= 0) return
            if (highlightFraction > 0.005f) {
                capsuleGlass.draw(canvas)
            }
            barPaint.color = LyricsRecyclerAdapter.LyricMotionMath.interpolateColor(
                LyricsFullscreenGrabberController.IDLE_BAR_COLOR,
                LyricsFullscreenGrabberController.ACTIVE_BAR_COLOR,
                highlightFraction
            )
            canvas.drawRoundRect(barRect, barRadiusPx, barRadiusPx, barPaint)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (visibility != VISIBLE || alpha <= 0.05f) return false
            val nowMs = SystemClock.elapsedRealtime()
            val travelPx = resolveGrabberTravelPx()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    SpringAnimatorHelper.cancelSpring(this@NowPlayingView, CHANNEL_LYRICS_FULLSCREEN)
                    lyricsGrabberController.onTouchDown(event.rawY, nowMs)
                    animateHighlight(1f)
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val p = lyricsGrabberController.onTouchMove(
                        rawY = event.rawY,
                        nowMs = nowMs,
                        travelDistancePx = travelPx,
                        touchSlopPx = touchSlop.toFloat()
                    )
                    applyLyricsFullscreenProgress(p)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    val isCancel = event.actionMasked == MotionEvent.ACTION_CANCEL
                    val prevFs = lyricsGrabberController.isFullscreen
                    val decision = lyricsGrabberController.onTouchRelease(
                        rawY = event.rawY,
                        isCancel = isCancel,
                        travelDistancePx = travelPx
                    )
                    animateHighlight(0f)
                    if (decision.wasTap) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        setLyricsFullscreenState(fullscreen = false, animate = true)
                    } else {
                        if (!isCancel && decision.targetFullscreen != prevFs) {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                        setLyricsFullscreenState(
                            fullscreen = decision.targetFullscreen,
                            animate = true,
                            initialVelocity = if (isCancel) 0f else decision.velocityProgressPerSec
                        )
                    }
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }

    private companion object {
        const val AUTO_RESUME_DELAY_MS = LyricMotionSpec.MANUAL_SCROLL_PAUSE_MS
        const val PREFS_NAME = "laguku_prefs"
        const val KEY_FAVORITES = "favorite_paths"
        const val CHANNEL_PLAY_DRAG = 21
        const val CHANNEL_AMOLED = 22
        const val CHANNEL_ARTIST_SLIDE = 23
        const val CHANNEL_COVER_DRAG = 25
        const val CHANNEL_POPOVER = 27
        const val CHANNEL_MODE_MORPH = 28
        const val CHANNEL_PLAY_SCALE_Y = 29
        const val CHANNEL_LYRICS_FULLSCREEN = 30
        const val CHANNEL_GRABBER_GLOW = 31
        const val CHANNEL_SWIPE_DISMISS = 32
        val SWIPE_DISMISS_EXIT_SPRING = SpringAnimatorHelper.springFromResponse(responseMs = 240f, dampingFraction = 1.0f)
    }
}
