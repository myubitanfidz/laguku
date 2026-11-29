package com.laguku.player

import com.laguku.player.ui.glass.CoverPaletteExtractor
import com.laguku.player.ui.glass.LiquidGlassDrawable
import com.laguku.player.ui.glass.StackBlur
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassAndPaletteTest {

    @Test
    fun stackBlur_preservesDimensionsAndSoftensSharpEdge() {
        val width = 32
        val height = 32
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                pixels[y * width + x] = if (x < width / 2) {
                    0xFF000000.toInt()
                } else {
                    0xFFFFFFFF.toInt()
                }
            }
        }

        val blurred = StackBlur.blurPixels(pixels, width, height, radius = 12)
        assertEquals(pixels.size, blurred.size)

        // Boundary pixels around x = 15..16 should transition smoothly into intermediate grays
        val leftBoundary = blurred[(height / 2) * width + (width / 2 - 1)]
        val rightBoundary = blurred[(height / 2) * width + (width / 2)]
        val leftR = (leftBoundary ushr 16) and 0xFF
        val rightR = (rightBoundary ushr 16) and 0xFF

        assertTrue("Expected left edge pixel to brighten after blur, got $leftR", leftR in 20..220)
        assertTrue("Expected right edge pixel to darken after blur, got $rightR", rightR in 35..235)
        assertTrue("Expected blurred pixels to preserve full alpha", ((leftBoundary ushr 24) and 0xFF) == 0xFF)
    }

    @Test
    fun stackBlur_handlesRadiusZeroEmptyAndSmallArraysSafely() {
        val sample = intArrayOf(0xFF112233.toInt(), 0xFF445566.toInt(), 0xFF778899.toInt(), 0xFFAABBCC.toInt())
        val zeroRadius = StackBlur.blurPixels(sample, 2, 2, radius = 0)
        assertArrayEquals(sample, zeroRadius)

        val emptyOut = StackBlur.blurPixels(IntArray(0), 0, 0, radius = 12)
        assertEquals(0, emptyOut.size)

        val singlePixel = intArrayOf(0xFF336699.toInt())
        val blurredSingle = StackBlur.blurPixels(singlePixel, 1, 1, radius = 12)
        assertEquals(1, blurredSingle.size)
        assertEquals(singlePixel[0], blurredSingle[0])

        val invalidDims = StackBlur.blurPixels(sample, 10, 10, radius = 5)
        assertArrayEquals(sample, invalidDims)
    }

    @Test
    fun boostVibrancePixels_amplifiesChromaPreservesNeutralGrayAndHandlesEdgeCases() {
        assertEquals(0, StackBlur.boostVibrancePixels(IntArray(0)).size)

        // Pure neutral grays remain unchanged regardless of vibrance factor
        val gray = intArrayOf(0xFF808080.toInt(), 0xFF202020.toInt())
        val grayOut = StackBlur.boostVibrancePixels(gray, factor = 1.7f)
        assertArrayEquals(gray, grayOut)

        // Saturated pixel increases channel separation from luminance while preserving alpha
        val mutedRed = 0xAA905050.toInt()
        val boosted = StackBlur.boostVibrancePixels(intArrayOf(mutedRed), factor = 1.6f)
        val outPx = boosted[0]
        assertEquals(0xAA, (outPx ushr 24) and 0xFF)
        val outR = (outPx ushr 16) and 0xFF
        val outG = (outPx ushr 8) and 0xFF
        assertTrue("Expected boosted red channel > original 0x90, got $outR", outR > 0x90)
        assertTrue("Expected green channel < original 0x50, got $outG", outG < 0x50)
    }

    @Test
    fun radialAlphaFeather_preservesCenterAndZeroesEdgesAndCorners() {
        for (size in listOf(48, 64)) {
            val center = size / 2
            assertEquals(255, StackBlur.computeRadialFeatherAlpha(center, center, size))

            // Corners and edge midpoints must strictly have alpha == 0
            assertEquals(0, StackBlur.computeRadialFeatherAlpha(0, 0, size))
            assertEquals(0, StackBlur.computeRadialFeatherAlpha(size - 1, 0, size))
            assertEquals(0, StackBlur.computeRadialFeatherAlpha(0, size - 1, size))
            assertEquals(0, StackBlur.computeRadialFeatherAlpha(size - 1, size - 1, size))
            assertEquals(0, StackBlur.computeRadialFeatherAlpha(0, center, size))
            assertEquals(0, StackBlur.computeRadialFeatherAlpha(size - 1, center, size))
            assertEquals(0, StackBlur.computeRadialFeatherAlpha(center, 0, size))
            assertEquals(0, StackBlur.computeRadialFeatherAlpha(center, size - 1, size))

            val solid = IntArray(size * size) { 0xFFCC4422.toInt() }
            val feathered = StackBlur.applyRadialAlphaFeather(solid, size)
            assertEquals(0xFF, (feathered[center * size + center] ushr 24) and 0xFF)

            for (i in 0 until size) {
                assertEquals(0, (feathered[i] ushr 24) and 0xFF)
                assertEquals(0, (feathered[(size - 1) * size + i] ushr 24) and 0xFF)
                assertEquals(0, (feathered[i * size] ushr 24) and 0xFF)
                assertEquals(0, (feathered[i * size + (size - 1)] ushr 24) and 0xFF)
            }

            // Center-to-edge radial falloff is monotonically non-increasing
            var prevAlpha = 255
            for (x in center until size) {
                val a = (feathered[center * size + x] ushr 24) and 0xFF
                assertTrue("Expected monotonic feather at x=$x: $a <= $prevAlpha", a <= prevAlpha)
                prevAlpha = a
            }
        }
    }

    @Test
    fun coverPalette_extractsDistinctColorsFromSyntheticBuffers() {
        val width = 32
        val height = 32
        val pixels = IntArray(width * height)
        for (i in pixels.indices) {
            pixels[i] = if (i % 3 == 0) {
                0xFF102840.toInt() // Deep navy
            } else {
                0xFFFF6D00.toInt() // Vibrant orange
            }
        }

        val palette = CoverPaletteExtractor.extractFromPixels(pixels)
        assertEquals(0xFF, (palette.deepBackdrop ushr 24) and 0xFF)
        assertEquals(0xFF, (palette.accentGlow ushr 24) and 0xFF)
        assertEquals(0xFF, (palette.glassTint ushr 24) and 0xFF)

        assertNotEquals(palette.deepBackdrop, palette.accentGlow)
        assertNotEquals(palette.deepBackdrop, palette.glassTint)
        assertNotEquals(palette.accentGlow, palette.glassTint)

        // Accent glow should remain noticeably brighter than deepBackdrop
        val accentR = (palette.accentGlow ushr 16) and 0xFF
        val deepR = (palette.deepBackdrop ushr 16) and 0xFF
        assertTrue("Expected accentGlow ($accentR) brighter than deepBackdrop ($deepR)", accentR > deepR)
    }

    @Test
    fun coverPalette_fallsBackGracefullyOnEmptyAndUniformAchromaticPixels() {
        val defaultPal = CoverPaletteExtractor.defaultPalette()

        assertEquals(defaultPal, CoverPaletteExtractor.extractFromPixels(IntArray(0)))

        val allBlack = IntArray(64) { 0xFF000000.toInt() }
        assertEquals(defaultPal, CoverPaletteExtractor.extractFromPixels(allBlack))

        val allWhite = IntArray(64) { 0xFFFFFFFF.toInt() }
        assertEquals(defaultPal, CoverPaletteExtractor.extractFromPixels(allWhite))

        val allTransparent = IntArray(64) { 0x00FF0000 }
        assertEquals(defaultPal, CoverPaletteExtractor.extractFromPixels(allTransparent))
    }

    @Test
    fun liquidGlassOptics_computesBoundedVelocityStretchXAndSpecularIntensity() {
        assertEquals(1.12f, LiquidGlassDrawable.OpticsMath.MAX_STRETCH_X, 0.0001f)
        assertEquals(1f, LiquidGlassDrawable.OpticsMath.computeVelocityStretchX(0f), 0.0001f)

        val slowStretch = LiquidGlassDrawable.OpticsMath.computeVelocityStretchX(450f)
        val fastStretch = LiquidGlassDrawable.OpticsMath.computeVelocityStretchX(2400f)
        val extremeStretch = LiquidGlassDrawable.OpticsMath.computeVelocityStretchX(50_000f)
        val negativeFast = LiquidGlassDrawable.OpticsMath.computeVelocityStretchX(-2400f)

        assertTrue(slowStretch > 1f && slowStretch < fastStretch)
        assertTrue(fastStretch <= 1.12f)
        assertTrue(extremeStretch <= 1.12f && extremeStretch > 1.11f)
        assertEquals(fastStretch, negativeFast, 0.0001f)

        val idleSpec = LiquidGlassDrawable.OpticsMath.computeSpecularIntensity(touchActive = false, stretchX = 1f)
        val touchSpec = LiquidGlassDrawable.OpticsMath.computeSpecularIntensity(touchActive = true, stretchX = 1f)
        val movingSpec = LiquidGlassDrawable.OpticsMath.computeSpecularIntensity(touchActive = true, stretchX = fastStretch)
        val dwellSpec = LiquidGlassDrawable.OpticsMath.computeSpecularIntensity(touchActive = true, stretchX = 1.12f, dwellFlash = 1f)

        assertEquals(0f, idleSpec, 0.0001f)
        assertTrue(touchSpec > idleSpec)
        assertTrue(movingSpec > touchSpec)
        assertTrue(dwellSpec in 0.99f..1f)
    }

    @Test
    fun tabBackdropSamplerMath_enforcesMax32PxBoundsExtractsChromaAndTriggersPolarity() {
        val sampler = LiquidGlassDrawable.TabBackdropSamplerMath
        assertEquals(32, sampler.MAX_SAMPLE_DIM_PX)
        assertEquals(16, sampler.DEFAULT_SAMPLE_DIM_PX)
        assertEquals(32, sampler.clampSampleDimension(64))
        assertEquals(16, sampler.clampSampleDimension(16))

        // Bright warm cover passing under the tab bar -> high luminance -> LIGHT polarity for SMALL glass
        val warmBrightPixels = IntArray(sampler.DEFAULT_SAMPLE_DIM_PX * sampler.DEFAULT_SAMPLE_DIM_PX) {
            0xFFF5D090.toInt()
        }
        val warmSample = sampler.computeAverageSample(warmBrightPixels)
        assertTrue("Expected bright warm luminance > 0.58f, got ${warmSample.luminance}", warmSample.luminance > 0.58f)
        assertEquals(0xFFF5D090.toInt(), warmSample.argb)
        assertTrue(
            LiquidGlassDrawable.BezelOpticsMath.resolvePolarityIsLight(
                LiquidGlassDrawable.GlassSurfaceScale.SMALL,
                warmSample.luminance,
                defaultLightMode = false
            )
        )

        // Deep cool cover -> low luminance -> DARK polarity
        val coolDarkPixels = IntArray(sampler.DEFAULT_SAMPLE_DIM_PX * sampler.DEFAULT_SAMPLE_DIM_PX) {
            0xFF14284A.toInt()
        }
        val coolSample = sampler.computeAverageSample(coolDarkPixels)
        assertTrue("Expected dark cool luminance < 0.25f, got ${coolSample.luminance}", coolSample.luminance < 0.25f)
        assertEquals(
            false,
            LiquidGlassDrawable.BezelOpticsMath.resolvePolarityIsLight(
                LiquidGlassDrawable.GlassSurfaceScale.SMALL,
                coolSample.luminance,
                defaultLightMode = false
            )
        )

        // Transparent/empty pixel buffer falls back gracefully
        val fallback = sampler.computeAverageSample(IntArray(16) { 0x00FF0000 }, count = 16, fallbackArgb = 0xFF203040.toInt())
        assertEquals(0xFF203040.toInt(), fallback.argb)

        // Smoothing interpolates smoothly without snapping immediately
        val smoothed = sampler.interpolateSample(coolSample.argb, coolSample.luminance, warmSample, factor = 0.25f)
        assertTrue(smoothed.luminance > coolSample.luminance && smoothed.luminance < warmSample.luminance)
    }
}
