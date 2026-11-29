package com.laguku.player.ui.library

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.laguku.player.R
import com.laguku.player.data.LibraryScanner
import com.laguku.player.metadata.BinaryTagReader
import com.laguku.player.metadata.SongDisplayFormatter
import com.laguku.player.model.AlbumGroup
import com.laguku.player.model.ArtistGroup
import com.laguku.player.model.CoverPalette
import com.laguku.player.model.FolderNode
import com.laguku.player.model.Playlist
import com.laguku.player.model.Track
import com.laguku.player.ui.glass.CoverPaletteExtractor
import com.laguku.player.ui.glass.InteractiveGlassScrubView
import com.laguku.player.ui.glass.LiquidGlassDrawable
import com.laguku.player.ui.motion.LiquidGlassPressAnimator
import com.laguku.player.ui.motion.PageMotionSpec
import com.laguku.player.ui.motion.SpringAnimatorHelper
import com.laguku.player.ui.player.NowPlayingView
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Main library browser following the Bottom-Half Thumb-Zone Layout:
 * - Top-to-middle area: passive header + scrollable RecyclerView for Lagu, Folder, Album, Artis, Playlist.
 * - Bottom dock anchored to bottom with WindowInsets navigationBars safe padding:
 *   1) Floating Mini Player glass pill directly above the bottom action/tab area
 *   2) Collapsible inline search box + Quick action strip (Putar Acak Semua + Cari, plus .m3u8 actions on Playlist)
 *   3) 5 Glass Capsule Tabs (Lagu, Folder, Album, Artis, Playlist) anchored at the very bottom.
 */
@SuppressLint("ViewConstructor")
class LibraryView(
    context: Context,
    private val callbacks: Callbacks
) : FrameLayout(context) {

    interface Callbacks {
        fun onPlayTracks(tracks: List<Track>, startIndex: Int)
        fun onTogglePlayPause()
        fun onNextTrack()
        fun onPreviousTrack()
        fun onOpenNowPlaying()
        fun onRequestStoragePermission()
        fun onImportM3u8Clicked()
        fun onExportM3u8Clicked()
        fun onCreatePlaylistClicked()
        fun onOpenUtilitiesClicked()
        fun onEnqueueTrack(track: Track)
        fun onPlayNextTrack(track: Track)
        fun onEditTrackTags(track: Track)
        fun onTogglePinFolder(folderPath: String)
        fun onBlacklistFolder(folderPath: String)
        fun onRefreshFolder(folderPath: String)
    }

    enum class Tab { SONGS, FOLDERS, ALBUMS, ARTISTS, PLAYLISTS }

    object LibraryLayoutSpec {
        const val CONTENT_TOP_PADDING_DP = 4f
        const val HEADER_TITLE_HEIGHT_DP = 32f
        const val HEADER_BOTTOM_PADDING_DP = 0f
        const val LIST_TOP_PADDING_DP = 4f
        const val LIST_BOTTOM_CLEARANCE_DP = 196f

        const val ROW_SPACING_DP = 6f
        const val ROW_CORNER_RADIUS_DP = 14f
        const val ROW_MIN_HEIGHT_DP = 56f
        const val ROW_PADDING_START_DP = 12f
        const val ROW_PADDING_TOP_DP = 10f
        const val ROW_PADDING_END_DP = 14f
        const val ROW_PADDING_BOTTOM_DP = 10f
        const val ROW_THUMB_SIZE_DP = 40f
        const val ROW_THUMB_RADIUS_DP = 10f
        const val ROW_TEXT_PADDING_START_DP = 12f
        const val ROW_TEXT_PADDING_END_DP = 8f
        const val ROW_TITLE_SP = 14.5f
        const val ROW_ARTIST_SP = 12f
        const val ROW_DURATION_SP = 12f

        const val HEADER_BUTTON_HEIGHT_DP = 44f
        const val HEADER_BUTTON_GAP_DP = 8f
        const val NAVBAR_BOTTOM_OFFSET_DP = 32f
        const val MINI_PLAYER_TO_NAV_GAP_DP = 11f
        const val GLASS_RIM_WIDTH_DP = 0.95f
        const val HAS_SHUFFLE_ALL_BUTTON = false

        fun computeHeaderTitleTopOffsetDp(): Float =
            CONTENT_TOP_PADDING_DP + (HEADER_BUTTON_HEIGHT_DP - HEADER_TITLE_HEIGHT_DP) * 0.5f

        fun computeFirstRowStartOffsetDp(): Float =
            CONTENT_TOP_PADDING_DP +
                maxOf(HEADER_TITLE_HEIGHT_DP + 6f, HEADER_BUTTON_HEIGHT_DP) +
                HEADER_BOTTOM_PADDING_DP +
                LIST_TOP_PADDING_DP
    }

    object LibraryBackdropMath {
        const val ACTIVE_TOP_ALPHA = 0xCC
        const val ACTIVE_MID_ALPHA = 0xC4
        const val ACTIVE_BOTTOM_ALPHA = 0xA6
        const val DEFAULT_OPAQUE_ALPHA = 0xFF

        fun resolveStopAlphas(
            hasActivePalette: Boolean,
            isAmoledMode: Boolean
        ): Triple<Int, Int, Int> {
            if (isAmoledMode || !hasActivePalette) {
                return Triple(DEFAULT_OPAQUE_ALPHA, DEFAULT_OPAQUE_ALPHA, DEFAULT_OPAQUE_ALPHA)
            }
            return Triple(ACTIVE_TOP_ALPHA, ACTIVE_MID_ALPHA, ACTIVE_BOTTOM_ALPHA)
        }
    }

    object NavBarScrollMath {
        const val COMPACT_SCALE = 0.94f
        const val SCROLL_THRESHOLD_PX = 16

        fun resolveCompactState(
            currentlyCompact: Boolean,
            dy: Int,
            thresholdPx: Int = SCROLL_THRESHOLD_PX
        ): Boolean {
            if (dy > thresholdPx) return true
            if (dy < -thresholdPx) return false
            return currentlyCompact
        }
    }

    object DockBoundaryMath {
        const val LIST_TO_DOCK_GAP_DP = 8f
        const val BOTTOM_FADE_HEIGHT_DP = 44f

        fun computeTargetListBottomInsetPx(
            navBottomPx: Int,
            imeBottomPx: Int,
            density: Float,
            hasMiniPlayer: Boolean,
            searchVisible: Boolean,
            playlistActionsVisible: Boolean,
            imeSearchActive: Boolean,
            navRowHeightPx: Int,
            miniPlayerHeightPx: Int,
            searchBoxHeightPx: Int,
            playlistActionsHeightPx: Int
        ): Int {
            val d = density.coerceAtLeast(1f)
            val gap = (LIST_TO_DOCK_GAP_DP * d).toInt()
            if (imeSearchActive) {
                val bottomPad = imeBottomPx.coerceAtLeast(0) + (10f * d).toInt()
                val searchBlock = searchBoxHeightPx.coerceAtLeast((48f * d).toInt()) + (8f * d).toInt()
                return bottomPad + searchBlock + gap
            }
            val dockBottom = navBottomPx.coerceAtLeast(0) + (LibraryLayoutSpec.NAVBAR_BOTTOM_OFFSET_DP * d).toInt()
            var stackH = navRowHeightPx.coerceAtLeast((60f * d).toInt())
            if (hasMiniPlayer) {
                stackH += miniPlayerHeightPx.coerceAtLeast((64f * d).toInt()) +
                    (LibraryLayoutSpec.MINI_PLAYER_TO_NAV_GAP_DP * d).toInt()
            }
            if (playlistActionsVisible) {
                stackH += playlistActionsHeightPx.coerceAtLeast((48f * d).toInt()) + (8f * d).toInt()
            }
            if (searchVisible) {
                stackH += searchBoxHeightPx.coerceAtLeast((48f * d).toInt()) + (8f * d).toInt()
            }
            return dockBottom + stackH + gap
        }
    }

    private sealed class ListEntry {
        data class TrackEntry(
            val track: Track,
            val queue: List<Track>,
            val indexInQueue: Int,
            val displayTitle: String,
            val displayArtist: String
        ) : ListEntry()
        data class FolderEntry(val node: FolderNode) : ListEntry()
        data class AlbumEntry(val group: AlbumGroup) : ListEntry()
        data class ArtistEntry(val group: ArtistGroup) : ListEntry()
        data class PlaylistEntry(val playlist: Playlist) : ListEntry()
    }

    private val density = resources.displayMetrics.density
    private var palette: CoverPalette = CoverPaletteExtractor.defaultPalette()
    private var hasActivePalette: Boolean = false
    private var dualColors = CoverPaletteExtractor.DualColorPathMath.extractChannels(palette)
    private var activeTrackPath: String? = null
    private var isAmoledMode: Boolean = false

    private val matteBgPaint = Paint()
    private val matteGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var allTracks: List<Track> = emptyList()
    private var folders: List<FolderNode> = emptyList()
    private var albums: List<AlbumGroup> = emptyList()
    private var artists: List<ArtistGroup> = emptyList()
    private var playlists: List<Playlist> = emptyList()

    private var activeTab: Tab = Tab.SONGS
    private var searchQuery: String = ""
    private var drillDownTitle: String? = null
    private var drillDownTracks: List<Track>? = null
    private var pinnedFolderPaths: Set<String> = emptySet()

    private val contentColumn = LinearLayout(context)

    // Top Header (Title left + Koleksi & Utilitas glass controls top-right)
    private val headerTitleView = TextView(context)
    private val headerSubtitleView = TextView(context)
    private val drillBackBtn = TextView(context)
    private val collectionBtn = LinearLayout(context)
    private val collectionIcon = ImageView(context)
    private val collectionLabel = TextView(context)
    private val collectionGlass = LiquidGlassDrawable(context, 22f, rimWidthDp = LibraryLayoutSpec.GLASS_RIM_WIDTH_DP)
    private val utilitiesBtn = ImageButton(context)
    private val utilitiesGlass = LiquidGlassDrawable(context, 22f, rimWidthDp = LibraryLayoutSpec.GLASS_RIM_WIDTH_DP)

    // Content list (bounded smoothly above bottom dock with matte fade)
    private val listContainer = FrameLayout(context)
    private val recyclerView = LibraryMaskRecyclerView(context)
    private val emptyStateView = TextView(context)
    private val permissionCard = LinearLayout(context)
    private val permissionCardBg = GradientDrawable().apply {
        setColor(LiquidGlassDrawable.LayerTokens.contentCardColor(isDarkMode = true))
        cornerRadius = 20f * resources.displayMetrics.density
    }
    private val permissionGrantBtn = TextView(context)

    private val listAdapter = LibraryAdapter(
        onEntryClick = { entry -> handleEntryClick(entry) },
        onEntryLongClick = { entry -> handleEntryLongClick(entry) }
    )

    // Raised Floating Bottom Overlay (Thumb-Zone)
    private val bottomOverlay = LinearLayout(context)

    // Floating Mini Player Pill (11dp above raised bottom navbar)
    private val miniPlayerPill = FrameLayout(context)
    private val miniPlayerGlass = LiquidGlassDrawable(context, 22f, rimWidthDp = LibraryLayoutSpec.GLASS_RIM_WIDTH_DP)
    private val miniCoverCard = FrameLayout(context)
    private val miniCoverPlaceholder = ImageView(context)
    private val miniCoverImage = ImageView(context)
    private val miniTitleView = TextView(context)
    private val miniArtistView = TextView(context)
    private val miniPlayPauseBtn = ImageButton(context)
    private val miniProgressBar = MiniProgressBarView(context)

    // Inline Search Box (above mini player)
    private val searchBox = EditText(context)
    private val searchGlass = LiquidGlassDrawable(context, 18f, rimWidthDp = LibraryLayoutSpec.GLASS_RIM_WIDTH_DP)

    private val playlistActionsRow = LinearLayout(context)
    private val importBtn = TextView(context)
    private val exportBtn = TextView(context)
    private val createPlaylistBtn = TextView(context)

    // Bottom 5-tab interactive glass scrub bar + detached circular Search capsule
    private val bottomNavRow = LinearLayout(context)
    private val bottomScrubBar = InteractiveGlassScrubView(context, 24f, rimWidthDp = LibraryLayoutSpec.GLASS_RIM_WIDTH_DP)
    private val searchCapsuleBtn = ImageButton(context)
    private val searchCapsuleGlass = LiquidGlassDrawable(context, 28f, rimWidthDp = LibraryLayoutSpec.GLASS_RIM_WIDTH_DP)
    private val tabViews = ArrayList<TabItemView>(5)
    private val accentTabViews = ArrayList<TabItemView>(5)
    private var isNavBarCompact: Boolean = false

    private var lastNavBottomPx: Int = 0
    private var lastImeBottomPx: Int = 0
    private var hasActiveMiniPlayer: Boolean = false
    private var isSearchVisible: Boolean = false
    private var isImeSearchMode: Boolean = false
    private var currentListBoundaryInsetPx: Int = 0
    private var listBoundaryInitialized: Boolean = false
    private var hostActive: Boolean = true
    private var pendingStaggerEntrance: Boolean = false
    private val staggerHandler = Handler(Looper.getMainLooper())
    private val staggerRunnables = ArrayList<Runnable>(12)
    private val staggerPostRunnable = Runnable { runVisibleRowsStagger() }
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val miniSwipeController = NowPlayingView.HorizontalSwipeCommitController()
    private val miniSwipeThresholdPx: Float = PageMotionSpec.SWIPE_COMMIT_THRESHOLD_DP * density
    private val miniSwipeMaxOffsetPx: Float = NowPlayingView.HorizontalSwipeCommitController.MAX_SWIPE_OFFSET_DP * density
    private var miniSwipePointerId: Int = MotionEvent.INVALID_POINTER_ID

    init {
        setWillNotDraw(false)
        buildUi()
        applyPalette(palette)
        selectTab(Tab.SONGS)
        updateListBottomBoundary(animate = false)
    }

    fun getUtilitiesAnchorView(): View = utilitiesBtn

    fun setHostActive(active: Boolean) {
        hostActive = active
        if (!active) {
            miniSwipePointerId = MotionEvent.INVALID_POINTER_ID
            bottomScrubBar.cancelActiveInteractions()
            SpringAnimatorHelper.cancelSpring(bottomScrubBar, CHANNEL_NAV_COMPACT)
            SpringAnimatorHelper.cancelSpring(miniPlayerPill, CHANNEL_MINI_SWIPE)
            SpringAnimatorHelper.cancelSpring(recyclerView, CHANNEL_LIST_BOUNDARY)
            miniPlayerPill.translationX = 0f
            cancelVisibleRowsStagger()
        }
    }

    override fun onDetachedFromWindow() {
        miniSwipePointerId = MotionEvent.INVALID_POINTER_ID
        bottomScrubBar.cancelActiveInteractions()
        SpringAnimatorHelper.cancelSpring(bottomScrubBar, CHANNEL_NAV_COMPACT)
        SpringAnimatorHelper.cancelSpring(recyclerView, CHANNEL_LIST_BOUNDARY)
        cancelVisibleRowsStagger()
        super.onDetachedFromWindow()
    }

    fun applySystemInsets(topPx: Int, bottomPx: Int, imeBottomPx: Int = 0) {
        lastNavBottomPx = bottomPx.coerceAtLeast(0)
        lastImeBottomPx = imeBottomPx.coerceAtLeast(0)
        contentColumn.setPadding(
            dp(16),
            topPx + dp(LibraryLayoutSpec.CONTENT_TOP_PADDING_DP.toInt()),
            dp(16),
            0
        )
        syncImeAndDockLayout(animate = listBoundaryInitialized)
    }

    fun setPalette(newPalette: CoverPalette) {
        palette = newPalette
        hasActivePalette = newPalette != CoverPaletteExtractor.defaultPalette()
        dualColors = CoverPaletteExtractor.DualColorPathMath.extractChannels(newPalette)
        applyPalette(newPalette)
        rebuildMatteShaders(width, height)
        invalidate()
    }

    fun setActiveTrack(track: Track?) {
        val nextPath = track?.path
        if (activeTrackPath == nextPath) return
        activeTrackPath = nextPath
        listAdapter.updateActiveTrack(nextPath)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildMatteShaders(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (isAmoledMode) {
            canvas.drawColor(0xFF000000.toInt())
            return
        }
        canvas.drawRect(0f, 0f, w, h, matteBgPaint)
        canvas.drawRect(0f, 0f, w, h, matteGlowPaint)
    }

    private fun rebuildMatteShaders(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val wf = w.toFloat()
        val hf = h.toFloat()
        val (topA, midA, botA) = LibraryBackdropMath.resolveStopAlphas(hasActivePalette, isAmoledMode)
        val topStop = (topA shl 24) or (dualColors.matteTop and 0x00FFFFFF)
        val midStop = (midA shl 24) or (dualColors.matteBottom and 0x00FFFFFF)
        val botStop = (botA shl 24) or (dualColors.matteBottom and 0x00FFFFFF)
        matteBgPaint.shader = LinearGradient(
            0f,
            0f,
            0f,
            hf,
            intArrayOf(topStop, midStop, botStop),
            floatArrayOf(0f, 0.56f, 1f),
            Shader.TileMode.CLAMP
        )
        val glowCenter = ((if (hasActivePalette) 0x52 else 0x88) shl 24) or (dualColors.matteAmbientGlow and 0x00FFFFFF)
        val glowMid = ((if (hasActivePalette) 0x22 else 0x33) shl 24) or (dualColors.matteAmbientGlow and 0x00FFFFFF)
        val glowEdge = dualColors.matteAmbientGlow and 0x00FFFFFF
        matteGlowPaint.shader = RadialGradient(
            wf * 0.35f,
            hf * 0.22f,
            maxOf(wf, hf) * 0.85f,
            intArrayOf(glowCenter, glowMid, glowEdge),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    fun setGlassTransparency(level: Float) {
        searchGlass.setContinuousTransparency(level)
        (drillBackBtn.background as? LiquidGlassDrawable)?.setContinuousTransparency(level)
        collectionGlass.setContinuousTransparency(level)
        searchCapsuleGlass.setContinuousTransparency(level)
        utilitiesGlass.setContinuousTransparency(level)
        (permissionGrantBtn.background as? LiquidGlassDrawable)?.setContinuousTransparency(level)
        (importBtn.background as? LiquidGlassDrawable)?.setContinuousTransparency(level)
        (exportBtn.background as? LiquidGlassDrawable)?.setContinuousTransparency(level)
        (createPlaylistBtn.background as? LiquidGlassDrawable)?.setContinuousTransparency(level)
        miniPlayerGlass.setContinuousTransparency(level)
        bottomScrubBar.setGlassTransparency(level)
    }

    fun setAccessibilityFlags(flags: LiquidGlassDrawable.AccessibilityFlags) {
        searchGlass.setAccessibilityFlags(flags)
        (drillBackBtn.background as? LiquidGlassDrawable)?.setAccessibilityFlags(flags)
        collectionGlass.setAccessibilityFlags(flags)
        searchCapsuleGlass.setAccessibilityFlags(flags)
        utilitiesGlass.setAccessibilityFlags(flags)
        (permissionGrantBtn.background as? LiquidGlassDrawable)?.setAccessibilityFlags(flags)
        (importBtn.background as? LiquidGlassDrawable)?.setAccessibilityFlags(flags)
        (exportBtn.background as? LiquidGlassDrawable)?.setAccessibilityFlags(flags)
        (createPlaylistBtn.background as? LiquidGlassDrawable)?.setAccessibilityFlags(flags)
        miniPlayerGlass.setAccessibilityFlags(flags)
        bottomScrubBar.setAccessibilityFlags(flags)
        listAdapter.setAccessibilityFlags(flags)
    }

    fun setLibraryData(
        tracks: List<Track>,
        loadedPlaylists: List<Playlist>,
        pinnedFolders: Set<String> = emptySet()
    ) {
        allTracks = tracks
        pinnedFolderPaths = pinnedFolders
        folders = LibraryScanner.groupByFolderWithPins(tracks, pinnedFolders)
        albums = LibraryScanner.groupByAlbum(tracks)
        artists = LibraryScanner.groupByArtist(tracks)
        playlists = loadedPlaylists
        drillDownTitle = null
        drillDownTracks = null
        pendingStaggerEntrance = true
        rebuildDisplayedEntries()
    }

    fun setAmoledMode(enabled: Boolean) {
        if (isAmoledMode == enabled) return
        isAmoledMode = enabled
        rebuildMatteShaders(width, height)
        syncBottomScrubBackdropFromPalette()
        invalidate()
    }

    fun handleBackStep(): Boolean {
        if (searchBox.visibility == View.VISIBLE) {
            toggleSearchBar()
            return true
        }
        if (drillDownTracks != null) {
            drillDownTitle = null
            drillDownTracks = null
            rebuildDisplayedEntries()
            return true
        }
        return false
    }

    fun setPlaylists(loadedPlaylists: List<Playlist>) {
        playlists = loadedPlaylists
        if (activeTab == Tab.PLAYLISTS && drillDownTracks == null) {
            rebuildDisplayedEntries()
        }
    }

    fun setPermissionRequired(required: Boolean) {
        permissionCard.visibility = if (required) View.VISIBLE else View.GONE
        recyclerView.visibility = if (required) View.GONE else View.VISIBLE
        if (required) {
            emptyStateView.visibility = View.GONE
        } else {
            rebuildDisplayedEntries()
        }
    }

    fun updateMiniPlayer(track: Track?, isPlaying: Boolean, artwork: Bitmap?) {
        hasActiveMiniPlayer = track != null
        if (track == null) {
            if (miniPlayerPill.visibility == View.VISIBLE) {
                SpringAnimatorHelper.springDismiss(miniPlayerPill, toTranslationY = dp(12).toFloat(), toScale = 0.96f)
                updateListBottomBoundary(animate = true)
            }
            return
        }
        if (!isImeSearchMode && miniPlayerPill.visibility != View.VISIBLE) {
            SpringAnimatorHelper.springReveal(miniPlayerPill, fromTranslationY = dp(12).toFloat(), fromScale = 0.96f)
            updateListBottomBoundary(animate = true)
        }
        miniTitleView.text = SongDisplayFormatter.formatTitle(
            track.title,
            track.artist,
            context.getString(R.string.unknown_title)
        )
        miniArtistView.text = SongDisplayFormatter.formatArtist(
            track.artist,
            context.getString(R.string.unknown_artist)
        )
        miniPlayPauseBtn.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        if (artwork != null && !artwork.isRecycled) {
            miniCoverImage.setImageBitmap(artwork)
            miniCoverImage.visibility = View.VISIBLE
            miniCoverPlaceholder.visibility = View.GONE
        } else {
            miniCoverImage.setImageBitmap(null)
            miniCoverImage.visibility = View.GONE
            miniCoverPlaceholder.visibility = View.VISIBLE
        }
    }

    fun updateMiniPlayerProgress(positionMs: Long, durationMs: Long) {
        val fraction = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
        miniProgressBar.setProgress(fraction)
    }

    private fun buildUi() {
        clipChildren = false
        clipToPadding = false
        contentColumn.orientation = LinearLayout.VERTICAL
        contentColumn.setPadding(dp(16), dp(LibraryLayoutSpec.CONTENT_TOP_PADDING_DP.toInt()), dp(16), 0)
        addView(contentColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 1. Header: Laguku title left + Koleksi & Utilitas top-right
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), dp(LibraryLayoutSpec.HEADER_BOTTOM_PADDING_DP.toInt()))
            clipChildren = false
            clipToPadding = false
        }
        val headerTitleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        headerTitleView.apply {
            text = context.getString(R.string.app_name)
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        headerSubtitleView.apply {
            setTextColor(0xA3FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        val pillOutlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val radius = minOf(22f * density, view.height * 0.5f)
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        drillBackBtn.apply {
            text = "\u2190 ${context.getString(R.string.back_to_list)}"
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
            background = LiquidGlassDrawable(context, 22f, palette, rimWidthDp = LibraryLayoutSpec.GLASS_RIM_WIDTH_DP)
            elevation = 0f
            outlineProvider = pillOutlineProvider
            clipToOutline = true
            setPadding(dp(12), dp(6), dp(12), dp(6))
            visibility = View.GONE
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            setOnClickListener {
                drillDownTitle = null
                drillDownTracks = null
                rebuildDisplayedEntries()
            }
        }
        headerTitleCol.addView(headerTitleView)
        headerTitleCol.addView(headerSubtitleView)
        headerTitleCol.addView(
            drillBackBtn,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(44)).apply { topMargin = dp(6) }
        )

        val btnH = (LibraryLayoutSpec.HEADER_BUTTON_HEIGHT_DP * density).toInt()
        val btnGap = (LibraryLayoutSpec.HEADER_BUTTON_GAP_DP * density).toInt()
        collectionBtn.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = collectionGlass
            elevation = 0f
            outlineProvider = pillOutlineProvider
            clipToOutline = true
            contentDescription = context.getString(R.string.collection_label)
            setPadding(dp(12), 0, dp(14), 0)
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT, collectionGlass)
            setOnClickListener { openCollectionFavorites() }
        }
        collectionIcon.apply {
            setImageResource(R.drawable.ic_favorite)
            imageTintList = ColorStateList.valueOf(palette.accentGlow)
        }
        collectionLabel.apply {
            text = context.getString(R.string.collection_label)
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            setPadding(dp(6), 0, 0, 0)
        }
        collectionBtn.addView(collectionIcon, LinearLayout.LayoutParams(dp(16), dp(16)))
        collectionBtn.addView(collectionLabel, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        utilitiesBtn.apply {
            setImageResource(R.drawable.ic_utilities)
            imageTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = utilitiesGlass
            elevation = 0f
            outlineProvider = pillOutlineProvider
            clipToOutline = true
            contentDescription = context.getString(R.string.utilities_short)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT, utilitiesGlass)
            setOnClickListener { callbacks.onOpenUtilitiesClicked() }
        }

        headerRow.addView(headerTitleCol, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(collectionBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, btnH))
        headerRow.addView(utilitiesBtn, LinearLayout.LayoutParams(btnH, btnH).apply { marginStart = btnGap })
        contentColumn.addView(headerRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 2. Full-height RecyclerView (1-col rows / 2-col Album Grid) + Swipe-to-Queue + Empty + Permission Card
        val gridLayoutManager = GridLayoutManager(context, 2).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int {
                    return if (listAdapter.getItemViewType(position) == LibraryAdapter.VIEW_TYPE_ALBUM_GRID) 1 else 2
                }
            }
        }
        recyclerView.apply {
            layoutManager = gridLayoutManager
            adapter = listAdapter
            itemAnimator = null
            background = null
            clipToPadding = false
            isVerticalFadingEdgeEnabled = false
            setPadding(
                0,
                dp(LibraryLayoutSpec.LIST_TOP_PADDING_DP.toInt()),
                0,
                dp(LibraryLayoutSpec.LIST_BOTTOM_CLEARANCE_DP.toInt())
            )
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    val nextCompact = NavBarScrollMath.resolveCompactState(isNavBarCompact, dy)
                    if (nextCompact != isNavBarCompact) {
                        setNavBarCompact(nextCompact)
                    }
                }
            })
        }
        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.RIGHT) {
            override fun getSwipeDirs(rv: RecyclerView, vh: RecyclerView.ViewHolder): Int {
                val pos = vh.bindingAdapterPosition
                val entry = listAdapter.getEntryOrNull(pos)
                return if (entry is ListEntry.TrackEntry) ItemTouchHelper.RIGHT else 0
            }

            override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean = false

            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {
                val pos = vh.bindingAdapterPosition
                val entry = listAdapter.getEntryOrNull(pos)
                if (entry is ListEntry.TrackEntry) {
                    vh.itemView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    callbacks.onEnqueueTrack(entry.track)
                }
                listAdapter.notifyItemChanged(pos)
            }
        }).attachToRecyclerView(recyclerView)
        emptyStateView.apply {
            text = context.getString(R.string.empty_library)
            setTextColor(0x88FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        buildPermissionCard()

        listContainer.apply {
            background = null
            clipChildren = false
            clipToPadding = false
            clipToOutline = false
        }
        listContainer.addView(recyclerView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        listContainer.addView(emptyStateView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        listContainer.addView(permissionCard, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        contentColumn.addView(listContainer, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        // 3. Raised Floating Bottom Overlay (Thumb-Zone)
        bottomOverlay.apply {
            orientation = LinearLayout.VERTICAL
            background = null
            elevation = 0f
            clipChildren = false
            clipToPadding = false
            setPadding(dp(16), 0, dp(16), (LibraryLayoutSpec.NAVBAR_BOTTOM_OFFSET_DP * density).toInt())
        }
        addView(
            bottomOverlay,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )

        // 3a. Collapsible Inline Search Input
        searchBox.apply {
            hint = context.getString(R.string.search_hint)
            setHintTextColor(0x80FFFFFF.toInt())
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = searchGlass
            minimumHeight = dp(48)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            isSingleLine = true
            visibility = View.GONE
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString()?.trim().orEmpty()
                    rebuildDisplayedEntries()
                }
            })
        }
        bottomOverlay.addView(
            searchBox,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        )

        // 3b. Playlist .m3u8 actions (when Playlist tab active at top level)
        playlistActionsRow.apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        configureActionChip(importBtn, context.getString(R.string.playlist_import)) {
            callbacks.onImportM3u8Clicked()
        }
        configureActionChip(exportBtn, context.getString(R.string.playlist_export)) {
            callbacks.onExportM3u8Clicked()
        }
        configureActionChip(createPlaylistBtn, context.getString(R.string.playlist_create)) {
            callbacks.onCreatePlaylistClicked()
        }
        playlistActionsRow.addView(importBtn, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        playlistActionsRow.addView(exportBtn, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        playlistActionsRow.addView(createPlaylistBtn, LinearLayout.LayoutParams(0, dp(48), 1f))
        bottomOverlay.addView(
            playlistActionsRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        )

        // 3c. Floating Mini Player Pill sitting 11dp directly above the raised Navbar
        buildMiniPlayer()
        bottomOverlay.addView(
            miniPlayerPill,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(64)).apply {
                bottomMargin = (LibraryLayoutSpec.MINI_PLAYER_TO_NAV_GAP_DP * density).toInt()
            }
        )

        // 3d. Bottom 5-Tab Interactive Glass Scrub Navigation + Detached Circular Search Capsule
        buildBottomTabBar()
        bottomNavRow.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        searchCapsuleBtn.apply {
            setImageResource(R.drawable.ic_search)
            imageTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            contentDescription = context.getString(R.string.search_label)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = searchCapsuleGlass
            elevation = 0f
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    val r = minOf(view.width, view.height) * 0.5f
                    outline.setRoundRect(0, 0, view.width, view.height, r)
                }
            }
            clipToOutline = true
            setPadding(dp(16), dp(16), dp(16), dp(16))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT, searchCapsuleGlass)
            setOnClickListener { toggleSearchBar() }
        }
        bottomNavRow.addView(
            bottomScrubBar,
            LinearLayout.LayoutParams(0, dp(60), 1f).apply { marginEnd = dp(10) }
        )
        bottomNavRow.addView(
            searchCapsuleBtn,
            LinearLayout.LayoutParams(dp(56), dp(56))
        )
        bottomOverlay.addView(
            bottomNavRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )
        bottomOverlay.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateListBottomBoundary(animate = listBoundaryInitialized)
        }
    }

    private fun openCollectionFavorites() {
        val prefs = context.getSharedPreferences("laguku_prefs", Context.MODE_PRIVATE)
        val favKeys = prefs.getStringSet("favorite_paths", emptySet()).orEmpty()
        val favTracks = allTracks.filter { track ->
            val key = track.path.ifBlank { "id:${track.id}" }
            favKeys.contains(key)
        }
        drillDownTitle = context.getString(R.string.collection_label)
        drillDownTracks = favTracks
        rebuildDisplayedEntries()
    }

    private fun buildPermissionCard() {
        permissionCard.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = permissionCardBg
            elevation = 6f * density
            setPadding(dp(24), dp(24), dp(24), dp(24))
            visibility = View.GONE
        }
        val title = TextView(context).apply {
            text = context.getString(R.string.permission_title)
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        }
        val msg = TextView(context).apply {
            text = context.getString(R.string.permission_message)
            setTextColor(0xA3FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(16))
        }
        permissionGrantBtn.apply {
            text = context.getString(R.string.permission_grant)
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            minimumHeight = dp(48)
            gravity = Gravity.CENTER
            background = LiquidGlassDrawable(context, 16f, palette).apply {
                setTintProfile(0.35f, 0.65f, preferAccentGlow = true)
            }
            setPadding(dp(20), dp(10), dp(20), dp(10))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.WIDE)
            setOnClickListener { callbacks.onRequestStoragePermission() }
        }
        permissionCard.addView(title)
        permissionCard.addView(msg)
        permissionCard.addView(permissionGrantBtn)
    }

    private fun buildMiniPlayer() {
        miniPlayerPill.apply {
            background = miniPlayerGlass
            elevation = 0f
            visibility = View.GONE
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, 22f * density)
                }
            }
            clipToOutline = true
            foreground = null
            setOnClickListener { callbacks.onOpenNowPlaying() }
            setOnTouchListener { v, event ->
                LiquidGlassPressAnimator.handleTouchEvent(
                    v,
                    event,
                    LiquidGlassPressAnimator.PressStyle.WIDE,
                    miniPlayerGlass
                )
                val nowMs = SystemClock.elapsedRealtime()
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        miniSwipePointerId = event.getPointerId(0)
                        SpringAnimatorHelper.cancelSpring(miniPlayerPill, CHANNEL_MINI_SWIPE)
                        miniSwipeController.onDown(event.rawX, event.rawY, nowMs)
                        false
                    }
                    MotionEvent.ACTION_POINTER_DOWN -> miniSwipePointerId != MotionEvent.INVALID_POINTER_ID
                    MotionEvent.ACTION_MOVE -> {
                        if (miniSwipePointerId == MotionEvent.INVALID_POINTER_ID) return@setOnTouchListener false
                        val pIdx = event.findPointerIndex(miniSwipePointerId)
                        if (pIdx < 0) return@setOnTouchListener false
                        val rawX = event.getX(pIdx) + (event.rawX - event.x)
                        val rawY = event.getY(pIdx) + (event.rawY - event.y)
                        val prevState = miniSwipeController.state
                        miniSwipeController.onMove(
                            x = rawX,
                            y = rawY,
                            nowMs = nowMs,
                            touchSlopPx = touchSlop.toFloat(),
                            swipeThresholdPx = miniSwipeThresholdPx,
                            maxOffsetPx = miniSwipeMaxOffsetPx
                        )
                        if (miniSwipeController.state == NowPlayingView.HorizontalSwipeCommitController.GestureState.HORIZONTAL_DRAG) {
                            if (prevState != NowPlayingView.HorizontalSwipeCommitController.GestureState.HORIZONTAL_DRAG) {
                                v.parent?.requestDisallowInterceptTouchEvent(true)
                            }
                            if (miniSwipeController.thresholdCrossedThisMove) {
                                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                            v.translationX = miniSwipeController.translationX
                            true
                        } else {
                            false
                        }
                    }
                    MotionEvent.ACTION_POINTER_UP -> {
                        val upId = event.getPointerId(event.actionIndex)
                        if (upId != miniSwipePointerId) return@setOnTouchListener false
                        val rawX = event.getX(event.actionIndex) + (event.rawX - event.x)
                        finishMiniSwipe(v, rawX, isCancel = false)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (miniSwipePointerId == MotionEvent.INVALID_POINTER_ID) return@setOnTouchListener false
                        val pIdx = event.findPointerIndex(miniSwipePointerId).takeIf { it >= 0 } ?: 0
                        val rawX = event.getX(pIdx) + (event.rawX - event.x)
                        finishMiniSwipe(v, rawX, isCancel = event.actionMasked == MotionEvent.ACTION_CANCEL)
                    }
                    else -> false
                }
            }
        }

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(8), dp(8))
        }

        val miniCoverRadiusPx = LiquidGlassDrawable.ConcentricShapeMath.computeInnerRadius(22f, 10f) * density
        miniCoverCard.apply {
            background = null
            elevation = 0f
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, miniCoverRadiusPx)
                }
            }
            clipToOutline = true
        }
        miniCoverPlaceholder.apply {
            setImageResource(R.drawable.ic_default_album_cover)
            imageTintList = null
            scaleType = ImageView.ScaleType.CENTER_CROP
            setPadding(0, 0, 0, 0)
        }
        miniCoverImage.apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }
        miniCoverCard.addView(miniCoverPlaceholder, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        miniCoverCard.addView(miniCoverImage, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val infoCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(8), 0)
        }
        miniTitleView.apply {
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        miniArtistView.apply {
            setTextColor(0xA3FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        infoCol.addView(miniTitleView)
        infoCol.addView(miniArtistView)

        miniPlayPauseBtn.apply {
            setImageResource(R.drawable.ic_play)
            background = null
            imageTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            contentDescription = context.getString(R.string.cd_play_pause)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            setOnClickListener { callbacks.onTogglePlayPause() }
        }

        row.addView(miniCoverCard, LinearLayout.LayoutParams(dp(44), dp(44)))
        row.addView(infoCol, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        row.addView(miniPlayPauseBtn, LinearLayout.LayoutParams(dp(48), dp(48)))

        miniPlayerPill.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        miniPlayerPill.addView(
            miniProgressBar,
            LayoutParams(LayoutParams.MATCH_PARENT, dp(3), Gravity.BOTTOM)
        )
    }

    private fun finishMiniSwipe(v: View, rawX: Float, isCancel: Boolean): Boolean {
        miniSwipePointerId = MotionEvent.INVALID_POINTER_ID
        v.parent?.requestDisallowInterceptTouchEvent(false)
        val wasHorizontal = miniSwipeController.state ==
            NowPlayingView.HorizontalSwipeCommitController.GestureState.HORIZONTAL_DRAG
        val triggerDir = miniSwipeController.onRelease(
            x = rawX,
            isCancel = isCancel,
            swipeThresholdPx = miniSwipeThresholdPx
        )
        if (wasHorizontal) {
            val profile = if (SpringAnimatorHelper.isReducedMotionEnabled(context)) {
                SpringAnimatorHelper.SPRING_REDUCED_MOTION
            } else {
                SpringAnimatorHelper.SPRING_BOUNCY
            }
            SpringAnimatorHelper.animateSpring(
                key = miniPlayerPill,
                start = miniPlayerPill.translationX,
                target = 0f,
                stiffness = profile.stiffness,
                dampingRatio = profile.dampingRatio,
                valueThreshold = 0.25f,
                channel = CHANNEL_MINI_SWIPE,
                onUpdate = { tx -> miniPlayerPill.translationX = tx }
            )
            if (triggerDir > 0) {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                callbacks.onNextTrack()
            } else if (triggerDir < 0) {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                callbacks.onPreviousTrack()
            }
            return true
        }
        miniPlayerPill.translationX = 0f
        return false
    }

    private fun buildBottomTabBar() {
        val tabsSpec = listOf(
            Triple(Tab.SONGS, R.string.tab_songs, R.drawable.ic_music_note),
            Triple(Tab.ALBUMS, R.string.tab_albums, R.drawable.ic_album),
            Triple(Tab.ARTISTS, R.string.tab_artists, R.drawable.ic_artist),
            Triple(Tab.FOLDERS, R.string.tab_folders, R.drawable.ic_folder),
            Triple(Tab.PLAYLISTS, R.string.tab_playlists, R.drawable.ic_playlist)
        )

        tabViews.clear()
        accentTabViews.clear()
        for ((tab, titleRes, iconRes) in tabsSpec) {
            val label = context.getString(titleRes)
            val baseTab = TabItemView(context, tab, label, iconRes, interactive = false).apply {
                setSelectedState(false, palette)
            }
            val accentTab = TabItemView(context, tab, label, iconRes, interactive = false).apply {
                setSelectedState(true, palette)
            }
            tabViews.add(baseTab)
            accentTabViews.add(accentTab)
        }
        bottomScrubBar.foreground = null
        bottomScrubBar.setNeutralLensMode(true)
        bottomScrubBar.setSlotPairs(tabViews, accentTabViews)
        bottomScrubBar.onSlotPreviewChanged = null
        bottomScrubBar.onSlotSelected = { idx ->
            val tab = tabViews.getOrNull(idx)?.tab
            if (tab != null && tab != activeTab) {
                selectTab(tab, updateScrub = false)
            }
        }
    }

    private fun setNavBarCompact(compact: Boolean) {
        if (isNavBarCompact == compact) return
        isNavBarCompact = compact
        val targetScale = if (compact) NavBarScrollMath.COMPACT_SCALE else 1f
        val targetAlpha = if (compact) 0.90f else 1f
        bottomScrubBar.pivotX = bottomScrubBar.width * 0.5f
        bottomScrubBar.pivotY = bottomScrubBar.height.toFloat()
        SpringAnimatorHelper.animateSpring(
            key = bottomScrubBar,
            start = bottomScrubBar.scaleX,
            target = targetScale,
            stiffness = SpringAnimatorHelper.SPRING_LOUPE_GLIDE.stiffness,
            dampingRatio = SpringAnimatorHelper.SPRING_LOUPE_GLIDE.dampingRatio,
            channel = CHANNEL_NAV_COMPACT,
            onUpdate = { s ->
                bottomScrubBar.scaleX = s
                bottomScrubBar.scaleY = s
                val t = ((s - NavBarScrollMath.COMPACT_SCALE) / (1f - NavBarScrollMath.COMPACT_SCALE)).coerceIn(0f, 1f)
                bottomScrubBar.alpha = 0.90f + (1f - 0.90f) * t
            }
        )
        if (SpringAnimatorHelper.getSpringValue(bottomScrubBar, CHANNEL_NAV_COMPACT) == null) {
            bottomScrubBar.alpha = targetAlpha
        }
    }

    private fun selectTab(tab: Tab, updateScrub: Boolean = true) {
        activeTab = tab
        drillDownTitle = null
        drillDownTracks = null
        setNavBarCompact(false)
        if (updateScrub) {
            val idx = tabViews.indexOfFirst { it.tab == tab }
            if (idx >= 0) {
                bottomScrubBar.setSelectedIndex(idx, animate = true)
            }
        }
        rebuildDisplayedEntries()
    }

    private fun toggleSearchBar() {
        val visible = isSearchVisible || searchBox.visibility == View.VISIBLE
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        if (visible) {
            isSearchVisible = false
            searchBox.setText("")
            searchQuery = ""
            searchBox.clearFocus()
            imm?.hideSoftInputFromWindow(searchBox.windowToken, 0)
            SpringAnimatorHelper.springDismiss(searchBox, toTranslationY = dp(8).toFloat(), toScale = 0.97f)
            searchCapsuleGlass.setTintProfile(0.56f, 0.10f, preferAccentGlow = false)
            searchCapsuleBtn.imageTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            syncImeAndDockLayout(animate = true)
            rebuildDisplayedEntries()
        } else {
            isSearchVisible = true
            SpringAnimatorHelper.springReveal(searchBox, fromTranslationY = dp(8).toFloat(), fromScale = 0.97f)
            searchCapsuleGlass.setTintProfile(0.35f, 0.45f, preferAccentGlow = true)
            searchCapsuleBtn.imageTintList = ColorStateList.valueOf(palette.accentGlow)
            searchBox.requestFocus()
            searchBox.post {
                imm?.showSoftInput(searchBox, InputMethodManager.SHOW_IMPLICIT)
            }
            syncImeAndDockLayout(animate = true)
        }
    }

    private fun syncImeAndDockLayout(animate: Boolean) {
        val imeActive = lastImeBottomPx > lastNavBottomPx && isSearchVisible
        val modeChanged = imeActive != isImeSearchMode
        isImeSearchMode = imeActive

        if (imeActive) {
            bottomOverlay.setPadding(
                dp(16),
                0,
                dp(16),
                lastImeBottomPx + dp(10)
            )
            SpringAnimatorHelper.cancelSpring(bottomNavRow)
            SpringAnimatorHelper.cancelSpring(miniPlayerPill)
            SpringAnimatorHelper.cancelSpring(playlistActionsRow)
            bottomNavRow.visibility = View.GONE
            miniPlayerPill.visibility = View.GONE
            playlistActionsRow.visibility = View.GONE
        } else {
            bottomOverlay.setPadding(
                dp(16),
                0,
                dp(16),
                lastNavBottomPx + (LibraryLayoutSpec.NAVBAR_BOTTOM_OFFSET_DP * density).toInt()
            )
            if (bottomNavRow.visibility != View.VISIBLE) {
                if (animate && modeChanged) {
                    SpringAnimatorHelper.springReveal(bottomNavRow, fromTranslationY = dp(10).toFloat(), fromScale = 0.96f)
                } else {
                    bottomNavRow.visibility = View.VISIBLE
                    bottomNavRow.alpha = 1f
                    bottomNavRow.translationY = 0f
                    bottomNavRow.scaleX = 1f
                    bottomNavRow.scaleY = 1f
                }
            }
            if (hasActiveMiniPlayer && miniPlayerPill.visibility != View.VISIBLE) {
                if (animate && modeChanged) {
                    SpringAnimatorHelper.springReveal(miniPlayerPill, fromTranslationY = dp(10).toFloat(), fromScale = 0.96f)
                } else {
                    miniPlayerPill.visibility = View.VISIBLE
                    miniPlayerPill.alpha = 1f
                    miniPlayerPill.translationY = 0f
                    miniPlayerPill.scaleX = 1f
                    miniPlayerPill.scaleY = 1f
                }
            }
            val showPlaylistActions = activeTab == Tab.PLAYLISTS && drillDownTracks == null
            if (showPlaylistActions && playlistActionsRow.visibility != View.VISIBLE) {
                playlistActionsRow.visibility = View.VISIBLE
                playlistActionsRow.alpha = 1f
                playlistActionsRow.translationY = 0f
            }
        }
        updateListBottomBoundary(animate = animate)
    }

    private fun updateListBottomBoundary(animate: Boolean) {
        val showPlaylistActions = activeTab == Tab.PLAYLISTS && drillDownTracks == null && !isImeSearchMode
        val targetInsetPx = DockBoundaryMath.computeTargetListBottomInsetPx(
            navBottomPx = lastNavBottomPx,
            imeBottomPx = lastImeBottomPx,
            density = density,
            hasMiniPlayer = hasActiveMiniPlayer && !isImeSearchMode,
            searchVisible = isSearchVisible,
            playlistActionsVisible = showPlaylistActions,
            imeSearchActive = isImeSearchMode,
            navRowHeightPx = bottomNavRow.height,
            miniPlayerHeightPx = miniPlayerPill.height,
            searchBoxHeightPx = searchBox.height,
            playlistActionsHeightPx = playlistActionsRow.height
        )
        val topPad = dp(LibraryLayoutSpec.LIST_TOP_PADDING_DP.toInt())
        val desiredPadBottom = targetInsetPx + dp(16)
        if (recyclerView.paddingTop != topPad || recyclerView.paddingBottom != desiredPadBottom) {
            recyclerView.setPadding(0, topPad, 0, desiredPadBottom)
        }
        if (targetInsetPx == currentListBoundaryInsetPx && listBoundaryInitialized) return
        currentListBoundaryInsetPx = targetInsetPx
        listBoundaryInitialized = true
        val targetF = targetInsetPx.toFloat()
        SpringAnimatorHelper.cancelSpring(recyclerView, CHANNEL_LIST_BOUNDARY)
        if (!animate || !hostActive || SpringAnimatorHelper.isReducedMotionEnabled(context)) {
            recyclerView.setBottomBoundaryOffsetPx(targetF)
        } else {
            val smooth = SpringAnimatorHelper.SPRING_SMOOTH
            SpringAnimatorHelper.animateSpring(
                key = recyclerView,
                start = recyclerView.getBottomBoundaryOffsetPx(),
                target = targetF,
                stiffness = smooth.stiffness,
                dampingRatio = smooth.dampingRatio,
                valueThreshold = 0.5f,
                channel = CHANNEL_LIST_BOUNDARY,
                onUpdate = { offset -> recyclerView.setBottomBoundaryOffsetPx(offset) },
                onEnd = { recyclerView.setBottomBoundaryOffsetPx(targetF) }
            )
        }
    }

    private fun handleEntryClick(entry: ListEntry) {
        when (entry) {
            is ListEntry.TrackEntry -> callbacks.onPlayTracks(entry.queue, entry.indexInQueue)
            is ListEntry.FolderEntry -> {
                drillDownTitle = entry.node.name
                drillDownTracks = entry.node.tracks
                rebuildDisplayedEntries()
            }
            is ListEntry.AlbumEntry -> {
                drillDownTitle = entry.group.name
                drillDownTracks = entry.group.tracks
                rebuildDisplayedEntries()
            }
            is ListEntry.ArtistEntry -> {
                drillDownTitle = entry.group.name
                drillDownTracks = entry.group.tracks
                rebuildDisplayedEntries()
            }
            is ListEntry.PlaylistEntry -> {
                drillDownTitle = entry.playlist.name
                drillDownTracks = entry.playlist.tracks
                rebuildDisplayedEntries()
            }
        }
    }

    private fun handleEntryLongClick(entry: ListEntry) {
        when (entry) {
            is ListEntry.TrackEntry -> {
                val options = arrayOf("Putar Berikutnya", "Tambah ke Antrean", "Edit Tag Audio")
                android.app.AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle(entry.track.title)
                    .setItems(options) { _, which ->
                        when (which) {
                            0 -> callbacks.onPlayNextTrack(entry.track)
                            1 -> callbacks.onEnqueueTrack(entry.track)
                            2 -> callbacks.onEditTrackTags(entry.track)
                        }
                    }
                    .show()
            }
            is ListEntry.FolderEntry -> {
                val path = entry.node.path
                val isPinned = path in pinnedFolderPaths
                val pinLabel = if (isPinned) "Lepas Sematan Folder" else "Sematkan Folder"
                val options = arrayOf(pinLabel, "Segarkan Folder", "Sembunyikan Folder (Blacklist)")
                android.app.AlertDialog.Builder(context, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle(entry.node.name)
                    .setItems(options) { _, which ->
                        when (which) {
                            0 -> callbacks.onTogglePinFolder(path)
                            1 -> callbacks.onRefreshFolder(path)
                            2 -> callbacks.onBlacklistFolder(path)
                        }
                    }
                    .show()
            }
            else -> Unit
        }
    }

    private fun rebuildDisplayedEntries() {
        val q = searchQuery.lowercase()
        val drillTracks = drillDownTracks

        if (drillTracks != null) {
            if (drillBackBtn.visibility != View.VISIBLE) {
                SpringAnimatorHelper.springReveal(drillBackBtn, fromTranslationX = -dp(12).toFloat(), fromScale = 0.96f)
            }
        } else if (drillBackBtn.visibility == View.VISIBLE) {
            SpringAnimatorHelper.springDismiss(drillBackBtn, toTranslationX = -dp(12).toFloat(), toScale = 0.96f)
        }
        if (drillTracks != null && !drillDownTitle.isNullOrBlank()) {
            headerSubtitleView.text = "${drillDownTitle} \u2022 ${context.getString(R.string.songs_count_fmt, drillTracks.size)}"
            headerSubtitleView.visibility = View.VISIBLE
        } else {
            headerSubtitleView.visibility = View.GONE
        }

        if (activeTab == Tab.PLAYLISTS && drillTracks == null && !isImeSearchMode) {
            if (playlistActionsRow.visibility != View.VISIBLE) {
                SpringAnimatorHelper.springReveal(playlistActionsRow, fromTranslationY = dp(8).toFloat(), fromScale = 0.97f)
                updateListBottomBoundary(animate = true)
            }
        } else if (playlistActionsRow.visibility == View.VISIBLE) {
            SpringAnimatorHelper.springDismiss(playlistActionsRow, toTranslationY = dp(8).toFloat(), toScale = 0.97f)
            updateListBottomBoundary(animate = true)
        }

        val unknownTitle = context.getString(R.string.unknown_title)
        val unknownArtist = context.getString(R.string.unknown_artist)
        val entries: List<ListEntry> = if (drillTracks != null) {
            val filtered = if (q.isEmpty()) drillTracks else drillTracks.filter { matchesQuery(it, q) }
            filtered.mapIndexed { idx, track ->
                ListEntry.TrackEntry(
                    track = track,
                    queue = filtered,
                    indexInQueue = idx,
                    displayTitle = SongDisplayFormatter.formatTitle(track.title, track.artist, unknownTitle),
                    displayArtist = SongDisplayFormatter.formatArtist(track.artist, unknownArtist)
                )
            }
        } else {
            when (activeTab) {
                Tab.SONGS -> {
                    val filtered = if (q.isEmpty()) allTracks else allTracks.filter { matchesQuery(it, q) }
                    filtered.mapIndexed { idx, track ->
                        ListEntry.TrackEntry(
                            track = track,
                            queue = filtered,
                            indexInQueue = idx,
                            displayTitle = SongDisplayFormatter.formatTitle(track.title, track.artist, unknownTitle),
                            displayArtist = SongDisplayFormatter.formatArtist(track.artist, unknownArtist)
                        )
                    }
                }
                Tab.FOLDERS -> {
                    val filtered = if (q.isEmpty()) folders else folders.filter {
                        it.name.lowercase().contains(q) || it.path.lowercase().contains(q)
                    }
                    filtered.map { ListEntry.FolderEntry(it) }
                }
                Tab.ALBUMS -> {
                    val filtered = if (q.isEmpty()) albums else albums.filter {
                        it.name.lowercase().contains(q) || it.artist.lowercase().contains(q)
                    }
                    filtered.map { ListEntry.AlbumEntry(it) }
                }
                Tab.ARTISTS -> {
                    val filtered = if (q.isEmpty()) artists else artists.filter {
                        it.name.lowercase().contains(q)
                    }
                    filtered.map { ListEntry.ArtistEntry(it) }
                }
                Tab.PLAYLISTS -> {
                    val filtered = if (q.isEmpty()) playlists else playlists.filter {
                        it.name.lowercase().contains(q)
                    }
                    filtered.map { ListEntry.PlaylistEntry(it) }
                }
            }
        }

        listAdapter.submitEntries(entries, palette, activeTrackPath)
        if (drillTracks != null && !drillDownTitle.isNullOrBlank()) {
            headerSubtitleView.text = "${drillDownTitle} \u2022 ${context.getString(R.string.songs_count_fmt, drillTracks.size)}"
            headerSubtitleView.visibility = View.VISIBLE
        } else if (entries.isNotEmpty()) {
            headerSubtitleView.text = when (activeTab) {
                Tab.SONGS -> context.getString(R.string.songs_count_fmt, entries.size)
                Tab.ALBUMS -> "${entries.size} album"
                Tab.ARTISTS -> "${entries.size} artis"
                Tab.FOLDERS -> "${entries.size} folder"
                Tab.PLAYLISTS -> "${entries.size} playlist"
            }
            headerSubtitleView.visibility = View.VISIBLE
        } else {
            headerSubtitleView.visibility = View.GONE
        }
        if (pendingStaggerEntrance && entries.isNotEmpty()) {
            pendingStaggerEntrance = false
            scheduleVisibleRowsStagger()
        }
        if (permissionCard.visibility != View.VISIBLE) {
            emptyStateView.text = if (activeTab == Tab.PLAYLISTS && drillTracks == null) {
                context.getString(R.string.playlist_empty)
            } else {
                context.getString(R.string.empty_library)
            }
            emptyStateView.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun scheduleVisibleRowsStagger() {
        cancelVisibleRowsStagger()
        if (!hostActive || SpringAnimatorHelper.isReducedMotionEnabled(context)) return
        recyclerView.post(staggerPostRunnable)
    }

    private fun runVisibleRowsStagger() {
        if (!hostActive || SpringAnimatorHelper.isReducedMotionEnabled(context)) return
        val visibleCount = minOf(recyclerView.childCount, PageMotionSpec.LIBRARY_STAGGER_MAX_ITEMS)
        val entryOffsetPx = PageMotionSpec.LIBRARY_ROW_ENTRY_OFFSET_DP * density
        for (i in 0 until visibleCount) {
            val child = recyclerView.getChildAt(i) ?: continue
            SpringAnimatorHelper.cancelSpring(child, CHANNEL_ROW_STAGGER)
            child.alpha = 0f
            child.translationY = entryOffsetPx
            val task = Runnable {
                if (!hostActive) {
                    child.alpha = 1f
                    child.translationY = 0f
                    return@Runnable
                }
                SpringAnimatorHelper.animateSpring(
                    key = child,
                    start = 0f,
                    target = 1f,
                    stiffness = SpringAnimatorHelper.SPRING_SMOOTH.stiffness,
                    dampingRatio = SpringAnimatorHelper.SPRING_SMOOTH.dampingRatio,
                    channel = CHANNEL_ROW_STAGGER,
                    onUpdate = { p ->
                        child.alpha = p.coerceIn(0f, 1f)
                        child.translationY = entryOffsetPx * (1f - p)
                    }
                )
            }
            staggerRunnables.add(task)
            staggerHandler.postDelayed(task, PageMotionSpec.computeStaggerDelayMs(i))
        }
    }

    private fun cancelVisibleRowsStagger() {
        recyclerView.removeCallbacks(staggerPostRunnable)
        for (i in 0 until staggerRunnables.size) {
            staggerHandler.removeCallbacks(staggerRunnables[i])
        }
        staggerRunnables.clear()
        for (i in 0 until recyclerView.childCount) {
            val child = recyclerView.getChildAt(i) ?: continue
            SpringAnimatorHelper.cancelSpring(child, CHANNEL_ROW_STAGGER)
            child.alpha = 1f
            child.translationY = 0f
        }
    }

    private fun syncBottomScrubBackdropFromPalette() {
        val backdropArgb = if (isAmoledMode) 0xFF000000.toInt() else palette.deepBackdrop
        val r = (backdropArgb ushr 16) and 0xFF
        val g = (backdropArgb ushr 8) and 0xFF
        val b = backdropArgb and 0xFF
        val lum = ((0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f).coerceIn(0f, 1f)
        bottomScrubBar.setSampledBackdrop((0xFF shl 24) or (backdropArgb and 0x00FFFFFF), lum)
    }

    private fun matchesQuery(track: Track, q: String): Boolean {
        return track.title.lowercase().contains(q) ||
            track.artist.lowercase().contains(q) ||
            track.album.lowercase().contains(q)
    }

    private fun configureActionChip(tv: TextView, label: String, onClick: () -> Unit) {
        tv.apply {
            text = label
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            background = LiquidGlassDrawable(context, 16f, palette)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.WIDE)
            setOnClickListener { onClick() }
        }
    }

    private fun applyPalette(newPalette: CoverPalette) {
        searchGlass.setPalette(newPalette)
        searchGlass.setPureLiquidColor(dualColors.pureLiquidTint)
        (drillBackBtn.background as? LiquidGlassDrawable)?.apply {
            setPalette(newPalette)
            setPureLiquidColor(dualColors.pureLiquidTint)
        }
        collectionGlass.setPalette(newPalette)
        collectionGlass.setPureLiquidColor(dualColors.pureLiquidTint)
        collectionGlass.applyRowTier(LiquidGlassDrawable.SurfaceTier.CHROME)
        collectionIcon.imageTintList = ColorStateList.valueOf(newPalette.accentGlow)
        searchCapsuleGlass.setPalette(newPalette)
        searchCapsuleGlass.setPureLiquidColor(dualColors.pureLiquidTint)
        searchCapsuleGlass.applyRowTier(LiquidGlassDrawable.SurfaceTier.CHROME)
        utilitiesGlass.setPalette(newPalette)
        utilitiesGlass.setPureLiquidColor(dualColors.pureLiquidTint)
        utilitiesGlass.applyRowTier(LiquidGlassDrawable.SurfaceTier.CHROME)
        if (searchBox.visibility == View.VISIBLE) {
            searchCapsuleBtn.imageTintList = ColorStateList.valueOf(newPalette.accentGlow)
        }
        (permissionGrantBtn.background as? LiquidGlassDrawable)?.setPalette(newPalette)
        (importBtn.background as? LiquidGlassDrawable)?.setPalette(newPalette)
        (exportBtn.background as? LiquidGlassDrawable)?.setPalette(newPalette)
        (createPlaylistBtn.background as? LiquidGlassDrawable)?.setPalette(newPalette)
        miniPlayerGlass.setPalette(newPalette)
        miniPlayerGlass.setPureLiquidColor(dualColors.pureLiquidTint)
        miniPlayerGlass.applyRowTier(LiquidGlassDrawable.SurfaceTier.ACTIVE_ROW)
        miniProgressBar.setAccentColor(newPalette.accentGlow)
        bottomScrubBar.setPalette(newPalette)
        syncBottomScrubBackdropFromPalette()
        for (item in tabViews) {
            item.setSelectedState(false, newPalette)
        }
        for (item in accentTabViews) {
            item.setSelectedState(true, newPalette)
        }
        listAdapter.updatePalette(newPalette)
    }

    private fun dp(value: Int): Int = (value * density).toInt()

    // --- Tab Item View ---

    private class TabItemView(
        context: Context,
        val tab: Tab,
        label: String,
        iconRes: Int,
        interactive: Boolean = true
    ) : LinearLayout(context) {

        private val density = resources.displayMetrics.density
        private val iconView = ImageView(context)
        private val labelView = TextView(context)

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            minimumHeight = (48 * density).toInt()
            setPadding((4 * density).toInt(), (4 * density).toInt(), (4 * density).toInt(), (4 * density).toInt())

            iconView.setImageResource(iconRes)
            labelView.apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
            }

            addView(iconView, LayoutParams((18 * density).toInt(), (18 * density).toInt()))
            addView(labelView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = (2 * density).toInt()
            })
            if (interactive) {
                LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.COMPACT)
            }
        }

        fun setSelectedState(selected: Boolean, palette: CoverPalette) {
            if (selected) {
                iconView.imageTintList = ColorStateList.valueOf(palette.accentGlow)
                labelView.setTextColor(palette.accentGlow)
            } else {
                iconView.imageTintList = ColorStateList.valueOf(0x8FFFFFFF.toInt())
                labelView.setTextColor(0x8FFFFFFF.toInt())
            }
        }
    }

    // --- Clipped RecyclerView for Seamless Dock Boundary (zero offscreen fade mask) ---

    private class LibraryMaskRecyclerView(context: Context) : RecyclerView(context) {
        private var bottomBoundaryOffsetPx: Float = 0f

        fun getBottomBoundaryOffsetPx(): Float = bottomBoundaryOffsetPx

        fun setBottomBoundaryOffsetPx(offsetPx: Float) {
            val clamped = offsetPx.coerceAtLeast(0f)
            if (abs(bottomBoundaryOffsetPx - clamped) < 0.25f) return
            bottomBoundaryOffsetPx = clamped
            invalidate()
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN && bottomBoundaryOffsetPx > 0f) {
                val visibleBottom = (height - bottomBoundaryOffsetPx).coerceAtLeast(0f)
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
            val visibleBottom = (h - bottomBoundaryOffsetPx).coerceIn(0f, h.toFloat())
            val saveCount = if (bottomBoundaryOffsetPx > 0.5f) {
                canvas.save().also {
                    canvas.clipRect(0f, 0f, w.toFloat(), visibleBottom)
                }
            } else {
                -1
            }

            super.dispatchDraw(canvas)

            if (saveCount >= 0) {
                canvas.restoreToCount(saveCount)
            }
        }
    }

    // --- Thin Mini Player Progress Bar (zero allocations in onDraw) ---

    private class MiniProgressBarView(context: Context) : View(context) {
        private var fraction: Float = 0f
        private val bgPaint = Paint().apply {
            color = 0x26FFFFFF
            style = Paint.Style.FILL
        }
        private val fgPaint = Paint().apply {
            color = CoverPaletteExtractor.defaultPalette().accentGlow
            style = Paint.Style.FILL
        }

        fun setAccentColor(color: Int) {
            if (fgPaint.color != color) {
                fgPaint.color = color
                invalidate()
            }
        }

        fun setProgress(value: Float) {
            val clamped = value.coerceIn(0f, 1f)
            if (fraction != clamped) {
                fraction = clamped
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            canvas.drawRect(0f, 0f, w, h, bgPaint)
            if (fraction > 0f) {
                canvas.drawRect(0f, 0f, w * fraction, h, fgPaint)
            }
        }
    }

    // --- RecyclerView Adapter (ZERO allocations in onBindViewHolder) ---

    private class LibraryAdapter(
        private val onEntryClick: (ListEntry) -> Unit,
        private val onEntryLongClick: (ListEntry) -> Unit,
        private val onThumbDecoded: (() -> Unit)? = null
    ) : RecyclerView.Adapter<LibraryAdapter.EntryViewHolder>() {

        private var entries: List<ListEntry> = emptyList()
        private var palette: CoverPalette = CoverPaletteExtractor.defaultPalette()
        private var activeTrackPath: String? = null
        private var accessibilityFlags: LiquidGlassDrawable.AccessibilityFlags =
            LiquidGlassDrawable.AccessibilityFlags()
        private var accentTintList: ColorStateList = ColorStateList.valueOf(palette.accentGlow)
        private var activeRowCardColor: Int = blendCardAccent(
            LiquidGlassDrawable.LayerTokens.DARK_ELEVATED_CARD,
            palette.accentGlow,
            0.13f
        )

        fun getEntryOrNull(position: Int): ListEntry? = entries.getOrNull(position)

        fun submitEntries(
            newEntries: List<ListEntry>,
            currentPalette: CoverPalette,
            activePath: String?
        ) {
            entries = newEntries
            activeTrackPath = activePath
            if (palette != currentPalette) {
                palette = currentPalette
                accentTintList = ColorStateList.valueOf(currentPalette.accentGlow)
                activeRowCardColor = blendCardAccent(
                    LiquidGlassDrawable.LayerTokens.DARK_ELEVATED_CARD,
                    currentPalette.accentGlow,
                    0.13f
                )
            }
            notifyDataSetChanged()
        }

        fun updatePalette(newPalette: CoverPalette) {
            if (palette != newPalette) {
                palette = newPalette
                accentTintList = ColorStateList.valueOf(newPalette.accentGlow)
                activeRowCardColor = blendCardAccent(
                    LiquidGlassDrawable.LayerTokens.DARK_ELEVATED_CARD,
                    newPalette.accentGlow,
                    0.13f
                )
            }
            notifyDataSetChanged()
        }

        fun updateActiveTrack(path: String?) {
            if (activeTrackPath == path) return
            activeTrackPath = path
            notifyDataSetChanged()
        }

        fun setAccessibilityFlags(flags: LiquidGlassDrawable.AccessibilityFlags) {
            accessibilityFlags = flags
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = entries.size

        override fun getItemViewType(position: Int): Int {
            return if (entries.getOrNull(position) is ListEntry.AlbumEntry) {
                VIEW_TYPE_ALBUM_GRID
            } else {
                VIEW_TYPE_ROW
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EntryViewHolder {
            val ctx = parent.context
            val density = ctx.resources.displayMetrics.density
            val dp = { v: Int -> (v * density).toInt() }
            val cornerPx = LibraryLayoutSpec.ROW_CORNER_RADIUS_DP * density
            val hairlinePx = (0.5f * density).toInt().coerceAtLeast(1)

            if (viewType == VIEW_TYPE_ALBUM_GRID) {
                val cardBg = GradientDrawable().apply {
                    setColor(LiquidGlassDrawable.LayerTokens.contentCardColor(isDarkMode = true, highContrast = accessibilityFlags.increaseContrast))
                    setStroke(
                        hairlinePx,
                        if (accessibilityFlags.increaseContrast) {
                            LiquidGlassDrawable.LayerTokens.HIGH_CONTRAST_DARK_BORDER
                        } else {
                            LiquidGlassDrawable.LayerTokens.DARK_HAIRLINE
                        }
                    )
                    cornerRadius = cornerPx
                }
                val card = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = GridLayoutManager.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginStart = dp(3)
                        marginEnd = dp(3)
                        bottomMargin = dp(LibraryLayoutSpec.ROW_SPACING_DP.toInt())
                    }
                    background = cardBg
                    elevation = 0f
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, cornerPx)
                        }
                    }
                    clipToOutline = true
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.WIDE)
                }
                val artRadiusPx = LibraryLayoutSpec.ROW_THUMB_RADIUS_DP * density
                val artView = SquareCoverImageView(ctx).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, artRadiusPx)
                        }
                    }
                    clipToOutline = true
                }
                val title = TextView(ctx).apply {
                    setTextColor(0xFFFFFFFF.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = TYPEFACE_MEDIUM
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(8), 0, dp(2))
                }
                val meta = TextView(ctx).apply {
                    setTextColor(0xB3FFFFFF.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                card.addView(artView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                card.addView(title, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                card.addView(meta, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

                val holder = AlbumGridViewHolder(card, cardBg, hairlinePx, artView, title, meta)
                card.setOnClickListener {
                    val pos = holder.bindingAdapterPosition
                    if (pos in entries.indices) onEntryClick(entries[pos])
                }
                card.setOnLongClickListener {
                    val pos = holder.bindingAdapterPosition
                    if (pos in entries.indices) {
                        onEntryLongClick(entries[pos])
                        true
                    } else false
                }
                return holder
            }

            val rowCardBg = GradientDrawable().apply {
                setColor(LiquidGlassDrawable.LayerTokens.contentCardColor(isDarkMode = true, highContrast = accessibilityFlags.increaseContrast))
                setStroke(
                    hairlinePx,
                    if (accessibilityFlags.increaseContrast) {
                        LiquidGlassDrawable.LayerTokens.HIGH_CONTRAST_DARK_BORDER
                    } else {
                        LiquidGlassDrawable.LayerTokens.DARK_HAIRLINE
                    }
                )
                cornerRadius = cornerPx
            }
            val rowWrapper = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = GridLayoutManager.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(LibraryLayoutSpec.ROW_SPACING_DP.toInt())
                }
                background = rowCardBg
                elevation = 0f
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, cornerPx)
                    }
                }
                clipToOutline = true
                LiquidGlassPressAnimator.attach(this, LiquidGlassPressAnimator.PressStyle.WIDE)
            }

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(LibraryLayoutSpec.ROW_MIN_HEIGHT_DP.toInt())
                setPadding(
                    dp(LibraryLayoutSpec.ROW_PADDING_START_DP.toInt()),
                    dp(LibraryLayoutSpec.ROW_PADDING_TOP_DP.toInt()),
                    dp(LibraryLayoutSpec.ROW_PADDING_END_DP.toInt()),
                    dp(LibraryLayoutSpec.ROW_PADDING_BOTTOM_DP.toInt())
                )
            }

            val thumbRadiusPx = LibraryLayoutSpec.ROW_THUMB_RADIUS_DP * density
            val iconBadge = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(9), dp(9), dp(9), dp(9))
                background = null
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: android.graphics.Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, thumbRadiusPx)
                    }
                }
                clipToOutline = true
            }
            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(
                    dp(LibraryLayoutSpec.ROW_TEXT_PADDING_START_DP.toInt()),
                    0,
                    dp(LibraryLayoutSpec.ROW_TEXT_PADDING_END_DP.toInt()),
                    0
                )
            }
            val primary = TextView(ctx).apply {
                setTextColor(0xFFFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, LibraryLayoutSpec.ROW_TITLE_SP)
                typeface = TYPEFACE_MEDIUM
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val secondary = TextView(ctx).apply {
                setTextColor(0xB3FFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, LibraryLayoutSpec.ROW_ARTIST_SP)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(primary)
            textCol.addView(secondary)

            val codecBadgeBg = GradientDrawable().apply {
                setColor(0x20FFFFFF)
                cornerRadius = 6f * density
            }
            val codecBadge = TextView(ctx).apply {
                setTextColor(0xCCFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                typeface = TYPEFACE_BOLD
                background = codecBadgeBg
                setPadding(dp(5), dp(2), dp(5), dp(2))
                maxLines = 1
                visibility = View.GONE
            }

            val trailing = TextView(ctx).apply {
                setTextColor(0x99FFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, LibraryLayoutSpec.ROW_DURATION_SP)
                fontFeatureSettings = "tnum"
                gravity = Gravity.END
                maxLines = 1
            }

            val thumbPx = dp(LibraryLayoutSpec.ROW_THUMB_SIZE_DP.toInt())
            row.addView(iconBadge, LinearLayout.LayoutParams(thumbPx, thumbPx))
            row.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(codecBadge, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            })
            row.addView(trailing, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

            rowWrapper.addView(row, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

            val folderBadgeBg = GradientDrawable().apply {
                setColor(0x28FFFFFF)
                cornerRadius = thumbRadiusPx
            }
            val holder = RowViewHolder(rowWrapper, rowCardBg, hairlinePx, iconBadge, primary, secondary, codecBadge, trailing, folderBadgeBg)
            rowWrapper.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos in entries.indices) {
                    onEntryClick(entries[pos])
                }
            }
            rowWrapper.setOnLongClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos in entries.indices) {
                    onEntryLongClick(entries[pos])
                    true
                } else false
            }
            return holder
        }

        override fun onBindViewHolder(holder: EntryViewHolder, position: Int) {
            val entry = entries[position]
            if (holder is AlbumGridViewHolder && entry is ListEntry.AlbumEntry) {
                val cardColor = LiquidGlassDrawable.LayerTokens.contentCardColor(
                    isDarkMode = true,
                    highContrast = accessibilityFlags.increaseContrast
                )
                holder.cardBg.setColor(cardColor)
                holder.cardBg.setStroke(
                    holder.hairlinePx,
                    if (accessibilityFlags.increaseContrast) {
                        LiquidGlassDrawable.LayerTokens.HIGH_CONTRAST_DARK_BORDER
                    } else {
                        LiquidGlassDrawable.LayerTokens.DARK_HAIRLINE
                    }
                )
                val repTrack = entry.group.tracks.firstOrNull()
                if (repTrack != null) {
                    TrackThumbnailLoader.bind(holder.iconBadge, repTrack, onThumbDecoded)
                } else {
                    holder.iconBadge.tag = null
                    holder.iconBadge.setImageResource(R.drawable.ic_default_album_cover)
                }
                holder.title.text = entry.group.name
                holder.bindAlbumMeta(entry.group.artist, entry.group.tracks.size)
                return
            }
            if (holder !is RowViewHolder) return

            val badgePad = (9f * holder.itemView.resources.displayMetrics.density).toInt()
            val isActive = entry is ListEntry.TrackEntry &&
                !activeTrackPath.isNullOrBlank() &&
                entry.track.path == activeTrackPath
            val cardColor = if (isActive && !accessibilityFlags.increaseContrast) {
                activeRowCardColor
            } else {
                LiquidGlassDrawable.LayerTokens.contentCardColor(
                    isDarkMode = true,
                    highContrast = accessibilityFlags.increaseContrast
                )
            }
            holder.rowCardBg.setColor(cardColor)
            val strokeColor = when {
                accessibilityFlags.increaseContrast -> LiquidGlassDrawable.LayerTokens.HIGH_CONTRAST_DARK_BORDER
                isActive -> (0x66 shl 24) or (palette.accentGlow and 0x00FFFFFF)
                else -> LiquidGlassDrawable.LayerTokens.DARK_HAIRLINE
            }
            holder.rowCardBg.setStroke(holder.hairlinePx, strokeColor)

            when (entry) {
                is ListEntry.TrackEntry -> {
                    val t = entry.track
                    if (holder.iconBadge.background != null) holder.iconBadge.background = null
                    holder.iconBadge.scaleType = ImageView.ScaleType.CENTER_CROP
                    holder.iconBadge.setPadding(0, 0, 0, 0)
                    holder.iconBadge.imageTintList = null
                    TrackThumbnailLoader.bind(holder.iconBadge, t, onThumbDecoded)
                    holder.primary.text = entry.displayTitle
                    holder.primary.setTextColor(if (isActive) palette.accentGlow else 0xFFFFFFFF.toInt())
                    holder.secondary.text = entry.displayArtist
                    val badgeLabel = resolveCodecBadgeLabel(t.path)
                    if (badgeLabel.isEmpty()) {
                        holder.codecBadge.visibility = View.GONE
                    } else {
                        holder.codecBadge.text = badgeLabel
                        holder.codecBadge.setTextColor(if (isActive) palette.accentGlow else 0xCCFFFFFF.toInt())
                        holder.codecBadge.visibility = View.VISIBLE
                    }
                    holder.bindDuration(t.durationMs)
                }
                is ListEntry.FolderEntry -> {
                    holder.codecBadge.visibility = View.GONE
                    holder.iconBadge.tag = null
                    if (holder.iconBadge.background !== holder.folderBadgeBg) {
                        holder.iconBadge.background = holder.folderBadgeBg
                    }
                    holder.iconBadge.scaleType = ImageView.ScaleType.CENTER_INSIDE
                    holder.iconBadge.setPadding(badgePad, badgePad, badgePad, badgePad)
                    holder.iconBadge.setImageResource(R.drawable.ic_folder)
                    holder.iconBadge.imageTintList = accentTintList
                    holder.primary.text = entry.node.name
                    holder.primary.setTextColor(0xFFFFFFFF.toInt())
                    holder.secondary.text = entry.node.path
                    holder.bindCount(entry.node.tracks.size)
                }
                is ListEntry.AlbumEntry -> {
                    holder.codecBadge.visibility = View.GONE
                    if (holder.iconBadge.background != null) holder.iconBadge.background = null
                    holder.iconBadge.scaleType = ImageView.ScaleType.CENTER_CROP
                    holder.iconBadge.setPadding(0, 0, 0, 0)
                    holder.iconBadge.imageTintList = null
                    val repTrack = entry.group.tracks.firstOrNull()
                    if (repTrack != null) {
                        TrackThumbnailLoader.bind(holder.iconBadge, repTrack, onThumbDecoded)
                    } else {
                        holder.iconBadge.tag = null
                        holder.iconBadge.setImageResource(R.drawable.ic_default_album_cover)
                    }
                    holder.primary.text = entry.group.name
                    holder.primary.setTextColor(0xFFFFFFFF.toInt())
                    holder.secondary.text = entry.group.artist
                    holder.bindCount(entry.group.tracks.size)
                }
                is ListEntry.ArtistEntry -> {
                    holder.codecBadge.visibility = View.GONE
                    holder.iconBadge.tag = null
                    if (holder.iconBadge.background != null) holder.iconBadge.background = null
                    holder.iconBadge.scaleType = ImageView.ScaleType.CENTER_CROP
                    holder.iconBadge.setPadding(0, 0, 0, 0)
                    holder.iconBadge.setImageResource(R.drawable.ic_default_album_cover)
                    holder.iconBadge.imageTintList = null
                    holder.primary.text = entry.group.name
                    holder.primary.setTextColor(0xFFFFFFFF.toInt())
                    holder.secondary.text = ""
                    holder.bindCount(entry.group.tracks.size)
                }
                is ListEntry.PlaylistEntry -> {
                    holder.codecBadge.visibility = View.GONE
                    holder.iconBadge.tag = null
                    if (holder.iconBadge.background !== holder.folderBadgeBg) {
                        holder.iconBadge.background = holder.folderBadgeBg
                    }
                    holder.iconBadge.scaleType = ImageView.ScaleType.CENTER_INSIDE
                    holder.iconBadge.setPadding(badgePad, badgePad, badgePad, badgePad)
                    holder.iconBadge.setImageResource(R.drawable.ic_playlist)
                    holder.iconBadge.imageTintList = accentTintList
                    holder.primary.text = entry.playlist.name
                    holder.primary.setTextColor(0xFFFFFFFF.toInt())
                    holder.secondary.text = entry.playlist.filePath
                    holder.bindCount(entry.playlist.tracks.size)
                }
            }
        }

        sealed class EntryViewHolder(
            itemView: View,
            val iconBadge: ImageView
        ) : RecyclerView.ViewHolder(itemView)

        class AlbumGridViewHolder(
            itemView: View,
            val cardBg: GradientDrawable,
            val hairlinePx: Int,
            iconBadge: ImageView,
            val title: TextView,
            val meta: TextView
        ) : EntryViewHolder(itemView, iconBadge) {
            private val countBuf = CharArray(12)

            fun bindAlbumMeta(artist: String, count: Int) {
                var idx = 0
                val v = count.coerceAtLeast(0)
                if (v == 0) {
                    countBuf[idx++] = '0'
                } else {
                    var div = 1
                    while (v / div >= 10) div *= 10
                    while (div > 0 && idx < countBuf.size) {
                        countBuf[idx++] = ('0'.code + (v / div) % 10).toChar()
                        div /= 10
                    }
                }
                if (artist.isNotEmpty()) {
                    meta.text = artist
                } else {
                    meta.setText(countBuf, 0, idx)
                }
            }
        }

        class RowViewHolder(
            itemView: View,
            val rowCardBg: GradientDrawable,
            val hairlinePx: Int,
            iconBadge: ImageView,
            val primary: TextView,
            val secondary: TextView,
            val codecBadge: TextView,
            val trailing: TextView,
            val folderBadgeBg: GradientDrawable
        ) : EntryViewHolder(itemView, iconBadge) {
            private val trailBuf = CharArray(16)

            fun bindDuration(durationMs: Long) {
                if (durationMs <= 0L) {
                    trailing.text = ""
                    return
                }
                val totalSec = durationMs / 1000L
                val min = totalSec / 60L
                val sec = totalSec % 60L
                var idx = writeDigits(min, pad2 = false, out = trailBuf, start = 0)
                trailBuf[idx++] = ':'
                idx = writeDigits(sec, pad2 = true, out = trailBuf, start = idx)
                trailing.setText(trailBuf, 0, idx)
            }

            fun bindCount(count: Int) {
                var idx = writeDigits(count.toLong().coerceAtLeast(0L), pad2 = false, out = trailBuf, start = 0)
                trailBuf[idx++] = ' '
                trailBuf[idx++] = 'l'
                trailBuf[idx++] = 'a'
                trailBuf[idx++] = 'g'
                trailBuf[idx++] = 'u'
                trailing.setText(trailBuf, 0, idx)
            }

            private fun writeDigits(value: Long, pad2: Boolean, out: CharArray, start: Int): Int {
                var idx = start
                val v = value.coerceAtLeast(0L)
                if (pad2 && v < 10L) {
                    out[idx++] = '0'
                    out[idx++] = ('0'.code + v.toInt()).toChar()
                    return idx
                }
                if (v == 0L) {
                    out[idx++] = '0'
                    return idx
                }
                var div = 1L
                while (v / div >= 10L) div *= 10L
                while (div > 0L && idx < out.size) {
                    out[idx++] = ('0'.code + ((v / div) % 10L).toInt()).toChar()
                    div /= 10L
                }
                return idx
            }
        }

        private class SquareCoverImageView(context: Context) : ImageView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val w = MeasureSpec.getSize(widthMeasureSpec)
                setMeasuredDimension(w, w)
            }
        }

        companion object {
            const val VIEW_TYPE_ROW = 0
            const val VIEW_TYPE_ALBUM_GRID = 1
            private val TYPEFACE_MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            private val TYPEFACE_BOLD: Typeface = Typeface.create("sans-serif", Typeface.BOLD)

            private fun resolveCodecBadgeLabel(path: String): String {
                val dot = path.lastIndexOf('.')
                if (dot < 0 || dot >= path.length - 1) return ""
                return when {
                    path.regionMatches(dot + 1, "flac", 0, 4, ignoreCase = true) && path.length - dot - 1 == 4 -> "FLAC"
                    path.regionMatches(dot + 1, "alac", 0, 4, ignoreCase = true) && path.length - dot - 1 == 4 -> "ALAC"
                    path.regionMatches(dot + 1, "wav", 0, 3, ignoreCase = true) && path.length - dot - 1 == 3 -> "WAV"
                    path.regionMatches(dot + 1, "opus", 0, 4, ignoreCase = true) && path.length - dot - 1 == 4 -> "OPUS"
                    path.regionMatches(dot + 1, "dsf", 0, 3, ignoreCase = true) && path.length - dot - 1 == 3 -> "DSD"
                    else -> ""
                }
            }

            private fun blendCardAccent(baseColor: Int, accentColor: Int, ratio: Float): Int {
                val t = ratio.coerceIn(0f, 1f)
                val inv = 1f - t
                val r = (((baseColor ushr 16) and 0xFF) * inv + ((accentColor ushr 16) and 0xFF) * t).toInt().coerceIn(0, 255)
                val g = (((baseColor ushr 8) and 0xFF) * inv + ((accentColor ushr 8) and 0xFF) * t).toInt().coerceIn(0, 255)
                val b = ((baseColor and 0xFF) * inv + (accentColor and 0xFF) * t).toInt().coerceIn(0, 255)
                return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    /**
     * Async 96x96 track thumbnail loader backed by LRU caches and URI-tag verification
     * so fast scrolling never swaps artwork between recycled rows.
     */
    private object TrackThumbnailLoader {
        private const val THUMB_SIZE_PX = 96
        private val bitmapCache = LruCache<String, Bitmap>(96)
        private val missingCache = LruCache<String, Boolean>(256)
        private val mainHandler = Handler(Looper.getMainLooper())
        private val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "LagukuTrackThumb").apply { isDaemon = true }
        }

        fun bind(imageView: ImageView, track: Track, onDecoded: (() -> Unit)? = null) {
            val key = track.contentUri.ifBlank { track.path }
            imageView.tag = key
            val cached = bitmapCache.get(key)?.takeIf { !it.isRecycled }
            if (cached != null) {
                imageView.setImageBitmap(cached)
                return
            }
            imageView.setImageResource(R.drawable.ic_default_album_cover)
            if (track.path.isBlank() || missingCache.get(key) == true) return

            val filePath = track.path
            executor.execute {
                val again = bitmapCache.get(key)?.takeIf { !it.isRecycled }
                if (again != null) {
                    mainHandler.post {
                        if (imageView.tag == key) {
                            imageView.setImageBitmap(again)
                            onDecoded?.invoke()
                        }
                    }
                    return@execute
                }
                val bytes = runCatching { BinaryTagReader.read(File(filePath)).artworkBytes }.getOrNull()
                val bmp = bytes?.let { decodeThumbnail(it) }
                if (bmp == null) {
                    missingCache.put(key, true)
                    return@execute
                }
                bitmapCache.put(key, bmp)
                mainHandler.post {
                    if (imageView.tag == key) {
                        imageView.setImageBitmap(bmp)
                        onDecoded?.invoke()
                    }
                }
            }
        }

        private fun decodeThumbnail(bytes: ByteArray): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return null

            var sampleSize = 1
            while (w / sampleSize > THUMB_SIZE_PX * 2 && h / sampleSize > THUMB_SIZE_PX * 2) {
                sampleSize *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
            if (decoded.width <= THUMB_SIZE_PX * 2 && decoded.height <= THUMB_SIZE_PX * 2) {
                return decoded
            }
            val scaled = Bitmap.createScaledBitmap(decoded, THUMB_SIZE_PX, THUMB_SIZE_PX, true)
            if (scaled !== decoded) decoded.recycle()
            return scaled
        }
    }

    private companion object {
        const val CHANNEL_NAV_COMPACT = 30
        const val CHANNEL_ROW_STAGGER = 41
        const val CHANNEL_MINI_SWIPE = 42
        const val CHANNEL_LIST_BOUNDARY = 43
    }
}
