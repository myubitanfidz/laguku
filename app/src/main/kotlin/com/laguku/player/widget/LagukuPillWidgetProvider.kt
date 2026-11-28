package com.laguku.player.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import com.laguku.player.MainActivity
import com.laguku.player.R
import com.laguku.player.metadata.BinaryTagReader
import com.laguku.player.metadata.SongDisplayFormatter
import com.laguku.player.model.CoverPalette
import com.laguku.player.model.Track
import com.laguku.player.service.PlaybackService
import com.laguku.player.ui.glass.CoverPaletteExtractor
import com.laguku.player.ui.glass.StackBlur
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Resizable 4-layer Liquid Glass home-screen pill widget for Laguku.
 *
 * Updates strictly on playback events pushed from [PlaybackService] with zero polling timers.
 * Offscreen 4-layer glass composition and StackBlur run off the main thread on [widgetExecutor],
 * keyed by `(widthPx, heightPx, dominantColor, isPlaying)` within Binder's 1 MB budget.
 */
class LagukuPillWidgetProvider : AppWidgetProvider() {

    enum class WidgetLayoutMode {
        COMPACT,
        STANDARD,
        EXPANDED
    }

    enum class PinWidgetStatus {
        PIN_REQUEST_SENT,
        UNSUPPORTED_USE_MANUAL_GUIDE
    }

    data class BackdropCacheKey(
        val widthPx: Int,
        val heightPx: Int,
        val dominantColor: Int,
        val isPlaying: Boolean
    )

    class BackdropBitmapCache<T>(private val maxEntries: Int = 2) {
        private val entries = LinkedHashMap<BackdropCacheKey, T>(maxEntries + 1, 0.75f, true)

        @Synchronized
        fun get(key: BackdropCacheKey): T? = entries[key]

        @Synchronized
        fun put(key: BackdropCacheKey, value: T): T? {
            entries[key] = value
            if (entries.size <= maxEntries) return null
            val eldestKey = entries.entries.firstOrNull()?.key ?: return null
            return entries.remove(eldestKey)
        }

        @Synchronized
        fun size(): Int = entries.size

        @Synchronized
        fun clear(): List<T> {
            val all = entries.values.toList()
            entries.clear()
            return all
        }
    }

    object WidgetOpticsMath {
        const val MAX_BACKDROP_WIDTH_PX = 720
        const val MAX_BACKDROP_HEIGHT_PX = 180
        const val OUTER_MARGIN_DP = 4f
        const val INNER_ARTWORK_PADDING_DP = 8f
        const val BEZEL_HINT_DP = 10f

        const val NEUTRAL_IDLE_COLOR = 0xFF1A202C.toInt()
        const val GLASS_BASE_DARK = 0xFF0C0E14.toInt()

        const val ALPHA_DARK_BACKDROP = 0.58f
        const val ALPHA_LIGHT_BACKDROP = 0.68f

        const val RIM_ALPHA_UPPER_LEFT = 0.65f
        const val RIM_ALPHA_MID = 0.10f
        const val RIM_ALPHA_LOWER_RIGHT = 0.35f

        fun computeBackdropSizePx(
            widthDp: Int,
            heightDp: Int,
            density: Float
        ): Pair<Int, Int> {
            val contentWidthDp = (widthDp - OUTER_MARGIN_DP * 2f).coerceAtLeast(120f)
            val contentHeightDp = (heightDp - OUTER_MARGIN_DP * 2f).coerceAtLeast(44f)
            val scale = density.coerceIn(1.5f, 2.5f)
            var w = (contentWidthDp * scale).roundToInt().coerceAtLeast(1)
            var h = (contentHeightDp * scale).roundToInt().coerceAtLeast(1)
            if (w > MAX_BACKDROP_WIDTH_PX || h > MAX_BACKDROP_HEIGHT_PX) {
                val factor = minOf(
                    MAX_BACKDROP_WIDTH_PX.toFloat() / w,
                    MAX_BACKDROP_HEIGHT_PX.toFloat() / h
                )
                w = (w * factor).roundToInt().coerceAtLeast(1)
                h = (h * factor).roundToInt().coerceAtLeast(1)
            }
            return w to h
        }

        fun computeConcentricArtworkRadiusDp(
            capsuleHeightDp: Float,
            innerPaddingDp: Float = INNER_ARTWORK_PADDING_DP
        ): Float {
            val outerRadiusDp = capsuleHeightDp.coerceAtLeast(24f) * 0.5f
            return (outerRadiusDp - innerPaddingDp).coerceIn(12f, 16f)
        }

        fun computeConcentricArtworkRadiusPx(
            artworkSizePx: Int,
            capsuleHeightDp: Float,
            innerPaddingDp: Float = INNER_ARTWORK_PADDING_DP
        ): Float {
            val artSpanDp = (capsuleHeightDp - innerPaddingDp * 1.5f).coerceAtLeast(24f)
            val radiusDp = computeConcentricArtworkRadiusDp(capsuleHeightDp, innerPaddingDp)
            return ((radiusDp / artSpanDp) * artworkSizePx).coerceIn(8f, artworkSizePx * 0.45f)
        }

        fun computeAmbientTintColors(
            dominantColor: Int,
            accentGlow: Int = dominantColor,
            isLightBackdrop: Boolean = false
        ): Pair<Int, Int> {
            val alpha = if (isLightBackdrop) ALPHA_LIGHT_BACKDROP else ALPHA_DARK_BACKDROP
            val alphaByte = (alpha * 255f).roundToInt().coerceIn(0, 255)
            val topTint = blendDarkGlass(accentGlow, dominantColor, bleedWeight = 0.28f, maxChannel = 54)
            val bottomTint = blendDarkGlass(dominantColor, GLASS_BASE_DARK, bleedWeight = 0.18f, maxChannel = 34)
            return ((alphaByte shl 24) or (topTint and 0x00FFFFFF)) to
                ((alphaByte shl 24) or (bottomTint and 0x00FFFFFF))
        }

        fun computeDirectionalRimAlphas(): Triple<Float, Float, Float> {
            return Triple(RIM_ALPHA_UPPER_LEFT, RIM_ALPHA_MID, RIM_ALPHA_LOWER_RIGHT)
        }

        fun computeRelativeLuminance(argb: Int): Double {
            fun linearize(channel: Int): Double {
                val c = (channel and 0xFF) / 255.0
                return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
            }
            val r = linearize(argb ushr 16)
            val g = linearize(argb ushr 8)
            val b = linearize(argb)
            return 0.2126 * r + 0.7152 * g + 0.0722 * b
        }

        fun computeContrastRatio(foregroundArgb: Int, backgroundArgb: Int): Double {
            val l1 = computeRelativeLuminance(foregroundArgb)
            val l2 = computeRelativeLuminance(backgroundArgb)
            val lighter = maxOf(l1, l2)
            val darker = minOf(l1, l2)
            return (lighter + 0.05) / (darker + 0.05)
        }

        private fun blendDarkGlass(
            sourceA: Int,
            sourceB: Int,
            bleedWeight: Float,
            maxChannel: Int
        ): Int {
            val baseR = (GLASS_BASE_DARK ushr 16) and 0xFF
            val baseG = (GLASS_BASE_DARK ushr 8) and 0xFF
            val baseB = GLASS_BASE_DARK and 0xFF

            val aR = (((sourceA ushr 16) and 0xFF) * 0.6f + ((sourceB ushr 16) and 0xFF) * 0.4f)
            val aG = (((sourceA ushr 8) and 0xFF) * 0.6f + ((sourceB ushr 8) and 0xFF) * 0.4f)
            val aB = ((sourceA and 0xFF) * 0.6f + (sourceB and 0xFF) * 0.4f)

            val w = bleedWeight.coerceIn(0f, 0.45f)
            val inv = 1f - w
            val r = (baseR * inv + aR * w).roundToInt().coerceIn(0, maxChannel)
            val g = (baseG * inv + aG * w).roundToInt().coerceIn(0, maxChannel)
            val b = (baseB * inv + aB * w).roundToInt().coerceIn(0, maxChannel)
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    data class WidgetPlaybackSnapshot(
        val trackId: Long = -1L,
        val trackUri: String = "",
        val filePath: String = "",
        val displayTitle: String = "",
        val artist: String = "",
        val album: String = "",
        val qualityBadge: String = "",
        val durationMs: Long = 0L,
        val isPlaying: Boolean = false,
        val queueIndex: Int = -1
    ) {
        fun hasTrack(): Boolean {
            return trackId > 0L || trackUri.isNotBlank() || filePath.isNotBlank() || displayTitle.isNotBlank()
        }

        companion object {
            val EMPTY = WidgetPlaybackSnapshot()

            fun fromTrack(track: Track?, isPlaying: Boolean, queueIndex: Int): WidgetPlaybackSnapshot {
                if (track == null) return EMPTY.copy(isPlaying = false)
                return WidgetPlaybackSnapshot(
                    trackId = track.id,
                    trackUri = track.contentUri,
                    filePath = track.path,
                    displayTitle = SongDisplayFormatter.formatTitle(track.title, track.artist, fallback = ""),
                    artist = SongDisplayFormatter.formatArtist(track.artist, fallback = ""),
                    album = track.album,
                    qualityBadge = track.quality.formatBadge(),
                    durationMs = track.durationMs,
                    isPlaying = isPlaying,
                    queueIndex = queueIndex
                )
            }
        }
    }

    object WidgetSyncLogic {
        fun resolveAuthoritativeSnapshot(
            liveTrack: Track?,
            livePlaying: Boolean,
            liveQueueIndex: Int,
            persisted: WidgetPlaybackSnapshot
        ): WidgetPlaybackSnapshot {
            if (liveTrack != null) {
                return WidgetPlaybackSnapshot.fromTrack(liveTrack, livePlaying, liveQueueIndex)
            }
            return if (persisted.hasTrack()) {
                persisted.copy(isPlaying = false)
            } else {
                WidgetPlaybackSnapshot.EMPTY
            }
        }

        fun findMatchingTrackIndex(
            tracks: List<Track>,
            trackId: Long,
            trackUri: String?,
            filePath: String?
        ): Int {
            if (tracks.isEmpty()) return -1
            if (trackId > 0L) {
                val byId = tracks.indexOfFirst { it.id == trackId }
                if (byId >= 0) return byId
            }
            if (!trackUri.isNullOrBlank()) {
                val byUri = tracks.indexOfFirst { it.contentUri == trackUri }
                if (byUri >= 0) return byUri
            }
            if (!filePath.isNullOrBlank()) {
                val byPath = tracks.indexOfFirst { it.path == filePath }
                if (byPath >= 0) return byPath
            }
            return -1
        }

        fun resolveColdStartTargetIndex(
            tracks: List<Track>,
            action: String,
            trackId: Long,
            trackUri: String?,
            filePath: String?,
            fallbackIndex: Int
        ): Int {
            if (tracks.isEmpty()) return -1
            val matched = findMatchingTrackIndex(tracks, trackId, trackUri, filePath)
            val base = when {
                matched >= 0 -> matched
                fallbackIndex in tracks.indices -> fallbackIndex
                else -> 0
            }
            return when (action) {
                PlaybackService.ACTION_NEXT -> (base + 1) % tracks.size
                PlaybackService.ACTION_PREVIOUS -> if (base > 0) base - 1 else tracks.lastIndex
                else -> base
            }
        }

        fun resolveWidgetActionToServiceAction(widgetAction: String?): String? {
            return when (widgetAction) {
                ACTION_WIDGET_PLAY_PAUSE -> PlaybackService.ACTION_PLAY_PAUSE
                ACTION_WIDGET_NEXT -> PlaybackService.ACTION_NEXT
                ACTION_WIDGET_PREV -> PlaybackService.ACTION_PREVIOUS
                else -> null
            }
        }
    }

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        val appContext = context.applicationContext
        val manager = AppWidgetManager.getInstance(appContext)
        val ids = manager.getAppWidgetIds(ComponentName(appContext, LagukuPillWidgetProvider::class.java))
        if (ids.isNotEmpty()) {
            onUpdate(appContext, manager, ids)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val appContext = context.applicationContext
        when (intent.action) {
            ACTION_WIDGET_PINNED -> {
                val manager = AppWidgetManager.getInstance(appContext)
                val ids = manager.getAppWidgetIds(ComponentName(appContext, LagukuPillWidgetProvider::class.java))
                if (ids.isNotEmpty()) {
                    onUpdate(appContext, manager, ids)
                }
            }
            ACTION_WIDGET_PLAY_PAUSE,
            ACTION_WIDGET_NEXT,
            ACTION_WIDGET_PREV -> {
                val serviceAction = WidgetSyncLogic.resolveWidgetActionToServiceAction(intent.action) ?: return
                val persisted = loadSnapshot(appContext)
                val trackId = intent.getLongExtra(EXTRA_WIDGET_TRACK_ID, persisted.trackId)
                val trackUri = intent.getStringExtra(EXTRA_WIDGET_TRACK_URI)?.takeIf { it.isNotBlank() } ?: persisted.trackUri
                val trackPath = intent.getStringExtra(EXTRA_WIDGET_TRACK_PATH)?.takeIf { it.isNotBlank() } ?: persisted.filePath
                val queueIndex = intent.getIntExtra(EXTRA_WIDGET_QUEUE_INDEX, persisted.queueIndex)
                dispatchActionToPlaybackService(appContext, serviceAction, trackId, trackUri, trackPath, queueIndex)
            }
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val appContext = context.applicationContext
        val state = resolveCurrentWidgetState(appContext)
        val density = appContext.resources.displayMetrics.density
        var needsAsyncRender = state.snapshot.filePath.isNotBlank() &&
            (state.artworkPath != state.snapshot.filePath || state.roundedArtworkBitmap == null || state.roundedArtworkBitmap.isRecycled)

        for (appWidgetId in appWidgetIds) {
            val options = appWidgetManager.getAppWidgetOptions(appWidgetId)
            val minWidthDp = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, DEFAULT_MIN_WIDTH_DP)
            val minHeightDp = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, DEFAULT_MIN_HEIGHT_DP)
            val (bmpW, bmpH) = WidgetOpticsMath.computeBackdropSizePx(minWidthDp, minHeightDp, density)
            val key = BackdropCacheKey(bmpW, bmpH, state.dominantColor, state.snapshot.isPlaying)
            val cachedBmp = backdropCache.get(key)?.takeIf { !it.isRecycled }
            if (cachedBmp == null) needsAsyncRender = true
            applyWidgetUpdate(appContext, appWidgetManager, appWidgetId, state, cachedBmp, options)
        }
        if (needsAsyncRender) {
            val idsCopy = appWidgetIds.copyOf()
            widgetExecutor.execute {
                val hydrated = hydrateArtworkIfNeeded(appContext, resolveCurrentWidgetState(appContext))
                cachedState = hydrated
                for (id in idsCopy) {
                    renderAndApplyForWidgetId(appContext, appWidgetManager, id, hydrated)
                }
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        val appContext = context.applicationContext
        val state = resolveCurrentWidgetState(appContext)
        val density = appContext.resources.displayMetrics.density
        val minWidthDp = newOptions.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, DEFAULT_MIN_WIDTH_DP)
        val minHeightDp = newOptions.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, DEFAULT_MIN_HEIGHT_DP)
        val (bmpW, bmpH) = WidgetOpticsMath.computeBackdropSizePx(minWidthDp, minHeightDp, density)
        val key = BackdropCacheKey(bmpW, bmpH, state.dominantColor, state.snapshot.isPlaying)
        val cachedBmp = backdropCache.get(key)?.takeIf { !it.isRecycled }
        applyWidgetUpdate(appContext, appWidgetManager, appWidgetId, state, cachedBmp, newOptions)
        if (cachedBmp == null || (state.snapshot.filePath.isNotBlank() && state.roundedArtworkBitmap == null)) {
            widgetExecutor.execute {
                val hydrated = hydrateArtworkIfNeeded(appContext, resolveCurrentWidgetState(appContext))
                cachedState = hydrated
                renderAndApplyForWidgetId(appContext, appWidgetManager, appWidgetId, hydrated, newOptions)
            }
        }
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        widgetExecutor.execute {
            for (bmp in backdropCache.clear()) {
                if (!bmp.isRecycled) bmp.recycle()
            }
            pendingRecycleBackdrop?.takeIf { !it.isRecycled }?.recycle()
            pendingRecycleBackdrop = null
            pendingRecycleBlurred?.takeIf { !it.isRecycled }?.recycle()
            pendingRecycleBlurred = null
        }
    }

    private data class CachedWidgetState(
        val snapshot: WidgetPlaybackSnapshot = WidgetPlaybackSnapshot.EMPTY,
        val artworkPath: String? = null,
        val artworkIdentity: Int = 0,
        val palette: CoverPalette = CoverPaletteExtractor.defaultPalette(),
        val dominantColor: Int = WidgetOpticsMath.NEUTRAL_IDLE_COLOR,
        val blurred64: Bitmap? = null,
        val roundedArtworkBitmap: Bitmap? = null
    )

    companion object {
        const val EXTRA_OPEN_NOW_PLAYING = "com.laguku.player.EXTRA_OPEN_NOW_PLAYING"
        const val EXTRA_WIDGET_TRACK_ID = "com.laguku.player.EXTRA_WIDGET_TRACK_ID"
        const val EXTRA_WIDGET_TRACK_URI = "com.laguku.player.EXTRA_WIDGET_TRACK_URI"
        const val EXTRA_WIDGET_TRACK_PATH = "com.laguku.player.EXTRA_WIDGET_TRACK_PATH"
        const val EXTRA_WIDGET_QUEUE_INDEX = "com.laguku.player.EXTRA_WIDGET_QUEUE_INDEX"

        const val ACTION_WIDGET_PINNED = "com.laguku.player.action.WIDGET_PINNED"
        const val ACTION_WIDGET_PLAY_PAUSE = "com.laguku.player.widget.ACTION_PLAY_PAUSE"
        const val ACTION_WIDGET_NEXT = "com.laguku.player.widget.ACTION_NEXT"
        const val ACTION_WIDGET_PREV = "com.laguku.player.widget.ACTION_PREV"
        const val ACTION_WIDGET_OPEN_PLAYER = "com.laguku.player.widget.ACTION_OPEN_PLAYER"

        const val REQ_OPEN_PLAYER = 200
        const val REQ_PREV = 201
        const val REQ_PLAY_PAUSE = 202
        const val REQ_NEXT = 203
        const val REQ_PIN_WIDGET = 204

        private const val PREFS_NAME = "laguku_widget_state"
        private const val KEY_TRACK_ID = "track_id"
        private const val KEY_TRACK_URI = "track_uri"
        private const val KEY_FILE_PATH = "file_path"
        private const val KEY_DISPLAY_TITLE = "display_title"
        private const val KEY_ARTIST = "artist"
        private const val KEY_ALBUM = "album"
        private const val KEY_QUALITY_BADGE = "quality_badge"
        private const val KEY_DURATION_MS = "duration_ms"
        private const val KEY_IS_PLAYING = "is_playing"
        private const val KEY_QUEUE_INDEX = "queue_index"

        private const val ARTWORK_SIZE_PX = 128
        private const val STACK_BLUR_RADIUS = 12

        private const val DEFAULT_MIN_WIDTH_DP = 250
        private const val DEFAULT_MIN_HEIGHT_DP = 56

        private const val SHEEN_TOP_COLOR = 0x36FFFFFF
        private const val SHEEN_BOTTOM_COLOR = 0x00FFFFFF
        private const val DEPTH_TOP_COLOR = 0x00000000
        private const val DEPTH_BOTTOM_COLOR = 0x28000000

        private val widgetExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "LagukuWidgetWorker").apply { isDaemon = true }
        }

        private val backdropCache = BackdropBitmapCache<Bitmap>(maxEntries = 2)

        @Volatile
        private var cachedState: CachedWidgetState = CachedWidgetState()
        private var pendingRecycleBackdrop: Bitmap? = null
        private var pendingRecycleBlurred: Bitmap? = null
        private var pendingRecycleArtwork: Bitmap? = null

        fun persistSnapshot(
            context: Context,
            track: Track?,
            isPlaying: Boolean,
            queueIndex: Int = -1
        ) {
            val snapshot = WidgetPlaybackSnapshot.fromTrack(track, isPlaying, queueIndex)
            saveSnapshot(context, snapshot)
        }

        fun saveSnapshot(context: Context, snapshot: WidgetPlaybackSnapshot) {
            runCatching {
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                prefs.edit()
                    .putLong(KEY_TRACK_ID, snapshot.trackId)
                    .putString(KEY_TRACK_URI, snapshot.trackUri)
                    .putString(KEY_FILE_PATH, snapshot.filePath)
                    .putString(KEY_DISPLAY_TITLE, snapshot.displayTitle)
                    .putString(KEY_ARTIST, snapshot.artist)
                    .putString(KEY_ALBUM, snapshot.album)
                    .putString(KEY_QUALITY_BADGE, snapshot.qualityBadge)
                    .putLong(KEY_DURATION_MS, snapshot.durationMs)
                    .putBoolean(KEY_IS_PLAYING, snapshot.isPlaying)
                    .putInt(KEY_QUEUE_INDEX, snapshot.queueIndex)
                    .apply()
            }
        }

        fun loadSnapshot(context: Context): WidgetPlaybackSnapshot {
            return runCatching {
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                WidgetPlaybackSnapshot(
                    trackId = prefs.getLong(KEY_TRACK_ID, -1L),
                    trackUri = prefs.getString(KEY_TRACK_URI, "").orEmpty(),
                    filePath = prefs.getString(KEY_FILE_PATH, "").orEmpty(),
                    displayTitle = prefs.getString(KEY_DISPLAY_TITLE, "").orEmpty(),
                    artist = prefs.getString(KEY_ARTIST, "").orEmpty(),
                    album = prefs.getString(KEY_ALBUM, "").orEmpty(),
                    qualityBadge = prefs.getString(KEY_QUALITY_BADGE, "").orEmpty(),
                    durationMs = prefs.getLong(KEY_DURATION_MS, 0L),
                    isPlaying = prefs.getBoolean(KEY_IS_PLAYING, false),
                    queueIndex = prefs.getInt(KEY_QUEUE_INDEX, -1)
                )
            }.getOrDefault(WidgetPlaybackSnapshot.EMPTY)
        }

        private fun resolveCurrentWidgetState(context: Context): CachedWidgetState {
            val live = PlaybackService.getLiveWidgetState()
            val persisted = loadSnapshot(context)
            val authoritative = WidgetSyncLogic.resolveAuthoritativeSnapshot(
                liveTrack = live?.track,
                livePlaying = live?.isPlaying == true,
                liveQueueIndex = live?.queueIndex ?: -1,
                persisted = persisted
            )
            val prev = cachedState
            val sameTrack = authoritative.filePath.isNotBlank() && authoritative.filePath == prev.artworkPath
            return if (sameTrack) {
                prev.copy(snapshot = authoritative)
            } else {
                CachedWidgetState(snapshot = authoritative)
            }
        }

        private fun hydrateArtworkIfNeeded(context: Context, state: CachedWidgetState): CachedWidgetState {
            val path = state.snapshot.filePath
            if (path.isBlank()) return state
            val prev = cachedState
            if (path == prev.artworkPath &&
                prev.roundedArtworkBitmap != null &&
                !prev.roundedArtworkBitmap.isRecycled &&
                prev.blurred64 != null &&
                !prev.blurred64.isRecycled
            ) {
                return prev.copy(snapshot = state.snapshot)
            }
            val liveArt = PlaybackService.getLiveWidgetState()
                ?.takeIf { it.track?.path == path }
                ?.artwork
                ?.takeIf { !it.isRecycled }
            val decoded = liveArt ?: runCatching {
                val bytes = BinaryTagReader.read(File(path)).artworkBytes ?: return@runCatching null
                decodeBoundedArtwork(bytes, ARTWORK_SIZE_PX * 2)
            }.getOrNull() ?: return state

            val palette = CoverPaletteExtractor.extract(decoded)
            val dominantColor = palette.glassTint
            val blurred64 = StackBlur.createBlurredBackdrop(decoded, radius = STACK_BLUR_RADIUS)
            val density = context.resources.displayMetrics.density
            val cornerPx = WidgetOpticsMath.computeConcentricArtworkRadiusPx(
                artworkSizePx = ARTWORK_SIZE_PX,
                capsuleHeightDp = DEFAULT_MIN_HEIGHT_DP - WidgetOpticsMath.OUTER_MARGIN_DP * 2f
            )
            val roundedArt = createRoundedArtworkBitmap(decoded, cornerPx, density)
            val artId = System.identityHashCode(decoded)
            if (decoded !== liveArt && !decoded.isRecycled) {
                decoded.recycle()
            }
            return CachedWidgetState(
                snapshot = state.snapshot,
                artworkPath = path,
                artworkIdentity = artId,
                palette = palette,
                dominantColor = dominantColor,
                blurred64 = blurred64,
                roundedArtworkBitmap = roundedArt
            )
        }

        private fun decodeBoundedArtwork(bytes: ByteArray, maxDim: Int): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return null
            var sample = 1
            while (w / sample > maxDim * 2 || h / sample > maxDim * 2) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        }

        private fun dispatchActionToPlaybackService(
            context: Context,
            serviceAction: String,
            trackId: Long,
            trackUri: String,
            trackPath: String,
            queueIndex: Int
        ) {
            val serviceIntent = Intent(context, PlaybackService::class.java).apply {
                action = serviceAction
                putExtra(EXTRA_WIDGET_TRACK_ID, trackId)
                putExtra(EXTRA_WIDGET_TRACK_URI, trackUri)
                putExtra(EXTRA_WIDGET_TRACK_PATH, trackPath)
                putExtra(EXTRA_WIDGET_QUEUE_INDEX, queueIndex)
            }
            val started = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(serviceIntent)
                } else {
                    context.startService(serviceIntent)
                }
                true
            }.getOrDefault(false)
            if (!started) {
                runCatching { context.startService(serviceIntent) }
            }
        }

        /**
         * Resolves adaptive layout mode from launcher-supplied widget dimensions in dp.
         */
        fun resolveLayoutMode(minWidthDp: Int, minHeightDp: Int): WidgetLayoutMode {
            return when {
                minHeightDp >= 110 -> WidgetLayoutMode.EXPANDED
                minHeightDp < 110 && minWidthDp < 220 -> WidgetLayoutMode.COMPACT
                else -> WidgetLayoutMode.STANDARD
            }
        }

        fun resolvePinRequestStatus(
            isPinSupported: Boolean,
            requestAccepted: Boolean
        ): PinWidgetStatus {
            return if (isPinSupported && requestAccepted) {
                PinWidgetStatus.PIN_REQUEST_SENT
            } else {
                PinWidgetStatus.UNSUPPORTED_USE_MANUAL_GUIDE
            }
        }

        fun resolvePinFeedbackRes(status: PinWidgetStatus): Int {
            return when (status) {
                PinWidgetStatus.PIN_REQUEST_SENT -> R.string.pin_widget_requested
                PinWidgetStatus.UNSUPPORTED_USE_MANUAL_GUIDE -> R.string.pin_widget_unsupported
            }
        }

        /**
         * Requests the launcher to pin the Laguku Pill widget onto the home screen
         * with an immutable confirmation broadcast PendingIntent.
         */
        fun requestPinWidgetStatus(context: Context): PinWidgetStatus {
            val appContext = context.applicationContext
            val manager = AppWidgetManager.getInstance(appContext)
            val isSupported = runCatching { manager.isRequestPinAppWidgetSupported }.getOrDefault(false)
            if (!isSupported) return PinWidgetStatus.UNSUPPORTED_USE_MANUAL_GUIDE
            val provider = ComponentName(appContext, LagukuPillWidgetProvider::class.java)
            val callbackIntent = Intent(appContext, LagukuPillWidgetProvider::class.java)
                .setAction(ACTION_WIDGET_PINNED)
            val successCallback = PendingIntent.getBroadcast(
                appContext,
                REQ_PIN_WIDGET,
                callbackIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val accepted = runCatching {
                manager.requestPinAppWidget(provider, null, successCallback)
            }.getOrDefault(false)
            return resolvePinRequestStatus(isSupported, accepted)
        }

        fun requestPinWidget(context: Context): Boolean {
            return requestPinWidgetStatus(context) == PinWidgetStatus.PIN_REQUEST_SENT
        }

        /**
         * Event-driven entry point invoked by [PlaybackService] on track, state, quality,
         * queue-completion, or artwork-decode transitions. Never blocks the calling thread.
         */
        fun updateAllWidgets(
            context: Context,
            track: Track?,
            isPlaying: Boolean,
            artworkBitmap: Bitmap?,
            queueIndex: Int = -1
        ) {
            val appContext = context.applicationContext
            val snapshot = WidgetPlaybackSnapshot.fromTrack(track, isPlaying, queueIndex)
            saveSnapshot(appContext, snapshot)
            val artworkRef = if (artworkBitmap != null && !artworkBitmap.isRecycled) artworkBitmap else null
            val artworkId = artworkRef?.let { System.identityHashCode(it) } ?: 0
            val trackPath = snapshot.filePath.takeIf { it.isNotBlank() }

            widgetExecutor.execute {
                val appWidgetManager = AppWidgetManager.getInstance(appContext)
                val componentName = ComponentName(appContext, LagukuPillWidgetProvider::class.java)
                val appWidgetIds = appWidgetManager.getAppWidgetIds(componentName)

                val prev = cachedState
                val sameArtwork = artworkRef != null &&
                    trackPath != null &&
                    trackPath == prev.artworkPath &&
                    artworkId == prev.artworkIdentity &&
                    prev.blurred64 != null &&
                    !prev.blurred64.isRecycled &&
                    prev.roundedArtworkBitmap != null &&
                    !prev.roundedArtworkBitmap.isRecycled

                val palette: CoverPalette
                val dominantColor: Int
                val blurred64: Bitmap?
                val roundedArt: Bitmap?
                if (sameArtwork) {
                    palette = prev.palette
                    dominantColor = prev.dominantColor
                    blurred64 = prev.blurred64
                    roundedArt = prev.roundedArtworkBitmap
                } else if (artworkRef != null && !artworkRef.isRecycled) {
                    palette = CoverPaletteExtractor.extract(artworkRef)
                    dominantColor = palette.glassTint
                    blurred64 = StackBlur.createBlurredBackdrop(artworkRef, radius = STACK_BLUR_RADIUS)
                    val density = appContext.resources.displayMetrics.density
                    val cornerPx = WidgetOpticsMath.computeConcentricArtworkRadiusPx(
                        artworkSizePx = ARTWORK_SIZE_PX,
                        capsuleHeightDp = DEFAULT_MIN_HEIGHT_DP - WidgetOpticsMath.OUTER_MARGIN_DP * 2f
                    )
                    roundedArt = createRoundedArtworkBitmap(artworkRef, cornerPx, density)
                } else {
                    palette = CoverPaletteExtractor.defaultPalette()
                    dominantColor = WidgetOpticsMath.NEUTRAL_IDLE_COLOR
                    blurred64 = null
                    roundedArt = null
                }

                val nextState = CachedWidgetState(
                    snapshot = snapshot,
                    artworkPath = trackPath,
                    artworkIdentity = artworkId,
                    palette = palette,
                    dominantColor = dominantColor,
                    blurred64 = blurred64,
                    roundedArtworkBitmap = roundedArt
                )
                cachedState = nextState

                if (appWidgetIds.isNotEmpty()) {
                    for (appWidgetId in appWidgetIds) {
                        renderAndApplyForWidgetId(appContext, appWidgetManager, appWidgetId, nextState)
                    }
                }

                if (!sameArtwork) {
                    recyclePreviousAfterCommit(prev.blurred64, prev.roundedArtworkBitmap)
                }
            }
        }

        private fun renderAndApplyForWidgetId(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int,
            state: CachedWidgetState,
            overrideOptions: Bundle? = null
        ) {
            val options = overrideOptions ?: appWidgetManager.getAppWidgetOptions(appWidgetId)
            val minWidthDp = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, DEFAULT_MIN_WIDTH_DP)
            val minHeightDp = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, DEFAULT_MIN_HEIGHT_DP)
            val density = context.resources.displayMetrics.density
            val (bmpW, bmpH) = WidgetOpticsMath.computeBackdropSizePx(minWidthDp, minHeightDp, density)
            val key = BackdropCacheKey(bmpW, bmpH, state.dominantColor, state.snapshot.isPlaying)

            var backdrop = backdropCache.get(key)?.takeIf { !it.isRecycled }
            var evicted: Bitmap? = null
            if (backdrop == null) {
                backdrop = composeGlassBackdropBitmap(
                    widthPx = bmpW,
                    heightPx = bmpH,
                    capsuleHeightDp = (minHeightDp - WidgetOpticsMath.OUTER_MARGIN_DP * 2f).coerceAtLeast(44f),
                    palette = state.palette,
                    dominantColor = state.dominantColor,
                    blurred64 = state.blurred64?.takeIf { !it.isRecycled },
                    isPlaying = state.snapshot.isPlaying
                )
                evicted = backdropCache.put(key, backdrop)
            }

            applyWidgetUpdate(context, appWidgetManager, appWidgetId, state, backdrop, options)

            if (evicted != null && evicted !== backdrop) {
                val previousPending = pendingRecycleBackdrop
                pendingRecycleBackdrop = evicted
                if (previousPending != null && previousPending !== backdrop && !previousPending.isRecycled) {
                    previousPending.recycle()
                }
            }
        }

        private fun recyclePreviousAfterCommit(oldBlurred: Bitmap?, oldRoundedArt: Bitmap?) {
            val prevB = pendingRecycleBlurred
            pendingRecycleBlurred = oldBlurred
            if (prevB != null && prevB !== oldBlurred && !prevB.isRecycled) {
                prevB.recycle()
            }

            val prevArt = pendingRecycleArtwork
            pendingRecycleArtwork = oldRoundedArt
            if (prevArt != null && prevArt !== oldRoundedArt && !prevArt.isRecycled) {
                prevArt.recycle()
            }
        }

        private fun applyWidgetUpdate(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int,
            state: CachedWidgetState,
            backdropBitmap: Bitmap?,
            overrideOptions: Bundle? = null
        ) {
            val options = overrideOptions ?: appWidgetManager.getAppWidgetOptions(appWidgetId)
            val minWidthDp = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, DEFAULT_MIN_WIDTH_DP)
            val minHeightDp = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, DEFAULT_MIN_HEIGHT_DP)
            val mode = resolveLayoutMode(minWidthDp, minHeightDp)

            val views = RemoteViews(context.packageName, R.layout.widget_laguku_pill)
            val snap = state.snapshot

            if (!snap.hasTrack()) {
                views.setTextViewText(R.id.widget_title, context.getString(R.string.widget_idle_title))
                views.setTextViewText(R.id.widget_artist, context.getString(R.string.widget_idle_subtitle))
                views.setTextViewText(R.id.widget_meta, "")
                views.setViewVisibility(R.id.widget_meta, View.GONE)
            } else {
                val title = snap.displayTitle.ifBlank { context.getString(R.string.unknown_title) }
                val artist = snap.artist.ifBlank { context.getString(R.string.unknown_artist) }
                val album = snap.album.ifBlank { context.getString(R.string.unknown_album) }
                val meta = if (snap.qualityBadge.isNotBlank()) "$album \u2022 ${snap.qualityBadge}" else album

                views.setTextViewText(R.id.widget_title, title)
                views.setTextViewText(R.id.widget_artist, artist)
                views.setTextViewText(R.id.widget_meta, meta)
                views.setViewVisibility(
                    R.id.widget_meta,
                    if (mode == WidgetLayoutMode.EXPANDED) View.VISIBLE else View.GONE
                )
            }

            views.setViewVisibility(
                R.id.widget_btn_prev,
                if (mode == WidgetLayoutMode.COMPACT) View.GONE else View.VISIBLE
            )

            views.setImageViewResource(
                R.id.widget_btn_play_pause,
                if (snap.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
            )

            val backdrop = backdropBitmap?.takeIf { !it.isRecycled }
            if (backdrop != null) {
                views.setInt(R.id.widget_capsule, "setBackgroundResource", 0)
                views.setViewVisibility(R.id.widget_backdrop, View.VISIBLE)
                views.setImageViewBitmap(R.id.widget_backdrop, backdrop)
            } else {
                views.setInt(R.id.widget_capsule, "setBackgroundResource", R.drawable.bg_widget_pill_glass)
                views.setViewVisibility(R.id.widget_backdrop, View.GONE)
            }

            val roundedArt = state.roundedArtworkBitmap?.takeIf { !it.isRecycled }
            if (roundedArt != null) {
                views.setImageViewBitmap(R.id.widget_artwork, roundedArt)
            } else {
                views.setImageViewResource(R.id.widget_artwork, R.drawable.ic_default_album_cover)
            }

            val openIntent = Intent(context, MainActivity::class.java).apply {
                action = ACTION_WIDGET_OPEN_PLAYER
                putExtra(EXTRA_OPEN_NOW_PLAYING, true)
                putExtra(EXTRA_WIDGET_TRACK_ID, snap.trackId)
                putExtra(EXTRA_WIDGET_TRACK_URI, snap.trackUri)
                putExtra(EXTRA_WIDGET_TRACK_PATH, snap.filePath)
                putExtra(EXTRA_WIDGET_QUEUE_INDEX, snap.queueIndex)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPendingIntent = PendingIntent.getActivity(
                context,
                REQ_OPEN_PLAYER,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_content_area, openPendingIntent)

            views.setOnClickPendingIntent(
                R.id.widget_btn_prev,
                createWidgetControlPendingIntent(
                    context = context,
                    widgetAction = ACTION_WIDGET_PREV,
                    requestCode = REQ_PREV,
                    snapshot = snap
                )
            )
            views.setOnClickPendingIntent(
                R.id.widget_btn_play_pause,
                createWidgetControlPendingIntent(
                    context = context,
                    widgetAction = ACTION_WIDGET_PLAY_PAUSE,
                    requestCode = REQ_PLAY_PAUSE,
                    snapshot = snap
                )
            )
            views.setOnClickPendingIntent(
                R.id.widget_btn_next,
                createWidgetControlPendingIntent(
                    context = context,
                    widgetAction = ACTION_WIDGET_NEXT,
                    requestCode = REQ_NEXT,
                    snapshot = snap
                )
            )

            appWidgetManager.updateAppWidget(appWidgetId, views)
        }

        private fun createWidgetControlPendingIntent(
            context: Context,
            widgetAction: String,
            requestCode: Int,
            snapshot: WidgetPlaybackSnapshot
        ): PendingIntent {
            val intent = Intent(context, LagukuPillWidgetProvider::class.java).apply {
                action = widgetAction
                putExtra(EXTRA_WIDGET_TRACK_ID, snapshot.trackId)
                putExtra(EXTRA_WIDGET_TRACK_URI, snapshot.trackUri)
                putExtra(EXTRA_WIDGET_TRACK_PATH, snapshot.filePath)
                putExtra(EXTRA_WIDGET_QUEUE_INDEX, snapshot.queueIndex)
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        /**
         * Renders the 4-layer Liquid Glass capsule offscreen bitmap at exact widget aspect ratio:
         * 1. Ambient Color Bleed & Tint (underlay + high-contrast translucent gradient)
         * 2. Top Specular Sheen & Bottom Optical Depth
         * 3. Bezel Edge Refraction Hint (~10dp inward perimeter band, centerWarp = false)
         * 4. 135-degree Directional Perimeter Rim Light (0.65 -> 0.10 -> 0.35 alpha at 1.0dp)
         */
        private fun composeGlassBackdropBitmap(
            widthPx: Int,
            heightPx: Int,
            capsuleHeightDp: Float,
            palette: CoverPalette,
            dominantColor: Int,
            blurred64: Bitmap?,
            isPlaying: Boolean
        ): Bitmap {
            val output = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(output)
            val pxPerDp = (heightPx / capsuleHeightDp.coerceAtLeast(1f)).coerceAtLeast(1f)
            val aaInset = (0.75f * pxPerDp).coerceIn(1f, 2f)
            val destRect = RectF(aaInset, aaInset, widthPx - aaInset, heightPx - aaInset)
            val capsuleRadius = destRect.height() * 0.5f

            val clipPath = Path().apply {
                addRoundRect(destRect, capsuleRadius, capsuleRadius, Path.Direction.CW)
            }
            canvas.save()
            canvas.clipPath(clipPath)

            // Layer 1: Ambient Color Bleed & Translucent Tint
            if (blurred64 != null && !blurred64.isRecycled) {
                val blurPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                    alpha = 64
                }
                canvas.drawBitmap(blurred64, null, destRect, blurPaint)
            }
            val (topAmbient, bottomAmbient) = WidgetOpticsMath.computeAmbientTintColors(
                dominantColor = dominantColor,
                accentGlow = palette.accentGlow,
                isLightBackdrop = false
            )
            val ambientPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                shader = LinearGradient(
                    destRect.left,
                    destRect.top,
                    destRect.right,
                    destRect.bottom,
                    topAmbient,
                    bottomAmbient,
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(destRect, ambientPaint)

            // Layer 2: Top Specular Sheen & Bottom Optical Depth
            val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                shader = LinearGradient(
                    0f,
                    destRect.top,
                    0f,
                    destRect.top + destRect.height() * 0.46f,
                    SHEEN_TOP_COLOR,
                    SHEEN_BOTTOM_COLOR,
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(destRect, sheenPaint)

            val depthPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                shader = LinearGradient(
                    0f,
                    destRect.top + destRect.height() * 0.58f,
                    0f,
                    destRect.bottom,
                    DEPTH_TOP_COLOR,
                    DEPTH_BOTTOM_COLOR,
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(destRect, depthPaint)

            // Layer 3: Bezel Edge Refraction Hint (~10dp rim band, center text untouched)
            val bezelBandPx = (WidgetOpticsMath.BEZEL_HINT_DP * pxPerDp).coerceIn(6f, capsuleRadius * 0.48f)
            val bezelStrokeRect = RectF(
                destRect.left + bezelBandPx * 0.5f,
                destRect.top + bezelBandPx * 0.5f,
                destRect.right - bezelBandPx * 0.5f,
                destRect.bottom - bezelBandPx * 0.5f
            )
            val bezelRadius = (capsuleRadius - bezelBandPx * 0.5f).coerceAtLeast(0f)
            val bezelAlpha = if (isPlaying) 0x22 else 0x18
            val bezelColors = intArrayOf(
                (bezelAlpha shl 24) or (palette.accentGlow and 0x00FFFFFF),
                0x06FFFFFF,
                (0x14 shl 24) or 0x00FFFFFF
            )
            val bezelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = bezelBandPx
                shader = LinearGradient(
                    destRect.left,
                    destRect.top,
                    destRect.right,
                    destRect.bottom,
                    bezelColors,
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRoundRect(bezelStrokeRect, bezelRadius, bezelRadius, bezelPaint)

            // Layer 4: 135-degree Directional Perimeter Rim Light (1.0dp optical hairline)
            val rimStrokePx = (1.0f * pxPerDp).coerceIn(1f, 2.5f)
            val halfRim = rimStrokePx * 0.5f
            val rimRect = RectF(
                destRect.left + halfRim,
                destRect.top + halfRim,
                destRect.right - halfRim,
                destRect.bottom - halfRim
            )
            val rimRadius = (capsuleRadius - halfRim).coerceAtLeast(0f)
            val (ulAlpha, midAlpha, lrAlpha) = WidgetOpticsMath.computeDirectionalRimAlphas()
            val rimColors = intArrayOf(
                ((ulAlpha * 255f).roundToInt().coerceIn(0, 255) shl 24) or 0xFFFFFF,
                ((midAlpha * 255f).roundToInt().coerceIn(0, 255) shl 24) or 0xFFFFFF,
                ((lrAlpha * 255f).roundToInt().coerceIn(0, 255) shl 24) or 0xFFFFFF
            )
            val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = rimStrokePx
                shader = LinearGradient(
                    destRect.left,
                    destRect.top,
                    destRect.right,
                    destRect.bottom,
                    rimColors,
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRoundRect(rimRect, rimRadius, rimRadius, rimPaint)
            canvas.restore()

            return output
        }

        private fun createRoundedArtworkBitmap(
            source: Bitmap,
            cornerRadiusPx: Float,
            density: Float
        ): Bitmap {
            val output = Bitmap.createBitmap(ARTWORK_SIZE_PX, ARTWORK_SIZE_PX, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(output)

            val srcW = source.width.toFloat().coerceAtLeast(1f)
            val srcH = source.height.toFloat().coerceAtLeast(1f)
            val scale = maxOf(ARTWORK_SIZE_PX / srcW, ARTWORK_SIZE_PX / srcH)
            val dx = (ARTWORK_SIZE_PX - srcW * scale) * 0.5f
            val dy = (ARTWORK_SIZE_PX - srcH * scale) * 0.5f

            val shaderMatrix = Matrix().apply {
                setScale(scale, scale)
                postTranslate(dx, dy)
            }
            val shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                setLocalMatrix(shaderMatrix)
            }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                this.shader = shader
            }
            val rect = RectF(0f, 0f, ARTWORK_SIZE_PX.toFloat(), ARTWORK_SIZE_PX.toFloat())
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, paint)

            // 0.75dp optical rim matching 44dp widget artwork scale
            val strokePx = (0.75f * (ARTWORK_SIZE_PX / (44f * density.coerceAtLeast(1f))) * density.coerceAtLeast(1f))
                .coerceIn(1.2f, 3f)
            val halfStroke = strokePx * 0.5f
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = strokePx
                color = 0x3DFFFFFF
            }
            val borderRect = RectF(
                halfStroke,
                halfStroke,
                ARTWORK_SIZE_PX - halfStroke,
                ARTWORK_SIZE_PX - halfStroke
            )
            canvas.drawRoundRect(
                borderRect,
                (cornerRadiusPx - halfStroke).coerceAtLeast(0f),
                (cornerRadiusPx - halfStroke).coerceAtLeast(0f),
                borderPaint
            )

            return output
        }
    }
}
