package com.tv.smartassist

import android.app.Activity
import android.content.Intent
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

    private val hideOsdRunnable = Runnable { setOsdVisible(false) }
    private val tickRunnable = object : Runnable {
        override fun run() {
            if (osdVisible) {
                updateClockAndProgress()
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        enableFullscreen()
        player?.playWhenReady = true
    }

    override fun onPause() {
        super.onPause()
        player?.pause()
    }

    override fun onDestroy() {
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
                    tvBadge.text = if (mode == MODE_LIVE) "LIVE • $qLabel" else qLabel
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "ExoPlayer error for $currentTitle ($currentUrl): ${error.errorCodeName}", error)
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
                    Log.i(TAG, "Retrying playback once for $currentTitle -> $currentUrl")
                    playStream(currentUrl, currentExt)
                    return
                }
                progressBuffering.visibility = View.GONE
                Toast.makeText(
                    this@TvPlayerActivity,
                    "Playback error (${error.errorCodeName})",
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

        retriedStream = false
        currentUrl = url
        currentTitle = intent.getStringExtra(EXTRA_TITLE)?.trim().orEmpty().ifEmpty { "Smart Assist Player" }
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
            MODE_LIVE -> "LIVE"
            MODE_SERIES -> "SERIES"
            else -> currentExt.uppercase(Locale.US).ifEmpty { "MOVIE" }
        }
        seekRow.visibility = if (mode == MODE_LIVE) View.GONE else View.VISIBLE
        btnNextEpisode.visibility = if (mode == MODE_SERIES && currentSeriesId.isNotEmpty()) View.VISIBLE else View.GONE
        tvHint.text = when (mode) {
            MODE_LIVE -> "OK: Info  •  ▲ ▼: Prev/Next Channel  •  Back: Exit"
            MODE_SERIES -> "OK: Play/Pause  •  ◄ ►: Seek 10s  •  Next Ep ▸  •  Back: Exit"
            else -> "OK: Play/Pause  •  ◄ ►: Seek 10s  •  Back: Exit"
        }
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
        exo.setMediaItem(builder.build())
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
            exo.playbackState == Player.STATE_BUFFERING -> "◌ Buffering…"
            mode == MODE_LIVE && (exo.isPlaying || exo.playWhenReady) -> "● LIVE"
            exo.isPlaying -> "▶ Playing"
            else -> "❚❚ Paused"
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

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (!osdVisible) {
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

    private fun zapLiveChannel(delta: Int) {
        if (currentChannelId.isEmpty()) {
            showOsd(autoHide = true)
            return
        }
        uiScope.launch {
            val snap = WizziCatalog.getSnapshot(this@TvPlayerActivity)
            val list = snap.liveChannels
            if (list.isEmpty()) return@launch
            val curIdx = list.indexOfFirst { it.id == currentChannelId }.let { if (it < 0) 0 else it }
            val nextIdx = (curIdx + delta + list.size) % list.size
            val nextCh = list[nextIdx]
            val creds = ConfigStore.getIptvCredentials(this@TvPlayerActivity) ?: return@launch

            val u = withContext(Dispatchers.IO) { URLEncoder.encode(creds.username, "UTF-8") }
            val p = withContext(Dispatchers.IO) { URLEncoder.encode(creds.password, "UTF-8") }
            val newUrl = "${creds.server.trimEnd('/')}/live/$u/$p/${nextCh.id}.ts"

            retriedStream = false
            currentChannelId = nextCh.id
            currentTitle = nextCh.name
            currentUrl = newUrl
            currentExt = "ts"
            bindMetadataAndControls(nextCh.categoryName)
            playStream(newUrl, "ts")
            loadLiveEpgForChannel(nextCh.id)
        }
    }

    private fun triggerNextSeriesEpisode() {
        if (currentSeriesId.isEmpty()) return
        uiScope.launch {
            val snap = WizziCatalog.getSnapshot(this@TvPlayerActivity)
            val series = snap.series.firstOrNull { it.id == currentSeriesId } ?: return@launch
            tvSubtitle.text = "Loading next episode…"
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
