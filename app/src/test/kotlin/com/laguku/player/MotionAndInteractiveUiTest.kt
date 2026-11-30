package com.laguku.player

import com.laguku.player.data.PlaybackStateStore
import com.laguku.player.metadata.SongDisplayFormatter
import com.laguku.player.ui.glass.CoverPaletteExtractor
import com.laguku.player.ui.glass.InteractiveGlassScrubView
import com.laguku.player.ui.glass.LiquidGlassDrawable
import com.laguku.player.ui.library.LibraryView
import com.laguku.player.ui.motion.LiquidGlassPressAnimator
import com.laguku.player.ui.motion.PageMotionSpec
import com.laguku.player.ui.motion.SpringAnimatorHelper
import com.laguku.player.ui.player.LyricMotionSpec
import com.laguku.player.ui.player.LyricsRecyclerAdapter
import com.laguku.player.ui.player.NowPlayingView
import com.laguku.player.ui.player.VinylDiscVisualizerView
import com.laguku.player.ui.player.WaveformPillSeekBarView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.math.roundToInt

class MotionAndInteractiveUiTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun springSolver_convergesAtCalibratedApplePresetAcross60Hz120HzAndDroppedFrames() {
        assertEquals("apple", SpringAnimatorHelper.MOTION_PRESET)
        assertEquals(420f, SpringAnimatorHelper.SPRING_STIFFNESS, 0.0001f)
        assertEquals(0.80f, SpringAnimatorHelper.SPRING_DAMPING_RATIO, 0.0001f)
        assertEquals(0.96f, SpringAnimatorHelper.SPRING_PRESS_SCALE, 0.0001f)

        val stepsHz = listOf(1f / 60f, 1f / 120f, 0.05f)
        for (dt in stepsHz) {
            val solver = SpringAnimatorHelper.SpringSolver(
                value = 0f,
                target = 1f,
                stiffness = SpringAnimatorHelper.SPRING_STIFFNESS,
                dampingRatio = SpringAnimatorHelper.SPRING_DAMPING_RATIO
            )
            var settled = false
            var ticks = 0
            while (!settled && ticks < 400) {
                settled = solver.step(dt)
                ticks++
            }
            assertTrue("Solver must settle for dt=$dt", settled)
            assertEquals(1f, solver.value, 0.0001f)
            assertEquals(0f, solver.velocity, 0.0001f)
        }
    }

    @Test
    fun ios26SpringProfiles_exposeCalibratedConstantsAndConvergeAt60And120Hz() {
        assertEquals(145f, SpringAnimatorHelper.SPRING_FLUID_SCROLL.stiffness, 0.0001f)
        assertEquals(0.94f, SpringAnimatorHelper.SPRING_FLUID_SCROLL.dampingRatio, 0.0001f)
        assertEquals(280f, SpringAnimatorHelper.SPRING_LOUPE_GLIDE.stiffness, 0.0001f)
        assertEquals(0.84f, SpringAnimatorHelper.SPRING_LOUPE_GLIDE.dampingRatio, 0.0001f)
        assertEquals(320f, SpringAnimatorHelper.SPRING_MORPH_SHEET.stiffness, 0.0001f)
        assertEquals(0.86f, SpringAnimatorHelper.SPRING_MORPH_SHEET.dampingRatio, 0.0001f)

        val profiles = listOf(
            SpringAnimatorHelper.SPRING_FLUID_SCROLL,
            SpringAnimatorHelper.SPRING_LOUPE_GLIDE,
            SpringAnimatorHelper.SPRING_MORPH_SHEET
        )
        for (profile in profiles) {
            for (dt in listOf(1f / 60f, 1f / 120f)) {
                val solver = SpringAnimatorHelper.SpringSolver(
                    value = 0f,
                    target = 1f,
                    stiffness = profile.stiffness,
                    dampingRatio = profile.dampingRatio
                )
                var settled = false
                var ticks = 0
                while (!settled && ticks < 500) {
                    settled = solver.step(dt)
                    ticks++
                }
                assertTrue("Profile $profile must settle at dt=$dt", settled)
                assertEquals(1f, solver.value, 0.0001f)
                assertEquals(0f, solver.velocity, 0.0001f)
            }
        }
    }

    @Test
    fun scrubMath_handlesNearestSlotRubberBandAndDynamicWidth() {
        val centers = floatArrayOf(100f, 250f, 450f)
        val widths = floatArrayOf(80f, 120f, 100f)

        assertEquals(0, InteractiveGlassScrubView.ScrubMath.nearestSlotIndex(130f, centers))
        assertEquals(1, InteractiveGlassScrubView.ScrubMath.nearestSlotIndex(240f, centers))
        assertEquals(2, InteractiveGlassScrubView.ScrubMath.nearestSlotIndex(520f, centers))

        // In-bounds: strictly 1:1
        assertEquals(250f, InteractiveGlassScrubView.ScrubMath.computeRubberBand(250f, 100f, 450f, 20f), 0.0001f)

        // Out-of-bounds: damped overshoot bounded by maxOvershoot
        val leftOvershoot = InteractiveGlassScrubView.ScrubMath.computeRubberBand(0f, 100f, 450f, 20f)
        assertTrue(leftOvershoot < 100f && leftOvershoot > 80f)

        val rightOvershoot = InteractiveGlassScrubView.ScrubMath.computeRubberBand(900f, 100f, 450f, 20f)
        assertTrue(rightOvershoot > 450f && rightOvershoot < 470f)

        // Midpoint width interpolation between slot 0 (80) and slot 1 (120)
        val midWidth = InteractiveGlassScrubView.ScrubMath.interpolateSlotWidth(175f, centers, widths)
        assertEquals(100f, midWidth, 0.001f)
    }

    @Test
    fun lyricWindowMath_framesMultiLineBlocksAndComputesWholeBlockBlurTiers() {
        val viewportH = 700
        val threeLineBlockH = 260

        val topAnchor = LyricsRecyclerAdapter.LyricWindowMath.computeScrollTopOffset(
            viewportH, threeLineBlockH, PlaybackStateStore.LYRIC_ANCHOR_TOP, topSafeMargin = 40, bottomSafeMargin = 80
        )
        val optimalAnchor = LyricsRecyclerAdapter.LyricWindowMath.computeScrollTopOffset(
            viewportH, threeLineBlockH, PlaybackStateStore.LYRIC_ANCHOR_OPTIMAL, topSafeMargin = 40, bottomSafeMargin = 80
        )
        val centerAnchor = LyricsRecyclerAdapter.LyricWindowMath.computeScrollTopOffset(
            viewportH, threeLineBlockH, PlaybackStateStore.LYRIC_ANCHOR_CENTER, topSafeMargin = 40, bottomSafeMargin = 80
        )

        assertTrue(topAnchor < optimalAnchor && optimalAnchor < centerAnchor)
        assertTrue(centerAnchor + threeLineBlockH <= viewportH - 80)

        // Huge 4-line block clamps safely above bottom margin without clipping
        val tallBlockH = 560
        val tallOffset = LyricsRecyclerAdapter.LyricWindowMath.computeScrollTopOffset(
            viewportH, tallBlockH, PlaybackStateStore.LYRIC_ANCHOR_CENTER, topSafeMargin = 40, bottomSafeMargin = 80
        )
        assertTrue(tallOffset <= viewportH - 80 - tallBlockH)

        // Adaptive fade shrinks so multi-line active block stays sharp
        val defaultFade = 90
        val normalFade = LyricsRecyclerAdapter.LyricWindowMath.computeAdaptiveFadeLength(viewportH, 100, defaultFade)
        val tallFade = LyricsRecyclerAdapter.LyricWindowMath.computeAdaptiveFadeLength(viewportH, 520, defaultFade)
        assertEquals(defaultFade, normalFade)
        assertTrue(tallFade < defaultFade && tallFade >= defaultFade / 3)

        // Whole-block blur tiers: active = 0, neighbors = 1, rest = 2
        assertEquals(0, LyricsRecyclerAdapter.LyricWindowMath.computeBlurTier(4, 4, synced = true, selectionMode = false))
        assertEquals(1, LyricsRecyclerAdapter.LyricWindowMath.computeBlurTier(3, 4, synced = true, selectionMode = false))
        assertEquals(1, LyricsRecyclerAdapter.LyricWindowMath.computeBlurTier(5, 4, synced = true, selectionMode = false))
        assertEquals(2, LyricsRecyclerAdapter.LyricWindowMath.computeBlurTier(2, 4, synced = true, selectionMode = false))
    }

    @Test
    fun playbackStateStore_persistsLyricHighlightFractionAcrossReloads() {
        val file = File(tempFolder.root, "state.json")
        val store1 = PlaybackStateStore(file)
        assertEquals(PlaybackStateStore.LYRIC_ANCHOR_OPTIMAL, store1.getLyricHighlightFraction(), 0.0001f)

        store1.setLyricHighlightFraction(PlaybackStateStore.LYRIC_ANCHOR_TOP)
        assertEquals(PlaybackStateStore.LYRIC_ANCHOR_TOP, PlaybackStateStore(file).getLyricHighlightFraction(), 0.0001f)

        store1.setLyricHighlightFraction(PlaybackStateStore.LYRIC_ANCHOR_CENTER)
        assertEquals(PlaybackStateStore.LYRIC_ANCHOR_CENTER, PlaybackStateStore(file).getLyricHighlightFraction(), 0.0001f)
    }

    @Test
    fun lyricTunerState_startsCollapsedAndAutoCollapsesOnSave() {
        val state = NowPlayingView.LyricTunerState()
        assertFalse(state.isExpanded)

        assertTrue(state.toggle())
        assertTrue(state.isExpanded)

        state.onSavePressed()
        assertFalse(state.isExpanded)

        state.expand()
        assertTrue(state.isExpanded)
        state.onEnterLyricsMode()
        assertFalse(state.isExpanded)
    }

    @Test
    fun vinylDisc_runsAt15SecondsPerRevolution() {
        assertEquals(24f, VinylDiscVisualizerView.TARGET_DEG_PER_SEC, 0.0001f)
    }

    @Test
    fun lyricAnchorPaddingAndEmptyGuard_alignFirstLineAt36Percent() {
        assertEquals(0 to 0, LyricsRecyclerAdapter.LyricWindowMath.computeAnchorPadding(0, 0.36f))
        assertEquals(280 to 720, LyricsRecyclerAdapter.LyricWindowMath.computeAnchorPadding(1000, PlaybackStateStore.LYRIC_ANCHOR_TOP))
        assertEquals(360 to 640, LyricsRecyclerAdapter.LyricWindowMath.computeAnchorPadding(1000, PlaybackStateStore.LYRIC_ANCHOR_OPTIMAL))
        assertEquals(480 to 520, LyricsRecyclerAdapter.LyricWindowMath.computeAnchorPadding(1000, PlaybackStateStore.LYRIC_ANCHOR_CENTER))

        assertEquals(-1, LyricsRecyclerAdapter.LyricWindowMath.resolveInitialAnchorIndex(0, -1))
        assertEquals(-1, LyricsRecyclerAdapter.LyricWindowMath.resolveInitialAnchorIndex(0, 2))
        assertEquals(0, LyricsRecyclerAdapter.LyricWindowMath.resolveInitialAnchorIndex(12, -1))
        assertEquals(5, LyricsRecyclerAdapter.LyricWindowMath.resolveInitialAnchorIndex(12, 5))
    }

    @Test
    fun subPixelScrollAccumulator_withUnifiedLyricSpringConvergesToZeroResidualError() {
        assertEquals(120f, LyricsRecyclerAdapter.LyricMotionMath.LYRIC_SCROLL_STIFFNESS, 0.0001f)
        assertEquals(0.78f, LyricsRecyclerAdapter.LyricMotionMath.LYRIC_SCROLL_DAMPING_RATIO, 0.0001f)
        assertEquals(0.94f, LyricsRecyclerAdapter.LyricMotionMath.FOCUS_SCALE_MIN, 0.0001f)
        assertFalse(LyricsRecyclerAdapter.LyricMotionMath.HAS_ITEM_BACKGROUND)

        val adapter = LyricsRecyclerAdapter(onLineTap = { _, _ -> })
        adapter.startSpringScrollTarget(137.4f)
        var scrolledPx = 0
        var ticks = 0
        while (adapter.isScrollSpringActive() && ticks < 500) {
            scrolledPx += adapter.stepSpringScroll(1f / 60f)
            ticks++
        }
        assertFalse(adapter.isScrollSpringActive())
        assertEquals(137, scrolledPx)
        assertEquals(0f, adapter.subPixelRemainder, 0.0001f)
    }

    @Test
    fun lyricMotionSpec_exposesExactPhysicsConstantsStaggerWordSweepAndPause() {
        assertEquals(120f, LyricMotionSpec.SPRING_STIFFNESS, 0.0001f)
        assertEquals(0.78f, LyricMotionSpec.SPRING_DAMPING_RATIO, 0.0001f)
        assertEquals(0.36f, LyricMotionSpec.FOCUS_ANCHOR_FRACTION, 0.0001f)
        assertEquals(40L, LyricMotionSpec.STAGGER_STEP_MS)
        assertEquals(90L, LyricMotionSpec.STAGGER_MAX_MS)
        assertEquals(0.94f, LyricMotionSpec.INACTIVE_SCALE, 0.0001f)
        assertEquals(3.5f, LyricMotionSpec.MAX_DEPTH_BLUR_PX, 0.0001f)
        assertTrue(LyricMotionSpec.WORD_SWEEP_ENABLED)
        assertEquals(2_500L, LyricMotionSpec.MANUAL_SCROLL_PAUSE_MS)

        // Stagger applies only to rows below activeIndex (capped at 90ms)
        assertEquals(0L, LyricsRecyclerAdapter.LyricMotionMath.computeStaggerDelayMs(rowIndex = 1, activeIndex = 2))
        assertEquals(0L, LyricsRecyclerAdapter.LyricMotionMath.computeStaggerDelayMs(rowIndex = 2, activeIndex = 2))
        assertEquals(40L, LyricsRecyclerAdapter.LyricMotionMath.computeStaggerDelayMs(rowIndex = 3, activeIndex = 2))
        assertEquals(80L, LyricsRecyclerAdapter.LyricMotionMath.computeStaggerDelayMs(rowIndex = 4, activeIndex = 2))
        assertEquals(90L, LyricsRecyclerAdapter.LyricMotionMath.computeStaggerDelayMs(rowIndex = 5, activeIndex = 2))

        // Downward microLagY only affects rows below activeIndex
        assertEquals(0f, LyricsRecyclerAdapter.LyricMotionMath.computeInitialMicroLagY(1, 2, 120f, 3f), 0.0001f)
        assertTrue(LyricsRecyclerAdapter.LyricMotionMath.computeInitialMicroLagY(3, 2, 120f, 3f) > 0f)
        assertEquals(0f, LyricsRecyclerAdapter.LyricMotionMath.computeInitialMicroLagY(3, 2, 120f, 3f, reducedMotion = true), 0.0001f)

        // Word-by-word sweep progression
        val parsed = com.laguku.player.lyrics.LrcParser.parse("[00:01.00]<00:01.00>Hello <00:01.50>world")
        val words = parsed.lines.first().words
        val midProgress = LyricsRecyclerAdapter.LyricMotionMath.computeSweepCharProgress(
            textLength = parsed.lines.first().text.length,
            words = words,
            lineStartMs = 1_000L,
            lineEndMs = 2_500L,
            positionMs = 1_750L
        )
        assertTrue("Expected sweep midProgress inside line text, got $midProgress", midProgress > 6f && midProgress < 11f)
    }

    @Test
    fun lyricViewHolder_hasNoBackgroundDrawableFieldAndSetActiveIndexSkipsNotifyItemChanged() {
        val bgFields = LyricsRecyclerAdapter.LyricViewHolder::class.java.declaredFields.filter { field ->
            field.name.contains("Glass", ignoreCase = true) ||
                field.name.contains("Pill", ignoreCase = true) ||
                field.name.contains("Background", ignoreCase = true)
        }
        assertTrue("LyricViewHolder must not hold any pill/background drawable fields: $bgFields", bgFields.isEmpty())

        val adapter = LyricsRecyclerAdapter(onLineTap = { _, _ -> })
        val parsed = com.laguku.player.lyrics.LrcParser.parse("[00:01.00]Line 1\n[00:05.00]Line 2\n[00:10.00]Line 3")
        // Seed adapter state directly (RecyclerView's AdapterDataObservable throws NPE in JVM stub jar if any notify* is called)
        LyricsRecyclerAdapter::class.java.getDeclaredField("lines").apply {
            isAccessible = true
            set(adapter, parsed.lines)
        }
        LyricsRecyclerAdapter::class.java.getDeclaredField("synced").apply {
            isAccessible = true
            setBoolean(adapter, true)
        }

        // Must update activeIndex in-place without invoking notifyItemChanged / notifyItemRangeChanged
        adapter.setActiveIndex(1, recyclerView = null, autoScroll = false)
        assertEquals(1, adapter.getActiveIndex())
        adapter.setActiveIndex(2, recyclerView = null, autoScroll = false)
        assertEquals(2, adapter.getActiveIndex())
    }

    @Test
    fun scrubDwellController_commitsAfter240msWithoutDoubleTriggerOnRelease() {
        assertEquals(240L, InteractiveGlassScrubView.ScrubDwellController.DWELL_DELAY_MS)
        val controller = InteractiveGlassScrubView.ScrubDwellController()

        controller.onTouchDown(initialSelectedIndex = 0)
        assertTrue(controller.onHoverSlot(2, nowMs = 1_000L))

        // Before 240ms: dwell does not fire
        assertEquals(null, controller.onDwellTimeout(1_239L))
        assertFalse(controller.dwellCommitted)

        // At 240ms: dwell commits slot 2 once
        assertEquals(2, controller.onDwellTimeout(1_240L))
        assertTrue(controller.dwellCommitted)

        // Release on slot 2 must NOT double-trigger
        assertEquals(null, controller.onTouchUp(targetIndex = 2, isCancel = false))

        // Quick drag + release before 240ms commits once on UP
        controller.onTouchDown(initialSelectedIndex = 2)
        controller.onHoverSlot(1, nowMs = 2_000L)
        assertEquals(1, controller.onTouchUp(targetIndex = 1, isCancel = false))

        // Cancel never commits
        controller.onTouchDown(initialSelectedIndex = 1)
        controller.onHoverSlot(4, nowMs = 3_000L)
        assertEquals(null, controller.onTouchUp(targetIndex = 4, isCancel = true))
    }

    @Test
    fun navBarScrollMath_shrinksOnDownScrollAndExpandsOnUpScroll() {
        assertEquals(0.94f, LibraryView.NavBarScrollMath.COMPACT_SCALE, 0.0001f)

        // Down scroll past threshold compacts navbar
        assertTrue(LibraryView.NavBarScrollMath.resolveCompactState(currentlyCompact = false, dy = 24))
        // Small jitter preserves current compact state
        assertTrue(LibraryView.NavBarScrollMath.resolveCompactState(currentlyCompact = true, dy = -4))
        assertFalse(LibraryView.NavBarScrollMath.resolveCompactState(currentlyCompact = false, dy = 6))
        // Up scroll past threshold restores full navbar
        assertFalse(LibraryView.NavBarScrollMath.resolveCompactState(currentlyCompact = true, dy = -24))
    }

    @Test
    fun lyricsMorphSpec_resolvesMiniHeaderSecondaryDockAndDissolutionStates() {
        assertEquals(44f, NowPlayingView.LyricsMorphSpec.MINI_COVER_SIZE_DP, 0.0001f)
        assertEquals(10f, NowPlayingView.LyricsMorphSpec.MINI_COVER_CORNER_RADIUS_DP, 0.0001f)
        assertEquals(16f, NowPlayingView.LyricsMorphSpec.MINI_TITLE_SIZE_SP, 0.0001f)
        assertEquals(13f, NowPlayingView.LyricsMorphSpec.MINI_ARTIST_SIZE_SP, 0.0001f)
        assertEquals(0.68f, NowPlayingView.LyricsMorphSpec.MINI_ARTIST_ALPHA, 0.0001f)
        assertEquals(340f, NowPlayingView.LyricsMorphSpec.MORPH_RESPONSE_MS, 0.0001f)
        assertEquals(0.88f, NowPlayingView.LyricsMorphSpec.MORPH_DAMPING_FRACTION, 0.0001f)
        assertEquals(0.70f, NowPlayingView.LyricsMorphSpec.LYRICS_VIEWPORT_TARGET_FRACTION, 0.0001f)
        assertEquals(SpringAnimatorHelper.SPRING_SMOOTH.dampingRatio, NowPlayingView.LyricsMorphSpec.MORPH_DAMPING_FRACTION, 0.0001f)

        val coverChrome = NowPlayingView.LyricsMorphSpec.resolveChromeState(NowPlayingView.DisplayMode.FULL_COVER)
        assertFalse(coverChrome.showMiniHeader)
        assertTrue(coverChrome.showPassiveHeader)
        assertTrue(coverChrome.showDockTrackRow)
        assertTrue(coverChrome.showSecondaryDockRow)
        assertTrue(coverChrome.showCenterCover)

        val discChrome = NowPlayingView.LyricsMorphSpec.resolveChromeState(NowPlayingView.DisplayMode.VINYL_DISC)
        assertFalse(discChrome.showMiniHeader)
        assertTrue(discChrome.showSecondaryDockRow)
        assertTrue(discChrome.showVinylDisc)

        val lyricsChrome = NowPlayingView.LyricsMorphSpec.resolveChromeState(NowPlayingView.DisplayMode.LYRICS_FOCUS)
        assertTrue(lyricsChrome.showMiniHeader)
        assertFalse(lyricsChrome.showPassiveHeader)
        assertFalse(lyricsChrome.showDockTrackRow)
        assertFalse(lyricsChrome.showSecondaryDockRow)
        assertTrue(lyricsChrome.showLyricsStage)

        val zenLyricsChrome = NowPlayingView.LyricsMorphSpec.resolveChromeState(NowPlayingView.DisplayMode.LYRICS_FOCUS, zenMode = true)
        assertFalse(zenLyricsChrome.showMiniHeader)

        val emptyEdge = NowPlayingView.LyricsMorphSpec.computeEdgeDissolutionAlphas(0, 500, 100f, hasLines = false)
        assertEquals(0f to 0f, emptyEdge)
        val topEdge = NowPlayingView.LyricsMorphSpec.computeEdgeDissolutionAlphas(0, 500, 100f, hasLines = true)
        assertEquals(0f, topEdge.first, 0.0001f)
        assertEquals(1f, topEdge.second, 0.0001f)
        val midEdge = NowPlayingView.LyricsMorphSpec.computeEdgeDissolutionAlphas(200, 500, 100f, hasLines = true)
        assertEquals(1f, midEdge.first, 0.0001f)
        assertEquals(1f, midEdge.second, 0.0001f)
        val bottomEdge = NowPlayingView.LyricsMorphSpec.computeEdgeDissolutionAlphas(500, 500, 100f, hasLines = true)
        assertEquals(1f, bottomEdge.first, 0.0001f)
        assertEquals(0f, bottomEdge.second, 0.0001f)
    }

    @Test
    fun ambientMeshMath_extracts3ColorsEnforces7To1ContrastAndGatesLifecycle() {
        assertEquals(20f, NowPlayingView.AmbientMeshMath.MESH_CYCLE_SECONDS, 0.0001f)
        assertEquals(7.0, NowPlayingView.AmbientMeshMath.MIN_TEXT_CONTRAST_RATIO, 0.0001)

        // Fallback on empty pixels uses dark glass mesh palette
        val fallback = NowPlayingView.AmbientMeshMath.extractMeshPaletteFromPixels(IntArray(0))
        assertEquals(NowPlayingView.AmbientMeshMath.defaultMeshPalette(), fallback)

        // Multi-color cover extracts 3 distinct palette blobs
        val vividPixels = IntArray(90) { i ->
            when (i % 3) {
                0 -> 0xFF1E88E5.toInt()
                1 -> 0xFFE53935.toInt()
                else -> 0xFF43A047.toInt()
            }
        }
        val extracted = NowPlayingView.AmbientMeshMath.extractMeshPaletteFromPixels(vividPixels)
        assertTrue(extracted.primaryBlob != extracted.secondaryBlob)
        assertTrue(extracted.secondaryBlob != extracted.tertiaryBlob)

        // Pure white worst-case cover still enforces >= 7.0:1 contrast with white text
        val whitePixels = IntArray(64) { 0xFFFFFFFF.toInt() }
        val whiteMesh = NowPlayingView.AmbientMeshMath.extractMeshPaletteFromPixels(whitePixels)
        val veilAlpha = NowPlayingView.AmbientMeshMath.computeAdaptiveVeilAlpha(
            whiteMesh.averageLuminance,
            whiteMesh.primaryBlob,
            whiteMesh.secondaryBlob,
            whiteMesh.tertiaryBlob
        )
        val dimmedWhite = NowPlayingView.AmbientMeshMath.blendColorOverBlack(0xFFFFFFFF.toInt(), veilAlpha)
        assertTrue(
            NowPlayingView.AmbientMeshMath.computeContrastRatio(0xFFFFFFFF.toInt(), dimmedWhite) >= 7.0
        )

        // 20s periodic harmonic orbit returns cleanly across full cycle 0..2*PI
        val startPos = FloatArray(3)
        val midPos = FloatArray(3)
        val endPos = FloatArray(3)
        NowPlayingView.AmbientMeshMath.computeBlobCenterAndRadius(0, 0f, 1080f, 2400f, startPos)
        NowPlayingView.AmbientMeshMath.computeBlobCenterAndRadius(0, Math.PI.toFloat(), 1080f, 2400f, midPos)
        NowPlayingView.AmbientMeshMath.computeBlobCenterAndRadius(0, (2.0 * Math.PI).toFloat(), 1080f, 2400f, endPos)
        assertEquals(startPos[0], endPos[0], 0.1f)
        assertEquals(startPos[1], endPos[1], 0.1f)
        assertTrue(kotlin.math.abs(startPos[0] - midPos[0]) > 50f)

        // Lifecycle gating for ambient mesh and word sweep
        assertTrue(NowPlayingView.AmbientMeshMath.shouldAnimateAmbient(true, true, true, false, 1f))
        assertFalse(NowPlayingView.AmbientMeshMath.shouldAnimateAmbient(false, true, true, false, 1f))
        assertFalse(NowPlayingView.AmbientMeshMath.shouldAnimateAmbient(true, false, true, false, 1f))
        assertFalse(NowPlayingView.AmbientMeshMath.shouldAnimateAmbient(true, true, false, false, 1f))
        assertFalse(NowPlayingView.AmbientMeshMath.shouldAnimateAmbient(true, true, true, true, 1f))
        assertFalse(NowPlayingView.AmbientMeshMath.shouldAnimateAmbient(true, true, true, false, 0f))

        assertTrue(
            NowPlayingView.AmbientMeshMath.shouldAnimateWordSweep(
                isPlaying = true,
                isPlayerVisible = true,
                isHostActive = true,
                mode = NowPlayingView.DisplayMode.LYRICS_FOCUS,
                synced = true,
                animatorDurationScale = 1f
            )
        )
        assertFalse(
            NowPlayingView.AmbientMeshMath.shouldAnimateWordSweep(
                isPlaying = false,
                isPlayerVisible = true,
                isHostActive = true,
                mode = NowPlayingView.DisplayMode.LYRICS_FOCUS,
                synced = true,
                animatorDurationScale = 1f
            )
        )
        assertFalse(
            NowPlayingView.AmbientMeshMath.shouldAnimateWordSweep(
                isPlaying = true,
                isPlayerVisible = true,
                isHostActive = true,
                mode = NowPlayingView.DisplayMode.FULL_COVER,
                synced = true,
                animatorDurationScale = 1f
            )
        )
        assertFalse(
            NowPlayingView.AmbientMeshMath.shouldAnimateWordSweep(
                isPlaying = true,
                isPlayerVisible = true,
                isHostActive = false,
                mode = NowPlayingView.DisplayMode.LYRICS_FOCUS,
                synced = true,
                animatorDurationScale = 1f
            )
        )
    }

    @Test
    fun interludeDotsMath_detectsIntroAndBetweenLine4000msGapsAndProgressiveDotFills() {
        assertEquals(4_000L, LyricsRecyclerAdapter.InterludeDotsMath.INTERLUDE_THRESHOLD_MS)
        assertEquals(3, LyricsRecyclerAdapter.InterludeDotsMath.DOT_COUNT)
        assertEquals(8f, LyricsRecyclerAdapter.InterludeDotsMath.DOT_DIAMETER_DP, 0.0001f)
        assertEquals(10f, LyricsRecyclerAdapter.InterludeDotsMath.DOT_GAP_DP, 0.0001f)

        val lines = listOf(
            com.laguku.player.model.LyricLine(timestampMs = 6_000L, text = "Intro arrives", endMs = 8_000L),
            com.laguku.player.model.LyricLine(timestampMs = 10_500L, text = "Short gap", endMs = 12_000L),
            com.laguku.player.model.LyricLine(timestampMs = 18_000L, text = "After long interlude", endMs = 20_000L)
        )

        // Intro >= 4000ms active with linear 0..1 progress
        val introHalf = LyricsRecyclerAdapter.InterludeDotsMath.resolveInterludeState(lines, positionMs = 3_000L)
        assertTrue(introHalf.active)
        assertTrue(introHalf.isIntro)
        assertEquals(0, introHalf.anchorRowIndex)
        assertEquals(0.5f, introHalf.progress, 0.001f)

        // Short 2500ms gap between lines 0 and 1 must NOT trigger dots
        val shortGap = LyricsRecyclerAdapter.InterludeDotsMath.resolveInterludeState(lines, positionMs = 9_000L)
        assertFalse(shortGap.active)

        // Long 6000ms gap between lines 1 and 2 triggers between-line interlude
        val longMid = LyricsRecyclerAdapter.InterludeDotsMath.resolveInterludeState(lines, positionMs = 15_000L)
        assertTrue(longMid.active)
        assertFalse(longMid.isIntro)
        assertEquals(1, longMid.anchorRowIndex)
        assertEquals(0.5f, longMid.progress, 0.001f)

        // Progressive 3-dot fill light across countdown
        val d0Start = LyricsRecyclerAdapter.InterludeDotsMath.computeDotFillAlpha(0, 0f)
        val d0Full = LyricsRecyclerAdapter.InterludeDotsMath.computeDotFillAlpha(0, 0.34f)
        val d1Half = LyricsRecyclerAdapter.InterludeDotsMath.computeDotFillAlpha(1, 0.50f)
        val d2End = LyricsRecyclerAdapter.InterludeDotsMath.computeDotFillAlpha(2, 1.00f)
        assertTrue(d0Full > d0Start)
        assertTrue(d1Half in 0.50f..0.75f)
        assertEquals(1.0f, d2End, 0.001f)
    }

    @Test
    fun horizontalSwipeCommitController_commitsTrackChangeOnlyOnReleaseAndAllowsCancelByReturningOrActionCancel() {
        val controller = NowPlayingView.HorizontalSwipeCommitController()
        val slopPx = 16f
        val thresholdPx = 150f
        val maxOffsetPx = 210f
        var navCount = 0
        var lastDir = 0
        val dispatchRelease: (Int) -> Unit = { dir ->
            if (dir != 0) {
                navCount++
                lastDir = dir
            }
        }

        // 1. ACTION_MOVE past threshold while finger still held down -> visual translationX updates, 0 track changes
        controller.onDown(x = 500f, y = 400f, nowMs = 1_000L)
        assertFalse(controller.onMove(x = 300f, y = 402f, nowMs = 1_040L, touchSlopPx = slopPx, swipeThresholdPx = thresholdPx, maxOffsetPx = maxOffsetPx))
        assertEquals(NowPlayingView.HorizontalSwipeCommitController.GestureState.HORIZONTAL_DRAG, controller.state)
        assertTrue("Expected rubber-band negative translationX, got ${controller.translationX}", controller.translationX < 0f)
        assertEquals(0, controller.committedDirection)
        assertEquals(0, navCount)

        // 2. Slide back to center before ACTION_UP -> neutral on release, 0 track changes
        assertFalse(controller.onMove(x = 492f, y = 401f, nowMs = 1_120L, touchSlopPx = slopPx, swipeThresholdPx = thresholdPx, maxOffsetPx = maxOffsetPx))
        dispatchRelease(controller.onRelease(x = 492f, isCancel = false, swipeThresholdPx = thresholdPx))
        assertEquals(0, controller.committedDirection)
        assertEquals(0f, controller.translationX, 0.0001f)
        assertEquals(0, navCount)

        // 3a. ACTION_UP outside threshold (swipe left -> next (+1) exactly once)
        controller.onDown(x = 500f, y = 400f, nowMs = 2_000L)
        controller.onMove(x = 460f, y = 400f, nowMs = 2_020L, touchSlopPx = slopPx, swipeThresholdPx = thresholdPx, maxOffsetPx = maxOffsetPx)
        controller.onMove(x = 310f, y = 400f, nowMs = 2_080L, touchSlopPx = slopPx, swipeThresholdPx = thresholdPx, maxOffsetPx = maxOffsetPx)
        assertEquals(0, navCount) // Still held -> 0 changes
        dispatchRelease(controller.onRelease(x = 310f, isCancel = false, swipeThresholdPx = thresholdPx))
        assertEquals(1, navCount)
        assertEquals(1, lastDir)
        assertEquals(0f, controller.translationX, 0.0001f)

        // 3b. ACTION_UP outside threshold (swipe right -> previous (-1) exactly once)
        navCount = 0
        lastDir = 0
        controller.onDown(x = 500f, y = 400f, nowMs = 3_000L)
        controller.onMove(x = 690f, y = 400f, nowMs = 3_080L, touchSlopPx = slopPx, swipeThresholdPx = thresholdPx, maxOffsetPx = maxOffsetPx)
        assertEquals(0, navCount)
        dispatchRelease(controller.onRelease(x = 690f, isCancel = false, swipeThresholdPx = thresholdPx))
        assertEquals(1, navCount)
        assertEquals(-1, lastDir)

        // 4. ACTION_CANCEL never triggers track change even when past threshold
        navCount = 0
        lastDir = 0
        controller.onDown(x = 500f, y = 400f, nowMs = 4_000L)
        controller.onMove(x = 280f, y = 400f, nowMs = 4_080L, touchSlopPx = slopPx, swipeThresholdPx = thresholdPx, maxOffsetPx = maxOffsetPx)
        dispatchRelease(controller.onRelease(x = 280f, isCancel = true, swipeThresholdPx = thresholdPx))
        assertEquals(0, navCount)
        assertEquals(0, controller.committedDirection)
        assertEquals(0f, controller.translationX, 0.0001f)

        // 5. Fast outward fling triggers next once on release; PlayLoupeController slide-back cancels cleanly
        navCount = 0
        lastDir = 0
        controller.onDown(x = 500f, y = 400f, nowMs = 5_000L)
        controller.onMove(x = 460f, y = 400f, nowMs = 5_020L, touchSlopPx = slopPx, swipeThresholdPx = thresholdPx, maxOffsetPx = maxOffsetPx)
        controller.onMove(x = 420f, y = 400f, nowMs = 5_040L, touchSlopPx = slopPx, swipeThresholdPx = thresholdPx, maxOffsetPx = maxOffsetPx) // -2000 px/s outward
        assertEquals(0, navCount)
        dispatchRelease(controller.onRelease(x = 420f, isCancel = false, swipeThresholdPx = thresholdPx))
        assertEquals(1, navCount)
        assertEquals(1, lastDir)

        val playCtrl = NowPlayingView.PlayLoupeController()
        playCtrl.onTouchDown()
        playCtrl.onDragMove(rawDxPx = 150f, thresholdPx = 120f, maxOffsetPx = 180f, nowMs = 6_000L)
        assertEquals(1, playCtrl.activeDirection)
        playCtrl.onDragMove(rawDxPx = 12f, thresholdPx = 120f, maxOffsetPx = 180f, nowMs = 6_400L)
        assertEquals(0, playCtrl.activeDirection)
        assertEquals(0, playCtrl.onTouchUp(wasDragging = true, isCancel = false))
    }

    @Test
    fun metadataGlassSpec_usesCalibratedTypographyAndThinRim() {
        assertEquals(18f, NowPlayingView.MetadataGlassSpec.TITLE_SIZE_SP, 0.0001f)
        assertEquals(14f, NowPlayingView.MetadataGlassSpec.ARTIST_SIZE_SP, 0.0001f)
        assertEquals(0.72f, NowPlayingView.MetadataGlassSpec.ARTIST_ALPHA, 0.0001f)
        assertEquals(1.0f, NowPlayingView.MetadataGlassSpec.RIM_WIDTH_DP, 0.0001f)
        assertEquals(18f, NowPlayingView.MetadataGlassSpec.CORNER_RADIUS_DP, 0.0001f)
        assertEquals((0.72f * 255f).roundToInt(), (NowPlayingView.MetadataGlassSpec.ARTIST_TEXT_COLOR ushr 24) and 0xFF)
        assertEquals(0xFFFFFF, NowPlayingView.MetadataGlassSpec.ARTIST_TEXT_COLOR and 0x00FFFFFF)
    }

    @Test
    fun activeTrackMetadata_hasZeroDarkBoxAndMovesTrackInfoIntoPopover() {
        val npSource = File("src/main/kotlin/com/laguku/player/ui/player/NowPlayingView.kt").readText()
        assertFalse(npSource.contains("metadataGlass"))
        assertFalse(npSource.contains("qualityBadgeGlass"))
        assertFalse(npSource.contains("private val passiveHeader"))
        assertFalse(npSource.contains("dockIconGlassFav"))
        assertFalse(npSource.contains("dockIconGlassQueue"))
        assertFalse(npSource.contains("abTempoRow"))
        assertFalse(npSource.contains("private val secondaryDockRow"))
        assertTrue(npSource.contains("metadataBlock.apply {\n            orientation = LinearLayout.VERTICAL\n            background = null") || npSource.contains("metadataBlock.apply {\r\n            orientation = LinearLayout.VERTICAL\r\n            background = null"))
        assertTrue(npSource.contains("popoverTrackInfoBlock"))
        assertTrue(npSource.contains("utilityPopoverContent.addView(\n            popoverTrackInfoBlock") || npSource.contains("utilityPopoverContent.addView(\r\n            popoverTrackInfoBlock"))

        val onTrackChangedBody = npSource.substringAfter("fun onTrackChanged(").substringBefore("private fun triggerTrackNavigation")
        assertFalse(onTrackChangedBody.contains("background"))
        assertFalse(onTrackChangedBody.contains("setBackground"))
        assertFalse(onTrackChangedBody.contains("GradientDrawable"))

        val renderBadgeBody = npSource.substringAfter("private fun renderQualityBadge(").substringBefore("fun isModalOpen")
        assertFalse(renderBadgeBody.contains("background"))
        assertFalse(renderBadgeBody.contains("setBackground"))
        assertFalse(renderBadgeBody.contains("GradientDrawable"))

        val lvSource = File("src/main/kotlin/com/laguku/player/ui/library/LibraryView.kt").readText()
        val updateMiniBody = lvSource.substringAfter("fun updateMiniPlayer(").substringBefore("fun updateMiniPlayerProgress")
        assertFalse(updateMiniBody.contains("background"))
        assertFalse(updateMiniBody.contains("setBackground"))
        assertFalse(updateMiniBody.contains("GradientDrawable"))
    }

    @Test
    fun utilityMenuState_opensClosesAndReportsAllFiveActiveIndicators() {
        val state = NowPlayingView.UtilityMenuState()
        assertFalse(state.isOpen)
        state.open()
        assertTrue(state.isOpen)
        state.close()
        assertFalse(state.isOpen)

        assertFalse(NowPlayingView.UtilityMenuState.hasActiveIndicator(dspActive = false, timerActive = false, amoledEnabled = false, abLoopActive = false, customTempoActive = false))
        assertTrue(NowPlayingView.UtilityMenuState.hasActiveIndicator(dspActive = true, timerActive = false, amoledEnabled = false))
        assertTrue(NowPlayingView.UtilityMenuState.hasActiveIndicator(dspActive = false, timerActive = true, amoledEnabled = false))
        assertTrue(NowPlayingView.UtilityMenuState.hasActiveIndicator(dspActive = false, timerActive = false, amoledEnabled = true))
        assertTrue(NowPlayingView.UtilityMenuState.hasActiveIndicator(dspActive = false, timerActive = false, amoledEnabled = false, abLoopActive = true))
        assertTrue(NowPlayingView.UtilityMenuState.hasActiveIndicator(dspActive = false, timerActive = false, amoledEnabled = false, customTempoActive = true))

        assertEquals(0.92f, NowPlayingView.UtilityPopoverSpec.INITIAL_SCALE, 0.0001f)
        assertEquals(0.88f, NowPlayingView.UtilityPopoverSpec.SPRING_DAMPING_RATIO, 0.0001f)
        assertFalse(NowPlayingView.UtilityPopoverSpec.USES_INNER_GLASS)
        assertEquals(listOf("AUDIO_LAB", "SLEEP_TIMER", "AMOLED_MODE", "AB_LOOP", "PLAYBACK_SPEED"), NowPlayingView.UtilityPopoverSpec.CONTROLS)
        assertTrue(NowPlayingView.UtilityPopoverSpec.shouldOpenUpwardFromTrigger(NowPlayingView.DisplayMode.FULL_COVER))
        assertTrue(NowPlayingView.UtilityPopoverSpec.shouldOpenUpwardFromTrigger(NowPlayingView.DisplayMode.VINYL_DISC))
        assertFalse(NowPlayingView.UtilityPopoverSpec.shouldOpenUpwardFromTrigger(NowPlayingView.DisplayMode.LYRICS_FOCUS))
    }

    @Test
    fun nowPlaying_hasEmptyTopHeaderAndContextualUtilityTriggerWithZeroInnerGlass() {
        val npSource = File("src/main/kotlin/com/laguku/player/ui/player/NowPlayingView.kt").readText()
        assertFalse(npSource.contains("labPill"))
        assertFalse(npSource.contains("timerPill"))
        assertFalse(npSource.contains("amoledPill"))
        assertFalse(npSource.contains("topHeaderFrame"))
        assertTrue(npSource.contains("showUtilitiesMenu"))
        assertTrue(npSource.contains("utilityTrigger"))
        assertTrue(npSource.contains("utilityTriggerPill"))
        assertTrue(npSource.contains("dockUtilitySpacer"))
        assertTrue(npSource.contains("positionUtilityPopoverCard"))
        assertTrue(npSource.contains("utilityPopoverCard"))
    }

    @Test
    fun coverAura_decaysToZeroBeforeHaloEdge() {
        assertEquals(0.24f, NowPlayingView.CoverAuraMath.alphaAt(0f), 0.0001f)
        assertEquals(0.09f, NowPlayingView.CoverAuraMath.alphaAt(0.50f), 0.0001f)
        assertEquals(0.02f, NowPlayingView.CoverAuraMath.alphaAt(0.78f), 0.0001f)
        assertEquals(0f, NowPlayingView.CoverAuraMath.alphaAt(1f), 0.0001f)
        assertTrue(NowPlayingView.CoverAuraMath.alphaAt(0.90f) < 0.02f)

        var prev = NowPlayingView.CoverAuraMath.alphaAt(0f)
        for (i in 1..20) {
            val next = NowPlayingView.CoverAuraMath.alphaAt(i / 20f)
            assertTrue("Expected strictly decreasing aura alpha at step $i", next < prev)
            prev = next
        }

        assertEquals(80f, NowPlayingView.CoverAuraMath.haloRadius(100f), 0.0001f)
        assertTrue(NowPlayingView.CoverAuraMath.auraCanvasSizePx(100f) >= 162)
        assertEquals(0, (NowPlayingView.CoverAuraMath.gradientColors().last() ushr 24) and 0xFF)
        assertEquals(0, NowPlayingView.CoverAuraMath.auraPaintAlpha(1f))
        assertEquals(255, NowPlayingView.CoverAuraMath.auraPaintAlpha(0f))
    }

    @Test
    fun coverArt_hasNoBoxShadowElevation() {
        val npSource = File("src/main/kotlin/com/laguku/player/ui/player/NowPlayingView.kt").readText()
        val stageBody = npSource.substringAfter("private fun buildCenterStage(").substringBefore("vinylDiscView.apply")
        assertFalse(Regex("""elevation\s*=\s*[1-9]""").containsMatchIn(stageBody))
        assertTrue(stageBody.contains("coverAuraView"))
    }

    @Test
    fun liquidGlassPressAnimator_appliesViscoelasticSquishReboundAndReduceMotionAlpha() {
        assertEquals(1.03f, LiquidGlassPressAnimator.COMPACT_PRESS_SCALE_X, 0.0001f)
        assertEquals(0.92f, LiquidGlassPressAnimator.COMPACT_PRESS_SCALE_Y, 0.0001f)
        assertEquals(0.975f, LiquidGlassPressAnimator.WIDE_PRESS_SCALE_X, 0.0001f)
        assertEquals(0.955f, LiquidGlassPressAnimator.WIDE_PRESS_SCALE_Y, 0.0001f)
        assertEquals(0.78f, LiquidGlassPressAnimator.REDUCED_MOTION_PRESS_ALPHA, 0.0001f)
        assertEquals(500f, LiquidGlassPressAnimator.PRESS_STIFFNESS, 0.0001f)
        assertEquals(0.72f, LiquidGlassPressAnimator.PRESS_DAMPING_RATIO, 0.0001f)
        assertEquals(380f, LiquidGlassPressAnimator.RELEASE_STIFFNESS, 0.0001f)
        assertEquals(0.66f, LiquidGlassPressAnimator.RELEASE_DAMPING_RATIO, 0.0001f)

        for ((style, expectedX, expectedY) in listOf(
            Triple(LiquidGlassPressAnimator.PressStyle.COMPACT, 1.03f, 0.92f),
            Triple(LiquidGlassPressAnimator.PressStyle.WIDE, 0.975f, 0.955f)
        )) {
            val state = LiquidGlassPressAnimator.PressPhysicsState(style, reducedMotion = false)
            state.onActionDown(42f, 18f)
            assertEquals(expectedX, state.targetScaleX, 0.0001f)
            assertEquals(expectedY, state.targetScaleY, 0.0001f)
            assertEquals(1f, state.targetPressFraction, 0.0001f)
            assertEquals(1f, state.targetAlpha, 0.0001f)

            val downSolverX = SpringAnimatorHelper.SpringSolver(
                value = 1f,
                target = state.targetScaleX,
                stiffness = state.activeStiffness,
                dampingRatio = state.activeDampingRatio
            )
            val downSolverY = SpringAnimatorHelper.SpringSolver(
                value = 1f,
                target = state.targetScaleY,
                stiffness = state.activeStiffness,
                dampingRatio = state.activeDampingRatio
            )
            var ticks = 0
            while ((!downSolverX.step(1f / 60f) || !downSolverY.step(1f / 60f)) && ticks < 400) {
                ticks++
            }
            assertTrue(ticks < 400)
            assertEquals(expectedX, downSolverX.value, 0.0002f)
            assertEquals(expectedY, downSolverY.value, 0.0002f)

            state.onActionUp()
            assertEquals(1.0f, state.targetScaleX, 0.0001f)
            assertEquals(1.0f, state.targetScaleY, 0.0001f)
            assertEquals(0f, state.targetPressFraction, 0.0001f)

            val upSolverX = SpringAnimatorHelper.SpringSolver(
                value = downSolverX.value,
                target = state.targetScaleX,
                stiffness = state.activeStiffness,
                dampingRatio = state.activeDampingRatio
            )
            val upSolverY = SpringAnimatorHelper.SpringSolver(
                value = downSolverY.value,
                target = state.targetScaleY,
                stiffness = state.activeStiffness,
                dampingRatio = state.activeDampingRatio
            )
            ticks = 0
            while ((!upSolverX.step(1f / 60f) || !upSolverY.step(1f / 60f)) && ticks < 400) {
                ticks++
            }
            assertTrue(ticks < 400)
            assertEquals(1.0f, upSolverX.value, 0.0002f)
            assertEquals(1.0f, upSolverY.value, 0.0002f)

            state.onActionDown(10f, 12f)
            state.onActionCancel()
            assertEquals(1.0f, state.targetScaleX, 0.0001f)
            assertEquals(1.0f, state.targetScaleY, 0.0001f)
            assertEquals(0f, state.targetPressFraction, 0.0001f)
        }

        val reducedState = LiquidGlassPressAnimator.PressPhysicsState(LiquidGlassPressAnimator.PressStyle.COMPACT, reducedMotion = true)
        reducedState.onActionDown(10f, 12f)
        assertEquals(1.0f, reducedState.targetScaleX, 0.0001f)
        assertEquals(1.0f, reducedState.targetScaleY, 0.0001f)
        assertEquals(0.78f, reducedState.targetAlpha, 0.0001f)
        reducedState.onActionUp()
        assertEquals(1.0f, reducedState.targetAlpha, 0.0001f)
    }

    @Test
    fun liquidGlassDrawable_pressOpticsBoostSpecularRimAndBezelFlex() {
        assertEquals(0f, LiquidGlassDrawable.PressOpticsMath.computeSpecularBoost(0f), 0.0001f)
        assertEquals(0f, LiquidGlassDrawable.PressOpticsMath.computeRimAlphaBoost(0f), 0.0001f)
        assertEquals(0f, LiquidGlassDrawable.PressOpticsMath.computeBezelPressFlex(0f), 0.0001f)
        assertTrue(LiquidGlassDrawable.PressOpticsMath.computeSpecularBoost(1f) > LiquidGlassDrawable.PressOpticsMath.computeSpecularBoost(0.5f))
        assertTrue(LiquidGlassDrawable.PressOpticsMath.computeRimAlphaBoost(1f) > LiquidGlassDrawable.PressOpticsMath.computeRimAlphaBoost(0.5f))
        assertEquals(1f, LiquidGlassDrawable.PressOpticsMath.computeBezelPressFlex(1f), 0.0001f)

        val glass = LiquidGlassDrawable(cornerRadiusPx = 20f, rimWidthPx = 2f)
        glass.setPressState(1f, 36f, 24f)
        assertEquals(1f, glass.getPressFraction(), 0.0001f)
        assertEquals(36f, glass.getTouchX(), 0.0001f)
        assertEquals(24f, glass.getTouchY(), 0.0001f)

        glass.setPressState(0f, 36f, 24f)
        assertEquals(0f, glass.getPressFraction(), 0.0001f)
    }

    @Test
    fun pageMotionSpec_matchesCalibratedPhysicsAndStaggerAndAuraConstants() {
        assertEquals(160f, PageMotionSpec.PAGE_MORPH_STIFFNESS, 0.0001f)
        assertEquals(0.68f, PageMotionSpec.PAGE_MORPH_DAMPING_RATIO, 0.0001f)
        assertEquals(0.94f, PageMotionSpec.LIBRARY_RECEDE_SCALE, 0.0001f)
        assertEquals(PageMotionSpec.LIBRARY_STAGGER_STEP_MS, 35L)
        assertEquals(8, PageMotionSpec.LIBRARY_STAGGER_MAX_ITEMS)
        assertEquals(24f, PageMotionSpec.LIBRARY_ROW_ENTRY_OFFSET_DP, 0.0001f)
        assertEquals(72f, PageMotionSpec.SWIPE_COMMIT_THRESHOLD_DP, 0.0001f)
        assertEquals(0.68f, PageMotionSpec.SWIPE_RUBBER_BAND_RESISTANCE, 0.0001f)
        assertTrue(PageMotionSpec.COMMIT_ON_RELEASE_ONLY)
        assertEquals(1.60f, PageMotionSpec.COVER_AURA_SCALE_MULTIPLIER, 0.0001f)
        assertEquals(4, PageMotionSpec.COVER_AURA_ALPHA_STOPS.size)
        assertEquals(0.24f, PageMotionSpec.COVER_AURA_ALPHA_STOPS[0], 0.0001f)
        assertEquals(0.09f, PageMotionSpec.COVER_AURA_ALPHA_STOPS[1], 0.0001f)
        assertEquals(0.02f, PageMotionSpec.COVER_AURA_ALPHA_STOPS[2], 0.0001f)
        assertEquals(0.00f, PageMotionSpec.COVER_AURA_ALPHA_STOPS[3], 0.0001f)

        assertEquals(1f, PageMotionSpec.computeLibraryRecedeScale(0f), 0.0001f)
        assertEquals(0.94f, PageMotionSpec.computeLibraryRecedeScale(1f), 0.0001f)
        assertEquals(0L, PageMotionSpec.computeStaggerDelayMs(0))
        assertEquals(105L, PageMotionSpec.computeStaggerDelayMs(3))
        assertEquals(1.60f, NowPlayingView.CoverAuraMath.HALO_SCALE, 0.0001f)
    }

    @Test
    fun horizontalSwipeCommitController_uses72DpThreshold068ResistanceAndResetsThresholdFlagOnRetreat() {
        assertEquals(72f, NowPlayingView.HorizontalSwipeCommitController.SWIPE_THRESHOLD_DP, 0.0001f)
        assertEquals(0.68f, NowPlayingView.HorizontalSwipeCommitController.RUBBER_BAND_RESISTANCE, 0.0001f)
        assertTrue(NowPlayingView.HorizontalSwipeCommitController.COMMIT_ON_RELEASE_ONLY)

        val controller = NowPlayingView.HorizontalSwipeCommitController()
        val slopPx = 12f
        val thresholdPx = 72f
        val maxOffsetPx = 96f

        controller.onDown(x = 300f, y = 400f, nowMs = 1_000L)
        assertFalse(controller.onMove(x = 250f, y = 400f, nowMs = 1_030L, touchSlopPx = slopPx, swipeThresholdPx = thresholdPx, maxOffsetPx = maxOffsetPx))
        // dx = -50f within threshold -> exact 0.68f rubber-band resistance (-34f)
        assertEquals(-34f, controller.translationX, 0.0001f)
        assertFalse(controller.isPastThreshold)
        assertFalse(controller.thresholdCrossedThisMove)

        // Cross 72dp threshold -> thresholdCrossedThisMove true once, committedDirection still 0 while held
        assertFalse(controller.onMove(x = 220f, y = 400f, nowMs = 1_060L, touchSlopPx = slopPx, swipeThresholdPx = thresholdPx, maxOffsetPx = maxOffsetPx))
        assertTrue(controller.isPastThreshold)
        assertTrue(controller.thresholdCrossedThisMove)
        assertEquals(0, controller.committedDirection)

        // Continue moving beyond threshold -> thresholdCrossedThisMove false (fires only once per crossing)
        assertFalse(controller.onMove(x = 200f, y = 400f, nowMs = 1_090L, touchSlopPx = slopPx, swipeThresholdPx = thresholdPx, maxOffsetPx = maxOffsetPx))
        assertTrue(controller.isPastThreshold)
        assertFalse(controller.thresholdCrossedThisMove)

        // Retreat back inside < 72dp before release -> resets threshold flag and returns 0 on release
        assertFalse(controller.onMove(x = 260f, y = 400f, nowMs = 1_140L, touchSlopPx = slopPx, swipeThresholdPx = thresholdPx, maxOffsetPx = maxOffsetPx))
        assertFalse(controller.isPastThreshold)
        assertFalse(controller.thresholdCrossedThisMove)
        assertEquals(0, controller.onRelease(x = 260f, isCancel = false, swipeThresholdPx = thresholdPx))
        assertEquals(0f, controller.translationX, 0.0001f)
    }

    @Test
    fun songDisplayFormatter_cleansTrackNumbersDuplicatedArtistsAndVideoNoise() {
        assertEquals(
            "You(=I)",
            SongDisplayFormatter.formatTitle("03.You(=I)- Bolbbalgan4", "Bolbbalgan4")
        )
        assertEquals(
            "past life",
            SongDisplayFormatter.formatTitle("Ariana Grande - past life (lyric visualizer)", "Ariana Grande")
        )
        assertEquals(
            "Super Shy",
            SongDisplayFormatter.formatTitle("01. Super Shy (Official Video)", "NewJeans")
        )
        assertEquals(
            "Hype Boy",
            SongDisplayFormatter.formatTitle("03 - Hype Boy (Official Audio)", "NewJeans")
        )
        assertEquals(
            "Ditto",
            SongDisplayFormatter.formatTitle("12_Ditto (Lyric Video)", "NewJeans")
        )
        assertEquals(
            "Dernière Danse",
            SongDisplayFormatter.formatTitle("Indila - Dernière Danse (Paroles/Lyrics)", "Indila")
        )
        assertEquals("1989", SongDisplayFormatter.formatTitle("1989", "Taylor Swift"))
        assertEquals("2002", SongDisplayFormatter.formatTitle("2002", "Anne-Marie"))
        assertEquals("Bolbbalgan4", SongDisplayFormatter.formatArtist("Bolbbalgan4 - Topic"))
    }

    @Test
    fun dualColorPath_separatesMatteGroundFromVividLiquidGlassAndRowTiers() {
        val vividPixels = IntArray(64) { 0xFFE53935.toInt() }
        val palette = CoverPaletteExtractor.extractFromPixels(vividPixels)
        val channels = CoverPaletteExtractor.DualColorPathMath.extractChannels(palette)

        val matteSat = CoverPaletteExtractor.DualColorPathMath.colorSaturation(channels.matteTop)
        val matteVal = CoverPaletteExtractor.DualColorPathMath.colorValue(channels.matteTop)
        val liquidSat = CoverPaletteExtractor.DualColorPathMath.colorSaturation(channels.pureLiquidTint)
        val liquidVal = CoverPaletteExtractor.DualColorPathMath.colorValue(channels.pureLiquidTint)

        assertTrue("Matte ground must stay calm/desaturated, got sat=$matteSat", matteSat <= 0.28f)
        assertTrue("Matte ground must stay dark, got val=$matteVal", matteVal <= 0.16f)
        assertTrue("Pure liquid path must preserve vivid color: $liquidSat > $matteSat", liquidSat > matteSat)
        assertTrue("Pure liquid path must preserve brightness: $liquidVal > $matteVal", liquidVal > matteVal)

        val inactive = LiquidGlassDrawable.RowTierTokens.profileFor(LiquidGlassDrawable.SurfaceTier.INACTIVE_ROW)
        val active = LiquidGlassDrawable.RowTierTokens.profileFor(LiquidGlassDrawable.SurfaceTier.ACTIVE_ROW)
        assertTrue(active.accentAlpha > inactive.accentAlpha)
        assertTrue(active.sheenScale > inactive.sheenScale)
        assertTrue(active.rimScale > inactive.rimScale)
        assertTrue(active.preferVivid)
        assertFalse(inactive.preferVivid)
        assertFalse(LiquidGlassDrawable.BezelOpticsMath.CENTER_WARP_ENABLED)
    }

    @Test
    fun libraryRows_enforceTwoLayerOpaqueContentCardsAndTranslucentActiveBackdrop() {
        val lvSource = File("src/main/kotlin/com/laguku/player/ui/library/LibraryView.kt").readText()
        assertFalse(lvSource.contains("topDissolutionEdge"))
        assertFalse(lvSource.contains("bottomDissolutionEdge"))
        assertTrue(lvSource.contains("listContainer.apply {\n            background = null") || lvSource.contains("listContainer.apply {\r\n            background = null"))
        assertTrue(lvSource.contains("bottomMargin = dp(LibraryLayoutSpec.ROW_SPACING_DP.toInt())"))
        assertTrue(lvSource.contains("isVerticalFadingEdgeEnabled = false"))
        assertFalse(lvSource.contains("DST_OUT"))

        // Strict Two-Layer Separation: LibraryAdapter uses solid opaque Content Layer cards (14dp + DARK_HAIRLINE), never LiquidGlassDrawable
        val adapterSource = lvSource.substringAfter("private class LibraryAdapter")
        assertTrue(adapterSource.contains("contentCardColor("))
        assertTrue(adapterSource.contains("DARK_HAIRLINE"))
        assertFalse("LibraryAdapter rows must stay on opaque Content Layer, not LiquidGlassDrawable", adapterSource.contains("LiquidGlassDrawable("))

        // Functional Layer chrome keeps LiquidGlassDrawable exclusively on nav bar, mini player, search capsule, and header
        assertTrue(lvSource.contains("miniPlayerGlass = LiquidGlassDrawable"))
        assertTrue(lvSource.contains("searchCapsuleGlass = LiquidGlassDrawable"))
        assertTrue(lvSource.contains("collectionGlass = LiquidGlassDrawable"))
        assertTrue(lvSource.contains("utilitiesGlass = LiquidGlassDrawable"))

        // Translucent active-track backdrop veil lets blurred album glow bleed behind bottom nav bar (except AMOLED)
        val (activeTop, activeMid, activeBot) = LibraryView.LibraryBackdropMath.resolveStopAlphas(hasActivePalette = true, isAmoledMode = false)
        assertEquals(0xCC, activeTop)
        assertTrue(activeMid in 0xB8..0xCC)
        assertTrue(activeBot < activeTop)
        val (amoledTop, amoledMid, amoledBot) = LibraryView.LibraryBackdropMath.resolveStopAlphas(hasActivePalette = true, isAmoledMode = true)
        assertEquals(0xFF, amoledTop)
        assertEquals(0xFF, amoledMid)
        assertEquals(0xFF, amoledBot)

        // Optical clarity & 135-degree specular rim contrast on floating glass chrome
        assertEquals(0.36f, LiquidGlassDrawable.GlassTokens.DEFAULT_CONTAINER_BASE_FRACTION, 0.0001f)
        assertEquals(0.16f, LiquidGlassDrawable.GlassTokens.DEFAULT_LENS_BASE_FRACTION, 0.0001f)
        assertEquals(0.36f, InteractiveGlassScrubView.DEFAULT_CONTAINER_BASE_FRACTION, 0.0001f)
        assertEquals(0.16f, InteractiveGlassScrubView.DEFAULT_LENS_BASE_FRACTION, 0.0001f)
        assertTrue(LiquidGlassDrawable.GlassTokens.SPECULAR_RIM_CONTRAST_BOOST > 1.3f)
        assertTrue(LiquidGlassDrawable.LayerTokens.MIN_CONTINUOUS_ALPHA <= 0.16f)
    }

    @Test
    fun libraryLayout_restoresBaselineDimensionsPreservesHeaderAndRaisedNavbar() {
        assertFalse(LibraryView.LibraryLayoutSpec.HAS_SHUFFLE_ALL_BUTTON)
        // Exact 073f749~1 row geometry restored
        assertEquals(6f, LibraryView.LibraryLayoutSpec.ROW_SPACING_DP, 0.0001f)
        assertEquals(14f, LibraryView.LibraryLayoutSpec.ROW_CORNER_RADIUS_DP, 0.0001f)
        assertEquals(56f, LibraryView.LibraryLayoutSpec.ROW_MIN_HEIGHT_DP, 0.0001f)
        assertEquals(40f, LibraryView.LibraryLayoutSpec.ROW_THUMB_SIZE_DP, 0.0001f)
        assertEquals(10f, LibraryView.LibraryLayoutSpec.ROW_THUMB_RADIUS_DP, 0.0001f)
        assertEquals(12f, LibraryView.LibraryLayoutSpec.ROW_PADDING_START_DP, 0.0001f)
        assertEquals(10f, LibraryView.LibraryLayoutSpec.ROW_PADDING_TOP_DP, 0.0001f)
        assertEquals(14f, LibraryView.LibraryLayoutSpec.ROW_PADDING_END_DP, 0.0001f)
        assertEquals(10f, LibraryView.LibraryLayoutSpec.ROW_PADDING_BOTTOM_DP, 0.0001f)
        assertEquals(14.5f, LibraryView.LibraryLayoutSpec.ROW_TITLE_SP, 0.0001f)
        assertEquals(12f, LibraryView.LibraryLayoutSpec.ROW_ARTIST_SP, 0.0001f)
        assertEquals(12f, LibraryView.LibraryLayoutSpec.ROW_DURATION_SP, 0.0001f)

        // Exact 073f749~1 vertical list start offset (topPx + 52dp) & header title start (topPx + 10dp)
        assertEquals(10f, LibraryView.LibraryLayoutSpec.computeHeaderTitleTopOffsetDp(), 0.0001f)
        assertEquals(52f, LibraryView.LibraryLayoutSpec.computeFirstRowStartOffsetDp(), 0.0001f)
        assertEquals(4f, LibraryView.LibraryLayoutSpec.LIST_TOP_PADDING_DP, 0.0001f)
        assertTrue(LibraryView.LibraryLayoutSpec.HEADER_BUTTON_HEIGHT_DP >= 44f)
        assertEquals(8f, LibraryView.LibraryLayoutSpec.HEADER_BUTTON_GAP_DP, 0.0001f)
        assertTrue(LibraryView.LibraryLayoutSpec.NAVBAR_BOTTOM_OFFSET_DP in 28f..36f)
        assertTrue(LibraryView.LibraryLayoutSpec.MINI_PLAYER_TO_NAV_GAP_DP in 10f..12f)
        assertTrue(LibraryView.LibraryLayoutSpec.GLASS_RIM_WIDTH_DP in 0.9f..1.0f)

        val lvSource = File("src/main/kotlin/com/laguku/player/ui/library/LibraryView.kt").readText()
        assertFalse(lvSource.contains("shuffleAllPill"))
        assertFalse(lvSource.contains("quickActionRow"))
        assertFalse(lvSource.contains("shuffleAllGlass"))
        assertTrue(lvSource.contains("collectionBtn"))
        assertTrue(lvSource.contains("utilitiesBtn"))
        assertTrue(lvSource.contains("bottomOverlay"))
    }

    @Test
    fun continuousModeMorph_interpolatesSingleCoverAndMetadataWithoutDuplicates() {
        val npSource = File("src/main/kotlin/com/laguku/player/ui/player/NowPlayingView.kt").readText()
        assertFalse(npSource.contains("lyricsMiniHeader"))
        assertFalse(npSource.contains("miniCoverFrame"))
        assertFalse(npSource.contains("miniTrackTitleView"))

        val lvSource = File("src/main/kotlin/com/laguku/player/ui/library/LibraryView.kt").readText()
        assertTrue(lvSource.contains("PageMotionSpec.LIBRARY_STAGGER_MAX_ITEMS"))

        val coverSizeDp = 260f
        val s0 = NowPlayingView.ContinuousModeMorphMath.evaluate(0.0f, coverSizeDp, -120f, -240f, 56f, -320f)
        val sMid1 = NowPlayingView.ContinuousModeMorphMath.evaluate(0.5f, coverSizeDp, -120f, -240f, 56f, -320f)
        val s1 = NowPlayingView.ContinuousModeMorphMath.evaluate(1.0f, coverSizeDp, -120f, -240f, 56f, -320f)
        val sMid2 = NowPlayingView.ContinuousModeMorphMath.evaluate(1.5f, coverSizeDp, -120f, -240f, 56f, -320f)
        val s2 = NowPlayingView.ContinuousModeMorphMath.evaluate(2.0f, coverSizeDp, -120f, -240f, 56f, -320f)

        // 0.0 -> 1.0: corner radius morphs 20dp -> 50% circle, metadata stays anchored
        assertEquals(20f, s0.coverCornerRadiusDp, 0.001f)
        assertEquals(0f, s0.discHoleAlpha, 0.001f)
        assertEquals(1f, s0.coverScale, 0.001f)
        assertEquals(0f, s0.metadataTy, 0.001f)
        assertEquals(0f, s0.lyricsAlpha, 0.001f)

        assertTrue(sMid1.coverCornerRadiusDp > 20f && sMid1.coverCornerRadiusDp < 130f)
        assertTrue(sMid1.discHoleAlpha in 0.1f..0.9f)
        assertEquals(0f, sMid1.metadataTy, 0.001f)

        assertEquals(130f, s1.coverCornerRadiusDp, 0.001f)
        assertEquals(1f, s1.discHoleAlpha, 0.001f)
        assertEquals(0f, s1.metadataTy, 0.001f)
        assertEquals(0f, s1.lyricsAlpha, 0.001f)

        // 1.0 -> 2.0: same single cover shrinks to 44dp (10dp radius) & metadata slides synchronously
        assertTrue(sMid2.coverScale in 0.2f..0.9f)
        assertTrue(sMid2.coverTy < 0f && sMid2.coverTy > -240f)
        assertTrue(sMid2.metadataTy < 0f && sMid2.metadataTy > -320f)
        assertTrue(sMid2.lyricsAlpha in 0.1f..0.9f)

        assertEquals(10f, s2.coverCornerRadiusDp, 0.001f)
        assertEquals(44f / coverSizeDp, s2.coverScale, 0.001f)
        assertEquals(-120f, s2.coverTx, 0.001f)
        assertEquals(-240f, s2.coverTy, 0.001f)
        assertEquals(56f, s2.metadataTx, 0.001f)
        assertEquals(-320f, s2.metadataTy, 0.001f)
        assertEquals(1f, s2.lyricsAlpha, 0.001f)
        assertEquals(0f, s2.discHoleAlpha, 0.001f)
        // Mode Disk (1.0) must clear static cover completely so spinning VinylDiscVisualizerView is unobstructed
        assertEquals(1f, s0.coverContentAlpha, 0.001f)
        assertEquals(0f, s1.coverContentAlpha, 0.001f)
        assertEquals(1f, s1.vinylLayerAlpha, 0.001f)
        assertEquals(1f, s2.coverContentAlpha, 0.001f)
        assertEquals(0f, s2.vinylLayerAlpha, 0.001f)
    }

    @Test
    fun modeSlideController_tracksRubberBandIgnoresSecondTouchAndCommitsOnDistanceOrFlick() {
        val ctrl = NowPlayingView.ModeSlideController()
        val pageW = 360f

        // Edge rubber-band formula: (overshoot * dim * 0.55) / (dim + 0.55 * abs(overshoot))
        val expectedOvershoot = (-0.4f * 1f * 0.55f) / (1f + 0.55f * 0.4f)
        assertEquals(
            expectedOvershoot,
            NowPlayingView.ModeSlideController.computeRubberBandProgress(-0.4f, minProgress = 0f, maxProgress = 2f, dim = 1f),
            0.0001f
        )

        // Apple momentum projection at deceleration 0.998
        val projected = NowPlayingView.ModeSlideController.projectMomentumPx(velocityPxPerSec = -500f)
        assertTrue("Negative flick must project negative displacement, got $projected", projected < -200f)

        // 1. Multi-touch protection: second pointer cannot hijack active drag
        ctrl.onDown(pointerId = 1, x = 200f, y = 300f, initialProgress = 0f, nowMs = 1_000L)
        assertEquals(0f, ctrl.onMove(pointerId = 2, x = 20f, y = 300f, pageWidthPx = pageW, touchSlopPx = 12f, nowMs = 1_020L), 0.0001f)
        assertFalse(ctrl.isDragging)

        // 2. Slow drag > 35% width from Sampul (0) -> commits to Disk (1)
        val pDrag = ctrl.onMove(pointerId = 1, x = 50f, y = 300f, pageWidthPx = pageW, touchSlopPx = 12f, nowMs = 1_200L)
        assertTrue(ctrl.isDragging)
        assertTrue("Expected modeProgress > 0.35, got $pDrag", pDrag > 0.35f)
        val dragRelease = ctrl.onRelease(pointerId = 1, pageWidthPx = pageW, isCancel = false)
        assertEquals(1, dragRelease.targetModeIndex)
        assertTrue(dragRelease.modeChanged)

        // 3. Fast flick (> 0.11 px/ms) with short drag from Disk (1) -> commits to Lirik (2)
        ctrl.onDown(pointerId = 5, x = 240f, y = 300f, initialProgress = 1f, nowMs = 2_000L)
        ctrl.onMove(pointerId = 5, x = 220f, y = 300f, pageWidthPx = pageW, touchSlopPx = 12f, nowMs = 2_020L)
        ctrl.onMove(pointerId = 5, x = 180f, y = 300f, pageWidthPx = pageW, touchSlopPx = 12f, nowMs = 2_040L) // -2.0 px/ms
        val flickRelease = ctrl.onRelease(pointerId = 5, pageWidthPx = pageW, isCancel = false)
        assertEquals(2, flickRelease.targetModeIndex)
        assertTrue(flickRelease.modeChanged)
        assertTrue("Spring release must inherit finger velocity", kotlin.math.abs(flickRelease.initialVelocityProgressPerSec) > 0.5f)

        // 4. Cancel snaps back to starting mode
        ctrl.onDown(pointerId = 9, x = 100f, y = 300f, initialProgress = 2f, nowMs = 3_000L)
        ctrl.onMove(pointerId = 9, x = 280f, y = 300f, pageWidthPx = pageW, touchSlopPx = 12f, nowMs = 3_060L)
        val cancelRelease = ctrl.onRelease(pointerId = 9, pageWidthPx = pageW, isCancel = true)
        assertEquals(2, cancelRelease.targetModeIndex)
        assertFalse(cancelRelease.modeChanged)
    }

    @Test
    fun vinylTurntablePhysics_rotatesContinuouslyCoastsWithoutAngleResetAndStopsInReduceMotion() {
        val physics = VinylDiscVisualizerView.TurntablePhysics()
        assertEquals(0f, physics.discAngleDeg, 0.0001f)

        // Spin up for 2 seconds at 60fps while playing
        for (i in 0 until 120) {
            physics.step(dtSec = 1f / 60f, isPlaying = true, reducedMotion = false)
        }
        val angleAtPause = physics.discAngleDeg
        assertTrue("Vinyl must rotate continuously when playing, angle=$angleAtPause", angleAtPause > 30f)
        assertTrue("Speed should approach ~24 deg/s, got ${physics.currentSpeedDegPerSec}", physics.currentSpeedDegPerSec > 20f)

        // Pause -> inertial coast-to-stop, never jumps back to 0f
        var ticks = 0
        while (physics.currentSpeedDegPerSec > 0f && ticks < 400) {
            physics.step(dtSec = 1f / 60f, isPlaying = false, reducedMotion = false)
            ticks++
        }
        assertEquals(0f, physics.currentSpeedDegPerSec, 0.001f)
        assertTrue("Vinyl must stop at coasted angle without resetting to 0", physics.discAngleDeg >= angleAtPause)

        // Reduce motion -> zero rotation advance
        val frozenAngle = physics.discAngleDeg
        for (i in 0 until 60) {
            physics.step(dtSec = 1f / 60f, isPlaying = true, reducedMotion = true)
        }
        assertEquals(0f, physics.currentSpeedDegPerSec, 0.0001f)
        assertEquals(frozenAngle, physics.discAngleDeg, 0.0001f)
    }

    @Test
    fun lyricsHeaderLayoutMath_anchorsBelowTopHeaderWithoutOverlapAcrossDensities() {
        for (density in listOf(1f, 2f, 3f, 3.5f)) {
            val topHeaderBottom = 44f * density
            val stageFrameTop = topHeaderBottom + 6f * density
            val geom = NowPlayingView.LyricsHeaderLayoutMath.computeGeometry(
                topHeaderBottomPx = topHeaderBottom,
                stageFrameTopPx = stageFrameTop,
                density = density
            )
            val minHeaderTop = topHeaderBottom + NowPlayingView.LyricsHeaderLayoutMath.HEADER_TOP_GAP_DP * density
            val minListTop = geom.lyricsHeaderTopY + (NowPlayingView.LyricsHeaderLayoutMath.MINI_COVER_SIZE_DP + NowPlayingView.LyricsHeaderLayoutMath.LIST_TOP_GAP_DP) * density
            assertTrue("lyricsHeaderTopY must sit >= topHeaderBottom + 8dp", geom.lyricsHeaderTopY >= minHeaderTop - 0.01f)
            assertTrue("lyricsListTopY must sit >= lyricsHeaderTopY + 54dp", geom.lyricsListTopY >= minListTop - 0.01f)
            assertEquals(geom.lyricsHeaderTopY + 22f * density, geom.miniCoverCenterY, 0.01f)
            assertTrue("lyricsContainerTopOffsetPx must clear mini cover + gap", geom.lyricsContainerTopOffsetPx >= 56f * density - 0.01f)
        }
    }

    @Test
    fun elasticDragSlider_conservesVolumeCapsAt124AndDisablesOnReduceMotion() {
        assertEquals(1.08f, WaveformPillSeekBarView.ElasticThumbMath.ACTIVE_LIFT_SCALE, 0.0001f)
        assertEquals(0.00035f, WaveformPillSeekBarView.ElasticThumbMath.VELOCITY_STRETCH_SENSITIVITY, 0.00001f)
        assertEquals(1.24f, WaveformPillSeekBarView.ElasticThumbMath.MAX_STRETCH_X, 0.0001f)

        val still = WaveformPillSeekBarView.ElasticThumbMath.computeStretchX(0f, reducedMotion = false)
        val medium = WaveformPillSeekBarView.ElasticThumbMath.computeStretchX(400f, reducedMotion = false)
        val fast = WaveformPillSeekBarView.ElasticThumbMath.computeStretchX(1500f, reducedMotion = false)
        val negativeFast = WaveformPillSeekBarView.ElasticThumbMath.computeStretchX(-1500f, reducedMotion = false)
        assertEquals(1f, still, 0.0001f)
        assertTrue(medium > still && medium < fast)
        assertEquals(1.24f, fast, 0.0001f)
        assertEquals(fast, negativeFast, 0.0001f)

        val squashMed = WaveformPillSeekBarView.ElasticThumbMath.computeSquashY(medium)
        val squashFast = WaveformPillSeekBarView.ElasticThumbMath.computeSquashY(fast)
        assertEquals(1f, medium * squashMed * squashMed, 0.001f)
        assertEquals(1f, fast * squashFast * squashFast, 0.001f)

        val reduced = WaveformPillSeekBarView.ElasticThumbMath.computeStretchX(2000f, reducedMotion = true)
        assertEquals(1f, reduced, 0.0001f)
        assertEquals(1f, WaveformPillSeekBarView.ElasticThumbMath.computeSquashY(reduced), 0.0001f)

        // Ensure no UI button still calls legacy SpringAnimatorHelper.attachPressFeedback
        val mainSources = File("src/main/kotlin/com/laguku/player").walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name != "SpringAnimatorHelper.kt" }
            .toList()
        assertTrue(mainSources.isNotEmpty())
        for (src in mainSources) {
            assertFalse(
                "Legacy attachPressFeedback call found in ${src.name}",
                src.readText().contains("SpringAnimatorHelper.attachPressFeedback")
            )
        }
    }

    @Test
    fun partialColorMasking_computesExactSubPixelOverlapAndUsesZeroAllocClipPaths() {
        // Capsule centered at 120px, width 100px -> covers [70, 170]
        val bounds = InteractiveGlassScrubView.PartialMaskClipMath.computeCapsuleRect(
            centerX = 120f,
            capsuleWidth = 100f,
            scaleX = 1f,
            scaleY = 1f,
            viewHeight = 60,
            verticalPaddingPx = 5
        )
        assertEquals(70f, bounds.left, 0.01f)
        assertEquals(170f, bounds.right, 0.01f)
        assertEquals(5f, bounds.top, 0.01f)
        assertEquals(55f, bounds.bottom, 0.01f)
        assertEquals(25f, bounds.cornerRadius, 0.01f)

        // Slot 0 [20, 120] is 50% covered by lens [70, 170], Slot 1 [120, 220] is 50% covered, Slot 2 [220, 320] is 0%
        assertEquals(
            0.5f,
            InteractiveGlassScrubView.PartialMaskClipMath.computeSlotOverlapFraction(20f, 120f, bounds.left, bounds.right),
            0.001f
        )
        assertEquals(
            0.5f,
            InteractiveGlassScrubView.PartialMaskClipMath.computeSlotOverlapFraction(120f, 220f, bounds.left, bounds.right),
            0.001f
        )
        assertEquals(
            0f,
            InteractiveGlassScrubView.PartialMaskClipMath.computeSlotOverlapFraction(220f, 320f, bounds.left, bounds.right),
            0.001f
        )

        val scrubSrc = File("src/main/kotlin/com/laguku/player/ui/glass/InteractiveGlassScrubView.kt").readText()
        assertTrue(scrubSrc.contains("clipOutPath(lensClipPath)"))
        assertTrue(scrubSrc.contains("clipPath(lensClipPath)"))
        assertTrue(scrubSrc.contains("fun setSlotPairs("))

        val lvSrc = File("src/main/kotlin/com/laguku/player/ui/library/LibraryView.kt").readText()
        val npSrc = File("src/main/kotlin/com/laguku/player/ui/player/NowPlayingView.kt").readText()
        assertTrue(lvSrc.contains("bottomScrubBar.setSlotPairs("))
        assertTrue(npSrc.contains("modeScrubPill.setSlotPairs("))
    }

    @Test
    fun asymmetricPopoverMorph_isFasterOutFadesContentEarlyAndEnforcesNoGlassOnGlass() {
        assertEquals(0.92f, NowPlayingView.UtilityPopoverSpec.INITIAL_SCALE, 0.001f)
        assertEquals(1.22f, NowPlayingView.UtilityPopoverSpec.OUT_SPEED_MULTIPLIER, 0.001f)
        assertEquals(0.30f, NowPlayingView.UtilityPopoverSpec.IN_TRIGGER_FADE_WINDOW, 0.001f)
        assertEquals(0.35f, NowPlayingView.UtilityPopoverSpec.OUT_CONTENT_FADE_WINDOW, 0.001f)
        assertFalse(NowPlayingView.UtilityPopoverSpec.USES_INNER_GLASS)

        val inSpring = SpringAnimatorHelper.SPRING_SMOOTH
        val outSpring = NowPlayingView.UtilityPopoverSpec.computeOutSpringProfile()
        assertTrue("OUT spring must be faster (higher stiffness) than IN", outSpring.stiffness > inSpring.stiffness * 1.4f)

        // IN trigger icon fades out within first 30%
        assertEquals(1f, NowPlayingView.UtilityPopoverSpec.computeInTriggerIconAlpha(0f), 0.001f)
        assertEquals(0.5f, NowPlayingView.UtilityPopoverSpec.computeInTriggerIconAlpha(0.15f), 0.01f)
        assertEquals(0f, NowPlayingView.UtilityPopoverSpec.computeInTriggerIconAlpha(0.30f), 0.001f)

        // OUT inner content fades completely out within first 35% so text never clips shrinking glass edge
        assertEquals(1f, NowPlayingView.UtilityPopoverSpec.computeOutContentAlpha(0f), 0.001f)
        assertTrue(NowPlayingView.UtilityPopoverSpec.computeOutContentAlpha(0.175f) in 0.45f..0.55f)
        assertEquals(0f, NowPlayingView.UtilityPopoverSpec.computeOutContentAlpha(0.35f), 0.001f)
        assertEquals(0f, NowPlayingView.UtilityPopoverSpec.computeOutContentAlpha(0.80f), 0.001f)

        // Enforce No Glass-on-Glass & no opaque nestedCardColor inside single glass sheets
        val sheetFiles = listOf(
            "src/main/kotlin/com/laguku/player/ui/player/AudioLabSheetView.kt",
            "src/main/kotlin/com/laguku/player/ui/library/LibraryUtilitiesSheetView.kt",
            "src/main/kotlin/com/laguku/player/ui/library/InsightsSheetView.kt",
            "src/main/kotlin/com/laguku/player/ui/player/TapToSyncSheetView.kt"
        )
        for (path in sheetFiles) {
            val content = File(path).readText()
            val glassCount = Regex("LiquidGlassDrawable\\(").findAll(content).count()
            assertEquals("Expected single sheet glass surface in $path, found $glassCount", 1, glassCount)
            assertFalse("Sheet $path must use vibrancy fills, not opaque nestedCardColor", content.contains("nestedCardColor("))
        }
    }

    @Test
    fun liquidGlassV120Tokens_supportDensityRimIntensityConcentricShapesAndNonMagneticGel() {
        assertEquals(0.50f, LiquidGlassDrawable.GlassTokens.DEFAULT_GLASS_DENSITY, 0.001f)
        assertEquals(0.08f, LiquidGlassDrawable.GlassTokens.MIN_GLASS_DENSITY, 0.001f)
        assertEquals(0.85f, LiquidGlassDrawable.GlassTokens.MAX_GLASS_DENSITY, 0.001f)
        assertEquals(1.0f, LiquidGlassDrawable.GlassTokens.DEFAULT_RIM_INTENSITY, 0.001f)
        assertEquals(0.35f, LiquidGlassDrawable.GlassTokens.REDUCE_BRIGHT_EFFECTS_RIM_INTENSITY, 0.001f)

        // Rim intensity scales rim highlight alphas proportionally (Reduce Bright Effects = 0.35)
        val (fullUl, fullMid, fullLr) = LiquidGlassDrawable.BezelOpticsMath.computeRimLightAlphas(
            isLightPolarity = false,
            materialization = 1f,
            rimIntensity = 1.0f
        )
        val (dimUl, dimMid, dimLr) = LiquidGlassDrawable.BezelOpticsMath.computeRimLightAlphas(
            isLightPolarity = false,
            materialization = 1f,
            rimIntensity = LiquidGlassDrawable.GlassTokens.REDUCE_BRIGHT_EFFECTS_RIM_INTENSITY
        )
        assertEquals(fullUl * 0.35f, dimUl, 0.001f)
        assertEquals(fullMid * 0.35f, dimMid, 0.001f)
        assertEquals(fullLr * 0.35f, dimLr, 0.001f)

        // Reduce Bright Effects accessibility flag resolves rim intensity <= 0.35
        val normalFlags = LiquidGlassDrawable.AccessibilityFlags()
        val dimFlags = LiquidGlassDrawable.AccessibilityFlags(reduceBrightEffects = true)
        assertEquals(1.0f, LiquidGlassDrawable.GlassTokens.resolveEffectiveRimIntensity(1.0f, normalFlags), 0.001f)
        assertEquals(0.35f, LiquidGlassDrawable.GlassTokens.resolveEffectiveRimIntensity(1.0f, dimFlags), 0.001f)

        // Concentric shapes: r_inner = max(0, r_outer - padding)
        assertEquals(12f, LiquidGlassDrawable.ConcentricShapeMath.computeInnerRadius(22f, 10f), 0.001f)
        assertEquals(0f, LiquidGlassDrawable.ConcentricShapeMath.computeInnerRadius(12f, 16f), 0.001f)

        // Non-magnetic gel & polynomial smooth-min (viscous separation) + 480ms fingertip glow decay
        assertFalse(SpringAnimatorHelper.GelPhysicsMath.MAGNETIC_PULL_ENABLED)
        val smin = SpringAnimatorHelper.GelPhysicsMath.computeViscousSmin(0.2f, 0.2f, 0.4f)
        assertTrue("Viscous smooth-min must blend smoothly below min(a,b), got $smin", smin < 0.2f && smin >= 0.09f)
        assertEquals(
            0.2f,
            SpringAnimatorHelper.GelPhysicsMath.computeViscousSmin(0.2f, 1.0f, 0.4f),
            0.0001f
        )
        assertTrue(SpringAnimatorHelper.SPRING_FINGERTIP_DECAY.stiffness < SpringAnimatorHelper.SPRING_SMOOTH.stiffness)
    }

    @Test
    fun worstCaseStressInputs_handleLongUnicodeDiacriticsRtlEmojiAndEdgeCountsSafely() {
        val adversarialNames = listOf(
            "01. Đặng Thị Ngọc Hân — Bartholomew-Montgomery-Smythe-Wetherington (Official Video)",
            "王秀英 — 超長中文歌曲標題測試不破版",
            "نور الهدى عبد الرحمن - أغنية عربية طويلة جداً",
            "\uD83D\uDC69\uD83C\uDFFD\u200D\uD83D\uDCBB Priya — Song Title",
            "A",
            "",
            "   "
        )
        for (raw in adversarialNames) {
            val cleanTitle = SongDisplayFormatter.formatTitle(raw, "Artist", "Judul Tidak Diketahui")
            val cleanArtist = SongDisplayFormatter.formatArtist(raw, "Artis Tidak Diketahui")
            assertTrue("Title must never be blank for input '$raw'", cleanTitle.isNotBlank())
            assertTrue("Artist must never be blank for input '$raw'", cleanArtist.isNotBlank())
        }

        // Single-slot / zero-slot scrub math must never divide by zero or throw
        assertEquals(0, InteractiveGlassScrubView.ScrubMath.nearestSlotIndex(50f, FloatArray(0)))
        assertEquals(0, InteractiveGlassScrubView.ScrubMath.nearestSlotIndex(50f, floatArrayOf(100f)))
        assertEquals(0f, InteractiveGlassScrubView.PartialMaskClipMath.computeSlotOverlapFraction(0f, 0f, 10f, 50f), 0.001f)
    }

    @Test
    fun v210_nowPlayingRemovesRedundantButtonsAndCentralizesMenu() {
        val npSource = File("src/main/kotlin/com/laguku/player/ui/player/NowPlayingView.kt").readText()
        assertFalse(npSource.contains("lyricTunerToggleBtn"))
        assertFalse(npSource.contains("lyricTunerToggleGlass"))
        assertFalse(npSource.contains("audioLabBtn"))
        assertFalse(npSource.contains("audioLabBtnGlass"))

        // Mode scrub pill fills the bottom mode row symmetrically without adjacent Audio Lab button
        val modeRowBlock = npSource.substringAfter("bottomModeRow.apply").substringBefore("collapsibleDockControls.addView(")
        assertTrue(modeRowBlock.contains("LayoutParams(LayoutParams.MATCH_PARENT, dp(48))"))
        assertFalse(modeRowBlock.contains("marginEnd"))

        // All utility and lyric actions centralized in ••• popover
        val popoverBlock = npSource.substringAfter("private fun buildUtilityPopoverOverlay()").substringBefore("private fun createPopoverHairline()")
        assertTrue(popoverBlock.contains("R.string.audio_lab_short"))
        assertTrue(popoverBlock.contains("R.string.menu_lyric_tuner"))
        assertTrue(popoverBlock.contains("R.string.menu_search_online_lyrics"))
        assertTrue(popoverBlock.contains("R.string.menu_tap_to_sync"))
        assertTrue(popoverBlock.contains("R.string.share_quote_card_label"))
        assertTrue(popoverBlock.contains("R.string.queue_title"))
        assertTrue(popoverBlock.contains("R.string.shortcut_amoled_short"))
    }

    @Test
    fun v210_vinylAndPerformanceOptimizationsUseGpuRotationStaticAmbientAndNoScrollPixelSampling() {
        val vinylSource = File("src/main/kotlin/com/laguku/player/ui/player/VinylDiscVisualizerView.kt").readText()
        assertTrue(vinylSource.contains("platterView.rotation = turntablePhysics.discAngleDeg"))
        assertTrue(vinylSource.contains("setLayerType(LAYER_TYPE_HARDWARE, null)"))
        assertTrue(vinylSource.contains("fun setModeActive(active: Boolean)"))
        val setPlayingBody = vinylSource.substringAfter("fun setPlaying(playing: Boolean)").substringBefore("fun setHostActive(")
        assertFalse("setPlaying must not short-circuit updateLoopState()", setPlayingBody.contains("if (this.isPlaying == playing) return"))

        val lvSource = File("src/main/kotlin/com/laguku/player/ui/library/LibraryView.kt").readText()
        assertFalse(lvSource.contains("sampleBottomTabBackdrop"))
        assertFalse(lvSource.contains("getPixels("))

        val npSource = File("src/main/kotlin/com/laguku/player/ui/player/NowPlayingView.kt").readText()
        val meshBlock = npSource.substringAfter("private class AmbientMeshBackdropView").substringBefore("private class DiscCenterOverlayView")
        assertTrue("AmbientMeshBackdropView must use dual GPU hardware layers", meshBlock.contains("setLayerType(LAYER_TYPE_HARDWARE, null)"))
        assertTrue(meshBlock.contains("layerPrimary.rotation = primaryAngleDeg"))
        assertTrue(meshBlock.contains("layerSecondary.rotation = secondaryAngleDeg"))
        assertTrue(meshBlock.contains("BitmapShader(ditherBitmap"))

        val lyricsSource = File("src/main/kotlin/com/laguku/player/ui/player/LyricsRecyclerAdapter.kt").readText()
        assertTrue(lyricsSource.contains("isViewInViewport"))
        assertTrue(lyricsSource.contains("refreshVisibleBlurEffects"))
    }

    @Test
    fun v210_lyricsFullscreenGrabberController_tracksOneToOneAndRestoresOnTapOrFlick() {
        val ctrl = NowPlayingView.LyricsFullscreenGrabberController()
        assertFalse(ctrl.isFullscreen)
        assertEquals(0f, ctrl.currentGlassAlpha(), 0.0001f)
        assertEquals(0x1AFFFFFF, ctrl.currentBarColor())

        // Touch down illuminates glass and bar immediately
        ctrl.onTouchDown(rawY = 1200f, nowMs = 1_000L)
        assertEquals(1f, ctrl.currentGlassAlpha(), 0.0001f)
        assertEquals(0xCCFFFFFF.toInt(), ctrl.currentBarColor())

        // Dragging down 50% of 400px travel maps 1:1 to progress = 0.50f and commits fullscreen
        val pMid = ctrl.onTouchMove(rawY = 1400f, nowMs = 1_100L, travelDistancePx = 400f, touchSlopPx = 12f)
        assertEquals(0.50f, pMid, 0.001f)
        val commit = ctrl.onTouchRelease(rawY = 1400f, isCancel = false, travelDistancePx = 400f)
        assertTrue(commit.targetFullscreen)
        assertFalse(commit.wasTap)
        assertTrue(ctrl.isFullscreen)
        assertEquals(0f, ctrl.currentGlassAlpha(), 0.0001f)
        assertEquals(0x1AFFFFFF, ctrl.currentBarColor())

        // Tapping bottom line while fullscreen restores dock controls
        ctrl.onTouchDown(rawY = 2000f, nowMs = 2_000L)
        val tapRestore = ctrl.onTouchRelease(rawY = 2000f, isCancel = false, travelDistancePx = 400f)
        assertTrue(tapRestore.wasTap)
        assertFalse(tapRestore.targetFullscreen)
        assertFalse(ctrl.isFullscreen)
    }

    @Test
    fun v210_fullPillRadiusAndLibraryDockBoundaryWithIme_computeExactGeometry() {
        assertEquals(30f, InteractiveGlassScrubView.PartialMaskClipMath.computeFullPillRadius(60f), 0.0001f)
        assertEquals(24f, InteractiveGlassScrubView.PartialMaskClipMath.computeFullPillRadius(48f), 0.0001f)
        assertEquals(0f, InteractiveGlassScrubView.PartialMaskClipMath.computeFullPillRadius(-5f), 0.0001f)

        val d = 2f
        val idle = LibraryView.DockBoundaryMath.computeTargetListBottomInsetPx(
            navBottomPx = 48,
            imeBottomPx = 0,
            density = d,
            hasMiniPlayer = false,
            searchVisible = false,
            playlistActionsVisible = false,
            imeSearchActive = false,
            navRowHeightPx = 120,
            miniPlayerHeightPx = 128,
            searchBoxHeightPx = 96,
            playlistActionsHeightPx = 96
        )
        val playing = LibraryView.DockBoundaryMath.computeTargetListBottomInsetPx(
            navBottomPx = 48,
            imeBottomPx = 0,
            density = d,
            hasMiniPlayer = true,
            searchVisible = false,
            playlistActionsVisible = false,
            imeSearchActive = false,
            navRowHeightPx = 120,
            miniPlayerHeightPx = 128,
            searchBoxHeightPx = 96,
            playlistActionsHeightPx = 96
        )
        val searching = LibraryView.DockBoundaryMath.computeTargetListBottomInsetPx(
            navBottomPx = 48,
            imeBottomPx = 0,
            density = d,
            hasMiniPlayer = true,
            searchVisible = true,
            playlistActionsVisible = false,
            imeSearchActive = false,
            navRowHeightPx = 120,
            miniPlayerHeightPx = 128,
            searchBoxHeightPx = 96,
            playlistActionsHeightPx = 96
        )
        val imeActive = LibraryView.DockBoundaryMath.computeTargetListBottomInsetPx(
            navBottomPx = 48,
            imeBottomPx = 680,
            density = d,
            hasMiniPlayer = true,
            searchVisible = true,
            playlistActionsVisible = false,
            imeSearchActive = true,
            navRowHeightPx = 120,
            miniPlayerHeightPx = 128,
            searchBoxHeightPx = 96,
            playlistActionsHeightPx = 96
        )
        assertTrue("Playing inset ($playing) must exceed idle ($idle)", playing > idle)
        assertTrue("Search inset ($searching) must exceed playing ($playing)", searching > playing)
        assertTrue("IME inset ($imeActive) must clear keyboard + search box", imeActive > 680 + 96)

        val mainSrc = File("src/main/kotlin/com/laguku/player/MainActivity.kt").readText()
        assertTrue(mainSrc.contains("WindowInsetsCompat.Type.ime()"))
        assertTrue(mainSrc.contains("isLyricsFullscreen()"))
    }

    @Test
    fun v220_appleMusicCapsuleSliderMath_scalesRailAndResistsEdges() {
        assertEquals(15f, WaveformPillSeekBarView.CapsuleSliderMath.computeRailHeightPx(0f, 3f), 0.001f)
        assertEquals(33f, WaveformPillSeekBarView.CapsuleSliderMath.computeRailHeightPx(1f, 3f), 0.001f)
        assertEquals(24f, WaveformPillSeekBarView.CapsuleSliderMath.computeRailHeightPx(0.5f, 3f), 0.001f)

        val maxStretch = 24f
        assertEquals(0f, WaveformPillSeekBarView.CapsuleSliderMath.computeRubberBandOvershootPx(0f, maxStretch), 0.0001f)
        val pullRight = WaveformPillSeekBarView.CapsuleSliderMath.computeRubberBandOvershootPx(80f, maxStretch)
        val pullLeft = WaveformPillSeekBarView.CapsuleSliderMath.computeRubberBandOvershootPx(-80f, maxStretch)
        assertTrue(pullRight > 0f && pullRight < maxStretch)
        assertEquals(-pullRight, pullLeft, 0.0001f)

        assertEquals(0xE6FFFFFF.toInt(), WaveformPillSeekBarView.CapsuleSliderMath.computeFillColor(0f))
        assertEquals(0xFFFFFFFF.toInt(), WaveformPillSeekBarView.CapsuleSliderMath.computeFillColor(1f))
    }

    @Test
    fun v220_miuiSafeVinylRotationFluidBackdropAndSkipsWaveformScan() {
        val vinylSource = File("src/main/kotlin/com/laguku/player/ui/player/VinylDiscVisualizerView.kt").readText()
        val doFrameBody = vinylSource.substringAfter("override fun doFrame").substringBefore("override fun onDoubleTap")
        assertTrue(doFrameBody.contains("turntablePhysics.step(dtSec, isPlaying, reducedMotion = false)"))
        val keepAnimBody = vinylSource.substringAfter("private fun shouldKeepAnimating()").substringBefore("private fun updateLoopState()")
        assertFalse(keepAnimBody.contains("isReducedMotionEnabled"))

        val mainSource = File("src/main/kotlin/com/laguku/player/MainActivity.kt").readText()
        val processTrackBody = mainSource.substringAfter("private fun processTrackArtworkAndLyricsAsync").substringBefore("private fun applyPaletteAndBackdrop")
        assertFalse(processTrackBody.contains("extractWaveformBars"))
        assertTrue(processTrackBody.contains("StackBlur.createVibrantMicroBackdrop"))

        val npSource = File("src/main/kotlin/com/laguku/player/ui/player/NowPlayingView.kt").readText()
        val stageMethod = npSource.substringAfter("private fun applyStageTransition(").substringBefore("private fun syncVinylCenterMetadata")
        assertTrue(stageMethod.contains("showCover || showAura"))
        assertTrue(stageMethod.contains("coverAuraView.visibility"))
    }

    @Test
    fun ambientBackdropDiagonalCoverage_exceedsViewportDiagonalAcrossPortraitAndLandscape() {
        val viewports = listOf(
            1080 to 2340, // Redmi 9 (~19.5:9 / 20:9 portrait)
            720 to 1600,
            1440 to 3120,
            2340 to 1080,
            1080 to 1080
        )
        for ((w, h) in viewports) {
            val diag = kotlin.math.hypot(w.toDouble(), h.toDouble())
            val side = NowPlayingView.AmbientMeshMath.computeRotatingLayerSidePx(w, h)
            assertTrue("Side ($side) for ${w}x${h} must be >= diagonal ($diag)", side >= diag)
            assertTrue(
                "Side ($side) for ${w}x${h} must include 15% headroom",
                side >= kotlin.math.ceil(diag * 1.15).toInt()
            )
        }
        assertEquals(0, NowPlayingView.AmbientMeshMath.computeRotatingLayerSidePx(0, 2340))
        assertEquals(0, NowPlayingView.AmbientMeshMath.computeRotatingLayerSidePx(1080, -1))

        val npSource = File("src/main/kotlin/com/laguku/player/ui/player/NowPlayingView.kt").readText()
        val meshBlock = npSource.substringAfter("private class AmbientMeshBackdropView").substringBefore("private class DiscCenterOverlayView")
        assertTrue(meshBlock.contains("computeRotatingLayerSidePx(w, h)"))
        assertTrue(meshBlock.contains("FILTER_BITMAP_FLAG"))
        assertTrue(meshBlock.contains("applyRadialAlphaFeather"))
        assertTrue(meshBlock.contains("setBackgroundColor(opaqueBaseColor)"))
        assertTrue(meshBlock.contains("clipToOutline = true"))
        assertTrue(npSource.contains("reduceMotionFlag"))
    }

    @Test
    fun swipeDownDismissController_enforces22PercentThresholdFlickMomentumHorizontalGuardAndZoneRules() {
        assertEquals(0.22f, NowPlayingView.SwipeDownDismissController.DISMISS_HEIGHT_FRACTION, 0.0001f)
        assertEquals(1.25f, NowPlayingView.SwipeDownDismissController.HORIZONTAL_RATIO_GUARD, 0.0001f)

        val screenH = 2000f // 22% threshold = 440px
        val slop = 24f
        val ctrl = NowPlayingView.SwipeDownDismissController()

        // 1. Slow drag < 22% snaps back (shouldDismiss = false) and tracks 1:1 >= 0f
        ctrl.onDown(pointerId = 1, rawX = 400f, rawY = 300f, eligible = true)
        assertFalse(ctrl.onMove(pointerId = 1, rawX = 400f, rawY = 320f, touchSlopPx = slop)) // <= slop
        assertFalse(ctrl.isDragging)
        assertTrue(ctrl.onMove(pointerId = 1, rawX = 400f, rawY = 600f, touchSlopPx = slop)) // +300px < 440px
        assertTrue(ctrl.isDragging)
        assertEquals(300f, ctrl.translationY, 0.001f)
        // Multi-touch second pointer cannot hijack active drag
        assertFalse(ctrl.onMove(pointerId = 2, rawX = 400f, rawY = 1500f, touchSlopPx = slop))
        val slowShort = ctrl.onRelease(pointerId = 1, velocityYPxPerSec = 80f, containerHeightPx = screenH, isCancel = false)
        assertTrue(slowShort.wasDragging)
        assertFalse(slowShort.shouldDismiss)

        // 2. Drag >= 22% height dismisses even at low velocity
        ctrl.onDown(pointerId = 1, rawX = 400f, rawY = 300f, eligible = true)
        assertTrue(ctrl.onMove(pointerId = 1, rawX = 400f, rawY = 740f, touchSlopPx = slop)) // +440px == 22%
        assertEquals(440f, ctrl.translationY, 0.001f)
        val distanceCommit = ctrl.onRelease(pointerId = 1, velocityYPxPerSec = 0f, containerHeightPx = screenH, isCancel = false)
        assertTrue(distanceCommit.wasDragging)
        assertTrue(distanceCommit.shouldDismiss)

        // 3. Fast downward flick (< 22% drag, projected past 22% with 0.998 deceleration) dismisses; cancel does not
        ctrl.onDown(pointerId = 3, rawX = 400f, rawY = 300f, eligible = true)
        assertTrue(ctrl.onMove(pointerId = 3, rawX = 400f, rawY = 430f, touchSlopPx = slop)) // +130px (> 20% of 440px)
        val flickCommit = ctrl.onRelease(pointerId = 3, velocityYPxPerSec = 950f, containerHeightPx = screenH, isCancel = false)
        assertTrue(flickCommit.shouldDismiss)

        ctrl.onDown(pointerId = 4, rawX = 400f, rawY = 300f, eligible = true)
        assertTrue(ctrl.onMove(pointerId = 4, rawX = 400f, rawY = 900f, touchSlopPx = slop))
        val cancelRelease = ctrl.onRelease(pointerId = 4, velocityYPxPerSec = 1500f, containerHeightPx = screenH, isCancel = true)
        assertFalse(cancelRelease.shouldDismiss)

        // 4. Horizontal drag is rejected and never transitions to vertical dismiss even if finger later moves down
        ctrl.onDown(pointerId = 5, rawX = 400f, rawY = 500f, eligible = true)
        assertFalse(ctrl.onMove(pointerId = 5, rawX = 450f, rawY = 510f, touchSlopPx = slop)) // dx=50 > slop
        assertEquals(NowPlayingView.SwipeDownDismissController.State.REJECTED, ctrl.state)
        assertFalse(ctrl.onMove(pointerId = 5, rawX = 450f, rawY = 1200f, touchSlopPx = slop))
        assertFalse(ctrl.isDragging)
        assertEquals(0f, ctrl.translationY, 0.001f)
        assertFalse(ctrl.onRelease(pointerId = 5, velocityYPxPerSec = 1500f, containerHeightPx = screenH, isCancel = false).shouldDismiss)

        // 5. Diagonal drag violating 1.25x vertical dominance stays non-dragging until rejected
        ctrl.onDown(pointerId = 6, rawX = 400f, rawY = 500f, eligible = true)
        assertFalse(ctrl.onMove(pointerId = 6, rawX = 432f, rawY = 532f, touchSlopPx = slop)) // dy=32 <= 32*1.25=40
        assertFalse(ctrl.isDragging)

        // 6. Zone guards: status bar (MIUI), popover/modal, controls, and scrolled lyrics list
        assertFalse(
            NowPlayingView.SwipeDownDismissController.isZoneEligible(
                isModalOpen = true, isZenMode = false, localDownY = 200f, topInsetPx = 80f,
                isLyricsMode = false, inBlockedControl = false, inBottomDock = false,
                inLyricsList = false, lyricsCanScrollUp = false
            )
        )
        assertFalse(
            NowPlayingView.SwipeDownDismissController.isZoneEligible(
                isModalOpen = false, isZenMode = false, localDownY = 50f, topInsetPx = 80f,
                isLyricsMode = false, inBlockedControl = false, inBottomDock = false,
                inLyricsList = false, lyricsCanScrollUp = false
            )
        )
        assertFalse(
            NowPlayingView.SwipeDownDismissController.isZoneEligible(
                isModalOpen = false, isZenMode = false, localDownY = 1800f, topInsetPx = 80f,
                isLyricsMode = true, inBlockedControl = true, inBottomDock = false,
                inLyricsList = false, lyricsCanScrollUp = false
            )
        )
        // Lyrics mode: blocked inside lyrics list if not at top (canScrollVertically(-1) == true)
        assertFalse(
            NowPlayingView.SwipeDownDismissController.isZoneEligible(
                isModalOpen = false, isZenMode = false, localDownY = 600f, topInsetPx = 80f,
                isLyricsMode = true, inBlockedControl = false, inBottomDock = false,
                inLyricsList = true, lyricsCanScrollUp = true
            )
        )
        // Lyrics mode: allowed inside lyrics list when at very top (!canScrollVertically(-1))
        assertTrue(
            NowPlayingView.SwipeDownDismissController.isZoneEligible(
                isModalOpen = false, isZenMode = false, localDownY = 600f, topInsetPx = 80f,
                isLyricsMode = true, inBlockedControl = false, inBottomDock = false,
                inLyricsList = true, lyricsCanScrollUp = false
            )
        )
        // Lyrics mode: allowed in top header / mini-header even when lyrics list is scrolled down
        assertTrue(
            NowPlayingView.SwipeDownDismissController.isZoneEligible(
                isModalOpen = false, isZenMode = false, localDownY = 150f, topInsetPx = 80f,
                isLyricsMode = true, inBlockedControl = false, inBottomDock = false,
                inLyricsList = false, lyricsCanScrollUp = true
            )
        )
    }

    @Test
    fun nowPlayingHeader_isEmptyAndUtilityTriggerFollows5ADockAndLyricsHeader() {
        val npSource = File("src/main/kotlin/com/laguku/player/ui/player/NowPlayingView.kt").readText()
        assertFalse(npSource.contains("collapseBtn"))
        assertFalse(npSource.contains("collapseBtnGlass"))
        assertFalse(npSource.contains("ic_chevron_down"))
        assertFalse(npSource.contains("cd_back"))
        assertFalse(npSource.contains("topHeaderFrame"))
        assertTrue(npSource.contains("contentColumn.addView(\n            utilityTrigger") || npSource.contains("contentColumn.addView(\r\n            utilityTrigger"))
        assertTrue(npSource.contains("dockTrackRow.addView(dockUtilitySpacer"))
        assertFalse(File("src/main/res/drawable/ic_chevron_down.xml").exists())

        val manifestSource = File("src/main/AndroidManifest.xml").readText()
        assertFalse(manifestSource.contains("RECORD_AUDIO"))

        val vinylSource = File("src/main/kotlin/com/laguku/player/ui/player/VinylDiscVisualizerView.kt").readText()
        assertTrue(vinylSource.contains("MAX_BEAT_RINGS = 4"))
        assertTrue(vinylSource.contains("RadialGradient"))
        assertFalse(vinylSource.contains("ringPhases"))
    }
}
