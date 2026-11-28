package com.laguku.player.ui.motion

import android.annotation.SuppressLint
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import com.laguku.player.ui.glass.LiquidGlassDrawable

/**
 * Centralized Apple Liquid Glass press physics & optics animator:
 * - Scales compact icons/pills to 0.92f and wide cards/pills to 0.95f on ACTION_DOWN
 *   with snappy compression (500f / 0.72f) and elastic release (380f / 0.66f) to 1.0f.
 * - Drives pressFraction & fingertip touch coordinates into LiquidGlassDrawable with zero allocations.
 * - Clears default Material foreground ripple so glass refraction stays unobstructed.
 */
object LiquidGlassPressAnimator {

    enum class PressStyle(val pressedScaleX: Float, val pressedScaleY: Float) {
        COMPACT(COMPACT_PRESS_SCALE_X, COMPACT_PRESS_SCALE_Y),
        WIDE(WIDE_PRESS_SCALE_X, WIDE_PRESS_SCALE_Y)
    }

    const val COMPACT_PRESS_SCALE_X = 1.03f
    const val COMPACT_PRESS_SCALE_Y = 0.92f
    const val WIDE_PRESS_SCALE_X = 0.975f
    const val WIDE_PRESS_SCALE_Y = 0.955f
    const val REDUCED_MOTION_PRESS_ALPHA = 0.78f
    const val PRESS_STIFFNESS = 500f
    const val PRESS_DAMPING_RATIO = 0.72f
    const val RELEASE_STIFFNESS = 380f
    const val RELEASE_DAMPING_RATIO = 0.66f
    const val CHANNEL_PRESS_SCALE_X = 31
    const val CHANNEL_PRESS_OPTICS = 32
    const val CHANNEL_PRESS_SCALE_Y = 33
    const val CHANNEL_PRESS_ALPHA = 34
    const val CHANNEL_FINGERTIP_DECAY = 35

    /**
     * Pure JVM-testable state machine mirroring viscoelastic touch-driven compression & rebound.
     */
    class PressPhysicsState(
        val style: PressStyle = PressStyle.COMPACT,
        var reducedMotion: Boolean = false
    ) {
        var targetScaleX: Float = 1f
            private set
        var targetScaleY: Float = 1f
            private set
        var targetPressFraction: Float = 0f
            private set
        var targetAlpha: Float = 1f
            private set
        var activeStiffness: Float = RELEASE_STIFFNESS
            private set
        var activeDampingRatio: Float = RELEASE_DAMPING_RATIO
            private set
        var lastTouchX: Float = 0f
            private set
        var lastTouchY: Float = 0f
            private set

        fun onActionDown(x: Float, y: Float) {
            lastTouchX = x
            lastTouchY = y
            if (reducedMotion) {
                targetScaleX = 1f
                targetScaleY = 1f
                targetPressFraction = 0f
                targetAlpha = REDUCED_MOTION_PRESS_ALPHA
                activeStiffness = SpringAnimatorHelper.SPRING_REDUCED_MOTION.stiffness
                activeDampingRatio = SpringAnimatorHelper.SPRING_REDUCED_MOTION.dampingRatio
            } else {
                targetScaleX = style.pressedScaleX
                targetScaleY = style.pressedScaleY
                targetPressFraction = 1f
                targetAlpha = 1f
                activeStiffness = PRESS_STIFFNESS
                activeDampingRatio = PRESS_DAMPING_RATIO
            }
        }

        fun onActionMove(x: Float, y: Float) {
            lastTouchX = x
            lastTouchY = y
        }

        fun onActionUp() {
            targetScaleX = 1f
            targetScaleY = 1f
            targetPressFraction = 0f
            targetAlpha = 1f
            if (reducedMotion) {
                activeStiffness = SpringAnimatorHelper.SPRING_REDUCED_MOTION.stiffness
                activeDampingRatio = SpringAnimatorHelper.SPRING_REDUCED_MOTION.dampingRatio
            } else {
                activeStiffness = RELEASE_STIFFNESS
                activeDampingRatio = RELEASE_DAMPING_RATIO
            }
        }

        fun onActionCancel() {
            onActionUp()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun attach(
        view: View,
        style: PressStyle = PressStyle.COMPACT,
        glassDrawable: LiquidGlassDrawable? = null
    ) {
        view.foreground = null
        view.setOnTouchListener { v, event ->
            handleTouchEvent(v, event, style, glassDrawable)
            false
        }
    }

    fun handleTouchEvent(
        view: View,
        event: MotionEvent,
        style: PressStyle = PressStyle.COMPACT,
        glassDrawable: LiquidGlassDrawable? = null
    ) {
        val glass = glassDrawable ?: (view.background as? LiquidGlassDrawable)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                animatePressDown(view, style, glass, event.x, event.y)
            }
            MotionEvent.ACTION_MOVE -> {
                glass?.setPressTouchPosition(event.x, event.y)
                SpringAnimatorHelper.broadcastNeighborLightBleed(view, event.x, event.y, active = true)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                animatePressRelease(view, glass, event.x, event.y)
            }
        }
    }

    fun animatePressDown(
        view: View,
        style: PressStyle,
        glass: LiquidGlassDrawable?,
        touchX: Float,
        touchY: Float
    ) {
        if (SpringAnimatorHelper.isReducedMotionEnabled(view.context)) {
            SpringAnimatorHelper.cancelSpring(view, CHANNEL_PRESS_SCALE_X)
            SpringAnimatorHelper.cancelSpring(view, CHANNEL_PRESS_SCALE_Y)
            view.scaleX = 1f
            view.scaleY = 1f
            glass?.setPressState(0f, touchX, touchY)
            SpringAnimatorHelper.broadcastNeighborLightBleed(view, touchX, touchY, active = false)
            SpringAnimatorHelper.animateSpring(
                key = view,
                start = view.alpha,
                target = REDUCED_MOTION_PRESS_ALPHA,
                stiffness = SpringAnimatorHelper.SPRING_REDUCED_MOTION.stiffness,
                dampingRatio = SpringAnimatorHelper.SPRING_REDUCED_MOTION.dampingRatio,
                channel = CHANNEL_PRESS_ALPHA,
                onUpdate = { a -> view.alpha = a.coerceIn(0f, 1f) }
            )
            return
        }

        SpringAnimatorHelper.animateSpring(
            key = view,
            start = view.scaleX,
            target = style.pressedScaleX,
            stiffness = PRESS_STIFFNESS,
            dampingRatio = PRESS_DAMPING_RATIO,
            channel = CHANNEL_PRESS_SCALE_X,
            onUpdate = { sx -> view.scaleX = sx }
        )
        SpringAnimatorHelper.animateSpring(
            key = view,
            start = view.scaleY,
            target = style.pressedScaleY,
            stiffness = PRESS_STIFFNESS,
            dampingRatio = PRESS_DAMPING_RATIO,
            channel = CHANNEL_PRESS_SCALE_Y,
            onUpdate = { sy -> view.scaleY = sy }
        )
        if (glass != null) {
            SpringAnimatorHelper.cancelSpring(glass, CHANNEL_FINGERTIP_DECAY)
            glass.setPressTouchPosition(touchX, touchY)
            glass.setFingertipIllumination(touchX, touchY, 1f)
            SpringAnimatorHelper.animateSpring(
                key = glass,
                start = glass.getPressFraction(),
                target = 1f,
                stiffness = PRESS_STIFFNESS,
                dampingRatio = PRESS_DAMPING_RATIO,
                channel = CHANNEL_PRESS_OPTICS,
                onUpdate = { f -> glass.setPressState(f, syncIllumination = false) }
            )
        }
        SpringAnimatorHelper.broadcastNeighborLightBleed(view, touchX, touchY, active = true)
    }

    fun animatePressRelease(
        view: View,
        glass: LiquidGlassDrawable?,
        touchX: Float,
        touchY: Float
    ) {
        if (SpringAnimatorHelper.isReducedMotionEnabled(view.context)) {
            SpringAnimatorHelper.cancelSpring(view, CHANNEL_PRESS_SCALE_X)
            SpringAnimatorHelper.cancelSpring(view, CHANNEL_PRESS_SCALE_Y)
            view.scaleX = 1f
            view.scaleY = 1f
            if (glass != null) {
                SpringAnimatorHelper.cancelSpring(glass, CHANNEL_PRESS_OPTICS)
                SpringAnimatorHelper.cancelSpring(glass, CHANNEL_FINGERTIP_DECAY)
                glass.setPressState(0f, touchX, touchY)
            }
            SpringAnimatorHelper.broadcastNeighborLightBleed(view, touchX, touchY, active = false)
            SpringAnimatorHelper.animateSpring(
                key = view,
                start = view.alpha,
                target = 1f,
                stiffness = SpringAnimatorHelper.SPRING_REDUCED_MOTION.stiffness,
                dampingRatio = SpringAnimatorHelper.SPRING_REDUCED_MOTION.dampingRatio,
                channel = CHANNEL_PRESS_ALPHA,
                onUpdate = { a -> view.alpha = a.coerceIn(0f, 1f) }
            )
            return
        }

        SpringAnimatorHelper.animateSpring(
            key = view,
            start = view.scaleX,
            target = 1f,
            stiffness = RELEASE_STIFFNESS,
            dampingRatio = RELEASE_DAMPING_RATIO,
            channel = CHANNEL_PRESS_SCALE_X,
            onUpdate = { sx -> view.scaleX = sx }
        )
        SpringAnimatorHelper.animateSpring(
            key = view,
            start = view.scaleY,
            target = 1f,
            stiffness = RELEASE_STIFFNESS,
            dampingRatio = RELEASE_DAMPING_RATIO,
            channel = CHANNEL_PRESS_SCALE_Y,
            onUpdate = { sy -> view.scaleY = sy }
        )
        if (glass != null) {
            glass.setPressTouchPosition(touchX, touchY)
            SpringAnimatorHelper.animateSpring(
                key = glass,
                start = glass.getPressFraction(),
                target = 0f,
                stiffness = RELEASE_STIFFNESS,
                dampingRatio = RELEASE_DAMPING_RATIO,
                channel = CHANNEL_PRESS_OPTICS,
                onUpdate = { f -> glass.setPressState(f, syncIllumination = false) }
            )
            val decay = SpringAnimatorHelper.SPRING_FINGERTIP_DECAY
            SpringAnimatorHelper.animateSpring(
                key = glass,
                start = glass.getFingertipIlluminationIntensity(),
                target = 0f,
                stiffness = decay.stiffness,
                dampingRatio = decay.dampingRatio,
                channel = CHANNEL_FINGERTIP_DECAY,
                onUpdate = { glow -> glass.setFingertipIllumination(touchX, touchY, glow) }
            )
        }
        SpringAnimatorHelper.broadcastNeighborLightBleed(view, touchX, touchY, active = false)
    }
}
