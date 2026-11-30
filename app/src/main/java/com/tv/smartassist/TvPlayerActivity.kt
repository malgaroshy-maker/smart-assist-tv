package com.tv.smartassist

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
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
 * Fullscreen Media3 player with a TV-friendly OSD:
 * - VOD / series: OK = pause/play on the first press, smart seeking (hold to accelerate, number keys jump to
 *   10..90 %), a full control row (DOWN while the OSD shows), audio / subtitle dialogs, speed, aspect,
 *   episode browser, auto-next with a 10 s countdown and a skip-intro shortcut.
 * - Live: channel zapping (UP/DOWN, number keys by list position, last-channel toggle), a channel list with
 *   now/next EPG and a favourites filter.
 * - Voice: [PlayerBus] delivers [PlayerCommand]s (pause, seek, subtitles...) from the assistant.
 *
 * No view is focusable unless the control row (or a panel / dialog) is explicitly open, so OK can never be
 * stolen by a button.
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
    private lateinit var tvSeekPreview: TextView
    private lateinit var seekRow: View
    private lateinit var vodProgress: ProgressBar
    private lateinit var tvPosTime: TextView
    private lateinit var tvDurTime: TextView
    private lateinit var controlsScroll: HorizontalScrollView
    private lateinit var btnRew: Button
    private lateinit var btnPlayPause: Button
    private lateinit var btnFwd: Button
    private lateinit var btnEpisodes: Button
    private lateinit var btnNextEpisode: Button
    private lateinit var btnAudio: Button
    private lateinit var btnSubs: Button
    private lateinit var btnSpeed: Button
    private lateinit var btnAspect: Button
    private lateinit var btnChannels: Button
    private lateinit var tvNumberEntry: TextView
    private lateinit var btnSkipIntro: Button
    private lateinit var nextCard: View
    private lateinit var tvNextTitle: TextView
    private lateinit var btnNextNow: Button
    private lateinit var btnNextCancel: Button
    private lateinit var episodePanel: View
    private lateinit var tvPanelTitle: TextView
    private lateinit var seasonRow: LinearLayout
    private lateinit var episodeList: ListView
    private lateinit var ctlButtons: List<Button>

    private var player: ExoPlayer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var epgJob: Job? = null

    private var mode = MODE_LIVE
    private var currentUrl = ""
    private var currentTitle = ""
    private var currentExt = ""
    private var currentChannelId = ""
    private var previousChannelId = ""
    private var currentSeriesId = ""
    private var currentEpisodeId = ""
    private var seriesName = ""
    private var osdVisible = true
    private var retriedStream = false
    private var watchKey = ""
    private var pendingResumeMs = 0L
    private var longPressHandled = false

    /** UI state */
    private var controlsActive = false
    private var lastCtlFocus: View? = null
    private var overlayPanel: View? = null
    private var channelPanelFavOnly = false
    private var favLongPressFired = false
    private var userPaused = false
    private var onScreen = false

    /** Seeking */
    private var seekTargetMs = -1L
    private var seekHoldStartMs = 0L
    private var lastSeekStepMs = 0L
    private val seekCommitRunnable = Runnable { commitSeek() }

    /** Live number entry */
    private val digitBuffer = DigitBuffer()
    private val digitCommitRunnable = Runnable { onDigitEvent(digitBuffer.flush()) }

    /** Series */
    private var episodeList_: List<XtreamClient.EpisodeItem> = emptyList()
    private var episodesFor = ""
    private var countdownActive = false
    private var countdownLeft = 0
    private var countdownCancelled = false
    private var nextRequested = false
    private var introUsed = false
    private var tracksApplied = false
    private var speedIdx = 1
    private var aspectIdx = 0

    private val saveRunnable = object : Runnable {
        override fun run() {
            saveProgressNow()
            mainHandler.postDelayed(this, SAVE_INTERVAL_MS)
        }
    }

    private val hideOsdRunnable = Runnable { setOsdVisible(false) }
    private val tickRunnable = object : Runnable {
        override fun run() {
            onTick()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Lang.ctx(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PlayerBus.attach(this)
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
        tvSeekPreview = findViewById(R.id.tv_seek_preview)
        seekRow = findViewById(R.id.seek_row)
        vodProgress = findViewById(R.id.vod_progress)
        tvPosTime = findViewById(R.id.tv_pos_time)
        tvDurTime = findViewById(R.id.tv_dur_time)
        controlsScroll = findViewById(R.id.controls_scroll)
        btnRew = findViewById(R.id.btn_rew)
        btnPlayPause = findViewById(R.id.btn_playpause)
        btnFwd = findViewById(R.id.btn_fwd)
        btnEpisodes = findViewById(R.id.btn_episodes)
        btnNextEpisode = findViewById(R.id.btn_next_episode)
        btnAudio = findViewById(R.id.btn_audio)
        btnSubs = findViewById(R.id.btn_subs)
        btnSpeed = findViewById(R.id.btn_speed)
        btnAspect = findViewById(R.id.btn_aspect)
        btnChannels = findViewById(R.id.btn_channels)
        tvNumberEntry = findViewById(R.id.tv_number_entry)
        btnSkipIntro = findViewById(R.id.btn_skip_intro)
        nextCard = findViewById(R.id.next_card)
        tvNextTitle = findViewById(R.id.tv_next_title)
        btnNextNow = findViewById(R.id.btn_next_now)
        btnNextCancel = findViewById(R.id.btn_next_cancel)
        episodePanel = findViewById(R.id.episode_panel)
        tvPanelTitle = findViewById(R.id.tv_panel_title)
        seasonRow = findViewById(R.id.season_row)
        episodeList = findViewById(R.id.episode_list)
        ctlButtons = listOf(
            btnRew, btnPlayPause, btnFwd, btnEpisodes, btnNextEpisode, btnAudio, btnSubs, btnSpeed, btnAspect, btnChannels
        )

        setupSubtitleView()
        setupControlClicks()
        initPlayer()
        applyIntentAndPlay(intent)
    }

    private fun setupSubtitleView() {
        playerView.subtitleView?.apply {
            setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            setApplyEmbeddedStyles(false)
            setApplyEmbeddedFontSizes(false)
            setBottomPaddingFraction(0.09f)
            setStyle(
                CaptionStyleCompat(
                    Color.WHITE, 0x99000000.toInt(), Color.TRANSPARENT,
                    CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, Typeface.DEFAULT_BOLD
                )
            )
        }
    }

    private fun setupControlClicks() {
        btnRew.setOnClickListener { stepSeekBy(-1) }
        btnFwd.setOnClickListener { stepSeekBy(+1) }
        btnPlayPause.setOnClickListener { togglePlayPause() }
        btnEpisodes.setOnClickListener { showEpisodePanel() }
        btnNextEpisode.setOnClickListener { playAdjacent(+1) }
        btnAudio.setOnClickListener { showTrackDialog(C.TRACK_TYPE_AUDIO) }
        btnSubs.setOnClickListener { showTrackDialog(C.TRACK_TYPE_TEXT) }
        btnSpeed.setOnClickListener { cycleSpeed() }
        btnAspect.setOnClickListener { cycleAspect() }
        btnChannels.setOnClickListener { showChannelList() }
        btnSkipIntro.setOnClickListener { skipIntro() }
        btnNextNow.setOnClickListener { playNextNow() }
        btnNextCancel.setOnClickListener { cancelCountdown() }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            applyIntentAndPlay(intent)
        }
    }

    override fun onStart() {
        super.onStart()
        onScreen = true
        isVisible = true
        PlayerBus.setForeground(true)
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.post(tickRunnable)
    }

    override fun onStop() {
        onScreen = false
        isVisible = false
        PlayerBus.setForeground(false)
        mainHandler.removeCallbacks(tickRunnable)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        enableFullscreen()
        if (!userPaused) player?.playWhenReady = true
        mainHandler.removeCallbacks(saveRunnable)
        if (mode != MODE_LIVE) mainHandler.postDelayed(saveRunnable, SAVE_INTERVAL_MS)
    }

    override fun onPause() {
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
        mainHandler.removeCallbacksAndMessages(null)
        PlayerBus.detach(this)
        isVisible = false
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

    // ------------------------------------------------------------------ player setup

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
                            if (!nextRequested) playAdjacent(+1, finishIfNone = true)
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

            override fun onTracksChanged(tracks: Tracks) {
                applyTrackDefaults(tracks)
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val qLabel = when {
                        videoSize.height >= 2000 -> "4K"
                        videoSize.height >= 1000 -> "1080p"
                        videoSize.height >= 700 -> "720p"
                        else -> "${videoSize.height}p"
                    }
                    tvBadge.text = if (mode == MODE_LIVE) "${getString(R.string.badge_live)} • $qLabel" else qLabel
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
        closeOverlay()
        leaveControls()
        retriedStream = false
        currentUrl = url
        watchKey = intent.getStringExtra(EXTRA_WATCH_KEY)?.trim().orEmpty()
        pendingResumeMs = intent.getLongExtra(EXTRA_RESUME_MS, 0L)
        currentTitle = intent.getStringExtra(EXTRA_TITLE)?.trim().orEmpty().ifEmpty { getString(R.string.player_default_title) }
        currentExt = intent.getStringExtra(EXTRA_EXT)?.trim().orEmpty()
        mode = intent.getStringExtra(EXTRA_MODE)?.trim().orEmpty().ifEmpty { MODE_LIVE }
        currentChannelId = intent.getStringExtra(EXTRA_CHANNEL_ID)?.trim().orEmpty()
        currentSeriesId = intent.getStringExtra(EXTRA_SERIES_ID)?.trim().orEmpty()
        currentEpisodeId = if (watchKey.startsWith("e:")) watchKey.removePrefix("e:") else ""
        seriesName = if (mode == MODE_SERIES) WatchStore.get(this, watchKey)?.seriesName.orEmpty() else ""
        val initialSubtitle = intent.getStringExtra(EXTRA_SUBTITLE)?.trim().orEmpty()

        // per-media state
        userPaused = false
        tracksApplied = false
        introUsed = false
        countdownCancelled = false
        nextRequested = false
        hideCountdown()
        seekTargetMs = -1L
        mainHandler.removeCallbacks(seekCommitRunnable)
        tvSeekPreview.visibility = View.GONE
        digitBuffer.clear()
        tvNumberEntry.visibility = View.GONE
        btnSkipIntro.visibility = View.GONE
        player?.setPlaybackSpeed(1f)
        speedIdx = 1
        updateSpeedLabel()

        bindMetadataAndControls(initialSubtitle)
        playStream(url, currentExt)
        if (mode == MODE_LIVE && currentChannelId.isNotEmpty()) {
            loadLiveEpgForChannel(currentChannelId)
        }
        if (mode == MODE_SERIES && currentSeriesId.isNotEmpty()) {
            uiScope.launch { ensureEpisodes() }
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
        val vod = mode != MODE_LIVE
        val series = mode == MODE_SERIES && currentSeriesId.isNotEmpty()
        seekRow.visibility = if (vod) View.VISIBLE else View.GONE
        btnRew.visibility = if (vod) View.VISIBLE else View.GONE
        btnPlayPause.visibility = if (vod) View.VISIBLE else View.GONE
        btnFwd.visibility = if (vod) View.VISIBLE else View.GONE
        btnSpeed.visibility = if (vod) View.VISIBLE else View.GONE
        btnEpisodes.visibility = if (series) View.VISIBLE else View.GONE
        btnNextEpisode.visibility = if (series) View.VISIBLE else View.GONE
        btnChannels.visibility = if (!vod) View.VISIBLE else View.GONE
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

    // ------------------------------------------------------------------ OSD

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
        updateControlsVisibility()
        if (autoHide) {
            scheduleAutoHide()
        }
    }

    private fun updateControlsVisibility() {
        controlsScroll.visibility = if ((mode != MODE_LIVE && osdVisible) || controlsActive) View.VISIBLE else View.GONE
    }

    private fun scheduleAutoHide() {
        mainHandler.removeCallbacks(hideOsdRunnable)
        if (overlayPanel != null || seekTargetMs >= 0L) return
        val exo = player
        if (exo != null && !exo.isPlaying && mode != MODE_LIVE && !controlsActive) return
        mainHandler.postDelayed(hideOsdRunnable, if (controlsActive) AUTO_HIDE_CONTROLS_MS else AUTO_HIDE_MS)
    }

    private fun setOsdVisible(visible: Boolean) {
        if (!visible) {
            leaveControls()
            osdVisible = false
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
        btnPlayPause.text = getString(if (exo.playWhenReady) R.string.ctl_pause else R.string.ctl_play)
    }

    private fun updateClockAndProgress() {
        tvClock.text = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        if (mode == MODE_LIVE) return
        val exo = player ?: return
        val dur = exo.duration.let { if (it == C.TIME_UNSET) 0L else it.coerceAtLeast(0L) }
        val pos = if (seekTargetMs >= 0L) seekTargetMs else exo.currentPosition.coerceAtLeast(0L)
        tvPosTime.text = SeekLogic.formatTime(pos)
        tvDurTime.text = if (dur > 0L) SeekLogic.formatTime(dur) else "--:--"
        vodProgress.progress = if (dur > 0L) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
        vodProgress.secondaryProgress = if (dur > 0L) ((exo.bufferedPosition * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
    }

    private fun toast(resId: Int, vararg a: Any) {
        Toast.makeText(this, getString(resId, *a), Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------------ 1 s ticker

    private fun onTick() {
        val exo = player ?: return
        val dur = exo.duration.let { if (it == C.TIME_UNSET) 0L else it.coerceAtLeast(0L) }
        val pos = exo.currentPosition.coerceAtLeast(0L)
        PlayerBus.publish(
            ConversationState.PlayerContext(currentTitle, mode, pos, dur, !exo.playWhenReady)
        )
        if (osdVisible) updateClockAndProgress()
        if (mode == MODE_LIVE) return
        checkSkipIntro(pos)
        checkAutoNext(exo, pos, dur)
    }

    private fun checkSkipIntro(pos: Long) {
        val show = mode == MODE_SERIES && !countdownActive && overlayPanel == null &&
            AutoNextLogic.skipIntroVisible(pos, introUsed)
        val vis = if (show) View.VISIBLE else View.GONE
        if (btnSkipIntro.visibility != vis) btnSkipIntro.visibility = vis
    }

    private fun hasNextEpisode(): Boolean {
        val idx = episodeList_.indexOfFirst { it.id == currentEpisodeId }
        return idx >= 0 && idx < episodeList_.size - 1
    }

    private fun checkAutoNext(exo: ExoPlayer, pos: Long, dur: Long) {
        if (mode != MODE_SERIES || currentSeriesId.isEmpty() || nextRequested) return
        val inWindow = AutoNextLogic.inWindow(pos, dur)
        if (!inWindow) {
            if (countdownActive) hideCountdown()
            if (dur - pos > AutoNextLogic.WINDOW_MS) countdownCancelled = false
            return
        }
        if (countdownCancelled || !hasNextEpisode()) return
        if (!countdownActive) {
            countdownActive = true
            countdownLeft = AutoNextLogic.COUNTDOWN_S
            btnSkipIntro.visibility = View.GONE
            nextCard.visibility = View.VISIBLE
        } else if (exo.isPlaying) {
            countdownLeft--
        }
        tvNextTitle.text = getString(R.string.next_countdown, countdownLeft.coerceAtLeast(0))
        if (countdownLeft <= 0) playNextNow()
    }

    private fun hideCountdown() {
        countdownActive = false
        nextCard.visibility = View.GONE
    }

    private fun cancelCountdown() {
        countdownCancelled = true
        hideCountdown()
    }

    private fun playNextNow() {
        hideCountdown()
        playAdjacent(+1)
    }

    private fun skipIntro() {
        introUsed = true
        btnSkipIntro.visibility = View.GONE
        seekToMs((player?.currentPosition ?: 0L) + AutoNextLogic.INTRO_SKIP_MS)
    }

    // ------------------------------------------------------------------ key handling

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val k = event.keyCode
        // A long press of OK in the live channel list toggles the favourite instead of tuning.
        val panel = overlayPanel
        if (panel != null && panel === channelPanel && (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 1) {
                favLongPressFired = true
                toggleFavouriteSelected()
                return true
            }
            if (event.action == KeyEvent.ACTION_UP && favLongPressFired) {
                favLongPressFired = false
                channelListView?.isPressed = false
                return true
            }
        }
        if (panel != null && (k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_ESCAPE)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) closeOverlay()
            return true
        }
        if (controlsActive) {
            if (k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_ESCAPE || k == KeyEvent.KEYCODE_DPAD_UP) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) leaveControls()
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN) scheduleAutoHide()
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent?): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) &&
            mode == MODE_LIVE && overlayPanel == null
        ) {
            longPressHandled = true
            showChannelList()
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (overlayPanel != null || controlsActive) return super.onKeyUp(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (mode == MODE_LIVE) {
                    val handled = longPressHandled
                    longPressHandled = false
                    if (!handled && event?.isCanceled != true) {
                        if (!osdVisible) showOsd(autoHide = true) else setOsdVisible(false)
                    }
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (mode != MODE_LIVE) {
                    seekHoldStartMs = 0L
                    scheduleSeekCommit(250L)
                }
                return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val repeat = event?.repeatCount ?: 0

        // Open panels / the control row own the D-pad (views already had their chance in dispatchKeyEvent).
        if (overlayPanel != null || controlsActive) {
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> true
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { togglePlayPause(); true }
                else -> super.onKeyDown(keyCode, event)
            }
        }

        // Next-episode countdown: OK = play now, Back = cancel
        if (countdownActive) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { if (repeat == 0) playNextNow(); return true }
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> { cancelCountdown(); return true }
            }
        }

        if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            if (repeat == 0) onDigitKey(keyCode - KeyEvent.KEYCODE_0)
            return true
        }

        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (mode == MODE_LIVE) {
                    // short press handled on key-up, long press opens the channel list
                    event?.startTracking()
                } else if (repeat == 0) {
                    togglePlayPause() // first press pauses / resumes AND shows the OSD
                }
                true
            }

            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                togglePlayPause()
                true
            }

            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                userPaused = false
                player?.play()
                showOsd(autoHide = true)
                true
            }

            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                userPaused = true
                player?.pause()
                showOsd(autoHide = false)
                true
            }

            KeyEvent.KEYCODE_DPAD_UP -> {
                if (mode == MODE_LIVE) {
                    zapLiveChannel(+1)
                } else if (btnSkipIntro.visibility == View.VISIBLE) {
                    skipIntro()
                } else {
                    showOsd(autoHide = true)
                }
                true
            }

            KeyEvent.KEYCODE_CHANNEL_UP -> {
                if (mode == MODE_LIVE) zapLiveChannel(+1) else if (mode == MODE_SERIES) playAdjacent(+1)
                true
            }

            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (mode == MODE_LIVE) {
                    zapLiveChannel(-1)
                } else if (osdVisible) {
                    enterControls()
                } else {
                    showOsd(autoHide = true)
                }
                true
            }

            KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                if (mode == MODE_LIVE) zapLiveChannel(-1) else if (mode == MODE_SERIES) playAdjacent(-1)
                true
            }

            KeyEvent.KEYCODE_LAST_CHANNEL -> {
                if (mode == MODE_LIVE) toggleLastChannel()
                true
            }

            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (mode != MODE_LIVE) holdSeek(-1, event) else showOsd(autoHide = true)
                true
            }

            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (mode != MODE_LIVE) holdSeek(+1, event) else showOsd(autoHide = true)
                true
            }

            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (mode == MODE_SERIES && currentSeriesId.isNotEmpty()) {
                    playAdjacent(+1)
                    true
                } else false
            }

            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (mode == MODE_SERIES && currentSeriesId.isNotEmpty()) {
                    playAdjacent(-1)
                    true
                } else false
            }

            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                if (osdVisible) enterControls() else showOsd(autoHide = true)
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
        if (exo.playWhenReady) {
            exo.pause()
            userPaused = true
            showOsd(autoHide = mode == MODE_LIVE)
        } else {
            userPaused = false
            exo.play()
            showOsd(autoHide = true)
        }
        updatePlayStateLabel()
    }

    // ------------------------------------------------------------------ control row

    private fun enterControls() {
        if (!osdVisible) showOsd(autoHide = false)
        val visible = ctlButtons.filter { it.visibility == View.VISIBLE }
        if (visible.isEmpty()) return
        controlsActive = true
        updateControlsVisibility()
        for (b in ctlButtons) b.isFocusable = true
        val target = lastCtlFocus?.takeIf { it.visibility == View.VISIBLE }
            ?: (if (btnPlayPause.visibility == View.VISIBLE) btnPlayPause else visible.first())
        target.requestFocus()
        scheduleAutoHide()
    }

    private fun leaveControls() {
        if (!controlsActive) return
        controlsActive = false
        lastCtlFocus = currentFocus
        for (b in ctlButtons) b.isFocusable = false
        currentFocus?.clearFocus()
        updateControlsVisibility()
        scheduleAutoHide()
    }

    // ------------------------------------------------------------------ seeking

    /** Key-driven seek: first press = 10 s, holding accelerates (10 s -> 30 s -> 60 s -> 5 min). */
    private fun holdSeek(dir: Int, ev: KeyEvent?) {
        val exo = player ?: return
        val now = SystemClock.uptimeMillis()
        val repeat = ev?.repeatCount ?: 0
        if (repeat == 0) {
            seekHoldStartMs = now
            lastSeekStepMs = 0L
        }
        if (!SeekLogic.shouldStep(repeat, now, lastSeekStepMs)) return
        lastSeekStepMs = now
        val dur = exo.duration.let { if (it == C.TIME_UNSET) 0L else it.coerceAtLeast(0L) }
        if (seekTargetMs < 0L) seekTargetMs = exo.currentPosition.coerceAtLeast(0L)
        val base = exo.currentPosition.coerceAtLeast(0L)
        seekTargetMs = SeekLogic.move(seekTargetMs, dir, if (repeat == 0) 0L else now - seekHoldStartMs, dur)
        showSeekPreview(seekTargetMs - base)
        scheduleSeekCommit(650L)
    }

    private fun stepSeekBy(dir: Int) {
        val exo = player ?: return
        val dur = exo.duration.let { if (it == C.TIME_UNSET) 0L else it.coerceAtLeast(0L) }
        if (seekTargetMs < 0L) seekTargetMs = exo.currentPosition.coerceAtLeast(0L)
        seekTargetMs = SeekLogic.move(seekTargetMs, dir, 0L, dur)
        showSeekPreview(seekTargetMs - exo.currentPosition)
        scheduleSeekCommit(500L)
    }

    private fun showSeekPreview(deltaMs: Long) {
        showOsd(autoHide = false)
        tvSeekPreview.text = SeekLogic.formatTime(seekTargetMs) + "  (" + SeekLogic.deltaLabel(deltaMs) + ")"
        tvSeekPreview.visibility = View.VISIBLE
        updateClockAndProgress()
    }

    private fun scheduleSeekCommit(delayMs: Long) {
        if (seekTargetMs < 0L) return
        mainHandler.removeCallbacks(seekCommitRunnable)
        mainHandler.postDelayed(seekCommitRunnable, delayMs)
    }

    private fun commitSeek() {
        val target = seekTargetMs
        seekTargetMs = -1L
        tvSeekPreview.visibility = View.GONE
        if (target >= 0L) seekToMs(target)
        showOsd(autoHide = true)
    }

    private fun seekToMs(ms: Long) {
        val exo = player ?: return
        val dur = exo.duration.let { if (it == C.TIME_UNSET) 0L else it.coerceAtLeast(0L) }
        val t = if (dur > 0L) ms.coerceIn(0L, (dur - 1_000L).coerceAtLeast(0L)) else ms.coerceAtLeast(0L)
        exo.seekTo(t)
        if (dur - t > AutoNextLogic.WINDOW_MS) {
            countdownCancelled = false
            hideCountdown()
        }
        updateClockAndProgress()
    }

    // ------------------------------------------------------------------ number keys

    private fun onDigitKey(digit: Int) {
        if (mode == MODE_LIVE) {
            mainHandler.removeCallbacks(digitCommitRunnable)
            val ev = digitBuffer.push(digit, SystemClock.uptimeMillis())
            onDigitEvent(ev)
            if (ev is DigitBuffer.Event.Pending) {
                mainHandler.postDelayed(digitCommitRunnable, DIGIT_TIMEOUT_MS)
            }
        } else {
            val exo = player ?: return
            val dur = exo.duration.let { if (it == C.TIME_UNSET) 0L else it.coerceAtLeast(0L) }
            if (dur <= 0L) return
            val t = SeekLogic.percentTarget(digit, dur)
            seekToMs(t)
            showOsd(autoHide = true)
            tvSeekPreview.text = "${digit * 10}%  " + SeekLogic.formatTime(t)
            tvSeekPreview.visibility = View.VISIBLE
            mainHandler.removeCallbacks(hidePreviewRunnable)
            mainHandler.postDelayed(hidePreviewRunnable, 1200L)
        }
    }

    private val hidePreviewRunnable = Runnable { if (seekTargetMs < 0L) tvSeekPreview.visibility = View.GONE }

    private fun onDigitEvent(ev: DigitBuffer.Event?) {
        when (ev) {
            null -> tvNumberEntry.visibility = View.GONE
            is DigitBuffer.Event.Pending -> {
                tvNumberEntry.text = ev.text
                tvNumberEntry.visibility = View.VISIBLE
            }
            is DigitBuffer.Event.Commit -> {
                tvNumberEntry.text = ev.number.toString()
                tvNumberEntry.visibility = View.VISIBLE
                mainHandler.removeCallbacks(digitCommitRunnable)
                mainHandler.postDelayed({ tvNumberEntry.visibility = View.GONE }, 900L)
                zapToPosition(ev.number)
            }
            DigitBuffer.Event.LastChannel -> {
                tvNumberEntry.visibility = View.GONE
                toggleLastChannel()
            }
        }
    }

    // ------------------------------------------------------------------ live TV

    /** Channels UP/DOWN cycles favourites (when in favourites mode) or the current category only. */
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

    /** Number key zapping: position N (1-based) in the current zap list. */
    private fun zapToPosition(n: Int) {
        uiScope.launch {
            val snap = WizziCatalog.getSnapshot(this@TvPlayerActivity)
            val list = zapCandidates(snap)
            val ch = list.getOrNull(n - 1)
            if (ch == null) {
                toast(R.string.no_channel_n, n)
                return@launch
            }
            if (ch.id != currentChannelId) tuneChannel(ch)
        }
    }

    private fun toggleLastChannel() {
        val prev = previousChannelId
        if (prev.isEmpty()) {
            toast(R.string.no_last_channel)
            return
        }
        uiScope.launch {
            val snap = WizziCatalog.getSnapshot(this@TvPlayerActivity)
            snap.liveChannels.firstOrNull { it.id == prev }?.let { tuneChannel(it) }
        }
    }

    private suspend fun tuneChannel(nextCh: WizziCatalog.LiveChannel) {
        val creds = ConfigStore.getIptvCredentials(this) ?: return
        val u = withContext(Dispatchers.IO) { URLEncoder.encode(creds.username, "UTF-8") }
        val p = withContext(Dispatchers.IO) { URLEncoder.encode(creds.password, "UTF-8") }
        val newUrl = "${creds.server.trimEnd('/')}/live/$u/$p/${nextCh.id}.ts"

        retriedStream = false
        if (currentChannelId.isNotEmpty() && currentChannelId != nextCh.id) previousChannelId = currentChannelId
        currentChannelId = nextCh.id
        currentTitle = nextCh.name
        currentUrl = newUrl
        currentExt = "ts"
        tracksApplied = false
        ConversationState.setNowPlaying(nextCh.name, MODE_LIVE, nextCh.id, channel = nextCh.name)
        bindMetadataAndControls(nextCh.categoryName)
        playStream(newUrl, "ts")
        loadLiveEpgForChannel(nextCh.id)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // Live channel panel (built in code)
    private var channelPanel: View? = null
    private var channelListView: ListView? = null
    private var channelAdapter: ChannelAdapter? = null
    private var channelEpg: Map<String, Pair<EpgManager.Programme?, EpgManager.Programme?>> = emptyMap()
    private var channelCategoryList: List<WizziCatalog.LiveChannel> = emptyList()
    private var channelAllList: List<WizziCatalog.LiveChannel> = emptyList()

    private inner class ChannelAdapter(var items: List<WizziCatalog.LiveChannel>) : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView ?: LayoutInflater.from(this@TvPlayerActivity).inflate(R.layout.item_picker_row, parent, false).also {
                it.isFocusable = false
                it.isClickable = false
                it.background = null
            }
            val ch = items[position]
            val fav = FavoritesStore.isFavorite(this@TvPlayerActivity, ch.id)
            val num = (position + 1).toString().padStart(2, ' ')
            row.findViewById<TextView>(R.id.row_title).text = "$num  " + (if (fav) "★ " else "") + ch.name
            val sub = row.findViewById<TextView>(R.id.row_sub)
            val (now, next) = channelEpg[ch.id] ?: (null to null)
            val line = when {
                now != null && next != null -> getString(R.string.chan_now_next, now.title, next.title)
                now != null -> getString(R.string.chan_now_only, now.title)
                next != null -> getString(R.string.chan_next_only, next.title)
                else -> ch.categoryName
            }
            sub.text = line
            sub.visibility = if (line.isEmpty()) View.GONE else View.VISIBLE
            PosterCache.load(ch.icon, row.findViewById<ImageView>(R.id.row_poster))
            return row
        }
    }

    /** Long-press OK (or the Channels button): channel list with now/next EPG and a favourites filter. */
    private fun showChannelList() {
        if (overlayPanel != null) return
        uiScope.launch {
            val snap = WizziCatalog.getSnapshot(this@TvPlayerActivity)
            val cur = snap.liveChannels.firstOrNull { it.id == currentChannelId }
            channelAllList = snap.liveChannels
            channelCategoryList = if (cur != null && cur.categoryId.isNotEmpty()) {
                snap.liveChannels.filter { it.categoryId == cur.categoryId }
            } else snap.liveChannels
            if (channelCategoryList.isEmpty()) return@launch
            channelEpg = try {
                EpgManager.nowNextFor(this@TvPlayerActivity, channelCategoryList + favouriteChannels())
            } catch (_: Exception) {
                emptyMap()
            }
            leaveControls()
            val adapter = ChannelAdapter(channelCategoryList)
            channelAdapter = adapter
            channelPanelFavOnly = false

            val panel = LinearLayout(this@TvPlayerActivity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(0xF010141D.toInt())
                setPadding(dp(10), dp(10), dp(10), dp(10))
            }
            val filterBtn = Button(this@TvPlayerActivity, null, 0, R.style.PlayerCtlBtn).apply {
                isFocusable = true
                text = getString(R.string.chan_filter_all)
            }
            val hint = TextView(this@TvPlayerActivity).apply {
                text = getString(R.string.chan_list_hint)
                setTextColor(0xFF94A3B8.toInt())
                textSize = 12f
                setPadding(dp(4), dp(6), dp(4), dp(6))
            }
            val lv = ListView(this@TvPlayerActivity).apply {
                divider = null
                isFocusable = true
                selector = getDrawable(R.drawable.row_bg)
                this.adapter = adapter
                setOnItemClickListener { _, _, pos, _ ->
                    val ch = adapter.items.getOrNull(pos) ?: return@setOnItemClickListener
                    closeOverlay()
                    uiScope.launch { tuneChannel(ch) }
                }
            }
            filterBtn.setOnClickListener {
                channelPanelFavOnly = !channelPanelFavOnly
                filterBtn.text = getString(if (channelPanelFavOnly) R.string.chan_filter_fav else R.string.chan_filter_all)
                adapter.items = if (channelPanelFavOnly) favouriteChannels() else channelCategoryList
                adapter.notifyDataSetChanged()
                if (channelPanelFavOnly && adapter.items.isEmpty()) toast(R.string.fav_empty)
            }
            panel.addView(filterBtn)
            panel.addView(hint)
            panel.addView(lv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            channelPanel = panel
            channelListView = lv
            overlayPanel = panel
            mainHandler.removeCallbacks(hideOsdRunnable)
            addContentView(panel, FrameLayout.LayoutParams(dp(460), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.START))
            val idx = channelCategoryList.indexOfFirst { it.id == currentChannelId }.coerceAtLeast(0)
            lv.setSelection(idx)
            lv.requestFocus()
        }
    }

    private fun favouriteChannels(): List<WizziCatalog.LiveChannel> {
        val ids = FavoritesStore.ids(this)
        return ids.mapNotNull { id -> channelAllList.firstOrNull { it.id == id } }
    }

    private fun toggleFavouriteSelected() {
        val lv = channelListView ?: return
        val ad = channelAdapter ?: return
        val ch = ad.items.getOrNull(lv.selectedItemPosition) ?: return
        if (FavoritesStore.isFavorite(this, ch.id)) {
            FavoritesStore.remove(this, ch.id)
            toast(R.string.fav_removed, ch.name)
        } else {
            FavoritesStore.add(this, ch.id)
            toast(R.string.fav_added, ch.name)
        }
        if (channelPanelFavOnly) ad.items = favouriteChannels()
        ad.notifyDataSetChanged()
    }

    private fun closeOverlay() {
        val panel = overlayPanel ?: return
        overlayPanel = null
        if (panel === channelPanel) {
            (panel.parent as? ViewGroup)?.removeView(panel)
            channelPanel = null
            channelListView = null
            channelAdapter = null
        } else {
            panel.visibility = View.GONE
        }
        currentFocus?.clearFocus()
        scheduleAutoHide()
    }

    // ------------------------------------------------------------------ series: episodes

    private suspend fun ensureEpisodes(): List<XtreamClient.EpisodeItem> {
        if (currentSeriesId.isEmpty()) return emptyList()
        if (episodesFor == currentSeriesId && episodeList_.isNotEmpty()) return episodeList_
        val wanted = currentSeriesId
        val eps = XtreamClient.fetchEpisodes(this, wanted)
        if (wanted == currentSeriesId) {
            episodeList_ = eps
            episodesFor = wanted
        }
        return eps
    }

    private suspend fun seriesEntry(): WizziCatalog.SeriesEntry {
        val snap = WizziCatalog.getSnapshot(this)
        return snap.series.firstOrNull { it.id == currentSeriesId }
            ?: WizziCatalog.SeriesEntry(currentSeriesId, seriesName.ifEmpty { currentTitle }, "", "", "", "", "")
    }

    /** Plays the next (+1) or previous (-1) episode of the series in the current order. */
    private fun playAdjacent(delta: Int, finishIfNone: Boolean = false) {
        if (mode != MODE_SERIES || currentSeriesId.isEmpty()) return
        if (delta > 0) nextRequested = true
        uiScope.launch {
            val eps = ensureEpisodes()
            val idx = eps.indexOfFirst { it.id == currentEpisodeId }
            val target = if (idx >= 0) eps.getOrNull(idx + delta) else null
            if (target == null) {
                nextRequested = false
                if (finishIfNone) finish() else toast(if (delta > 0) R.string.no_next_episode else R.string.no_prev_episode)
                return@launch
            }
            toast(R.string.loading_next_episode)
            val res = XtreamClient.playEpisode(this@TvPlayerActivity, seriesEntry(), target.id, if (delta > 0) 0L else null)
            if (!res.success) {
                nextRequested = false
                Toast.makeText(this@TvPlayerActivity, res.speakError ?: res.statusLabel, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private inner class EpisodeAdapter(var items: List<XtreamClient.EpisodeItem>) : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView ?: LayoutInflater.from(this@TvPlayerActivity).inflate(R.layout.item_episode_row, parent, false)
            val ep = items[position]
            val w = WatchStore.get(this@TvPlayerActivity, WatchStore.episodeKey(ep.id))
            row.findViewById<TextView>(R.id.ep_tag).text =
                "S${ep.season}E${ep.episodeNum.toString().padStart(2, '0')}"
            val title = row.findViewById<TextView>(R.id.ep_title)
            title.text = ep.title.ifBlank { getString(R.string.episode_n, ep.episodeNum) }
            title.setTypeface(null, if (ep.id == currentEpisodeId) Typeface.BOLD else Typeface.NORMAL)
            val bar = row.findViewById<ProgressBar>(R.id.ep_progress)
            val frac = when {
                w == null -> 0
                w.finished -> 1000
                w.durationMs > 0 -> ((w.positionMs * 1000L) / w.durationMs).toInt().coerceIn(0, 1000)
                else -> 0
            }
            bar.progress = frac
            bar.visibility = if (frac > 0) View.VISIBLE else View.INVISIBLE
            row.findViewById<TextView>(R.id.ep_done).visibility = if (w?.finished == true) View.VISIBLE else View.INVISIBLE
            return row
        }
    }

    private fun showEpisodePanel() {
        if (mode != MODE_SERIES || overlayPanel != null) return
        uiScope.launch {
            val eps = ensureEpisodes()
            if (eps.isEmpty()) {
                toast(R.string.no_episodes_status)
                return@launch
            }
            leaveControls()
            val seasons = eps.map { it.season }.distinct().sorted()
            val current = eps.firstOrNull { it.id == currentEpisodeId }
            val adapter = EpisodeAdapter(emptyList())
            episodeList.adapter = adapter
            tvPanelTitle.text = seriesName.ifEmpty { TextNorm.stripYear(currentTitle) }

            fun showSeason(season: Int, selectCurrent: Boolean) {
                adapter.items = eps.filter { it.season == season }
                adapter.notifyDataSetChanged()
                if (selectCurrent) {
                    val i = adapter.items.indexOfFirst { it.id == currentEpisodeId }
                    if (i >= 0) episodeList.setSelection(i)
                }
            }

            seasonRow.removeAllViews()
            for (s in seasons) {
                val chip = Button(this@TvPlayerActivity, null, 0, R.style.PlayerCtlBtn).apply {
                    isFocusable = true
                    text = getString(R.string.season_chip, s)
                    setOnClickListener { showSeason(s, false) }
                    setOnFocusChangeListener { _, has -> if (has) showSeason(s, false) }
                }
                seasonRow.addView(chip)
            }
            episodeList.setOnItemClickListener { _, _, pos, _ ->
                val ep = adapter.items.getOrNull(pos) ?: return@setOnItemClickListener
                closeOverlay()
                if (ep.id == currentEpisodeId) return@setOnItemClickListener
                uiScope.launch {
                    val res = XtreamClient.playEpisode(this@TvPlayerActivity, seriesEntry(), ep.id)
                    if (!res.success) Toast.makeText(this@TvPlayerActivity, res.speakError ?: res.statusLabel, Toast.LENGTH_SHORT).show()
                }
            }
            showSeason(current?.season ?: seasons.first(), true)
            episodePanel.visibility = View.VISIBLE
            overlayPanel = episodePanel
            mainHandler.removeCallbacks(hideOsdRunnable)
            btnSkipIntro.visibility = View.GONE
            episodeList.requestFocus()
        }
    }

    // ------------------------------------------------------------------ audio / subtitles

    private class TrackRef(val group: Tracks.Group, val index: Int, val label: String, val selected: Boolean, val lang: String)

    private fun describeTrack(f: Format, type: Int, n: Int): String {
        val lang = LangCode.norm(f.language)
        val locale = resources.configuration.locales[0]
        val name = f.label?.takeIf { it.isNotBlank() }
            ?: lang.takeIf { it.isNotEmpty() }?.let { l ->
                Locale(l).getDisplayLanguage(locale).replaceFirstChar { it.uppercase(locale) }
            }
            ?: getString(R.string.track_n, n)
        val extra = ArrayList<String>()
        if (type == C.TRACK_TYPE_AUDIO && f.channelCount > 0) {
            extra.add(
                when (f.channelCount) {
                    1 -> "1.0"; 2 -> "2.0"; 6 -> "5.1"; 8 -> "7.1"; else -> f.channelCount.toString() + "ch"
                }
            )
        }
        if ((f.selectionFlags and C.SELECTION_FLAG_FORCED) != 0) extra.add(getString(R.string.track_forced))
        return if (extra.isEmpty()) name else name + "  (" + extra.joinToString(", ") + ")"
    }

    private fun collectTracks(type: Int): List<TrackRef> {
        val exo = player ?: return emptyList()
        val out = ArrayList<TrackRef>()
        for (g in exo.currentTracks.groups) {
            if (g.type != type) continue
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                val f = g.getTrackFormat(i)
                out.add(TrackRef(g, i, describeTrack(f, type, out.size + 1), g.isTrackSelected(i), f.language.orEmpty()))
            }
        }
        return out
    }

    private fun textDisabled(): Boolean =
        player?.trackSelectionParameters?.disabledTrackTypes?.contains(C.TRACK_TYPE_TEXT) == true

    private fun selectTrack(ref: TrackRef) {
        val exo = player ?: return
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(ref.group.type, false)
            .setOverrideForType(TrackSelectionOverride(ref.group.mediaTrackGroup, ref.index))
            .build()
    }

    private fun disableText(disabled: Boolean) {
        val exo = player ?: return
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, disabled)
            .build()
    }

    private fun prefKey(): String? = if (mode == MODE_SERIES && currentSeriesId.isNotEmpty()) currentSeriesId else null

    private fun remember(audio: Boolean, lang: String) {
        val key = prefKey() ?: return
        if (audio) PlayerPrefs.setAudio(this, key, lang) else PlayerPrefs.setSub(this, key, lang)
    }

    private fun showTrackDialog(type: Int) {
        val isText = type == C.TRACK_TYPE_TEXT
        val tracks = collectTracks(type)
        if (tracks.isEmpty()) {
            toast(if (isText) R.string.no_sub_tracks else R.string.no_audio_tracks)
            return
        }
        val labels = ArrayList<String>()
        if (isText) labels.add(getString(R.string.subs_off))
        tracks.forEach { labels.add(it.label) }
        var checked = if (isText) {
            if (textDisabled()) 0 else (tracks.indexOfFirst { it.selected } + 1)
        } else tracks.indexOfFirst { it.selected }.coerceAtLeast(0)
        if (checked < 0) checked = 0
        mainHandler.removeCallbacks(hideOsdRunnable)
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(if (isText) R.string.dlg_subtitles else R.string.dlg_audio)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dlg, which ->
                if (isText && which == 0) {
                    disableText(true)
                    remember(false, "off")
                } else {
                    val ref = tracks[if (isText) which - 1 else which]
                    selectTrack(ref)
                    remember(!isText, LangCode.norm(ref.lang).ifEmpty { "und" })
                }
                dlg.dismiss()
            }
            .setOnDismissListener { scheduleAutoHide() }
            .show()
    }

    /** Once per media item: restore the remembered language, else default to Arabic subtitles when present. */
    private fun applyTrackDefaults(tracks: Tracks) {
        if (tracksApplied || tracks.groups.isEmpty() || mode == MODE_LIVE) return
        if (tracks.groups.none { it.type == C.TRACK_TYPE_AUDIO || it.type == C.TRACK_TYPE_TEXT }) return
        tracksApplied = true
        val key = prefKey()
        val savedAudio = key?.let { PlayerPrefs.audio(this, it) }
        val savedSub = key?.let { PlayerPrefs.sub(this, it) }
        if (!savedAudio.isNullOrEmpty() && savedAudio != "und") {
            collectTracks(C.TRACK_TYPE_AUDIO).firstOrNull { LangCode.matches(it.lang, savedAudio) && !it.selected }
                ?.let { selectTrack(it) }
        }
        when {
            savedSub == "off" -> disableText(true)
            !savedSub.isNullOrEmpty() && savedSub != "und" ->
                collectTracks(C.TRACK_TYPE_TEXT).firstOrNull { LangCode.matches(it.lang, savedSub) }?.let { selectTrack(it) }
            else ->
                collectTracks(C.TRACK_TYPE_TEXT).firstOrNull { LangCode.matches(it.lang, "ar") }?.let { selectTrack(it) }
        }
    }

    private fun setLangTrack(type: Int, lang: String): PlayerBus.Result {
        val isText = type == C.TRACK_TYPE_TEXT
        if (isText && lang == "off") {
            disableText(true)
            remember(false, "off")
            return PlayerBus.Result(true, Lang.str(this, R.string.pc_subs_off))
        }
        val ref = collectTracks(type).firstOrNull { LangCode.matches(it.lang, lang) }
            ?: return PlayerBus.Result(false, Lang.str(this, if (isText) R.string.pc_no_subs_lang else R.string.pc_no_audio_lang))
        selectTrack(ref)
        remember(!isText, LangCode.norm(ref.lang))
        return PlayerBus.Result(true, Lang.str(this, if (isText) R.string.pc_subs_on else R.string.pc_audio_set, ref.label))
    }

    // ------------------------------------------------------------------ speed / aspect

    private fun cycleSpeed() {
        speedIdx = (speedIdx + 1) % SPEEDS.size
        player?.setPlaybackSpeed(SPEEDS[speedIdx])
        updateSpeedLabel()
    }

    private fun setSpeed(rate: Float) {
        player?.setPlaybackSpeed(rate)
        val i = SPEEDS.indexOfFirst { kotlin.math.abs(it - rate) < 0.01f }
        if (i >= 0) speedIdx = i
        btnSpeed.text = getString(R.string.ctl_speed_fmt_x, rateLabel(rate))
    }

    private fun rateLabel(r: Float): String =
        if (r == r.toInt().toFloat()) r.toInt().toString() else r.toString().trimEnd('0')

    private fun updateSpeedLabel() {
        btnSpeed.text = getString(R.string.ctl_speed_fmt_x, rateLabel(SPEEDS[speedIdx]))
    }

    private fun cycleAspect() {
        aspectIdx = (aspectIdx + 1) % 3
        playerView.resizeMode = when (aspectIdx) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            2 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        btnAspect.text = getString(
            when (aspectIdx) {
                1 -> R.string.ctl_aspect_fill
                2 -> R.string.ctl_aspect_zoom
                else -> R.string.ctl_aspect_fit
            }
        )
    }

    // ------------------------------------------------------------------ voice (PlayerBus)

    /** Runs on the main thread (marshalled by [PlayerBus]). */
    fun handlePlayerCommand(cmd: PlayerCommand): PlayerBus.Result {
        val exo = player ?: return PlayerBus.Result(false, Lang.str(this, R.string.pc_no_player))
        val vod = mode != MODE_LIVE
        return when (cmd) {
            PlayerCommand.Pause -> {
                userPaused = true
                exo.pause()
                showOsd(autoHide = false)
                updatePlayStateLabel()
                PlayerBus.Result(true, Lang.str(this, R.string.pc_paused))
            }
            PlayerCommand.Play -> {
                userPaused = false
                exo.play()
                showOsd(autoHide = true)
                updatePlayStateLabel()
                PlayerBus.Result(true, Lang.str(this, R.string.pc_playing))
            }
            is PlayerCommand.SeekRelative -> {
                if (!vod) return PlayerBus.Result(false, Lang.str(this, R.string.pc_live_seek))
                seekToMs(exo.currentPosition + cmd.seconds * 1000L)
                showOsd(autoHide = true)
                PlayerBus.Result(true, Lang.str(this, R.string.pc_seeked))
            }
            is PlayerCommand.SeekTo -> {
                if (!vod) return PlayerBus.Result(false, Lang.str(this, R.string.pc_live_seek))
                seekToMs(cmd.ms)
                showOsd(autoHide = true)
                PlayerBus.Result(true, Lang.str(this, R.string.pc_seeked))
            }
            PlayerCommand.NextEpisode, PlayerCommand.PrevEpisode -> {
                if (mode != MODE_SERIES || currentSeriesId.isEmpty()) {
                    PlayerBus.Result(false, Lang.str(this, R.string.pc_not_series))
                } else {
                    playAdjacent(if (cmd == PlayerCommand.NextEpisode) +1 else -1)
                    PlayerBus.Result(true, Lang.str(this, R.string.loading_next_episode))
                }
            }
            is PlayerCommand.Subtitles -> setLangTrack(C.TRACK_TYPE_TEXT, cmd.lang)
            is PlayerCommand.Audio -> setLangTrack(C.TRACK_TYPE_AUDIO, cmd.lang)
            is PlayerCommand.Speed -> {
                if (!vod) return PlayerBus.Result(false, Lang.str(this, R.string.pc_live_seek))
                setSpeed(cmd.rate)
                PlayerBus.Result(true, Lang.str(this, R.string.pc_speed, rateLabel(cmd.rate)))
            }
        }
    }

    companion object {
        private const val TAG = "SmartAssistPlayer"
        private const val AUTO_HIDE_MS = 4000L
        private const val AUTO_HIDE_CONTROLS_MS = 7000L
        private const val SAVE_INTERVAL_MS = 10_000L
        private const val DIGIT_TIMEOUT_MS = 1500L
        private val SPEEDS = floatArrayOf(0.75f, 1.0f, 1.25f, 1.5f)

        @Volatile
        var isVisible = false
            private set

        /** Closes the built-in player if it is open ("close this app"). */
        fun finishCurrent() {
            PlayerBus.finishActive()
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
