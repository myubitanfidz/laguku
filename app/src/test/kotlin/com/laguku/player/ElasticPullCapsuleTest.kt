package com.laguku.player

import com.laguku.player.ui.glass.ElasticPullCapsuleView.ElasticPullMath
import com.laguku.player.ui.motion.SpringAnimatorHelper.SwipeDismissMath
import com.laguku.player.ui.player.NowPlayingView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI

class ElasticPullCapsuleTest {

    @Test
    fun rubberBand_isZeroAtOriginBoundedAndSymmetric() {
        assertEquals(0f, ElasticPullMath.computeRubberBand(0f, 100f), 0.0001f)
        assertEquals(0f, ElasticPullMath.computeRubberBand(50f, 0f), 0.0001f)

        val pos = ElasticPullMath.computeRubberBand(80f, 100f)
        val neg = ElasticPullMath.computeRubberBand(-80f, 100f)
        assertTrue(pos > 0f && pos < 80f)
        assertEquals(-pos, neg, 0.0001f)

        val huge = ElasticPullMath.computeRubberBand(10_000f, 100f)
        assertTrue(huge < 100f && huge > 95f)
    }

    @Test
    fun elasticWidth_tracksOneToOneUpToMaxPullAndDampsBeyondAndNegative() {
        val base = 120f
        val maxPull = 100f

        val atRest = ElasticPullMath.computeElasticWidth(0f, base, maxPull)
        assertEquals(base, atRest.widthPx, 0.0001f)
        assertEquals(0f, atRest.progress, 0.0001f)
        assertEquals(0f, atRest.overshootPx, 0.0001f)

        val midPull = ElasticPullMath.computeElasticWidth(60f, base, maxPull)
        assertEquals(base + 60f, midPull.widthPx, 0.0001f)
        assertEquals(0.6f, midPull.progress, 0.0001f)
        assertEquals(0f, midPull.overshootPx, 0.0001f)

        val overPull = ElasticPullMath.computeElasticWidth(160f, base, maxPull)
        assertEquals(1f, overPull.progress, 0.0001f)
        assertEquals(60f, overPull.overshootPx, 0.0001f)
        assertTrue(overPull.widthPx > base + maxPull && overPull.widthPx < base + 160f)

        val leftPull = ElasticPullMath.computeElasticWidth(-120f, base, maxPull)
        assertTrue(leftPull.widthPx < base && leftPull.widthPx >= base * 0.86f)
        assertEquals(0f, leftPull.progress, 0.0001f)
    }

    @Test
    fun resolveSteppedValue_snapsSleepTimerAndTempoAndClampsBounds() {
        // Sleep timer: 0..90 min, 5 min steps, 10px per step
        assertEquals(
            30f,
            ElasticPullMath.resolveSteppedValue(15f, dxPx = 30f, pixelsPerStep = 10f, step = 5f, minValue = 0f, maxValue = 90f),
            0.001f
        )
        assertEquals(
            90f,
            ElasticPullMath.resolveSteppedValue(70f, dxPx = 100f, pixelsPerStep = 10f, step = 5f, minValue = 0f, maxValue = 90f),
            0.001f
        )
        assertEquals(
            0f,
            ElasticPullMath.resolveSteppedValue(10f, dxPx = -100f, pixelsPerStep = 10f, step = 5f, minValue = 0f, maxValue = 90f),
            0.001f
        )

        // Vocal tempo: 0.75..1.50, 0.05 steps
        assertEquals(
            1.15f,
            ElasticPullMath.resolveSteppedValue(1.00f, dxPx = 30f, pixelsPerStep = 10f, step = 0.05f, minValue = 0.75f, maxValue = 1.50f),
            0.001f
        )
        assertEquals(
            0.75f,
            ElasticPullMath.resolveSteppedValue(0.85f, dxPx = -80f, pixelsPerStep = 10f, step = 0.05f, minValue = 0.75f, maxValue = 1.50f),
            0.001f
        )
    }

    @Test
    fun rollingBlurAndPreviews_respectCapsMidnightWrapAndReducedMotion() {
        assertEquals(0f, ElasticPullMath.computeRollingBlurPx(0f), 0.0001f)
        val midBlur = ElasticPullMath.computeRollingBlurPx(700f)
        assertTrue(midBlur in 0.9f..1.1f)
        assertEquals(2.0f, ElasticPullMath.computeRollingBlurPx(5_000f), 0.0001f)
        assertEquals(0f, ElasticPullMath.computeRollingBlurPx(5_000f, reducedMotion = true), 0.0001f)

        assertEquals("Nonaktif", ElasticPullMath.formatSleepTimerPreview(0, 22, 10))
        assertEquals("30 min \u2022 22:34", ElasticPullMath.formatSleepTimerPreview(30, 22, 4))
        assertEquals("30 min \u2022 00:15", ElasticPullMath.formatSleepTimerPreview(30, 23, 45))

        assertEquals("1.00\u00D7 \u2022 Normal", ElasticPullMath.formatTempoPreview(1.00f))
        assertEquals("0.85\u00D7 \u2022 Lambat", ElasticPullMath.formatTempoPreview(0.85f))
        assertEquals("1.25\u00D7 \u2022 Cepat", ElasticPullMath.formatTempoPreview(1.25f))
    }

    @Test
    fun swipeDismissMomentum_usesApple0998ProjectionAnd011FlickThreshold() {
        val threshold = 160f
        assertFalse(SwipeDismissMath.shouldDismissWithMomentum(dragDyPx = 20f, velocityYPxPerSec = 500f, thresholdPx = threshold))
        assertFalse(SwipeDismissMath.shouldDismissWithMomentum(dragDyPx = 60f, velocityYPxPerSec = 100f, thresholdPx = threshold))
        assertTrue(SwipeDismissMath.shouldDismissWithMomentum(dragDyPx = 160f, velocityYPxPerSec = 0f, thresholdPx = threshold))
        // 0.25 px/ms > 0.11 px/ms with >20% drag projects > 160px
        assertTrue(SwipeDismissMath.shouldDismissWithMomentum(dragDyPx = 45f, velocityYPxPerSec = 250f, thresholdPx = threshold))
    }

    @Test
    fun ambientMesh4Orbs_arePeriodicAcrossFullCycle() {
        val start = FloatArray(3)
        val end = FloatArray(3)
        for (idx in 0 until 4) {
            NowPlayingView.AmbientMeshMath.computeBlobCenterAndRadius(idx, 0f, 1080f, 2400f, start)
            NowPlayingView.AmbientMeshMath.computeBlobCenterAndRadius(idx, (2.0 * PI).toFloat(), 1080f, 2400f, end)
            assertEquals("Orb $idx X must wrap smoothly", start[0], end[0], 0.2f)
            assertEquals("Orb $idx Y must wrap smoothly", start[1], end[1], 0.2f)
            assertTrue("Orb $idx radius must be positive", start[2] > 100f)
        }
    }

    @Test
    fun mainActivityAndGradle_enforceZeroBitmapBackdropLazySheetsAndV2Version() {
        val mainSrc = File("src/main/kotlin/com/laguku/player/MainActivity.kt").readText()
        assertFalse(mainSrc.contains("backdropPrimary"))
        assertFalse(mainSrc.contains("backdropSecondary"))
        assertFalse(mainSrc.contains("createBlurredBackdrop"))
        assertTrue(mainSrc.contains("private var audioLabSheet: AudioLabSheetView? = null"))
        assertTrue(mainSrc.contains("private var utilitiesSheet: LibraryUtilitiesSheetView? = null"))
        assertTrue(mainSrc.contains("private var insightsSheet: InsightsSheetView? = null"))
        assertTrue(mainSrc.contains("private var tapToSyncSheet: TapToSyncSheetView? = null"))

        val gradleSrc = File("build.gradle.kts").readText()
        assertTrue(gradleSrc.contains("versionCode = 3"))
        assertTrue(gradleSrc.contains("versionName = \"2.0.0\""))
    }
}
