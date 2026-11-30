package com.tv.smartassist

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Random

/**
 * Smart Assist Home: a launcher-like screen with horizontal rows of focusable cards (continue watching, live
 * sports, my teams, favourite channels, recommended movies, series, settings) and a search box with a mic button.
 * Memory-light: RecyclerView recycles the cards, posters are only decoded for visible cards (PosterCache,
 * small RGB_565 bitmaps) and the cache is cleared in onStop.
 */
class HomeActivity : Activity() {

    private class Card(
        val title: String,
        val sub: String = "",
        val poster: String = "",
        /** Tile cards have no poster (teams, settings). */
        val tile: Boolean = false,
        /** Logos are letterboxed instead of cropped. */
        val logo: Boolean = false,
        val action: suspend () -> Unit
    )

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var rowsBox: LinearLayout
    private lateinit var searchEdit: EditText
    private lateinit var micBtn: ImageButton
    private val rows = HashMap<String, Row>()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private inner class CardAdapter : RecyclerView.Adapter<CardAdapter.VH>() {
        var items: List<Card> = emptyList()

        inner class VH(val root: LinearLayout, val img: ImageView, val title: TextView, val sub: TextView) :
            RecyclerView.ViewHolder(root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val root = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(dp(CARD_W), ViewGroup.LayoutParams.WRAP_CONTENT).also { it.marginEnd = dp(10) }
                setBackgroundResource(R.drawable.row_bg)
                isFocusable = true
                isClickable = true
                setPadding(dp(6), dp(6), dp(6), dp(6))
            }
            val img = ImageView(parent.context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(CARD_W - 12), dp(POSTER_H))
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(0xFF1E293B.toInt())
                contentDescription = null
            }
            val title = TextView(parent.context).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(null, Typeface.BOLD)
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(2), dp(6), dp(2), 0)
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            }
            val sub = TextView(parent.context).apply {
                setTextColor(0xFF94A3B8.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(2), 0, dp(2), 0)
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            }
            root.addView(img)
            root.addView(title)
            root.addView(sub)
            return VH(root, img, title, sub)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val c = items[position]
            holder.title.text = c.title
            holder.sub.text = c.sub
            holder.sub.visibility = if (c.sub.isEmpty()) View.GONE else View.VISIBLE
            if (c.tile) {
                holder.img.visibility = View.GONE
                holder.title.minLines = 3
                holder.title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            } else {
                holder.img.visibility = View.VISIBLE
                holder.title.minLines = 0
                holder.title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                holder.img.scaleType = if (c.logo) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
                holder.img.setPadding(if (c.logo) dp(14) else 0, if (c.logo) dp(14) else 0, if (c.logo) dp(14) else 0, if (c.logo) dp(14) else 0)
                PosterCache.load(c.poster, holder.img)
            }
            holder.root.setOnClickListener { uiScope.launch { try { c.action() } catch (e: Exception) { Log.w(TAG, "card failed: ${e.message}") } } }
        }

        override fun onViewRecycled(holder: VH) {
            holder.img.setImageDrawable(null)
            holder.img.tag = null
        }

        override fun getItemCount() = items.size
    }

    private inner class Row(val key: String, titleRes: Int) {
        val adapter = CardAdapter()
        val title = TextView(this@HomeActivity).apply {
            setText(titleRes)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(14), 0, dp(6))
        }
        val rv = RecyclerView(this@HomeActivity).apply {
            layoutManager = LinearLayoutManager(this@HomeActivity, LinearLayoutManager.HORIZONTAL, false)
            adapter = this@Row.adapter
            itemAnimator = null
            clipToPadding = false
            setPadding(dp(4), dp(4), dp(4), dp(4))
            setHasFixedSize(true)
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        val container = LinearLayout(this@HomeActivity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(title)
            addView(rv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(POSTER_H + 70)))
        }

        fun set(cards: List<Card>, titleOverride: String? = null) {
            if (titleOverride != null) title.text = titleOverride
            adapter.items = cards
            adapter.notifyDataSetChanged()
            container.visibility = if (cards.isEmpty()) View.GONE else View.VISIBLE
            if (cards.isNotEmpty()) focusFirstIfNeeded(rv)
        }
    }

    private fun focusFirstIfNeeded(rv: RecyclerView) {
        if (currentFocus != null && currentFocus !== micBtn && currentFocus !== searchEdit) return
        rv.post { rv.getChildAt(0)?.requestFocus() }
    }

    private fun addRow(key: String, titleRes: Int): Row {
        val r = Row(key, titleRes)
        rows[key] = r
        rowsBox.addView(r.container)
        return r
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        Lang.set(null)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0B0E14.toInt())
            setPadding(dp(36), dp(20), dp(36), dp(10))
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val appTitle = TextView(this).apply {
            setText(R.string.app_name)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTypeface(null, Typeface.BOLD)
        }
        searchEdit = EditText(this).apply {
            hint = getString(R.string.home_search_hint)
            setHintTextColor(0xFF94A3B8.toInt())
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            setBackgroundResource(R.drawable.pill_bg)
            setPadding(dp(18), dp(8), dp(18), dp(8))
            setOnEditorActionListener { v, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0)
                    runSearch(text.toString())
                    true
                } else false
            }
        }
        micBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_mic)
            setBackgroundResource(R.drawable.ctl_btn_bg)
            isFocusable = true
            contentDescription = getString(R.string.home_mic)
            setOnClickListener { startActivity(Intent(this@HomeActivity, AssistActivity::class.java)) }
        }
        top.addView(appTitle)
        top.addView(searchEdit, LinearLayout.LayoutParams(0, dp(48), 1f).also { it.marginStart = dp(24) })
        top.addView(micBtn, LinearLayout.LayoutParams(dp(56), dp(48)).also { it.marginStart = dp(12) })
        root.addView(top)

        rowsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            addView(rowsBox)
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        addRow("search", R.string.home_search_results)
        addRow("continue", R.string.home_continue)
        addRow("sports", R.string.home_sports_live)
        addRow("teams", R.string.home_teams)
        addRow("favs", R.string.home_favs)
        addRow("movies", R.string.home_movies)
        addRow("series", R.string.home_series)
        addRow("settings", R.string.home_settings)
        loadAll()
        micBtn.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        loadContinue()
        loadFavs()
    }

    override fun onStop() {
        PosterCache.clear()
        super.onStop()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private suspend fun play(block: suspend () -> TvActionExecutor.ExecutionResult) {
        val r = block()
        if (!r.success) toast(r.speakError ?: r.statusLabel)
    }

    // ---------------------------------------------------------------- rows

    private fun loadAll() {
        loadContinue()
        loadSports()
        loadTeams()
        loadFavs()
        loadMovies()
        loadSeries()
        loadSettings()
    }

    private fun guarded(name: String, block: suspend () -> Unit) {
        uiScope.launch {
            try {
                block()
            } catch (e: Exception) {
                Log.w(TAG, "$name failed: ${Redact.text(e.message)}")
            }
        }
    }

    private fun loadContinue() = guarded("continue") {
        val entries = withContext(Dispatchers.IO) { WatchStore.recentUnfinished(this@HomeActivity, 10) }
        val snap = if (entries.any { it.kind != "movie" }) WizziCatalog.getSnapshot(this@HomeActivity) else null
        val ctx = applicationContext
        val cards = entries.map { e ->
            if (e.kind == "movie") {
                val movie = MovieCatalog.MovieEntry(e.itemId, e.title, "", verified = true, ext = e.ext, poster = e.poster)
                Card(
                    TextNorm.stripYear(e.title), getString(R.string.continue_sub_movie, SeekLogic.formatTime(e.positionMs)), e.poster
                ) { play { XtreamClient.resolveAndPlay(ctx, movie, e.positionMs) } }
            } else {
                val series = snap?.series?.firstOrNull { it.id == e.seriesId }
                    ?: WizziCatalog.SeriesEntry(e.seriesId, e.seriesName, "", "", "", "", "", e.poster)
                Card(
                    TextNorm.stripYear(e.seriesName.ifEmpty { e.title }),
                    getString(R.string.continue_sub_ep, e.season, e.episode, SeekLogic.formatTime(e.positionMs)),
                    e.poster.ifEmpty { series.cover }
                ) { play { XtreamClient.playSeriesEpisode(ctx, series, null, null, false) } }
            }
        }
        rows["continue"]?.set(cards)
    }

    private fun loadSports() = guarded("sports") {
        val hits = EpgManager.sportsTonight(this@HomeActivity, 16)
        val ordered = hits.filter { it.isLiveNow }.ifEmpty { hits.take(6) }
        val ctx = applicationContext
        val cards = ordered.map { h ->
            val tag = if (h.isLiveNow) getString(R.string.live_now_tag) else EpgManager.formatLocalTime(h.programme.startMs)
            Card(h.programme.title, tag + " • " + h.displayChannelName, h.channel?.icon.orEmpty(), logo = true) {
                val ch = h.channel
                if (ch != null) play { XtreamClient.playLiveChannel(ctx, ch) }
                else toast(getString(R.string.channel_not_found, h.displayChannelName))
            }
        }
        rows["sports"]?.set(cards)
    }

    private fun loadTeams() = guarded("teams") {
        val teams = FavoritesStore.teams(this@HomeActivity).take(5)
        val ctx = applicationContext
        val cards = ArrayList<Card>()
        if (teams.isEmpty()) {
            cards.add(Card(getString(R.string.home_teams_hint), tile = true) {
                startActivity(Intent(this@HomeActivity, AssistActivity::class.java))
            })
        }
        for (t in teams) {
            val fx = FixturesClient.upcoming(t, 2) ?: continue
            for (f in fx.fixtures) {
                cards.add(
                    Card(f.name, FixturesClient.formatWhen(f.startMs, Lang.current ?: java.util.Locale.getDefault().language), tile = true) {
                        val hit = EpgManager.searchSchedule(ctx, t)
                            .filter { !it.isReplay && it.channel != null }
                            .minByOrNull { kotlin.math.abs(it.programme.startMs - f.startMs) }
                        val ch = hit?.channel
                        if (hit != null && ch != null && kotlin.math.abs(hit.programme.startMs - f.startMs) <= 3 * 60 * 60_000L) {
                            play { XtreamClient.playLiveChannel(ctx, ch) }
                        } else {
                            toast(getString(R.string.home_match_no_channel))
                        }
                    }
                )
            }
        }
        rows["teams"]?.set(cards)
    }

    private fun loadFavs() = guarded("favs") {
        val snap = WizziCatalog.getSnapshot(this@HomeActivity)
        val ctx = applicationContext
        val cards = FavoritesStore.ids(this@HomeActivity).mapNotNull { id -> snap.liveChannels.firstOrNull { it.id == id } }
            .map { ch ->
                Card(ch.name, ch.categoryName, ch.icon, logo = true) {
                    FavoritesStore.setZapFavorites(ctx, true)
                    play { XtreamClient.playLiveChannel(ctx, ch) }
                }
            }
        rows["favs"]?.set(cards)
    }

    private fun dailySeed(): Long = System.currentTimeMillis() / 86_400_000L

    private fun loadMovies() = guarded("movies") {
        val ctx = applicationContext
        val picks = withContext(Dispatchers.IO) {
            val all = MovieCatalog.getMovies(ctx)
            val pool = all.filter { it.verified }.ifEmpty { all }
            pool.shuffled(java.util.Random(dailySeed())).take(14)
        }
        val cards = picks.map { m ->
            val sub = listOf(m.year, m.rating.takeIf { it.isNotEmpty() }?.let { "★ $it" }.orEmpty())
                .filter { it.isNotEmpty() }.joinToString(" • ")
            Card(TextNorm.stripYear(m.name), sub, m.poster) { play { resumeMovie(ctx, m) } }
        }
        rows["movies"]?.set(cards)
    }

    private suspend fun resumeMovie(ctx: Context, m: MovieCatalog.MovieEntry): TvActionExecutor.ExecutionResult {
        val w = WatchStore.get(ctx, WatchStore.movieKey(m.id))
        val pos = if (w != null && !w.finished && w.positionMs >= 60_000L) w.positionMs else 0L
        return XtreamClient.resolveAndPlay(ctx, m, pos)
    }

    private fun loadSeries() = guarded("series") {
        val snap = WizziCatalog.getSnapshot(this@HomeActivity)
        val ctx = applicationContext
        val picks = snap.series.shuffled(Random(dailySeed() + 7)).take(14)
        val cards = picks.map { s ->
            val sub = listOf(s.year, s.rating.takeIf { it.isNotEmpty() }?.let { "★ $it" }.orEmpty())
                .filter { it.isNotEmpty() }.joinToString(" • ")
            Card(TextNorm.stripYear(s.name), sub, s.cover) { play { XtreamClient.playSeriesEpisode(ctx, s, null, null, false) } }
        }
        rows["series"]?.set(cards)
    }

    private fun loadSettings() = guarded("settings") {
        val ctx = applicationContext
        val cards = listOf(
            Card(getString(R.string.home_diagnostics), tile = true) { startActivity(Intent(this@HomeActivity, MainActivity::class.java)) },
            Card(getString(R.string.home_refresh_catalog), tile = true) {
                toast(getString(R.string.refreshing_catalog))
                WizziCatalog.refreshNow(ctx)
                loadAll()
            },
            Card(getString(R.string.home_sync_teams), tile = true) {
                val n = TeamSync.sync(ctx)
                toast(getString(R.string.home_sync_done, n))
            },
            Card(getString(R.string.home_accessibility), tile = true) {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: Exception) {
                    toast(PilotAccessibilityService.COMPONENT)
                }
            }
        )
        rows["settings"]?.set(cards)
    }

    // ---------------------------------------------------------------- search

    private fun runSearch(raw: String) {
        val q = raw.trim()
        if (q.isEmpty()) {
            rows["search"]?.set(emptyList())
            return
        }
        guarded("search") {
            val ctx = applicationContext
            val snap = WizziCatalog.getSnapshot(ctx)
            val scored = withContext(Dispatchers.Default) {
                val qp = TextNorm.prepare(q)
                val out = ArrayList<Pair<Double, Card>>()
                MovieCatalog.getMovies(ctx).mapNotNull { m ->
                    val sc = TextNorm.scorePrepared(qp, TextNorm.prepare(m.name, stripCandidateYear = true))
                    if (sc > 0) sc to m else null
                }.sortedByDescending { it.first }.take(6).forEach { (sc, m) ->
                    out.add(sc to Card(TextNorm.stripYear(m.name), getString(R.string.kind_movie), m.poster) { play { resumeMovie(ctx, m) } })
                }
                snap.series.mapNotNull { s ->
                    val sc = TextNorm.scorePrepared(qp, TextNorm.prepare(s.name, stripCandidateYear = true))
                    if (sc > 0) sc to s else null
                }.sortedByDescending { it.first }.take(6).forEach { (sc, s) ->
                    out.add(sc to Card(TextNorm.stripYear(s.name), getString(R.string.kind_series), s.cover) {
                        play { XtreamClient.playSeriesEpisode(ctx, s, null, null, false) }
                    })
                }
                snap.liveChannels.mapNotNull { ch ->
                    val sc = TextNorm.scorePrepared(qp, TextNorm.prepare(ch.name, expandAliases = false))
                    if (sc > 0) sc to ch else null
                }.sortedByDescending { it.first }.take(6).forEach { (sc, ch) ->
                    out.add(sc to Card(ch.name, getString(R.string.kind_live), ch.icon, logo = true) {
                        play { XtreamClient.playLiveChannel(ctx, ch) }
                    })
                }
                out.sortedByDescending { it.first }.map { it.second }
            }
            val row = rows["search"] ?: return@guarded
            if (scored.isEmpty()) {
                row.set(emptyList())
                toast(getString(R.string.home_search_none, q))
            } else {
                row.set(scored, getString(R.string.home_search_results_for, q))
                row.rv.post { row.rv.getChildAt(0)?.requestFocus() }
            }
        }
    }

    companion object {
        private const val TAG = "SmartAssistHome"
        private const val CARD_W = 150
        private const val POSTER_H = 210
    }
}
