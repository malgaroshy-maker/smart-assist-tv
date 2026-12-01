package com.tv.smartassist

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.Calendar

private suspend fun checkActive() = currentCoroutineContext().ensureActive()

/** Alarm tick (every ~15 min): asks [AppIndexer] whether an idle-time index run is due. */
class IndexReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        try {
            AppIndexer.onTick(context.applicationContext)
        } catch (e: Exception) {
            Log.w("SmartAssistIndex", "tick failed: ${e.message}")
        }
    }
}

/** Reads the device state that [IdlePolicy] needs. */
object IdleProbe {
    fun read(ctx: Context, now: Long = System.currentTimeMillis()): IdlePolicy.Inputs {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return IdlePolicy.Inputs(pm.isInteractive, hour, launcherFrontSince(ctx, now), now)
    }

    private fun homePackages(ctx: Context): Set<String> {
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        @Suppress("DEPRECATION")
        return ctx.packageManager.queryIntentActivities(i, 0).mapNotNull { it.activityInfo?.packageName }.toSet()
    }

    /** Time the launcher came to the front when it is the last resumed app, else 0. */
    private fun launcherFrontSince(ctx: Context, now: Long): Long {
        return try {
            val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val events = usm.queryEvents(now - 60 * 60_000L, now) ?: return 0L
            val ev = UsageEvents.Event()
            var lastPkg: String? = null
            var lastTs = 0L
            while (events.hasNextEvent()) {
                events.getNextEvent(ev)
                if (ev.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                    lastPkg = ev.packageName
                    lastTs = ev.timeStamp
                }
            }
            if (lastPkg != null && lastPkg in homePackages(ctx)) lastTs else 0L
        } catch (_: Exception) {
            0L
        }
    }
}

/**
 * Idle-time indexer: walks the main lists of AYA, Drama Live and Oscar through the accessibility service and
 * stores compact entries in app_index.json (see [AppIndex]). It runs only when [IdlePolicy] says the TV is idle,
 * stops at once on any key press, screen-on, or when the user opens another app, and never clicks unsafe labels.
 * The adb action RUN_INDEX starts it by hand (ignoring the idle rule and the abort-on-input rule).
 */
object AppIndexer {
    private const val TAG = "SmartAssistIndex"
    const val ACTION_TICK = "com.tv.smartassist.alarm.INDEX_TICK"
    private const val RC_TICK = 9102
    private const val TICK_MS = 15L * 60_000L
    private const val APP_BUDGET_MS = 150_000L
    private const val MAX_PAGES = 5

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var job: Job? = null

    @Volatile
    private var forced = false

    fun isRunning() = job?.isActive == true

    fun shortToPkg(s: String?): String? = when (s?.trim()?.lowercase()) {
        null, "" -> null
        "aya", "آية", "اية" -> PilotSafety.AYA
        "drama", "dramalive", "drama_live", "دراما" -> PilotSafety.DRAMA
        "oscar", "أوسكار", "اوسكار" -> PilotSafety.OSCAR
        else -> s.trim()
    }

    // ---- scheduling ----

    private fun tickIntent(ctx: Context, flags: Int): PendingIntent? =
        PendingIntent.getBroadcast(
            ctx.applicationContext, RC_TICK,
            Intent(ctx.applicationContext, IndexReceiver::class.java).setAction(ACTION_TICK),
            flags or PendingIntent.FLAG_IMMUTABLE
        )

    /** Arms the repeating tick (idempotent). The tick itself is cheap: it only reads two timestamps. */
    fun ensureScheduled(ctx: Context) {
        try {
            val am = ctx.applicationContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = tickIntent(ctx, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
            am.setInexactRepeating(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 5 * 60_000L, TICK_MS, pi)
        } catch (e: Exception) {
            Log.w(TAG, "schedule failed: ${e.message}")
        }
    }

    fun onTick(ctx: Context) {
        if (isRunning() || AppPilot.isRunning() || !PilotAccessibilityService.isConnected()) return
        val now = System.currentTimeMillis()
        val next = IdlePolicy.nextJob(AppIndex.lastFullMs(ctx), AppIndex.lastMatchMs(ctx), now)
        if (next == IdlePolicy.Job.NONE) return
        if (!IdlePolicy.isIdle(IdleProbe.read(ctx, now))) return
        start(ctx, force = false, onlyPkg = null, matchesOnly = next == IdlePolicy.Job.MATCHES)
    }

    // ---- control ----

    /** Any key / input while an idle run is active: stop immediately. */
    fun onUserInput(reason: String) {
        if (!isRunning() || forced) return
        Log.i(TAG, "index run stopped: $reason")
        job?.cancel(CancellationException(reason))
    }

    fun cancelIfRunning(reason: String) {
        if (isRunning()) {
            Log.i(TAG, "index run cancelled: $reason")
            job?.cancel(CancellationException(reason))
        }
    }

    private fun installed(ctx: Context, pkg: String) = ctx.packageManager.getLaunchIntentForPackage(pkg) != null ||
        ctx.packageManager.getLeanbackLaunchIntentForPackage(pkg) != null

    /** Starts a run; returns the job (null when it could not start). */
    fun start(ctx: Context, force: Boolean, onlyPkg: String?, matchesOnly: Boolean): Job? {
        val appCtx = ctx.applicationContext
        if (isRunning()) return job
        if (AppPilot.isRunning() || !PilotAccessibilityService.isConnected()) {
            Log.w(TAG, "index not started: pilot busy or accessibility service off")
            return null
        }
        val targets = (if (onlyPkg != null) listOf(onlyPkg) else PilotSafety.THIRD_PARTY).filter { it in PilotSafety.THIRD_PARTY && installed(appCtx, it) }
        if (targets.isEmpty()) return null
        forced = force
        job = scope.launch { run(appCtx, targets, force, matchesOnly, onlyPkg != null) }
        return job
    }

    private suspend fun run(ctx: Context, targets: List<String>, force: Boolean, matchesOnly: Boolean, single: Boolean) {
        val svc = PilotAccessibilityService.instance ?: return
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "smartassist:index")
        val screenOn = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) = onUserInput("screen on")
        }
        val t0 = System.currentTimeMillis()
        PilotAccessibilityService.indexing = true
        try {
            wake.acquire(25 * 60_000L)
            if (!force) {
                svc.setKeyWatch(true)
                ctx.registerReceiver(screenOn, IntentFilter(Intent.ACTION_SCREEN_ON))
            }
            PerfLog.append(ctx, "INDEX start apps=${targets.size} matchesOnly=$matchesOnly force=$force")
            for (pkg in targets) {
                checkActive()
                val s = Session(ctx, svc, pkg, force)
                val before = System.currentTimeMillis()
                val ok = try {
                    when (pkg) {
                        PilotSafety.AYA -> indexAya(s, matchesOnly)
                        PilotSafety.DRAMA -> if (matchesOnly) true else indexDrama(s)
                        PilotSafety.OSCAR -> indexOscar(s, matchesOnly)
                        else -> true
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "index $pkg failed: ${Redact.text(e.message)}")
                    false
                }
                PerfLog.append(ctx, "INDEX $pkg ok=$ok in ${System.currentTimeMillis() - before}ms total=${AppIndex.load(ctx).count { it.pkg == pkg }}")
            }
            if (!single) {
                val now = System.currentTimeMillis()
                if (matchesOnly) AppIndex.markMatches(ctx, now) else AppIndex.markFull(ctx, now)
            }
            PerfLog.append(ctx, "INDEX done in ${System.currentTimeMillis() - t0}ms")
        } catch (e: CancellationException) {
            PerfLog.append(ctx, "INDEX stopped: ${e.message}")
            throw e
        } finally {
            PilotAccessibilityService.indexing = false
            svc.setKeyWatch(false)
            try { if (!force) ctx.unregisterReceiver(screenOn) } catch (_: Exception) {}
            try { if (wake.isHeld) wake.release() } catch (_: Exception) {}
            forced = false
            svc.home()
            // Fully close the apps this run opened: left in the background they hold video memory, and three of them
            // together exhausted the TV's graphics pool (screen freeze). Skip any the user is now watching.
            withContext(NonCancellable) {
                try {
                    // home() is asynchronous: wait until the scanned app has left the front before deciding.
                    var fg = svc.foregroundPackage()
                    val t0 = System.currentTimeMillis()
                    while (fg in targets && System.currentTimeMillis() - t0 < 4_000L) {
                        delay(400)
                        fg = svc.foregroundPackage()
                    }
                    AppStopper.forceStop(ctx, targets.filter { it != fg })
                } catch (e: Exception) {
                    Log.w(TAG, "close after index failed: ${e.message}")
                }
            }
        }
    }

    // ---- per-app scans ----

    /** One app's scanning helper: fresh launch, guarded snapshots, selector clicks, scrolling collection. */
    private class Session(val ctx: Context, val svc: PilotAccessibilityService, val pkg: String, val force: Boolean) {
        val startedAt = System.currentTimeMillis()
        val now = System.currentTimeMillis()
        val spinner = Health.spinnerWatch()

        fun overBudget() = System.currentTimeMillis() - startedAt > APP_BUDGET_MS

        suspend fun launch(): Boolean {
            val intent = AppCatalog.buildLaunchIntent(ctx, pkg) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            PilotAccessibilityService.markChange()
            ctx.startActivity(intent)
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 12_000L) {
                checkActive()
                if (svc.foregroundPackage() == pkg) {
                    UiOps.settle()
                    delay(2_500) // pop-ups arrive late; the pop-up closer handles them
                    UiOps.settle()
                    return true
                }
                delay(500)
            }
            return false
        }

        /** Snapshot of the target app; null when something else is in front (an ad opened a downloader, the user left...). */
        suspend fun snap(): PilotTree.Result? {
            checkActive()
            val (fg, tree) = svc.snapshot() ?: return null
            if (fg == pkg) return tree
            if (fg != null && fg != ctx.packageName) {
                if (!force && !PilotSafety.UNSAFE_PKG.containsMatchIn(fg) && fg !in PilotSafety.THIRD_PARTY) {
                    throw CancellationException("user opened $fg")
                }
                svc.back()
                delay(700)
            }
            return null
        }

        suspend fun click(sel: Selector, timeoutMs: Long = 4_000L, vars: Map<String, String> = emptyMap()): Boolean {
            val f = UiOps.waitFind(sel, vars, timeoutMs, null)
            val e = (f as? UiOps.Found.Hit)?.entry ?: return false
            if (PilotSafety.isUnsafeLabel(e.label) || PilotSafety.isUnsafeLabel(e.text) || PilotSafety.isUnsafeLabel(e.desc)) return false
            UiOps.click(ctx, svc, e)
            UiOps.settle()
            delay(700)
            return true
        }

        /** Scrolls through the current list collecting [extract] results until a page adds nothing new. */
        suspend fun <T> collect(pages: Int = MAX_PAGES, extract: (PilotTree.Result) -> List<T>): List<T> {
            val out = LinkedHashSet<T>()
            repeat(pages) {
                if (overBudget()) return@repeat
                val tree = snap() ?: return out.toList()
                val before = out.size
                out.addAll(extract(tree))
                if (it > 0 && out.size == before) return out.toList()
                UiOps.scrollFirst(ctx, svc, tree, true)
                UiOps.settle()
                delay(600)
            }
            return out.toList()
        }

        suspend fun matchCards(pages: Int = 4): List<MatchCards.Card> = collect(pages) { MatchCards.parse(it.entries) }

        /** True once the list shows content; false (and the app marked down) after 20 s of spinner only / an error text. */
        suspend fun waitListLoaded(minEntries: Int = 8): Boolean {
            val t0 = System.currentTimeMillis()
            spinner.reset()
            while (System.currentTimeMillis() - t0 < 45_000L) {
                val tree = snap()
                if (tree != null) {
                    if (Health.looksLikeError(tree.entries.map { it.label })) {
                        Health.markAppDown(pkg)
                        return false
                    }
                    if (tree.entries.size >= minEntries && !tree.progress) return true
                    if (spinner.observe(Health.isSpinnerOnly(tree.progress, tree.entries.size), System.currentTimeMillis())) {
                        Health.markAppDown(pkg)
                        PerfLog.append(ctx, "INDEX $pkg list stuck on a spinner -> app marked down")
                        return false
                    }
                }
                delay(700)
            }
            return false
        }

        fun matchEntries(cards: List<MatchCards.Card>, section: String) =
            cards.map { IndexEntry(it.title, "match", pkg, section, it.time, it.live, it.finished, now) }

        fun titleEntries(titles: List<String>, kind: String, section: String) =
            titles.map { IndexEntry(it, kind, pkg, section, addedMs = now) }

        fun save(kinds: Set<String>, fresh: List<IndexEntry>) {
            if (fresh.isEmpty()) return // keep the old entries when a scan found nothing
            AppIndex.replace(ctx, pkg, kinds, fresh)
        }
    }

    private suspend fun indexAya(s: Session, matchesOnly: Boolean): Boolean {
        if (!s.launch()) return false
        // Home = today's matches.
        s.save(setOf("match"), s.matchEntries(s.matchCards(), "home"))
        if (matchesOnly) return true
        // Films and series: the first pages of the list (the list sometimes spins forever: that marks AYA down).
        if (!s.click(Selector(text = "ومسلسلات|مسلسلات", clickable = true))) return false
        if (!s.waitListLoaded()) return false
        val titles = s.collect { TitleCollector.titles(it.entries) }
        s.save(setOf("vod"), s.titleEntries(titles, "vod", "lists"))
        return true
    }

    private val DRAMA_TABS = listOf("الأكثر مشاهدة", "ليبيا", "مباريات مباشر", "الوان", "شاهد", "رياضة", "ترفيه عربي", "أخبار", "أطفال")

    private suspend fun indexDrama(s: Session): Boolean {
        if (!s.launch()) return false
        val tabNames = DRAMA_TABS.map { TextNorm.normalize(it, expandAliases = false) }.toSet() +
            setOf(TextNorm.normalize("المفضلة", expandAliases = false))
        val all = ArrayList<IndexEntry>()
        for (tab in DRAMA_TABS) {
            checkActive()
            if (s.overBudget()) break
            val before = s.snap() ?: continue
            val tabNode = SelectorMatcher.find(Selector(text = tab), before.entries, emptyMap(), before.width, before.height) ?: continue
            if (PilotSafety.isUnsafeLabel(tabNode.label)) continue
            UiOps.click(s.ctx, s.svc, tabNode)
            UiOps.settle()
            delay(900)
            val below = tabNode.bottom
            val titles = s.collect(4) { tree ->
                TitleCollector.titles(tree.entries.filter { it.top >= below }, exclude = tabNames)
            }
            all += s.titleEntries(titles, "live", tab)
        }
        s.save(setOf("live"), all)
        return all.isNotEmpty()
    }

    private suspend fun oscarMenu(s: Session, n: Int): Boolean =
        s.click(Selector(region = "right", clickable = true, nth = n))

    private suspend fun indexOscar(s: Session, matchesOnly: Boolean): Boolean {
        if (!s.launch()) return false
        val matches = ArrayList<IndexEntry>()
        // Home: the row of today's match cards.
        var featured: List<String> = emptyList()
        s.snap()?.let { tree ->
            matches += s.matchEntries(MatchCards.parse(tree.entries.filter { it.centerX < tree.width * 0.82 }), "home")
            // The featured carousel (upper part of the home page) feeds the "new and trending" row of Smart Assist Home.
            val matchWords = matches.flatMap { it.title.split(" - ") }.map { TextNorm.normalize(it, expandAliases = false) }.toSet()
            featured = TitleCollector.titles(
                tree.entries.filter { it.centerX < tree.width * 0.82 && it.centerY < tree.height * 0.6 }, exclude = matchWords
            ).take(8)
        }
        // Football section.
        if (oscarMenu(s, 6)) matches += s.matchEntries(s.matchCards(3), "football")
        s.save(setOf("match"), matches.distinctBy { it.title })
        if (matchesOnly) return true
        if (oscarMenu(s, 5)) {
            val t = s.collect { tree -> TitleCollector.titles(tree.entries.filter { it.centerX < tree.width * 0.82 }) }
            s.save(setOf("live"), s.titleEntries(t, "live", "live"))
        }
        val vod = ArrayList<IndexEntry>()
        vod += s.titleEntries(featured, "vod", "featured")
        for ((n, section) in listOf(3 to "movies", 2 to "series")) {
            if (!oscarMenu(s, n)) continue
            val t = s.collect(3) { tree -> TitleCollector.titles(tree.entries.filter { it.centerX < tree.width * 0.82 }) }
            vod += s.titleEntries(t, "vod", section)
        }
        s.save(setOf("vod"), vod.distinctBy { TextNorm.normalize(it.title, expandAliases = false) })
        return true
    }
}
