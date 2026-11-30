package com.tv.smartassist

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Lets [AppPilot] read the active window and act on its nodes. It is idle unless a pilot task ([active]), an
 * index run ([indexing]) or a pop-up window of AYA / Drama Live / Oscar is active, and keeps no reference to any node tree: every call fetches the root, serializes or acts, and recycles.
 *
 * dispatchGesture is deliberately not used (this TV's firmware ignores gesture taps); coordinate taps go
 * through LocalAdb ("input tap").
 */
class PilotAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        PopupWatcher.loadSettings(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (active || indexing) lastChangeMs = SystemClock.uptimeMillis()
        // Pop-up closing: only for the three apps in front, only for a short window after they appear.
        val ev = event ?: return
        if (PopupWatcher.enabled) {
            val pkg = ev.packageName?.toString() ?: return
            if (pkg in PilotSafety.THIRD_PARTY) PopupWatcher.onEvent(this, pkg, ev.eventType)
        }
    }

    /** Only delivered while the indexer asked for key events: any key press stops an idle-time index run at once. */
    override fun onKeyEvent(event: android.view.KeyEvent?): Boolean {
        if (indexing) AppIndexer.onUserInput("key")
        return false
    }

    /** Turns key filtering on only while an index run is active (the service sees no keys otherwise). */
    fun setKeyWatch(on: Boolean) {
        try {
            val info = serviceInfo ?: return
            info.flags = if (on) info.flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            else info.flags and android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS.inv()
            serviceInfo = info
        } catch (_: Exception) {
        }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        active = false
        indexing = false
        PopupWatcher.stop()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ---- reading ----

    private class AxNode(private val info: AccessibilityNodeInfo) : UiNode {
        private val rect = Rect().also { info.getBoundsInScreen(it) }
        override val className: String get() = info.className?.toString().orEmpty()
        override val text: String? get() = info.text?.toString()
        override val contentDescription: String? get() = info.contentDescription?.toString()
        override val viewId: String? get() = info.viewIdResourceName
        override val clickable: Boolean get() = info.isClickable
        override val focusable: Boolean get() = info.isFocusable
        override val editable: Boolean get() = info.isEditable
        override val scrollable: Boolean get() = info.isScrollable
        override val visible: Boolean get() = info.isVisibleToUser
        override val left: Int get() = rect.left
        override val top: Int get() = rect.top
        override val right: Int get() = rect.right
        override val bottom: Int get() = rect.bottom
        override val childCount: Int get() = info.childCount
        override fun child(index: Int): UiNode? = info.getChild(index)?.let { AxNode(it) }

        @Suppress("DEPRECATION")
        override fun release() {
            try { info.recycle() } catch (_: Exception) {}
        }
    }

    /** Package of the active window (null when unavailable). */
    fun foregroundPackage(): String? {
        val root = rootInActiveWindow ?: return null
        val p = root.packageName?.toString()
        @Suppress("DEPRECATION")
        try { root.recycle() } catch (_: Exception) {}
        return p
    }

    /** Numbered snapshot of the active window, or null when there is none. */
    /** Topmost application window (dialogs and popups are separate windows), else the active window. */
    private fun topRoot(): AccessibilityNodeInfo? {
        try {
            val app = windows
                .filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                .maxByOrNull { it.layer }
            app?.root?.let { return it }
        } catch (_: Exception) {
        }
        return rootInActiveWindow
    }

    fun snapshot(): Pair<String?, PilotTree.Result>? {
        val root = topRoot() ?: return null
        val pkg = root.packageName?.toString()
        val node = AxNode(root)
        return try {
            pkg to PilotTree.serialize(node)
        } finally {
            node.release()
        }
    }

    // ---- acting ----

    /** Walks [path] from the live root; the caller must recycle the result. */
    private fun resolve(path: List<Int>): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo = topRoot() ?: return null
        for (idx in path) {
            val next = cur.getChild(idx)
            recycle(cur)
            cur = next ?: return null
        }
        return cur
    }

    @Suppress("DEPRECATION")
    private fun recycle(n: AccessibilityNodeInfo?) {
        try { n?.recycle() } catch (_: Exception) {}
    }

    /** ACTION_CLICK on the node or its nearest clickable ancestor. Returns false when nothing accepted it. */
    fun click(entry: PilotTree.Entry): Boolean {
        var node = resolve(entry.path) ?: return false
        var hops = 0
        while (hops < 8) {
            if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                recycle(node)
                return true
            }
            val parent = node.parent
            recycle(node)
            node = parent ?: return false
            hops++
        }
        recycle(node)
        return false
    }

    /** ACTION_FOCUS on the node (D-pad apps), nearest focusable ancestor if the node itself is not. */
    fun focus(entry: PilotTree.Entry): Boolean {
        var node = resolve(entry.path) ?: return false
        var hops = 0
        while (hops < 8) {
            if (node.isFocusable && node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
                recycle(node)
                return true
            }
            val parent = node.parent
            recycle(node)
            node = parent ?: return false
            hops++
        }
        recycle(node)
        return false
    }

    fun setText(entry: PilotTree.Entry, text: String): Boolean {
        val node = resolve(entry.path) ?: return false
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } finally {
            recycle(node)
        }
    }

    /** ACTION_SCROLL_FORWARD / BACKWARD on the node or its nearest scrollable ancestor. */
    fun scroll(entry: PilotTree.Entry, forward: Boolean): Boolean {
        var node = resolve(entry.path) ?: return false
        var hops = 0
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        while (hops < 8) {
            if (node.isScrollable && node.performAction(action)) {
                recycle(node)
                return true
            }
            val parent = node.parent
            recycle(node)
            node = parent ?: return false
            hops++
        }
        recycle(node)
        return false
    }

    fun back(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun home(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    companion object {
        const val COMPONENT = "com.tv.smartassist/.PilotAccessibilityService"

        @Volatile
        var instance: PilotAccessibilityService? = null
            private set

        /** True only while a pilot task runs; the service ignores events otherwise. */
        @Volatile
        var active = false

        /** True while the idle-time indexer is running (the service tracks screen changes for it). */
        @Volatile
        var indexing = false

        @Volatile
        var lastChangeMs = 0L

        fun isConnected() = instance != null

        fun markChange() {
            lastChangeMs = SystemClock.uptimeMillis()
        }

        /** The adb commands that enable the service without dropping the services that are already enabled. */
        fun enableCommands(): String =
            "adb shell settings get secure enabled_accessibility_services  # then append \":$COMPONENT\" and run:  " +
                "adb shell settings put secure enabled_accessibility_services \"<existing>:$COMPONENT\" && " +
                "adb shell settings put secure accessibility_enabled 1"

        fun isEnabledInSettings(context: Context): Boolean {
            val v = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            return v.split(':').any { it.equals(COMPONENT, true) || it.equals("com.tv.smartassist/com.tv.smartassist.PilotAccessibilityService", true) }
        }
    }
}
