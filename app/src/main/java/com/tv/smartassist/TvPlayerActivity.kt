package com.tv.smartassist

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.Gravity
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ListView
import java.lang.ref.WeakReference
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Fullscreen Media3 ExoPlayer activity with an auto-hiding Android TV header/footer HUD:
 * - Shows exact channel / movie / series title, live EPG Now/Next, clock, and resolution badge.
 * - Auto-hides cleanly after 4 seconds (stays visible only while paused on VOD/Series).
 * - Supports D-pad channel zapping (Live TV), 10s seek (VOD/Series), and Next Episode playback.
 */
@OptIn(UnstableApi::class)
class TvPlayerActivity : Activity() {

    private lateinit var playerView: PlayerView
    private lateinit var progressBuffering: ProgressBar
    private lateinit var topHeaderBar: View
    private lateinit var bottomControlsBar: View
    private lateinit var tvTitle: TextView
    private lateinit var tvSubtitle: TextView
    private lateinit var tvBadge: TextView
    private lateinit var tvClock: TextView
    private lateinit var tvState: TextView
    private lateinit var tvHint: TextView
    private lateinit var seekRow: View
    private lateinit var vodProgress: ProgressBar
    private lateinit var tvPosTime: TextView
    private lateinit var tvDurTime: TextView
    private lateinit var btnNextEpisode: Button

    private var player: ExoPlayer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var epgJob: Job? = null

    private var mode = MODE_LIVE
    private var currentUrl = ""
    private var currentTitle = ""
    private var currentExt = ""
    private var currentChannelId = ""
    private var currentSeriesId = ""
    private var osdVisible = true
    private var retriedStream = false
    private var watchKey = ""
    private var pendingResumeMs = 0L
    private var channelListView: ListView? = null
    private var longPressHandled = false

    private val saveRunnable = object : Runnable {
        override fun run() {
            saveProgressNow()
            mainHandler.postDelayed(this, SAVE_INTERVAL_MS)
        }
    }

    private val hideOsdRunnable = Runnable { setOsdVisible(false) }
    private val tickRunnable = object : Runnable {
        override fun run() {
            if (osdVisible) {
                updateClockAndProgress()
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Lang.ctx(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = WeakReference(this)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_LTR
        enableFullscreen()
        setContentView(R.layout.activity_tv_player)

        playerView = findViewById(R.id.player_view)
        progressBuffering = findViewById(R.id.progress_buffering)
        topHeaderBar = findViewById(R.id.top_header_bar)
        bottomControlsBar = findViewById(R.id.bottom_controls_bar)
        tvTitle = findViewById(R.id.tv_player_title)
        tvSubtitle = findViewById(R.id.tv_player_subtitle)
        tvBadge = findViewById(R.id.tv_player_badge)
        tvClock = findViewById(R.id.tv_player_clock)
        tvState = findViewById(R.id.tv_player_state)
        tvHint = findViewById(R.id.tv_player_hint)
        seekRow = findViewById(R.id.seek_row)
        vodProgress = findViewById(R.id.vod_progress)
        tvPosTime = findViewById(R.id.tv_pos_time)
        tvDurTime = findViewById(R.id.tv_dur_time)
        btnNextEpisode = findViewById(R.id.btn_next_episode)

        btnNextEpisode.setOnClickListener { triggerNextSeriesEpisode() }

        initPlayer()
        applyIntentAndPlay(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            applyIntentAndPlay(intent)
        }
    }

    override fun onResume() {
        super.onResume()
        isVisible = true
        enableFullscreen()
        player?.playWhenReady = true
        mainHandler.removeCallbacks(saveRunnable)
        if (mode != MODE_LIVE) mainHandler.postDelayed(saveRunnable, SAVE_INTERVAL_MS)
    }

    override fun onPause() {
        isVisible = false
        saveProgressNow()
        mainHandler.removeCallbacks(saveRunnable)
        super.onPause()
        player?.pause()
    }

    /** Saves the playback position (movies / episodes only) every 10 s, on pause and on exit. */
    private fun saveProgressNow(finished: Boolean = false) {
        if (watchKey.isEmpty() || mode == MODE_LIVE) return
        val exo = player ?: return
        if (exo.playbackState == Player.STATE_IDLE) return
        val dur = exo.duration.let { if (it == C.TIME_UNSET || it < 0) 0L else it }
        val pos = if (finished && dur > 0) dur else exo.currentPosition.coerceAtLeast(0L)
        WatchStore.savePosition(this, watchKey, pos, dur)
    }

    override fun onDestroy() {
        saveProgressNow()
        mainHandler.removeCallbacks(saveRunnable)
        isVisible = false
        if (instance?.get() === this) instance = null
        mainHandler.removeCallbacks(hideOsdRunnable)
        mainHandler.removeCallbacks(tickRunnable)
        uiScope.cancel()
        playerView.player = null
        player?.release()
        player = null
        super.onDestroy()
    }

    private fun enableFullscreen() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun initPlayer() {
        val streamClient = XtreamClient.sharedHttpClient.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        val httpFactory = OkHttpDataSource.Factory(streamClient)
            .setUserAgent("SmartAssistTV/1.0")
        val mediaSourceFactory = DefaultMediaSourceFactory(this)
            .setDataSourceFactory(httpFactory)

        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .setSeekBackIncrementMs(10_000L)
            .setSeekForwardIncrementMs(10_000L)
            .setHandleAudioBecomingNoisy(true)
            .build()
        exo.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            true
        )

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        progressBuffering.visibility = View.VISIBLE
                        updatePlayStateLabel()
                    }
                    Player.STATE_READY -> {
                        progressBuffering.visibility = View.GONE
                        updatePlayStateLabel()
                        if (exo.isPlaying) scheduleAutoHide()
                    }
                    Player.STATE_ENDED -> {
                        progressBuffering.visibility = View.GONE
                        saveProgressNow(finished = true)
                        if (mode == MODE_SERIES && currentSeriesId.isNotEmpty()) {
                            triggerNextSeriesEpisode()
                        } else if (mode != MODE_LIVE) {
                            finish()
                        }
                    }
                    Player.STATE_IDLE -> {
                        progressBuffering.visibility = View.GONE
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updatePlayStateLabel()
                if (isPlaying) {
                    scheduleAutoHide()
                } else if (mode != MODE_LIVE) {
                    showOsd(autoHide = false)
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val qLabel = when {
                        videoSize.height >= 2000 -> "4K"
                        videoSize.height >= 1000 -> "1080p"
                        videoSize.height >= 700 -> "720p"
                        else -> "${videoSize.height}p"
                    }
                    tvBadge.text = if (mode == MODE_LIVE) "${getString(R.string.badge_live)} \u2022 $qLabel" else qLabel
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "ExoPlayer error for $currentTitle (${Redact.url(currentUrl)}): ${error.errorCodeName} ${Redact.text(error.message)}")
                if (!retriedStream && currentUrl.isNotEmpty()) {
                    retriedStream = true
                    if (mode == MODE_LIVE) {
                        when {
                            currentUrl.endsWith(".ts", ignoreCase = true) -> {
                                currentUrl = currentUrl.dropLast(3) + ".m3u8"
                                currentExt = "m3u8"
                            }
                            currentUrl.endsWith(".m3u8", ignoreCase = true) -> {
                                currentUrl = currentUrl.dropLast(5) + ".ts"
                                currentExt = "ts"
                            }
                        }
                    }
                    Log.i(TAG, "Retrying playback once for $currentTitle -> ${Redact.url(currentUrl)}")
                    playStream(currentUrl, currentExt)
                    return
                }
                progressBuffering.visibility = View.GONE
                Toast.makeText(
                    this@TvPlayerActivity,
                    getString(R.string.playback_error, error.errorCodeName),
                    Toast.LENGTH_LONG
                ).show()
                showOsd(autoHide = false)
            }
        })

        player = exo
        playerView.player = exo
    }

    private fun applyIntentAndPlay(intent: Intent) {
        val url = intent.getStringExtra(EXTRA_URL)?.trim().orEmpty()
        if (url.isEmpty()) {
            finish()
            return
        }

        saveProgressNow()
        retriedStream = false
        currentUrl = url
        watchKey = intent.getStringExtra(EXTRA_WATCH_KEY)?.trim().orEmpty()
        pendingResumeMs = intent.getLongExtra(EXTRA_RESUME_MS, 0L)
        currentTitle = intent.getStringExtra(EXTRA_TITLE)?.trim().orEmpty().ifEmpty { getString(R.string.player_default_title) }
        currentExt = intent.getStringExtra(EXTRA_EXT)?.trim().orEmpty()
        mode = intent.getStringExtra(EXTRA_MODE)?.trim().orEmpty().ifEmpty { MODE_LIVE }
        currentChannelId = intent.getStringExtra(EXTRA_CHANNEL_ID)?.trim().orEmpty()
        currentSeriesId = intent.getStringExtra(EXTRA_SERIES_ID)?.trim().orEmpty()
        val initialSubtitle = intent.getStringExtra(EXTRA_SUBTITLE)?.trim().orEmpty()

        bindMetadataAndControls(initialSubtitle)
        playStream(url, currentExt)
        if (mode == MODE_LIVE && currentChannelId.isNotEmpty()) {
            loadLiveEpgForChannel(currentChannelId)
        }
    }

    private fun bindMetadataAndControls(subtitle: String) {
        tvTitle.text = currentTitle
        setSubtitleText(subtitle)
        tvBadge.text = when (mode) {
            MODE_LIVE -> getString(R.string.badge_live)
            MODE_SERIES -> getString(R.string.badge_series)
            else -> currentExt.uppercase(Locale.US).ifEmpty { getString(R.string.badge_movie) }
        }
        seekRow.visibility = if (mode == MODE_LIVE) View.GONE else View.VISIBLE
        btnNextEpisode.visibility = if (mode == MODE_SERIES && currentSeriesId.isNotEmpty()) View.VISIBLE else View.GONE
        tvHint.text = getString(
            when (mode) {
                MODE_LIVE -> R.string.hint_player_live
                MODE_SERIES -> R.string.hint_player_series
                else -> R.string.hint_player_movie
            }
        )
        updatePlayStateLabel()
        showOsd(autoHide = true)
    }

    private fun playStream(url: String, ext: String) {
        val exo = player ?: return
        progressBuffering.visibility = View.VISIBLE

        val builder = MediaItem.Builder().setUri(url)
        if (ext.equals("m3u8", ignoreCase = true) || url.endsWith(".m3u8", ignoreCase = true)) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        val start = pendingResumeMs
        pendingResumeMs = 0L
        if (start > 0L) exo.setMediaItem(builder.build(), start) else exo.setMediaItem(builder.build())
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun loadLiveEpgForChannel(channelId: String) {
        epgJob?.cancel()
        epgJob = uiScope.launch {
            val snap = WizziCatalog.getSnapshot(this@TvPlayerActivity)
            val ch = snap.liveChannels.firstOrNull { it.id == channelId } ?: return@launch
            val guideText = EpgManager.getQuickGuideForPlayer(this@TvPlayerActivity, ch)
            if (guideText.isNotEmpty() && currentChannelId == channelId) {
                setSubtitleText(guideText)
            } else if (currentChannelId == channelId && ch.categoryName.isNotEmpty()) {
                setSubtitleText(ch.categoryName)
            }
        }
    }

    private fun setSubtitleText(text: String) {
        if (text.isBlank()) {
            tvSubtitle.visibility = View.GONE
        } else {
            tvSubtitle.text = text
            tvSubtitle.visibility = View.VISIBLE
        }
    }

    private fun showOsd(autoHide: Boolean) {
        mainHandler.removeCallbacks(hideOsdRunnable)
        osdVisible = true
        updateClockAndProgress()

        if (topHeaderBar.visibility != View.VISIBLE) {
            topHeaderBar.alpha = 0f
            topHeaderBar.visibility = View.VISIBLE
            topHeaderBar.animate().alpha(1f).setDuration(180L).start()
        } else {
            topHeaderBar.alpha = 1f
        }

        if (bottomControlsBar.visibility != View.VISIBLE) {
            bottomControlsBar.alpha = 0f
            bottomControlsBar.visibility = View.VISIBLE
            bottomControlsBar.animate().alpha(1f).setDuration(180L).start()
        } else {
            bottomControlsBar.alpha = 1f
        }

        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.postDelayed(tickRunnable, 1000L)
        if (autoHide) {
            scheduleAutoHide()
        }
    }

    private fun scheduleAutoHide() {
        mainHandler.removeCallbacks(hideOsdRunnable)
        val exo = player
        if (exo != null && !exo.isPlaying && mode != MODE_LIVE) return
        mainHandler.postDelayed(hideOsdRunnable, AUTO_HIDE_MS)
    }

    private fun setOsdVisible(visible: Boolean) {
        if (!visible) {
            osdVisible = false
            mainHandler.removeCallbacks(tickRunnable)
            topHeaderBar.animate().alpha(0f).setDuration(220L).withEndAction {
                if (!osdVisible) topHeaderBar.visibility = View.GONE
            }.start()
            bottomControlsBar.animate().alpha(0f).setDuration(220L).withEndAction {
                if (!osdVisible) bottomControlsBar.visibility = View.GONE
            }.start()
        } else {
            showOsd(autoHide = true)
        }
    }

    private fun updatePlayStateLabel() {
        val exo = player ?: return
        tvState.text = when {
            exo.playbackState == Player.STATE_BUFFERING -> getString(R.string.state_buffering)
            mode == MODE_LIVE && (exo.isPlaying || exo.playWhenReady) -> getString(R.string.state_live)
            exo.isPlaying -> getString(R.string.state_playing)
            else -> getString(R.string.state_paused)
        }
    }

    private fun updateClockAndProgress() {
        tvClock.text = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        if (mode == MODE_LIVE) return
        val exo = player ?: return
        val dur = exo.duration.coerceAtLeast(0L)
        val pos = exo.currentPosition.coerceAtLeast(0L)
        tvPosTime.text = formatDuration(pos)
        tvDurTime.text = if (dur > 0L) formatDuration(dur) else "--:--"
        vodProgress.progress = if (dur > 0L) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
    }

    private fun formatDuration(ms: Long): String {
        val totalSec = ms / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent?): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) &&
            mode == MODE_LIVE && channelListView == null
        ) {
            longPressHandled = true
            showChannelList()
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) &&
            mode == MODE_LIVE && channelListView == null
        ) {
            val handled = longPressHandled
            longPressHandled = false
            if (!handled && event?.isCanceled != true) {
                if (!osdVisible) showOsd(autoHide = true) else setOsdVisible(false)
            }
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (channelListView != null) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
                hideChannelList()
                return true
            }
            return super.onKeyDown(keyCode, event)
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (mode == MODE_LIVE) {
                    // short press handled on key-up, long press opens the category channel list
                    event?.startTracking()
                } else if (!osdVisible) {
                    showOsd(autoHide = true)
                } else if (mode != MODE_LIVE) {
                    togglePlayPause()
                } else {
                    setOsdVisible(false)
                }
                true
            }

            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                togglePlayPause()
                true
            }

            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                player?.play()
                showOsd(autoHide = true)
                true
            }

            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                player?.pause()
                showOsd(autoHide = false)
                true
            }

            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                if (mode == MODE_LIVE) {
                    zapLiveChannel(+1)
                } else {
                    showOsd(autoHide = true)
                    if (btnNextEpisode.visibility == View.VISIBLE) btnNextEpisode.requestFocus()
                }
                true
            }

            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                if (mode == MODE_LIVE) {
                    zapLiveChannel(-1)
                } else {
                    showOsd(autoHide = true)
                }
                true
            }

            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (mode != MODE_LIVE) {
                    player?.seekBack()
                }
                showOsd(autoHide = true)
                true
            }

            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (mode != MODE_LIVE) {
                    player?.seekForward()
                }
                showOsd(autoHide = true)
                true
            }

            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (mode == MODE_SERIES && currentSeriesId.isNotEmpty()) {
                    triggerNextSeriesEpisode()
                    true
                } else false
            }

            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                if (osdVisible) setOsdVisible(false) else showOsd(autoHide = true)
                true
            }

            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MEDIA_STOP -> {
                finish()
                true
            }

            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun togglePlayPause() {
        val exo = player ?: return
        if (exo.isPlaying) {
            exo.pause()
            showOsd(autoHide = mode == MODE_LIVE)
        } else {
            exo.play()
            showOsd(autoHide = true)
        }
    }

    /** Channels ▲/▼ cycles through: favourites (when in favourites mode) or the current category only. */
    private fun zapCandidates(snap: WizziCatalog.CatalogSnapshot): List<WizziCatalog.LiveChannel> {
        val all = snap.liveChannels
        if (FavoritesStore.isZapFavorites(this)) {
            val ids = FavoritesStore.ids(this)
            val favs = ids.mapNotNull { id -> all.firstOrNull { it.id == id } }
            if (favs.size > 1 && favs.any { it.id == currentChannelId }) return favs
        }
        val cur = all.firstOrNull { it.id == currentChannelId }
        if (cur != null && cur.categoryId.isNotEmpty()) {
            val sameCat = all.filter { it.categoryId == cur.categoryId }
            if (sameCat.size > 1) return sameCat
        }
        return all
    }

    private fun zapLiveChannel(delta: Int) {
        if (currentChannelId.isEmpty()) {
            showOsd(autoHide = true)
            return
        }
        uiScope.launch {
            val snap = WizziCatalog.getSnapshot(this@TvPlayerActivity)
            val list = zapCandidates(snap)
            if (list.isEmpty()) return@launch
            val curIdx = list.indexOfFirst { it.id == currentChannelId }.let { if (it < 0) 0 else it }
            val nextIdx = (curIdx + delta + list.size) % list.size
            tuneChannel(list[nextIdx])
        }
    }

    private suspend fun tuneChannel(nextCh: WizziCatalog.LiveChannel) {
        val creds = ConfigStore.getIptvCredentials(this) ?: return
        val u = withContext(Dispatchers.IO) { URLEncoder.encode(creds.username, "UTF-8") }
        val p = withContext(Dispatchers.IO) { URLEncoder.encode(creds.password, "UTF-8") }
        val newUrl = "${creds.server.trimEnd('/')}/live/$u/$p/${nextCh.id}.ts"

        retriedStream = false
        currentChannelId = nextCh.id
        currentTitle = nextCh.name
        currentUrl = newUrl
        currentExt = "ts"
        ConversationState.setNowPlaying(nextCh.name, MODE_LIVE, nextCh.id, channel = nextCh.name)
        bindMetadataAndControls(nextCh.categoryName)
        playStream(newUrl, "ts")
        loadLiveEpgForChannel(nextCh.id)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Long-press OK in live TV: focusable list of the channels in the current category. */
    private fun showChannelList() {
        uiScope.launch {
            val snap = WizziCatalog.getSnapshot(this@TvPlayerActivity)
            val cur = snap.liveChannels.firstOrNull { it.id == currentChannelId }
            val list = if (cur != null && cur.categoryId.isNotEmpty()) {
                snap.liveChannels.filter { it.categoryId == cur.categoryId }
            } else snap.liveChannels
            if (list.isEmpty()) return@launch
            val lv = ListView(this@TvPlayerActivity).apply {
                setBackgroundColor(0xEE10141D.toInt())
                divider = null
                isFocusable = true
                adapter = ArrayAdapter(
                    this@TvPlayerActivity, android.R.layout.simple_list_item_1,
                    list.map { (if (FavoritesStore.isFavorite(this@TvPlayerActivity, it.id)) "\u2605 " else "") + it.name }
                )
                setOnItemClickListener { _, _, pos, _ ->
                    hideChannelList()
                    uiScope.launch { tuneChannel(list[pos]) }
                }
            }
            channelListView = lv
            addContentView(lv, FrameLayout.LayoutParams(dp(420), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.START))
            val idx = list.indexOfFirst { it.id == currentChannelId }.coerceAtLeast(0)
            lv.setSelection(idx)
            lv.requestFocus()
        }
    }

    private fun hideChannelList() {
        channelListView?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        channelListView = null
    }

    private fun triggerNextSeriesEpisode() {
        if (currentSeriesId.isEmpty()) return
        uiScope.launch {
            val snap = WizziCatalog.getSnapshot(this@TvPlayerActivity)
            val series = snap.series.firstOrNull { it.id == currentSeriesId } ?: return@launch
            tvSubtitle.text = getString(R.string.loading_next_episode)
            tvSubtitle.visibility = View.VISIBLE
            showOsd(autoHide = true)
            val res = XtreamClient.playSeriesEpisode(this@TvPlayerActivity, series, null, null, true)
            if (!res.success) {
                Toast.makeText(this@TvPlayerActivity, res.speakError ?: res.statusLabel, Toast.LENGTH_SHORT).show()
            }
        }
    }

    companion object {
        private const val TAG = "SmartAssistPlayer"
        private const val AUTO_HIDE_MS = 4000L
        private const val SAVE_INTERVAL_MS = 10_000L

        @Volatile
        var isVisible = false
            private set
        private var instance: WeakReference<TvPlayerActivity>? = null

        /** Closes the built-in player if it is open ("close this app"). */
        fun finishCurrent() {
            val a = instance?.get() ?: return
            a.runOnUiThread { if (!a.isFinishing) a.finish() }
        }

        const val EXTRA_WATCH_KEY = "player_watch_key"
        const val EXTRA_RESUME_MS = "player_resume_ms"

        const val MODE_LIVE = "live"
        const val MODE_MOVIE = "movie"
        const val MODE_SERIES = "series"

        const val EXTRA_URL = "player_url"
        const val EXTRA_TITLE = "player_title"
        const val EXTRA_SUBTITLE = "player_subtitle"
        const val EXTRA_EXT = "player_ext"
        const val EXTRA_MODE = "player_mode"
        const val EXTRA_CHANNEL_ID = "player_channel_id"
        const val EXTRA_SERIES_ID = "player_series_id"
    }
}
