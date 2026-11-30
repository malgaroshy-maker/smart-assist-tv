package com.tv.smartassist

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Auto-closes pop-ups (modder dialog, ad cards, interstitials) of AYA, Drama Live and Oscar whenever one of them
 * is in front. It is event-driven and short-lived: a window state change of a watched app opens a 20 s scan window,
 * scans are debounced and capped, and nothing runs for any other app. The choice of what to click is
 * [PopupRules] (never an unsafe / link / download / Telegram control).
 * The voice command "وقف إغلاق الإعلانات" switches it off ([setEnabled]).
 */
object PopupWatcher {
    private const val PREFS = "smart_assist_popups"
    private const val KEY_ENABLED = "enabled"
    private const val WINDOW_MS = 20_000L
    private const val SCAN_DELAY_MS = 500L
    private const val MAX_SCANS = 14
    private const val MAX_SAME_CLICK = 3

    @Volatile
    var enabled = true
        private set

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Default)
    private var windowUntil = 0L
    private var scans = 0
    private var lastClickKey = ""
    private var sameClicks = 0
    private var scheduled = false
    private var watchedPkg = ""

    private val scanRunnable = Runnable {
        scheduled = false
        scan()
    }

    fun loadSettings(ctx: Context) {
        enabled = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)
    }

    fun setEnabled(ctx: Context, on: Boolean) {
        enabled = on
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()
        if (!on) stop()
    }

    fun stop() {
        handler.removeCallbacks(scanRunnable)
        scheduled = false
        windowUntil = 0L
    }

    fun onEvent(svc: PilotAccessibilityService, pkg: String, type: Int) {
        val now = SystemClock.uptimeMillis()
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            windowUntil = now + WINDOW_MS
            scans = 0
            sameClicks = 0
            lastClickKey = ""
            watchedPkg = pkg
        } else if (now > windowUntil) {
            return
        }
        if (scans >= MAX_SCANS || scheduled) return
        scheduled = true
        handler.postDelayed(scanRunnable, SCAN_DELAY_MS)
    }

    private fun scan() {
        val svc = PilotAccessibilityService.instance ?: return
        if (!enabled || SystemClock.uptimeMillis() > windowUntil || scans >= MAX_SCANS) return
        // The pilot/indexer handle their own screens; closing things under them wiped typed searches.
        if (AppPilot.isRunning() || AppIndexer.isRunning()) return
        scans++
        val snap = svc.snapshot() ?: return
        val (pkg, tree) = snap
        if (pkg == null || pkg !in PilotSafety.THIRD_PARTY) return
        val pick = PopupRules.pick(pkg, tree.entries) ?: return
        val key = pkg + "|" + pick.entry.label + "|" + pick.entry.viewId
        sameClicks = if (key == lastClickKey) sameClicks + 1 else 1
        lastClickKey = key
        if (sameClicks > MAX_SAME_CLICK) return
        PerfLog.append(svc, "POPUP close '${pick.entry.label.ifEmpty { "#" + pick.entry.viewId }}' rule=${pick.rule} app=$pkg")
        scope.launch {
            UiOps.click(svc, svc, pick.entry)
            // A second pop-up often follows the first (modder dialog, then the ad card).
            handler.post {
                windowUntil = maxOf(windowUntil, SystemClock.uptimeMillis() + 4_000L)
                if (!scheduled) {
                    scheduled = true
                    handler.postDelayed(scanRunnable, 800L)
                }
            }
        }
    }
}
