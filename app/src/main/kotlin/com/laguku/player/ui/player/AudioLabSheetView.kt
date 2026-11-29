package com.laguku.player.ui.player

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import com.laguku.player.R
import com.laguku.player.audio.AudioEngine
import com.laguku.player.audio.TenBandBiquadEq
import com.laguku.player.model.AudioDspConfig
import com.laguku.player.model.CoverPalette
import com.laguku.player.service.ActiveOutputRoute
import com.laguku.player.service.BluetoothSettings
import com.laguku.player.ui.glass.CoverPaletteExtractor
import com.laguku.player.ui.glass.ElasticPullCapsuleView
import com.laguku.player.ui.glass.LiquidGlassDrawable
import com.laguku.player.ui.motion.LiquidGlassPressAnimator
import com.laguku.player.ui.motion.SpringAnimatorHelper
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Progressive-disclosure bottom-half Liquid Glass sheet consolidating all DSP,
 * Bluetooth intelligence, and tempo/loop controls into 3 clean capsule tabs:
 * 1) EQ 10-Band (+ active output route profile & presets)
 * 2) Akustik & Bluetooth (Crossfeed, Smart Loudness, Auto-Trim, Balance, Mono, Shuffle Crossfade,
 *    Sample Rate Passthrough, BT Latency Offset, BT Pre-Roll, Auto-Play / Auto-Pause TWS)
 * 3) Tempo & Loop (Speed 0.5x..2.0x, Pitch 0.5x..2.0x, AB-Loop, Chapter Markers)
 */
@SuppressLint("ViewConstructor")
class AudioLabSheetView(
    context: Context,
    private val onDismiss: () -> Unit
) : FrameLayout(context) {

    enum class LabTab { EQ_10, ACOUSTICS_BT, TEMPO_LOOP }

    interface Callbacks {
        fun onDspConfigChanged(config: AudioDspConfig)
        fun onBluetoothSettingsChanged(settings: BluetoothSettings, deviceLatencyMs: Long)
        fun onClearAbLoop()
        fun onSetAbStart()
        fun onSetAbEnd()
        fun onJumpToChapter(startMs: Long)
        fun onSleepTimerMinutesChanged(minutes: Int) {}
    }

    var callbacks: Callbacks? = null

    private val density = resources.displayMetrics.density
    private var palette: CoverPalette = CoverPaletteExtractor.defaultPalette()
    private var activeTab: LabTab = LabTab.EQ_10

    private var dspConfig: AudioDspConfig = AudioDspConfig()
    private var btSettings: BluetoothSettings = BluetoothSettings()
    private var btDeviceLatencyMs: Long = -180L
    private var activeRoute: ActiveOutputRoute? = null
    private var audioEngine: AudioEngine? = null
    private var sleepTimerMinutes: Int = 0

    private val sheetCard = LinearLayout(context)
    private val sheetGlass = LiquidGlassDrawable(context, 24f)
    private val routeBanner = TextView(context)
    private val tabRow = LinearLayout(context)
    private val tabViews = ArrayList<Pair<LabTab, TextView>>(3)
    private val scrollView = ScrollView(context)
    private val bodyContainer = LinearLayout(context)
    private val eqBandSliders = ArrayList<VerticalEqBandView>(TenBandBiquadEq.BAND_COUNT)
    private val eqBandValueLabels = ArrayList<TextView>(TenBandBiquadEq.BAND_COUNT)

    init {
        setBackgroundColor(0x9904060A.toInt())
        isClickable = true
        setOnClickListener { onDismiss() }
        buildUi()
        applyPalette(palette)
    }

    fun applyBottomInset(bottomPx: Int) {
        sheetCard.setPadding(dp(16), dp(16), dp(16), dp(16) + bottomPx)
    }

    fun setPalette(newPalette: CoverPalette) {
        palette = newPalette
        applyPalette(newPalette)
    }

    fun setGlassTransparency(level: Float) {
        sheetGlass.setContinuousTransparency(level)
    }

    fun setAccessibilityFlags(flags: LiquidGlassDrawable.AccessibilityFlags) {
        sheetGlass.setAccessibilityFlags(flags)
    }

    fun bindState(
        engine: AudioEngine?,
        route: ActiveOutputRoute?,
        bt: BluetoothSettings,
        deviceLatencyMs: Long,
        sleepTimerMinutes: Int = 0
    ) {
        audioEngine = engine
        activeRoute = route
        btSettings = bt
        btDeviceLatencyMs = deviceLatencyMs
        this.sleepTimerMinutes = sleepTimerMinutes.coerceIn(0, 90)
        dspConfig = engine?.getDspConfig() ?: AudioDspConfig()
        routeBanner.text = route?.let { "Rute Aktif: ${it.displayName} (${it.type.name})" } ?: "Rute Aktif: Speaker"
        renderActiveTab()
    }

    private fun buildUi() {
        sheetCard.apply {
            orientation = LinearLayout.VERTICAL
            background = sheetGlass
            setPadding(dp(16), dp(10), dp(16), dp(20))
            elevation = 20f * density
            isClickable = true
        }
        val grabberHandle = View(context).apply {
            background = GradientDrawable().apply {
                setColor(0x55FFFFFF)
                cornerRadius = 2f * density
            }
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(context).apply {
            text = context.getString(R.string.audio_lab_title)
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        }
        val closeBtn = TextView(context).apply {
            text = context.getString(R.string.eq_close)
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            minimumHeight = dp(48)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(0x24FFFFFF)
                cornerRadius = 14f * density
            }
            setPadding(dp(14), dp(8), dp(14), dp(8))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            setOnClickListener { onDismiss() }
        }
        headerRow.addView(titleTv, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(closeBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        routeBanner.apply {
            setTextColor(0xB3FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, dp(10))
        }

        tabRow.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val specs = listOf(
            LabTab.EQ_10 to context.getString(R.string.tab_eq_10),
            LabTab.ACOUSTICS_BT to context.getString(R.string.tab_acoustics_bt),
            LabTab.TEMPO_LOOP to context.getString(R.string.tab_tempo_loop)
        )
        for ((tab, label) in specs) {
            val tv = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                minimumHeight = dp(48)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(8), dp(8), dp(8), dp(8))
                LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
                setOnClickListener {
                    activeTab = tab
                    updateTabVisuals()
                    renderActiveTab()
                    SpringAnimatorHelper.springReveal(bodyContainer, fromTranslationY = 12f * density, fromScale = 0.99f)
                }
            }
            tabViews.add(tab to tv)
            tabRow.addView(tv, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        }

        bodyContainer.orientation = LinearLayout.VERTICAL
        scrollView.addView(bodyContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        sheetCard.addView(grabberHandle, LinearLayout.LayoutParams(dp(36), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(10)
        })
        sheetCard.addView(headerRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        sheetCard.addView(routeBanner, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        sheetCard.addView(tabRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

        val maxBodyH = (resources.displayMetrics.heightPixels * 0.48f).toInt()
        sheetCard.addView(scrollView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, maxBodyH))

        SpringAnimatorHelper.attachSwipeToDismiss(grabberHandle, sheetCard, onDismiss = onDismiss)
        SpringAnimatorHelper.attachSwipeToDismiss(headerRow, sheetCard, onDismiss = onDismiss)
        addView(sheetCard, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        updateTabVisuals()
    }

    private fun updateTabVisuals() {
        val activeColor = (0x66 shl 24) or (palette.accentGlow and 0x00FFFFFF)
        val inactiveColor = 0x1EFFFFFF
        for ((tab, tv) in tabViews) {
            val sel = tab == activeTab
            val bg = (tv.background as? GradientDrawable) ?: GradientDrawable().also {
                it.cornerRadius = 16f * density
                tv.background = it
            }
            bg.setColor(if (sel) activeColor else inactiveColor)
            tv.setTextColor(if (sel) 0xFFFFFFFF.toInt() else 0xA3FFFFFF.toInt())
        }
    }

    private fun renderActiveTab() {
        bodyContainer.removeAllViews()
        when (activeTab) {
            LabTab.EQ_10 -> renderEqTab()
            LabTab.ACOUSTICS_BT -> renderAcousticsBtTab()
            LabTab.TEMPO_LOOP -> renderTempoLoopTab()
        }
    }

    private fun renderEqTab() {
        eqBandSliders.clear()
        eqBandValueLabels.clear()

        addToggleRow("Aktifkan Equalizer 10-Band", dspConfig.eqEnabled) { checked ->
            dspConfig = dspConfig.copy(eqEnabled = checked)
            callbacks?.onDspConfigChanged(dspConfig)
        }

        // Preset strip
        val presetScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(4), 0, dp(10))
        }
        val presetRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for (presetName in TenBandBiquadEq.PRESET_NAMES) {
            val chip = TextView(context).apply {
                text = presetName
                setTextColor(0xFFFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                minimumHeight = dp(44)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(0x1EFFFFFF)
                    cornerRadius = 14f * density
                }
                setPadding(dp(12), dp(6), dp(12), dp(6))
                LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
                setOnClickListener {
                    val preset = TenBandBiquadEq.PRESETS[presetName] ?: return@setOnClickListener
                    dspConfig = dspConfig.copy(eqEnabled = true, eqBandsDb = preset.copyOf())
                    callbacks?.onDspConfigChanged(dspConfig)
                    if (eqBandSliders.size == TenBandBiquadEq.BAND_COUNT) {
                        for (idx in 0 until TenBandBiquadEq.BAND_COUNT) {
                            val v = preset[idx]
                            eqBandSliders[idx].setDb(v, animate = true)
                            eqBandValueLabels[idx].text = formatCompactDb(v)
                        }
                    } else {
                        renderActiveTab()
                    }
                }
            }
            presetRow.addView(chip, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            })
        }
        presetScroll.addView(presetRow)
        bodyContainer.addView(presetScroll)

        // Horizontal 10-band EQ deck (31 Hz -> 16 kHz) in thumb zone
        val eqDeckScroll = HorizontalScrollView(context).apply {
            isFillViewport = true
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(4), 0, dp(8))
        }
        val eqDeckRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        for (i in 0 until TenBandBiquadEq.BAND_COUNT) {
            val hz = TenBandBiquadEq.BAND_FREQUENCIES_HZ[i].toInt()
            val freqLabel = if (hz >= 1000) "${hz / 1000}k" else "$hz"
            val currentDb = dspConfig.eqBandsDb[i]

            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(2), dp(4), dp(2), dp(4))
            }
            val valTv = TextView(context).apply {
                text = formatCompactDb(currentDb)
                setTextColor(0xE6FFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                fontFeatureSettings = "tnum"
                gravity = Gravity.CENTER
                maxLines = 1
            }
            val bandSlider = VerticalEqBandView(context).apply {
                setAccentColor(palette.accentGlow)
                setDb(currentDb, animate = false)
                onDbChanged = { db, fromUser ->
                    valTv.text = formatCompactDb(db)
                    if (fromUser) {
                        val nextBands = dspConfig.eqBandsDb.copyOf()
                        nextBands[i] = db
                        dspConfig = dspConfig.copy(eqBandsDb = nextBands)
                        callbacks?.onDspConfigChanged(dspConfig)
                    }
                }
            }
            val freqTv = TextView(context).apply {
                text = freqLabel
                setTextColor(0xA3FFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                fontFeatureSettings = "tnum"
                gravity = Gravity.CENTER
                maxLines = 1
            }

            eqBandValueLabels.add(valTv)
            eqBandSliders.add(bandSlider)

            col.addView(valTv, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            col.addView(bandSlider, LinearLayout.LayoutParams(dp(40), dp(148)).apply {
                topMargin = dp(4)
                bottomMargin = dp(4)
            })
            col.addView(freqTv, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            eqDeckRow.addView(col, LinearLayout.LayoutParams(dp(42), LayoutParams.WRAP_CONTENT, 1f))
        }

        eqDeckScroll.addView(eqDeckRow)
        bodyContainer.addView(eqDeckScroll, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private fun renderAcousticsBtTab() {
        addSliderRow(
            label = "Crossfeed",
            initialValueText = "${(dspConfig.crossfeedLevel * 100).roundToInt()}%",
            maxProgress = 100,
            initialProgress = (dspConfig.crossfeedLevel * 100f).roundToInt().coerceIn(0, 100)
        ) { p, tv, fromUser ->
            tv.text = "$p%"
            if (fromUser) {
                dspConfig = dspConfig.copy(crossfeedLevel = p / 100f)
                callbacks?.onDspConfigChanged(dspConfig)
            }
        }

        addSliderRow(
            label = "L/R Balance",
            initialValueText = formatBalance(dspConfig.balance),
            maxProgress = 200,
            initialProgress = ((dspConfig.balance + 1f) * 100f).roundToInt().coerceIn(0, 200)
        ) { p, tv, fromUser ->
            val bal = (p - 100) / 100f
            tv.text = formatBalance(bal)
            if (fromUser) {
                dspConfig = dspConfig.copy(balance = bal)
                callbacks?.onDspConfigChanged(dspConfig)
            }
        }

        addToggleRow("Smart Loudness (RMS)", dspConfig.smartLoudnessEnabled) { checked ->
            dspConfig = dspConfig.copy(smartLoudnessEnabled = checked)
            callbacks?.onDspConfigChanged(dspConfig)
        }
        addToggleRow("Pangkas Hening Awal/Akhir (-65 dB)", dspConfig.autoTrimSilenceEnabled) { checked ->
            dspConfig = dspConfig.copy(autoTrimSilenceEnabled = checked)
            callbacks?.onDspConfigChanged(dspConfig)
        }
        addToggleRow("Mono Downmix", dspConfig.monoDownmix) { checked ->
            dspConfig = dspConfig.copy(monoDownmix = checked)
            callbacks?.onDspConfigChanged(dspConfig)
        }
        addToggleRow("Crossfade Shuffle 1.8s (Gapless di Album)", dspConfig.shuffleCrossfadeEnabled) { checked ->
            dspConfig = dspConfig.copy(shuffleCrossfadeEnabled = checked)
            callbacks?.onDspConfigChanged(dspConfig)
        }
        addToggleRow("Passthrough Sample Rate (USB DAC)", dspConfig.passthroughSampleRateEnabled) { checked ->
            dspConfig = dspConfig.copy(passthroughSampleRateEnabled = checked)
            callbacks?.onDspConfigChanged(dspConfig)
        }

        addSliderRow(
            label = "Latensi Lirik BT",
            initialValueText = "${btDeviceLatencyMs}ms",
            maxProgress = 100,
            initialProgress = ((btDeviceLatencyMs + 500L) / 10L).toInt().coerceIn(0, 100)
        ) { p, tv, fromUser ->
            val ms = (p * 10L) - 500L
            tv.text = "${ms}ms"
            if (fromUser) {
                btDeviceLatencyMs = ms
                btSettings = btSettings.copy(defaultBtLatencyOffsetMs = ms)
                callbacks?.onBluetoothSettingsChanged(btSettings, btDeviceLatencyMs)
            }
        }

        addToggleRow("BT Wake-Up Pre-Roll (~150ms)", btSettings.btPreRollEnabled) { checked ->
            btSettings = btSettings.copy(btPreRollEnabled = checked)
            dspConfig = dspConfig.copy(btPreRollEnabled = checked)
            callbacks?.onDspConfigChanged(dspConfig)
            callbacks?.onBluetoothSettingsChanged(btSettings, btDeviceLatencyMs)
        }
        addToggleRow("Putar Otomatis Saat TWS Terhubung", btSettings.autoPlayOnConnect) { checked ->
            btSettings = btSettings.copy(autoPlayOnConnect = checked)
            callbacks?.onBluetoothSettingsChanged(btSettings, btDeviceLatencyMs)
        }
        addToggleRow("Jeda Otomatis Saat TWS Dilepas", btSettings.autoPauseOnDisconnect) { checked ->
            btSettings = btSettings.copy(autoPauseOnDisconnect = checked)
            callbacks?.onBluetoothSettingsChanged(btSettings, btDeviceLatencyMs)
        }
    }

    private fun renderTempoLoopTab() {
        // Elastic Pull-to-Stretch Capsule for Vocal Tempo (0.75x .. 1.50x)
        bodyContainer.addView(TextView(context).apply {
            text = "Tempo Vokal (Tarik Elastis)"
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, dp(2), 0, dp(4))
        })
        val tempoCapsule = ElasticPullCapsuleView(context).apply {
            setAccentColor(palette.accentGlow)
            configure(
                minValue = 0.75f,
                maxValue = 1.50f,
                step = 0.05f,
                initialValue = dspConfig.speed.coerceIn(0.75f, 1.50f),
                pixelsPerStepDp = 9f,
                valueFormatter = { v -> String.format(Locale.US, "%.2f\u00D7", v) },
                previewFormatter = { v -> ElasticPullCapsuleView.ElasticPullMath.formatTempoPreview(v) }
            )
            onValuePreviewChanged = { nextSpeed ->
                dspConfig = dspConfig.copy(speed = nextSpeed)
                callbacks?.onDspConfigChanged(dspConfig)
            }
            onValueCommitted = { nextSpeed ->
                dspConfig = dspConfig.copy(speed = nextSpeed)
                callbacks?.onDspConfigChanged(dspConfig)
            }
            onTap = {
                setValue(1.00f, notify = true)
            }
        }
        bodyContainer.addView(tempoCapsule, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        // Elastic Pull-to-Stretch Capsule for Sleep Timer (0 .. 90 min)
        val cal = Calendar.getInstance()
        val nowH = cal.get(Calendar.HOUR_OF_DAY)
        val nowM = cal.get(Calendar.MINUTE)
        bodyContainer.addView(TextView(context).apply {
            text = "Timer Tidur (Tarik Elastis)"
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, dp(2), 0, dp(4))
        })
        val sleepCapsule = ElasticPullCapsuleView(context).apply {
            setAccentColor(palette.accentGlow)
            configure(
                minValue = 0f,
                maxValue = 90f,
                step = 5f,
                initialValue = sleepTimerMinutes.toFloat(),
                pixelsPerStepDp = 7.5f,
                valueFormatter = { v -> if (v.roundToInt() <= 0) "Off" else "${v.roundToInt()} min" },
                previewFormatter = { v ->
                    ElasticPullCapsuleView.ElasticPullMath.formatSleepTimerPreview(v.roundToInt(), nowH, nowM)
                }
            )
            onValueCommitted = { mins ->
                val m = mins.roundToInt().coerceIn(0, 90)
                sleepTimerMinutes = m
                callbacks?.onSleepTimerMinutesChanged(m)
            }
            onTap = {
                val next = if (sleepTimerMinutes > 0) 0 else 30
                setValue(next.toFloat(), notify = true)
            }
        }
        bodyContainer.addView(sleepCapsule, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        addSliderRow(
            label = "Kecepatan",
            initialValueText = String.format(java.util.Locale.US, "%.2fx", dspConfig.speed),
            maxProgress = 150,
            initialProgress = ((dspConfig.speed - 0.5f) * 100f).roundToInt().coerceIn(0, 150)
        ) { p, tv, fromUser ->
            val speed = (0.5f + p / 100f).coerceIn(0.5f, 2.0f)
            tv.text = String.format(java.util.Locale.US, "%.2fx", speed)
            if (fromUser) {
                dspConfig = dspConfig.copy(speed = speed)
                callbacks?.onDspConfigChanged(dspConfig)
            }
        }

        addSliderRow(
            label = "Nada (Pitch)",
            initialValueText = String.format(java.util.Locale.US, "%.2fx", dspConfig.pitch),
            maxProgress = 150,
            initialProgress = ((dspConfig.pitch - 0.5f) * 100f).roundToInt().coerceIn(0, 150)
        ) { p, tv, fromUser ->
            val pitch = (0.5f + p / 100f).coerceIn(0.5f, 2.0f)
            tv.text = String.format(java.util.Locale.US, "%.2fx", pitch)
            if (fromUser) {
                dspConfig = dspConfig.copy(pitch = pitch)
                callbacks?.onDspConfigChanged(dspConfig)
            }
        }

        val resetBtn = createChipButton("Reset Tempo & Nada 1.00x") {
            dspConfig = dspConfig.copy(speed = 1.0f, pitch = 1.0f)
            callbacks?.onDspConfigChanged(dspConfig)
            renderActiveTab()
        }
        bodyContainer.addView(resetBtn, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(48)).apply {
            topMargin = dp(4)
            bottomMargin = dp(12)
        })

        val abRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        abRow.addView(createChipButton("Set A") { callbacks?.onSetAbStart() }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        abRow.addView(createChipButton("Set B") { callbacks?.onSetAbEnd() }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        abRow.addView(createChipButton("Hapus AB") { callbacks?.onClearAbLoop() }, LinearLayout.LayoutParams(0, dp(48), 1f))
        bodyContainer.addView(abRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })

        val chapters = audioEngine?.getCurrentTrack()?.chapters.orEmpty()
        if (chapters.isNotEmpty()) {
            val chHeader = TextView(context).apply {
                text = "Penanda Bab (Chapters)"
                setTextColor(0xCCFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(0, dp(4), 0, dp(6))
            }
            bodyContainer.addView(chHeader)
            for (ch in chapters) {
                val sec = ch.startMs / 1000L
                val timeLabel = "${sec / 60}:${(sec % 60).toString().padStart(2, '0')}"
                val btn = createChipButton("$timeLabel \u2022 ${ch.title}") {
                    callbacks?.onJumpToChapter(ch.startMs)
                }.apply { fontFeatureSettings = "tnum" }
                bodyContainer.addView(btn, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(48)).apply {
                    bottomMargin = dp(6)
                })
            }
        }
    }

    private fun addToggleRow(label: String, initial: Boolean, onChanged: (Boolean) -> Unit) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(0, dp(4), 0, dp(4))
        }
        val tv = TextView(context).apply {
            text = label
            setTextColor(0xE6FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        @SuppressLint("UseSwitchCompatOrMaterialCode")
        val sw = Switch(context).apply {
            isChecked = initial
            thumbTintList = ColorStateList.valueOf(palette.accentGlow)
            trackTintList = ColorStateList.valueOf(0x44FFFFFF)
            setOnCheckedChangeListener { _, checked -> onChanged(checked) }
        }
        row.addView(tv, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        row.addView(sw)
        bodyContainer.addView(row)
    }

    private fun addSliderRow(
        label: String,
        initialValueText: String,
        maxProgress: Int,
        initialProgress: Int,
        onProgress: (Int, TextView, Boolean) -> Unit
    ) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(0, dp(2), 0, dp(2))
        }
        val labelTv = TextView(context).apply {
            text = label
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            width = dp(82)
        }
        val valTv = TextView(context).apply {
            text = initialValueText
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            fontFeatureSettings = "tnum"
            gravity = Gravity.END
            width = dp(60)
        }
        val sb = SeekBar(context).apply {
            max = maxProgress
            progress = initialProgress
            progressTintList = ColorStateList.valueOf(palette.accentGlow)
            thumbTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    onProgress(progress, valTv, fromUser)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        row.addView(labelTv)
        row.addView(sb, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        row.addView(valTv)
        bodyContainer.addView(row)
    }

    private fun createChipButton(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            background = GradientDrawable().apply {
                setColor(0x1EFFFFFF)
                cornerRadius = 16f * density
            }
            setPadding(dp(12), dp(8), dp(12), dp(8))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            setOnClickListener { onClick() }
        }
    }

    private fun formatCompactDb(db: Float): String {
        val rounded = (db * 10f).roundToInt() / 10f
        return when {
            rounded > 0f -> "+$rounded"
            rounded == 0f -> "0.0"
            else -> "$rounded"
        }
    }

    private fun formatBalance(bal: Float): String {
        val pct = (bal * 100f).roundToInt()
        return when {
            pct == 0 -> "C"
            pct < 0 -> "L ${-pct}%"
            else -> "R $pct%"
        }
    }

    private fun applyPalette(newPalette: CoverPalette) {
        sheetGlass.setPalette(newPalette)
        sheetGlass.setSurfaceScale(LiquidGlassDrawable.GlassSurfaceScale.LARGE)
        sheetGlass.setTintProfile(baseFraction = 0.88f, accentFraction = 0.14f)
        for (slider in eqBandSliders) {
            slider.setAccentColor(newPalette.accentGlow)
        }
        updateTabVisuals()
    }

    private fun dp(value: Int): Int = (value * density).toInt()

    /**
     * Vertical EQ band fader with zero allocations inside [onDraw] / [onTouchEvent],
     * 0 dB center detent haptic, and spring interpolation when presets apply.
     */
    private class VerticalEqBandView(context: Context) : View(context) {
        var onDbChanged: ((Float, Boolean) -> Unit)? = null

        private val density = resources.displayMetrics.density
        private var currentDb: Float = 0f
        private var lastDetentSign: Int = 0
        private var thumbScaleX: Float = 1f
        private var thumbScaleY: Float = 1f
        private var lastTouchY: Float = 0f
        private var lastTouchMs: Long = 0L
        private val mainHandler = Handler(Looper.getMainLooper())
        private val idleDecayRunnable = Runnable {
            val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context)
            val restScale = if (reduced) 1f else WaveformPillSeekBarView.ElasticThumbMath.ACTIVE_LIFT_SCALE
            animateThumbElasticity(restScale, restScale, bouncy = true)
        }

        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0x33FFFFFF
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = CoverPaletteExtractor.defaultPalette().accentGlow
        }
        private val centerTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (1.2f * density).coerceAtLeast(1f)
            color = 0x66FFFFFF
        }
        private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xFFFFFFFF.toInt()
        }
        private val trackRect = RectF()
        private val fillRect = RectF()
        private val thumbRect = RectF()

        fun setAccentColor(color: Int) {
            if (fillPaint.color != color) {
                fillPaint.color = color
                invalidate()
            }
        }

        fun setDb(db: Float, animate: Boolean) {
            val clamped = db.coerceIn(-12f, 12f)
            if (!animate || SpringAnimatorHelper.isReducedMotionEnabled(context)) {
                SpringAnimatorHelper.cancelSpring(this, 1)
                currentDb = clamped
                invalidate()
            } else {
                SpringAnimatorHelper.animateSpring(
                    key = this,
                    start = currentDb,
                    target = clamped,
                    stiffness = SpringAnimatorHelper.SPRING_STIFFNESS,
                    dampingRatio = SpringAnimatorHelper.SPRING_DAMPING_RATIO,
                    valueThreshold = 0.05f,
                    channel = 1,
                    onUpdate = { v ->
                        currentDb = v.coerceIn(-12f, 12f)
                        invalidate()
                    }
                )
            }
        }

        override fun onDetachedFromWindow() {
            mainHandler.removeCallbacks(idleDecayRunnable)
            SpringAnimatorHelper.cancelSpring(this, CHANNEL_DB)
            SpringAnimatorHelper.cancelSpring(this, CHANNEL_ELASTIC_X)
            SpringAnimatorHelper.cancelSpring(this, CHANNEL_ELASTIC_Y)
            super.onDetachedFromWindow()
        }

        private fun animateThumbElasticity(targetX: Float, targetY: Float, bouncy: Boolean) {
            val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context)
            if (reduced) {
                SpringAnimatorHelper.cancelSpring(this, CHANNEL_ELASTIC_X)
                SpringAnimatorHelper.cancelSpring(this, CHANNEL_ELASTIC_Y)
                thumbScaleX = 1f
                thumbScaleY = 1f
                invalidate()
                return
            }
            val profile = if (bouncy) SpringAnimatorHelper.SPRING_BOUNCY else SpringAnimatorHelper.SPRING_SNAPPY
            SpringAnimatorHelper.animateSpring(
                key = this,
                start = thumbScaleX,
                target = targetX,
                stiffness = profile.stiffness,
                dampingRatio = profile.dampingRatio,
                valueThreshold = 0.002f,
                channel = CHANNEL_ELASTIC_X,
                onUpdate = { sx ->
                    thumbScaleX = sx
                    invalidate()
                }
            )
            SpringAnimatorHelper.animateSpring(
                key = this,
                start = thumbScaleY,
                target = targetY,
                stiffness = profile.stiffness,
                dampingRatio = profile.dampingRatio,
                valueThreshold = 0.002f,
                channel = CHANNEL_ELASTIC_Y,
                onUpdate = { sy ->
                    thumbScaleY = sy
                    invalidate()
                }
            )
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width * 0.5f
            val vPad = 10f * density
            val top = vPad
            val bottom = (height - vPad).coerceAtLeast(top + 8f)
            val span = bottom - top
            val midY = top + span * 0.5f
            val trackHalfW = 2.2f * density

            trackRect.set(cx - trackHalfW, top, cx + trackHalfW, bottom)
            canvas.drawRoundRect(trackRect, trackHalfW, trackHalfW, trackPaint)

            canvas.drawLine(cx - 7f * density, midY, cx + 7f * density, midY, centerTickPaint)

            val norm = (currentDb / 12f).coerceIn(-1f, 1f)
            val thumbY = midY - norm * (span * 0.5f)
            if (abs(thumbY - midY) > 1f) {
                fillRect.set(
                    cx - trackHalfW,
                    minOf(midY, thumbY),
                    cx + trackHalfW,
                    maxOf(midY, thumbY)
                )
                canvas.drawRoundRect(fillRect, trackHalfW, trackHalfW, fillPaint)
            }

            val thumbHalfW = 9f * density * thumbScaleX
            val thumbHalfH = 4.5f * density * thumbScaleY
            thumbRect.set(cx - thumbHalfW, thumbY - thumbHalfH, cx + thumbHalfW, thumbY + thumbHalfH)
            canvas.drawRoundRect(thumbRect, thumbHalfH, thumbHalfH, thumbPaint)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    SpringAnimatorHelper.cancelSpring(this, CHANNEL_DB)
                    SpringAnimatorHelper.cancelSpring(this, CHANNEL_ELASTIC_X)
                    SpringAnimatorHelper.cancelSpring(this, CHANNEL_ELASTIC_Y)
                    mainHandler.removeCallbacks(idleDecayRunnable)
                    lastTouchY = event.y
                    lastTouchMs = SystemClock.elapsedRealtime()
                    val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context)
                    if (!reduced) {
                        val lift = WaveformPillSeekBarView.ElasticThumbMath.ACTIVE_LIFT_SCALE
                        animateThumbElasticity(lift, lift, bouncy = false)
                    }
                    parent?.requestDisallowInterceptTouchEvent(true)
                    updateFromY(event.y)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val nowMs = SystemClock.elapsedRealtime()
                    val dtSec = ((nowMs - lastTouchMs).coerceAtLeast(1L)) / 1000f
                    val vyPxPerSec = (event.y - lastTouchY) / dtSec
                    lastTouchY = event.y
                    lastTouchMs = nowMs
                    val reduced = SpringAnimatorHelper.isReducedMotionEnabled(context)
                    if (!reduced) {
                        SpringAnimatorHelper.cancelSpring(this, CHANNEL_ELASTIC_X)
                        SpringAnimatorHelper.cancelSpring(this, CHANNEL_ELASTIC_Y)
                        val lift = WaveformPillSeekBarView.ElasticThumbMath.ACTIVE_LIFT_SCALE
                        val stretchY = WaveformPillSeekBarView.ElasticThumbMath.computeStretchX(vyPxPerSec, reducedMotion = false)
                        val squashX = WaveformPillSeekBarView.ElasticThumbMath.computeSquashY(stretchY)
                        thumbScaleX = lift * squashX
                        thumbScaleY = lift * stretchY
                        mainHandler.removeCallbacks(idleDecayRunnable)
                        mainHandler.postDelayed(idleDecayRunnable, IDLE_DECAY_DELAY_MS)
                        invalidate()
                    }
                    updateFromY(event.y)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(idleDecayRunnable)
                    animateThumbElasticity(1f, 1f, bouncy = true)
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private companion object {
            const val CHANNEL_DB = 1
            const val CHANNEL_ELASTIC_X = 2
            const val CHANNEL_ELASTIC_Y = 3
            const val IDLE_DECAY_DELAY_MS = 90L
        }

        override fun performClick(): Boolean = super.performClick()

        private fun updateFromY(y: Float) {
            val vPad = 10f * density
            val top = vPad
            val bottom = (height - vPad).coerceAtLeast(top + 8f)
            val frac = ((bottom - y) / (bottom - top)).coerceIn(0f, 1f)
            val rawDb = (frac * 24f - 12f).coerceIn(-12f, 12f)
            val stepped = (rawDb * 2f).roundToInt() / 2f
            val sign = when {
                stepped > 0.25f -> 1
                stepped < -0.25f -> -1
                else -> 0
            }
            if (sign == 0 && lastDetentSign != 0) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            lastDetentSign = sign
            if (currentDb != stepped) {
                currentDb = stepped
                onDbChanged?.invoke(stepped, true)
                invalidate()
            }
        }
    }
}
