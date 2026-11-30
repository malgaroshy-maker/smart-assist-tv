package com.tv.smartassist

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.Random

/**
 * Smart Assist Home (1.4): a Netflix-style screen. A hero banner (a smart pick) on top, then compact rows of focusable
 * cards: continue watching, my teams, today's matches, favourite channels, new and trending, suggested movies, series and
 * settings. The page is Arabic / RTL, so every row starts on the RIGHT (LinearLayoutManager follows the layout direction).
 *
 * Memory-light for a 2 GB TV: RecyclerView recycles the cards, posters are decoded small (PosterCache, RGB_565) and only
 * for bound (visible) cards, the cache is cleared in onStop, rows without data stay hidden, and every row loads on its
 * own coroutine (cached data first, then the network).
 */
class HomeActivity : Activity() {

    private class Card(
        val kind: Int,
        val title: String,
        val sub: String = "",
        val poster: String = "",
        /** Logos are letterboxed instead of cropped. */
        val logo: Boolean = false,
        /** Wide cards: small line above the title (league). */
        val kicker: String = "",
        val lines: List<String> = emptyList(),
        /** "LIVE" pill (red) or a kick-off time. */
        val badge: String = "",
        val badgeLive: Boolean = false,
        /** Source chips (Wizzi / آية / أوسكار). */
        val chips: List<String> = emptyList(),
        /** 0..100 progress bar on posters, -1 = none. */
        val progress: Int = -1,
        val action: suspend () -> Unit
    )

    private class HeroData(
        val kindLabel: String,
        val title: String,
        val sub: String,
        val image: String,
        val logo: Boolean,
        val plot: String,
        val play: suspend () -> Unit,
        val more: suspend () -> Unit
    )

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var searchEdit: EditText
    private lateinit var micBtn: ImageButton
    private val rows = LinkedHashMap<String, Row>()
    private lateinit var searchRow: SearchGrid

    // hero views
    private lateinit var heroBox: FrameLayout
    private lateinit var heroImg: ImageView
    private lateinit var heroKind: TextView
    private lateinit var heroTitle: TextView
    private lateinit var heroSub: TextView
    private lateinit var heroPlay: TextView
    private lateinit var heroMore: TextView
    private var heroData: HeroData? = null

    // state shared between rows and the hero
    @Volatile private var matches: List<MergedMatch> = emptyList()
    @Volatile private var teamInfos: Map<String, HomeData.TeamInfo> = emptyMap()
    @Volatile private var unfinished: WatchStore.Entry? = null
    @Volatile private var unfinishedSeries: WizziCatalog.SeriesEntry? = null
    @Volatile private var newFilm: MovieCatalog.MovieEntry? = null

    private val isArabic: Boolean get() = resources.configuration.locales.get(0).language == "ar"
    private val langCode: String get() = if (isArabic) "ar" else "en"

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun dpf(v: Float) = v * resources.displayMetrics.density

    // ------------------------------------------------------------------ cards

    private inner class CardAdapter : RecyclerView.Adapter<CardAdapter.VH>() {
        var items: List<Card> = emptyList()

        inner class VH(val root: LinearLayout, val kind: Int) : RecyclerView.ViewHolder(root) {
            val img: ImageView? = root.findViewWithTag("img")
            val ph: TextView? = root.findViewWithTag("ph")
            val chip: TextView? = root.findViewWithTag("chip")
            val fill: View? = root.findViewWithTag("fill")
            val rest: View? = root.findViewWithTag("rest")
            val bar: View? = root.findViewWithTag("bar")
            val title: TextView? = root.findViewWithTag("title")
            val sub: TextView? = root.findViewWithTag("sub")
            val kicker: TextView? = root.findViewWithTag("kicker")
            val badge: TextView? = root.findViewWithTag("badge")
            val chips: LinearLayout? = root.findViewWithTag("chips")
            val lines: List<TextView> = (0 until 3).mapNotNull { root.findViewWithTag<TextView>("line$it") }
        }

        override fun getItemViewType(position: Int) = items[position].kind

        private fun tv(ctx: Context, tag: String, sp: Float, color: Int, bold: Boolean = false, maxLines: Int = 1) = TextView(ctx).apply {
            this.tag = tag
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            if (bold) setTypeface(null, Typeface.BOLD)
            this.maxLines = maxLines
            ellipsize = TextUtils.TruncateAt.END
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        }

        private fun baseRoot(ctx: Context, w: Int, h: Int): LinearLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = RecyclerView.LayoutParams(w, h).also { it.marginEnd = dp(10) }
            setBackgroundResource(R.drawable.card_bg)
            isFocusable = true
            isClickable = true
            setPadding(dp(4), dp(4), dp(4), dp(4))
            setOnFocusChangeListener { v, has ->
                v.animate().scaleX(if (has) 1.08f else 1f).scaleY(if (has) 1.08f else 1f).setDuration(110).start()
                v.elevation = if (has) dpf(8f) else 0f
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val muted = 0xFF94A3B8.toInt()
            return when (viewType) {
                K_POSTER -> {
                    val root = baseRoot(ctx, dp(POSTER_W + 8), ViewGroup.LayoutParams.WRAP_CONTENT)
                    val frame = FrameLayout(ctx)
                    frame.addView(ImageView(ctx).apply {
                        tag = "img"
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        setBackgroundColor(0xFF1E293B.toInt())
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, FrameLayout.LayoutParams(dp(POSTER_W), dp(POSTER_H)))
                    frame.addView(tv(ctx, "ph", 14f, Color.WHITE, true, 5).apply {
                        gravity = Gravity.CENTER
                        textAlignment = View.TEXT_ALIGNMENT_CENTER
                        setPadding(dp(10), dp(10), dp(10), dp(10))
                    }, FrameLayout.LayoutParams(dp(POSTER_W), dp(POSTER_H)))
                    frame.addView(tv(ctx, "chip", 10f, Color.WHITE, true).apply {
                        setBackgroundResource(R.drawable.chip_bg)
                        setPadding(dp(6), dp(2), dp(6), dp(2))
                    }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).also {
                        it.setMargins(dp(6), dp(6), dp(6), dp(6))
                    })
                    val bar = LinearLayout(ctx).apply {
                        tag = "bar"
                        orientation = LinearLayout.HORIZONTAL
                        setBackgroundColor(0x99000000.toInt())
                        addView(View(ctx).apply { tag = "fill"; setBackgroundColor(0xFF38BDF8.toInt()) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0f))
                        addView(View(ctx).apply { tag = "rest" }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
                    }
                    frame.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4), Gravity.BOTTOM))
                    root.addView(frame, LinearLayout.LayoutParams(dp(POSTER_W), dp(POSTER_H)))
                    root.addView(tv(ctx, "title", 12f, Color.WHITE, true).apply { setPadding(dp(2), dp(4), dp(2), 0) })
                    root.addView(tv(ctx, "sub", 10f, muted).apply { setPadding(dp(2), 0, dp(2), dp(2)) })
                    VH(root, viewType)
                }
                K_WIDE -> {
                    val root = baseRoot(ctx, dp(WIDE_W), dp(WIDE_H))
                    root.setPadding(dp(10), dp(8), dp(10), dp(8))
                    val head = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                    head.addView(ImageView(ctx).apply {
                        tag = "img"
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, LinearLayout.LayoutParams(dp(40), dp(40)).also { it.marginEnd = dp(8) })
                    val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                    col.addView(tv(ctx, "kicker", 10f, 0xFF38BDF8.toInt()))
                    col.addView(tv(ctx, "title", 15f, Color.WHITE, true, 2))
                    head.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    head.addView(tv(ctx, "badge", 11f, Color.WHITE, true).apply {
                        setPadding(dp(8), dp(2), dp(8), dp(2))
                        gravity = Gravity.CENTER
                    })
                    root.addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    for (i in 0 until 3) {
                        root.addView(tv(ctx, "line$i", 11f, muted, false, if (i == 0) 2 else 1).apply { setPadding(0, dp(2), 0, 0) })
                    }
                    root.addView(View(ctx), LinearLayout.LayoutParams(1, 0, 1f))
                    root.addView(LinearLayout(ctx).apply { tag = "chips"; orientation = LinearLayout.HORIZONTAL })
                    VH(root, viewType)
                }
                else -> {
                    val root = baseRoot(ctx, dp(TILE_W), dp(TILE_H))
                    root.gravity = Gravity.CENTER
                    root.addView(tv(ctx, "title", 15f, Color.WHITE, true, 3).apply {
                        gravity = Gravity.CENTER
                        textAlignment = View.TEXT_ALIGNMENT_CENTER
                    })
                    root.addView(tv(ctx, "sub", 11f, muted).apply { textAlignment = View.TEXT_ALIGNMENT_CENTER })
                    VH(root, viewType)
                }
            }
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val c = items[position]
            holder.title?.text = c.title
            holder.sub?.let { it.text = c.sub; it.visibility = if (c.sub.isEmpty()) View.GONE else View.VISIBLE }
            when (holder.kind) {
                K_POSTER -> {
                    val img = holder.img!!
                    img.scaleType = if (c.logo) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
                    val pad = if (c.logo) dp(16) else 0
                    img.setPadding(pad, pad, pad, pad)
                    holder.ph?.let { it.text = c.title; it.visibility = if (c.poster.isEmpty()) View.VISIBLE else View.GONE }
                    holder.chip?.let { it.text = c.badge; it.visibility = if (c.badge.isEmpty()) View.GONE else View.VISIBLE }
                    val p = c.progress
                    holder.bar?.visibility = if (p in 0..100) View.VISIBLE else View.GONE
                    if (p in 0..100) {
                        (holder.fill?.layoutParams as? LinearLayout.LayoutParams)?.weight = p.toFloat()
                        (holder.rest?.layoutParams as? LinearLayout.LayoutParams)?.weight = (100 - p).toFloat()
                        holder.bar?.requestLayout()
                    }
                    PosterCache.load(c.poster, img)
                }
                K_WIDE -> {
                    holder.kicker?.let { it.text = c.kicker; it.visibility = if (c.kicker.isEmpty()) View.GONE else View.VISIBLE }
                    holder.img?.let {
                        it.visibility = if (c.poster.isEmpty()) View.GONE else View.VISIBLE
                        PosterCache.load(c.poster, it)
                    }
                    holder.badge?.let {
                        it.text = c.badge
                        it.visibility = if (c.badge.isEmpty()) View.GONE else View.VISIBLE
                        if (c.badgeLive) it.setBackgroundResource(R.drawable.badge_live_bg) else it.setBackgroundResource(R.drawable.chip_bg)
                    }
                    holder.lines.forEachIndexed { i, t ->
                        val l = c.lines.getOrNull(i).orEmpty()
                        t.text = l
                        t.visibility = if (l.isEmpty()) View.GONE else View.VISIBLE
                    }
                    holder.chips?.let { box ->
                        box.removeAllViews()
                        for (name in c.chips.take(4)) {
                            box.addView(TextView(box.context).apply {
                                text = name
                                setTextColor(Color.WHITE)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                                setBackgroundResource(R.drawable.chip_bg)
                                setPadding(dp(7), dp(2), dp(7), dp(2))
                            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.marginEnd = dp(5) })
                        }
                    }
                }
            }
            holder.root.setOnClickListener { uiScope.launch { try { c.action() } catch (e: Exception) { Log.w(TAG, "card failed: ${Redact.text(e.message)}") } } }
        }

        override fun onViewRecycled(holder: VH) {
            holder.img?.setImageDrawable(null)
            holder.img?.tag = null
        }

        override fun getItemCount() = items.size
    }

    // ------------------------------------------------------------------ rows

    private fun sectionTitle(text: Int) = TextView(this).apply {
        setText(text)
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setTypeface(null, Typeface.BOLD)
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        setPaddingRelative(dp(8), dp(10), dp(8), dp(2))
    }

    private inner class Row(val key: String, titleRes: Int, private val rowHeightDp: Int) {
        val adapter = CardAdapter()
        val title = sectionTitle(titleRes)
        val rv = RecyclerView(this@HomeActivity).apply {
            layoutManager = LinearLayoutManager(this@HomeActivity, LinearLayoutManager.HORIZONTAL, false)
            adapter = this@Row.adapter
            itemAnimator = null
            clipToPadding = false
            clipChildren = false
            setPaddingRelative(dp(6), dp(8), dp(6), dp(8))
            setHasFixedSize(true)
            setItemViewCacheSize(2)
        }
        val container = LinearLayout(this@HomeActivity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            clipChildren = false
            clipToPadding = false
            addView(title)
            addView(rv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(rowHeightDp)))
        }

        fun set(cards: List<Card>) {
            val hadFocus = rv.hasFocus()
            adapter.items = cards
            adapter.notifyDataSetChanged()
            container.visibility = if (cards.isEmpty()) View.GONE else View.VISIBLE
            if (cards.isNotEmpty() && !hadFocus) ensureFocus()
        }
    }

    private fun addRow(key: String, titleRes: Int, heightDp: Int): Row {
        val r = Row(key, titleRes, heightDp)
        rows[key] = r
        content.addView(r.container)
        return r
    }

    /** Search results: compact poster cards in a grid (wrap_content: at most 18 cards). */
    private inner class SearchGrid {
        val adapter = CardAdapter()
        val title = sectionTitle(R.string.home_search_results)
        val rv = RecyclerView(this@HomeActivity).apply {
            val spanCount = ((resources.displayMetrics.widthPixels / resources.displayMetrics.density - 72) / (POSTER_W + 18)).toInt().coerceIn(3, 12)
            layoutManager = GridLayoutManager(this@HomeActivity, spanCount)
            adapter = this@SearchGrid.adapter
            itemAnimator = null
            clipToPadding = false
            clipChildren = false
            isNestedScrollingEnabled = false
            setPaddingRelative(dp(6), dp(8), dp(6), dp(8))
        }
        val container = LinearLayout(this@HomeActivity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(title)
            addView(rv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        fun set(cards: List<Card>, heading: String? = null) {
            if (heading != null) title.text = heading
            adapter.items = cards
            adapter.notifyDataSetChanged()
            container.visibility = if (cards.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    /** Focus goes to the hero's play button, else the first card, unless the user already moved somewhere real. */
    private fun ensureFocus() {
        val f = currentFocus
        if (f != null && f !== micBtn && f !== searchEdit) return
        content.post {
            if (currentFocus != null && currentFocus !== micBtn && currentFocus !== searchEdit) return@post
            if (heroData != null && heroBox.visibility == View.VISIBLE) {
                heroPlay.requestFocus()
            } else {
                rows.values.firstOrNull { it.container.visibility == View.VISIBLE }?.rv?.let { rv ->
                    rv.post { rv.getChildAt(0)?.requestFocus() }
                }
            }
        }
    }

    // ------------------------------------------------------------------ lifecycle

    /** ScrollView that leaves scrolling to [snapTo]: a focused card brings its whole row to the top. */
    private class SnapScrollView(ctx: Context) : ScrollView(ctx) {
        override fun computeScrollDeltaToGetChildRectOnScreen(rect: android.graphics.Rect?): Int = 0
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        Lang.set(null)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0B0E14.toInt())
            // The page is Arabic: rows, buttons and the top bar all run right-to-left (first card on the right).
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(32), dp(12), dp(32), dp(4))
            clipChildren = false
        }
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF0B0E14.toInt())
            translationZ = 8f
        }
        searchEdit = EditText(this).apply {
            hint = getString(R.string.home_search_hint)
            setHintTextColor(0xFF94A3B8.toInt())
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            setBackgroundResource(R.drawable.pill_bg)
            setPaddingRelative(dp(18), dp(6), dp(18), dp(6))
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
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
        // RTL: the first child sits on the right, so the search box spans from the right edge and the mic ends up top-left.
        topBar.addView(searchEdit, LinearLayout.LayoutParams(0, dp(TOP_H), 1f))
        topBar.addView(micBtn, LinearLayout.LayoutParams(dp(TOP_H), dp(TOP_H)).also { it.marginStart = dp(12) })
        root.addView(topBar)

        scroll = SnapScrollView(this).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            // Clip the scrolled rows to the scroll area so they never slide under the search bar.
            clipChildren = true
            clipToPadding = true
            setPadding(0, dp(10), 0, 0)
        }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        buildHero()
        searchRow = SearchGrid()
        content.addView(searchRow.container)
        addRow("continue", R.string.home_continue, POSTER_ROW_H)
        addRow("teams", R.string.home_teams, WIDE_ROW_H)
        addRow("today", R.string.home_today, WIDE_ROW_H)
        addRow("favs", R.string.home_favs, WIDE_ROW_H)
        addRow("new", R.string.home_new, POSTER_ROW_H)
        addRow("movies", R.string.home_movies, POSTER_ROW_H)
        addRow("series", R.string.home_series, POSTER_ROW_H)
        addRow("settings", R.string.home_settings, TILE_ROW_H)

        root.viewTreeObserver.addOnGlobalFocusChangeListener { _, newFocus -> snapTo(newFocus) }
        loadAll()
        micBtn.requestFocus()
    }

    /** Brings the row (or the hero) holding [v] to the top of the scroll area. */
    private fun snapTo(v: View?) {
        if (v == null) return
        var c: View? = v
        while (c != null && c.parent !== content) c = c.parent as? View
        if (c == null) {
            if (v === micBtn || v === searchEdit) scroll.smoothScrollTo(0, 0)
            return
        }
        scroll.smoothScrollTo(0, if (c === heroBox) 0 else (c.top - dp(2)).coerceAtLeast(0))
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

    // ------------------------------------------------------------------ hero

    private fun buildHero() {
        val h = (resources.displayMetrics.heightPixels * HERO_FRACTION).toInt()
        heroBox = FrameLayout(this).apply {
            visibility = View.GONE
            clipChildren = false
            isFocusable = false
        }
        heroImg = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF111827.toInt())
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        heroBox.addView(heroImg, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // Scrims: dark on the text side (right in RTL) and at the bottom, so the title stays readable on any poster.
        val sideOrientation = GradientDrawable.Orientation.RIGHT_LEFT
        heroBox.addView(View(this).apply {
            background = GradientDrawable(sideOrientation, intArrayOf(0xF00B0E14.toInt(), 0xB00B0E14.toInt(), 0x000B0E14))
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        heroBox.addView(View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xFF0B0E14.toInt(), 0x000B0E14))
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(70), Gravity.BOTTOM))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM or Gravity.START
            setPaddingRelative(dp(20), dp(10), dp(20), dp(14))
        }
        heroKind = TextView(this).apply {
            setTextColor(0xFF38BDF8.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        }
        heroTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            setTypeface(null, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            setShadowLayer(6f, 0f, 2f, Color.BLACK)
        }
        heroSub = TextView(this).apply {
            setTextColor(0xFFCBD5E1.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        }
        fun heroButton(textRes: Int, onClick: () -> Unit) = TextView(this).apply {
            setText(textRes)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(26), dp(8), dp(26), dp(8))
            setBackgroundResource(R.drawable.hero_btn_bg)
            isFocusable = true
            isClickable = true
            setOnFocusChangeListener { v, has -> (v as TextView).setTextColor(if (has) 0xFF0B0E14.toInt() else Color.WHITE) }
            setOnClickListener { onClick() }
        }
        heroPlay = heroButton(R.string.home_play) { heroData?.let { d -> uiScope.launch { runGuarded { d.play() } } } }
        heroMore = heroButton(R.string.home_more) { heroData?.let { d -> uiScope.launch { runGuarded { d.more() } } } }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(heroPlay, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.marginEnd = dp(12) })
        buttons.addView(heroMore)
        col.addView(heroKind)
        col.addView(heroTitle)
        col.addView(heroSub, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.topMargin = dp(2); it.bottomMargin = dp(10) })
        col.addView(buttons)
        heroBox.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        content.addView(heroBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h))
    }

    private suspend fun runGuarded(block: suspend () -> Unit) {
        try { block() } catch (e: Exception) { Log.w(TAG, "action failed: ${Redact.text(e.message)}") }
    }

    /** Picks the hero in the fixed order (my team live, big live match, unfinished, new film) from what is loaded so far. */
    private fun refreshHero() {
        val teams = FavoritesStore.teams(this)
        val (mine, big) = HeroPick.liveMatches(matches, teams)
        val unf = unfinished?.let { e -> buildUnfinishedHero(e) }
        val film = newFilm?.let { m -> buildFilmHero(m) }
        val pick = HeroPick.pick(
            mine?.let { buildMatchHero(it, HeroKind.TEAM_LIVE) },
            big?.let { buildMatchHero(it, HeroKind.BIG_LIVE) },
            unf, film
        )
        val d = pick?.value
        heroData = d
        if (d == null) {
            heroBox.visibility = View.GONE
            return
        }
        heroBox.visibility = View.VISIBLE
        heroKind.text = d.kindLabel
        heroTitle.text = d.title
        heroSub.text = d.sub
        heroSub.visibility = if (d.sub.isEmpty()) View.GONE else View.VISIBLE
        heroImg.scaleType = if (d.logo) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
        val pad = if (d.logo) dp(60) else 0
        heroImg.setPadding(pad, pad, pad, pad)
        PosterCache.load(d.image, heroImg, HERO_IMG_W)
        ensureFocus()
    }

    private fun matchTitle(m: MergedMatch) = BidiText.isolate(m.home) + "  –  " + BidiText.isolate(m.away)

    private fun matchSub(m: MergedMatch): String {
        val ctx = this
        val parts = ArrayList<String>()
        if (m.live) parts.add(getString(R.string.src_live_tag)) else if (m.startMs > 0) parts.add(MatchTime.clock(m.startMs))
        m.sources.firstOrNull { it.channelName.isNotBlank() }?.let { parts.add(BidiText.isolate(it.channelName)) }
        parts.add(m.sources.joinToString(getString(R.string.list_separator)) { SourceSearch.sourceName(ctx, it.source) })
        if (m.league.isNotBlank()) parts.add(BidiText.isolate(m.league))
        return parts.joinToString(" • ")
    }

    private fun buildMatchHero(m: MergedMatch, kind: HeroKind): HeroData {
        val logo = m.sources.firstOrNull { it.source == SourceRank.WIZZI }?.channelId.orEmpty()
        return HeroData(
            getString(if (kind == HeroKind.TEAM_LIVE) R.string.hero_team_live else R.string.hero_big_live),
            matchTitle(m), matchSub(m), channelIcon(logo), true, "",
            play = { playMatch(m) }, more = { showSources(m) }
        )
    }

    private fun channelIcon(channelId: String): String =
        if (channelId.isEmpty()) "" else channelIcons[channelId].orEmpty()

    private val channelIcons = HashMap<String, String>()

    private fun buildUnfinishedHero(e: WatchStore.Entry): HeroData {
        val series = unfinishedSeries
        val name = TextNorm.stripYear(if (e.kind == "movie") e.title else e.seriesName.ifEmpty { e.title })
        val pct = if (e.durationMs > 0) (e.positionMs * 100 / e.durationMs).toInt().coerceIn(0, 100) else -1
        val pos = SeekLogic.formatTime(e.positionMs)
        val sub = (if (e.kind == "movie") getString(R.string.continue_sub_movie, BidiText.isolate(pos))
        else BidiText.episode(e.season, e.episode, pos, isArabic)) + if (pct >= 0) " • " + BidiText.isolate("$pct%") else ""
        val ctx = applicationContext
        return HeroData(
            getString(R.string.hero_unfinished), name, sub, e.poster.ifEmpty { series?.cover.orEmpty() }, false, series?.plot.orEmpty(),
            play = { resumeEntry(ctx, e, series) },
            more = { showInfo(name, sub, series?.plot.orEmpty()) }
        )
    }

    private fun buildFilmHero(m: MovieCatalog.MovieEntry): HeroData {
        val ctx = applicationContext
        val sub = listOf(m.year, m.rating.takeIf { it.isNotEmpty() }?.let { "★ $it" }.orEmpty(), m.category)
            .filter { it.isNotEmpty() }.joinToString(" • ")
        return HeroData(
            getString(R.string.hero_new_film), TextNorm.stripYear(m.name), sub, m.poster, false, "",
            play = { play { resumeMovie(ctx, m) } },
            more = { showInfo(TextNorm.stripYear(m.name), sub, "") }
        )
    }

    private fun showInfo(title: String, sub: String, plot: String) {
        val body = listOf(sub, plot).filter { it.isNotBlank() }.joinToString("\n\n")
        showDialog(title, body.ifBlank { title })
    }

    private fun showDialog(title: String, body: String) {
        val dlg = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(body)
            .setPositiveButton(R.string.home_close, null)
            .create()
        dlg.window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL
        dlg.show()
    }

    // ------------------------------------------------------------------ rows

    private fun loadAll() {
        loadContinue()
        loadTeams()
        loadToday()
        loadFavs()
        loadNew()
        loadMovies()
        loadSeries()
        loadSettings()
    }

    private fun guarded(name: String, block: suspend () -> Unit) {
        uiScope.launch {
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "$name failed: ${Redact.text(e.message)}")
            }
        }
    }

    private suspend fun resumeEntry(ctx: Context, e: WatchStore.Entry, series: WizziCatalog.SeriesEntry?) {
        if (e.kind == "movie") {
            val movie = MovieCatalog.MovieEntry(e.itemId, e.title, "", verified = true, ext = e.ext, poster = e.poster)
            play { XtreamClient.resolveAndPlay(ctx, movie, e.positionMs) }
        } else {
            val s = series ?: WizziCatalog.SeriesEntry(e.seriesId, e.seriesName, "", "", "", "", "", e.poster)
            play { XtreamClient.playSeriesEpisode(ctx, s, null, null, false) }
        }
    }

    private fun loadContinue() = guarded("continue") {
        val entries = withContext(Dispatchers.IO) { WatchStore.recentUnfinished(this@HomeActivity, 10) }
        val snap = if (entries.any { it.kind != "movie" }) withContext(Dispatchers.IO) { WizziCatalog.getSnapshot(this@HomeActivity) } else null
        val ctx = applicationContext
        val cards = entries.map { e ->
            val series = if (e.kind == "movie") null else snap?.series?.firstOrNull { it.id == e.seriesId }
            val pct = if (e.durationMs > 0) (e.positionMs * 100 / e.durationMs).toInt().coerceIn(0, 100) else -1
            val pos = SeekLogic.formatTime(e.positionMs)
            if (e.kind == "movie") {
                Card(K_POSTER, TextNorm.stripYear(e.title), getString(R.string.continue_sub_movie, BidiText.isolate(pos)), e.poster, progress = pct) {
                    resumeEntry(ctx, e, null)
                }
            } else {
                Card(
                    K_POSTER, TextNorm.stripYear(e.seriesName.ifEmpty { e.title }),
                    BidiText.episode(e.season, e.episode, pos, isArabic), e.poster.ifEmpty { series?.cover.orEmpty() }, progress = pct
                ) { resumeEntry(ctx, e, series) }
            }
        }
        rows["continue"]?.set(cards)
        unfinished = entries.firstOrNull()
        unfinishedSeries = entries.firstOrNull()?.let { e -> if (e.kind == "movie") null else snap?.series?.firstOrNull { it.id == e.seriesId } }
        refreshHero()
    }

    // ---- my teams ----

    private fun loadTeams() = guarded("teams") {
        val teams = FavoritesStore.teams(this@HomeActivity).take(5)
        if (teams.isEmpty()) {
            rows["teams"]?.set(listOf(Card(K_TILE, getString(R.string.home_teams_hint)) {
                startActivity(Intent(this@HomeActivity, AssistActivity::class.java))
            }))
            return@guarded
        }
        // 1. cached data first
        val cached = HomeData.cachedTeams(this@HomeActivity, teams)
        if (cached.isNotEmpty()) {
            teamInfos = cached
            renderTeams(teams)
        } else {
            renderTeams(teams)
        }
        // 2. refresh the stale ones (the clients cache each call for 30 min)
        val stale = teams.filter { cached[it]?.isFresh() != true }
        if (stale.isEmpty()) return@guarded
        val fresh = withContext(Dispatchers.IO) {
            stale.map { t -> async { t to HomeData.loadTeam(this@HomeActivity, t) } }.awaitAll()
        }
        val merged = HashMap(teamInfos)
        for ((t, info) in fresh) if (info != null) merged[t] = info
        teamInfos = merged
        renderTeams(teams)
    }

    private fun liveMatchOf(team: String): MergedMatch? = matches.firstOrNull { it.live && MatchMerge.involves(it, team) }

    private fun renderTeams(teams: List<String>) {
        val cards = teams.map { t ->
            val info = teamInfos[t]
            val live = liveMatchOf(t)
            val lines = ArrayList<String>()
            if (info != null) {
                info.next()?.let { next ->
                    lines.add(getString(R.string.home_team_next, BidiText.isolate(info.opponent(next)), FixturesClient.formatWhen(next.startMs, langCode)))
                }
            }
            info?.last()?.let { r ->
                val word = when (r.outcome) { "W" -> R.string.res_won; "L" -> R.string.res_lost; "D" -> R.string.res_drew; else -> 0 }
                lines.add(
                    if (word != 0) getString(R.string.home_team_last, BidiText.isolate(r.scoreLine()), getString(word))
                    else getString(R.string.home_team_last_plain, BidiText.isolate(r.scoreLine()))
                )
            }
            info?.position()?.let { lines.add(getString(R.string.home_team_pos, it.rank, it.points)) }
            if (lines.isEmpty()) lines.add(getString(R.string.home_team_no_data))
            Card(
                K_WIDE, BidiText.isolate(info?.name ?: t), kicker = info?.next()?.competition?.takeIf { it.isNotBlank() }?.let { BidiText.isolate(it) } ?: info?.league.orEmpty(),
                lines = lines, badge = if (live != null) getString(R.string.src_live_tag) else "", badgeLive = live != null
            ) {
                val m = liveMatchOf(t)
                if (m != null) playMatch(m) else showTeamDetail(info)
            }
        }
        rows["teams"]?.set(cards)
        refreshHero()
    }

    private fun showTeamDetail(info: HomeData.TeamInfo?) {
        if (info == null) {
            toast(getString(R.string.home_team_no_data))
            return
        }
        val sb = StringBuilder()
        sb.append(getString(R.string.home_next3)).append('\n')
        if (info.fixtures.isEmpty()) sb.append("• —\n")
        for (f in info.fixtures.take(3)) {
            sb.append("• ").append(FixturesClient.formatWhen(f.startMs, langCode)).append(" — ")
                .append(BidiText.isolate(info.opponent(f)))
            if (f.competition.isNotBlank()) sb.append(" (").append(BidiText.isolate(f.competition)).append(')')
            sb.append('\n')
        }
        sb.append('\n').append(getString(R.string.home_last3)).append('\n')
        if (info.results.isEmpty()) sb.append("• —\n")
        for (r in info.results.take(3)) {
            sb.append("• ").append(BidiText.isolate(r.scoreLine()))
            val word = when (r.outcome) { "W" -> R.string.res_won; "L" -> R.string.res_lost; "D" -> R.string.res_drew; else -> 0 }
            if (word != 0) sb.append(" — ").append(getString(word))
            sb.append('\n')
        }
        val top = info.top(5)
        if (top.isNotEmpty()) {
            sb.append('\n').append(getString(R.string.home_top5)).append('\n')
            for (r in top) sb.append(r.rank).append(". ").append(BidiText.isolate(r.team)).append(" — ").append(r.points).append('\n')
        }
        showDialog(BidiText.isolate(info.name), sb.toString().trimEnd())
    }

    // ---- today's matches ----

    private fun loadToday() = guarded("today") {
        val merged = HomeData.todayMatches(this@HomeActivity)
        matches = merged
        // cache the channel logos for the hero (Wizzi channels are in the disk-cached snapshot)
        val ids = merged.flatMap { m -> m.sources.map { it.channelId } }.filter { it.isNotEmpty() }.toSet()
        if (ids.isNotEmpty()) {
            val snap = withContext(Dispatchers.IO) { WizziCatalog.getSnapshot(this@HomeActivity) }
            for (ch in snap.liveChannels) if (ch.id in ids) channelIcons[ch.id] = ch.icon
        }
        val cards = merged.take(14).map { m ->
            val icon = m.sources.firstOrNull { it.channelId.isNotEmpty() }?.channelId?.let { channelIcon(it) }.orEmpty()
            Card(
                K_WIDE, BidiText.isolate(m.home) + "\n" + BidiText.isolate(m.away), poster = icon,
                kicker = if (m.league.isNotBlank()) BidiText.isolate(m.league) else "",
                badge = if (m.live) getString(R.string.src_live_tag) else if (m.startMs > 0) MatchTime.clock(m.startMs) else "",
                badgeLive = m.live,
                chips = m.sources.map { SourceSearch.sourceName(this@HomeActivity, it.source) }
            ) { playMatch(m) }
        }
        rows["today"]?.set(cards)
        FavoritesStore.teams(this@HomeActivity).take(5).takeIf { it.isNotEmpty() }?.let { renderTeams(it) }
        refreshHero()
    }

    private suspend fun playMatch(m: MergedMatch) {
        if (m.sources.size == 1) playSource(m, m.sources[0]) else showSources(m)
    }

    /** One source plays directly: a Wizzi channel starts at once, an app source runs the pilot with "match X vs Y". */
    private suspend fun playSource(m: MergedMatch, s: RawMatch): TvActionExecutor.ExecutionResult {
        val ctx = applicationContext
        val res = if (s.source == SourceRank.WIZZI) {
            val ch = withContext(Dispatchers.IO) { WizziCatalog.getSnapshot(ctx).liveChannels.firstOrNull { it.id == s.channelId } }
            if (ch == null) TvActionExecutor.ExecutionResult(false, getString(R.string.home_match_no_channel), getString(R.string.home_match_no_channel))
            else XtreamClient.playLiveChannel(ctx, ch)
        } else {
            val app = withContext(Dispatchers.IO) { AppCatalog.getInstalledApps(ctx) }.firstOrNull { it.packageName == s.source }
            if (app == null) TvActionExecutor.ExecutionResult(false, getString(R.string.app_not_found_status, s.source), getString(R.string.app_not_found_speak))
            else SourceSearch.pilotResult(ctx, app, "match ${m.home} vs ${m.away}", langCode, true)
        }
        if (!res.success) toast(res.speakError ?: res.statusLabel) else if (s.source != SourceRank.WIZZI) toast(res.statusLabel)
        return res
    }

    /** Several sources (or the "more" button): the existing picker overlay, one row per source. */
    private suspend fun showSources(m: MergedMatch) {
        val ctx = applicationContext
        val items = m.sources.map { s ->
            val extra = if (m.startMs > 0 && !m.live) MatchTime.clock(m.startMs) else ""
            PickerItem(
                m.home + " - " + m.away,
                SourceSearch.subtitle(ctx, s.source, listOf(s.channelName, extra).filter { it.isNotBlank() }.joinToString(" • "), m.live, false)
            ) { playSource(m, s) }
        }
        PickerHub.show(ctx, getString(R.string.source_pick_title, m.home + " - " + m.away), items, "", langCode)
    }

    // ---- favourite channels ----

    private fun loadFavs() = guarded("favs") {
        val ctx = applicationContext
        val (channels, isFav) = withContext(Dispatchers.IO) {
            val snap = WizziCatalog.getSnapshot(ctx)
            val favs = FavoritesStore.ids(ctx).mapNotNull { id -> snap.liveChannels.firstOrNull { it.id == id } }
            if (favs.isNotEmpty()) favs to true
            else listOf("beIN Sports 1", "beIN Sports 2", "beIN Sports 3", "beIN Sports 4", "MBC 1")
                .mapNotNull { WizziCatalog.findLiveChannel(ctx, it) }.distinctBy { it.id } to false
        }
        // paint at once, add "now: programme" when the guide answers
        rows["favs"]?.set(channels.map { favCard(it, isFav, null) })
        if (channels.isEmpty()) return@guarded
        val nowNext = withContext(Dispatchers.IO) { try { EpgManager.nowNextFor(ctx, channels) } catch (_: Exception) { emptyMap() } }
        if (nowNext.isNotEmpty()) rows["favs"]?.set(channels.map { favCard(it, isFav, nowNext[it.id]?.first?.title) })
    }

    private fun favCard(ch: WizziCatalog.LiveChannel, isFav: Boolean, now: String?): Card {
        val ctx = applicationContext
        return Card(
            K_WIDE, ch.name, poster = ch.icon, kicker = ch.categoryName,
            lines = if (now.isNullOrBlank()) emptyList() else listOf(getString(R.string.home_now_prog, BidiText.isolate(now)))
        ) {
            FavoritesStore.setZapFavorites(ctx, isFav)
            play { XtreamClient.playLiveChannel(ctx, ch) }
        }
    }

    // ---- new and trending ----

    private fun loadNew() = guarded("new") {
        val ctx = applicationContext
        val cards = withContext(Dispatchers.IO) {
            val out = ArrayList<Card>()
            val wizzi = SourceSearch.sourceName(ctx, SourceRank.WIZZI)
            val movies = MovieCatalog.getMovies(ctx).filter { it.poster.isNotEmpty() }
                .sortedByDescending { it.id.toLongOrNull() ?: 0L }.take(8)
            for (m in movies) out.add(Card(K_POSTER, TextNorm.stripYear(m.name), m.year, m.poster, badge = wizzi) { play { resumeMovie(ctx, m) } })
            val snap = WizziCatalog.getSnapshot(ctx)
            for (s in snap.series.filter { it.cover.isNotEmpty() }.sortedByDescending { it.id.toLongOrNull() ?: 0L }.take(6)) {
                out.add(Card(K_POSTER, TextNorm.stripYear(s.name), s.year, s.cover, badge = wizzi) { play { XtreamClient.playSeriesEpisode(ctx, s, null, null, false) } })
            }
            // Oscar: the featured carousel (indexed as "featured"), else the first items of its index
            val oscar = if (AppIndex.hasData(ctx)) AppIndex.load(ctx).filter { it.pkg == PilotSafety.OSCAR && it.kind == "vod" } else emptyList()
            val picks = oscar.filter { it.section == "featured" }.ifEmpty { oscar.take(6) }.take(8)
            val oscarName = SourceSearch.sourceName(ctx, PilotSafety.OSCAR)
            for (e in picks) out.add(Card(K_POSTER, e.title, "", "", badge = oscarName) { pilotApp(PilotSafety.OSCAR, "movie ${e.title}") })
            // the newest film becomes a hero candidate when nothing live / unfinished exists
            newFilm = movies.firstOrNull()
            out
        }
        rows["new"]?.set(cards)
        refreshHero()
    }

    private suspend fun pilotApp(pkg: String, goal: String) {
        val ctx = applicationContext
        val app = withContext(Dispatchers.IO) { AppCatalog.getInstalledApps(ctx) }.firstOrNull { it.packageName == pkg }
        if (app == null) {
            toast(getString(R.string.app_not_found_speak))
            return
        }
        val res = SourceSearch.pilotResult(ctx, app, goal, langCode, true)
        toast(if (res.success) res.statusLabel else res.speakError ?: res.statusLabel)
    }

    // ---- movies / series / settings ----

    private fun dailySeed(): Long = System.currentTimeMillis() / 86_400_000L

    private fun loadMovies() = guarded("movies") {
        val ctx = applicationContext
        val picks = withContext(Dispatchers.IO) {
            val all = MovieCatalog.getMovies(ctx)
            val pool = all.filter { it.verified }.ifEmpty { all }
            pool.shuffled(Random(dailySeed())).take(14)
        }
        val cards = picks.map { m ->
            val sub = listOf(m.year, m.rating.takeIf { it.isNotEmpty() }?.let { "★ $it" }.orEmpty())
                .filter { it.isNotEmpty() }.joinToString(" • ")
            Card(K_POSTER, TextNorm.stripYear(m.name), sub, m.poster) { play { resumeMovie(ctx, m) } }
        }
        rows["movies"]?.set(cards)
    }

    private suspend fun resumeMovie(ctx: Context, m: MovieCatalog.MovieEntry): TvActionExecutor.ExecutionResult {
        val w = WatchStore.get(ctx, WatchStore.movieKey(m.id))
        val pos = if (w != null && !w.finished && w.positionMs >= 60_000L) w.positionMs else 0L
        return XtreamClient.resolveAndPlay(ctx, m, pos)
    }

    private fun loadSeries() = guarded("series") {
        val ctx = applicationContext
        val picks = withContext(Dispatchers.IO) { WizziCatalog.getSnapshot(ctx).series.shuffled(Random(dailySeed() + 7)).take(14) }
        val cards = picks.map { s ->
            val sub = listOf(s.year, s.rating.takeIf { it.isNotEmpty() }?.let { "★ $it" }.orEmpty())
                .filter { it.isNotEmpty() }.joinToString(" • ")
            Card(K_POSTER, TextNorm.stripYear(s.name), sub, s.cover) { play { XtreamClient.playSeriesEpisode(ctx, s, null, null, false) } }
        }
        rows["series"]?.set(cards)
    }

    private fun loadSettings() = guarded("settings") {
        val ctx = applicationContext
        val cards = listOf(
            Card(K_TILE, getString(R.string.home_diagnostics)) { startActivity(Intent(this@HomeActivity, MainActivity::class.java)) },
            Card(K_TILE, getString(R.string.home_refresh_catalog)) {
                toast(getString(R.string.refreshing_catalog))
                withContext(Dispatchers.IO) { WizziCatalog.refreshNow(ctx) }
                loadAll()
            },
            Card(K_TILE, getString(R.string.home_sync_teams)) {
                val n = TeamSync.sync(ctx)
                toast(getString(R.string.home_sync_done, n))
            },
            Card(K_TILE, getString(R.string.home_accessibility)) {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: Exception) {
                    toast(PilotAccessibilityService.COMPONENT)
                }
            }
        )
        rows["settings"]?.set(cards)
    }

    // ------------------------------------------------------------------ search

    private fun runSearch(raw: String) {
        val q = raw.trim()
        if (q.isEmpty()) {
            searchRow.set(emptyList())
            return
        }
        guarded("search") {
            val ctx = applicationContext
            val snap = withContext(Dispatchers.IO) { WizziCatalog.getSnapshot(ctx) }
            val scored = withContext(Dispatchers.Default) {
                val qp = TextNorm.prepare(q)
                val out = ArrayList<Pair<Double, Card>>()
                MovieCatalog.getMovies(ctx).mapNotNull { m ->
                    val sc = TextNorm.scorePrepared(qp, TextNorm.prepare(m.name, stripCandidateYear = true))
                    if (sc > 0) sc to m else null
                }.sortedByDescending { it.first }.take(8).forEach { (sc, m) ->
                    out.add(sc to Card(K_POSTER, TextNorm.stripYear(m.name), getString(R.string.kind_movie), m.poster) { play { resumeMovie(ctx, m) } })
                }
                snap.series.mapNotNull { s ->
                    val sc = TextNorm.scorePrepared(qp, TextNorm.prepare(s.name, stripCandidateYear = true))
                    if (sc > 0) sc to s else null
                }.sortedByDescending { it.first }.take(8).forEach { (sc, s) ->
                    out.add(sc to Card(K_POSTER, TextNorm.stripYear(s.name), getString(R.string.kind_series), s.cover) {
                        play { XtreamClient.playSeriesEpisode(ctx, s, null, null, false) }
                    })
                }
                snap.liveChannels.mapNotNull { ch ->
                    val sc = TextNorm.scorePrepared(qp, TextNorm.prepare(ch.name, expandAliases = false))
                    if (sc > 0) sc to ch else null
                }.sortedByDescending { it.first }.take(6).forEach { (sc, ch) ->
                    out.add(sc to Card(K_POSTER, ch.name, getString(R.string.kind_live), ch.icon, logo = true) {
                        play { XtreamClient.playLiveChannel(ctx, ch) }
                    })
                }
                out.sortedByDescending { it.first }.map { it.second }.take(18)
            }
            if (scored.isEmpty()) {
                searchRow.set(emptyList())
                toast(getString(R.string.home_search_none, q))
            } else {
                searchRow.set(scored, getString(R.string.home_search_results_for, q))
                searchRow.rv.post { searchRow.rv.getChildAt(0)?.requestFocus() }
            }
        }
    }

    companion object {
        private const val TAG = "SmartAssistHome"
        private const val K_POSTER = 0
        private const val K_WIDE = 1
        private const val K_TILE = 2
        private const val POSTER_W = 150
        private const val POSTER_H = 220
        private const val WIDE_W = 260
        private const val WIDE_H = 146
        private const val TILE_W = 200
        private const val TILE_H = 84
        private const val TOP_H = 56
        private const val POSTER_ROW_H = POSTER_H + 66
        private const val WIDE_ROW_H = WIDE_H + 30
        private const val TILE_ROW_H = TILE_H + 30
        private const val HERO_FRACTION = 0.40f
        private const val HERO_IMG_W = 480
    }
}
