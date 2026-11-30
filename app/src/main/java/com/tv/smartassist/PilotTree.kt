package com.tv.smartassist

/** Minimal view of an accessibility node so the serializer can be unit tested with a fake tree. */
interface UiNode {
    val className: String
    val text: String?
    val contentDescription: String?
    val viewId: String?
    val clickable: Boolean
    val focusable: Boolean
    val editable: Boolean
    val scrollable: Boolean
    val visible: Boolean
    val left: Int
    val top: Int
    val right: Int
    val bottom: Int
    val childCount: Int
    fun child(index: Int): UiNode?

    /** Called after the serializer is done with a node (AccessibilityNodeInfo.recycle on old APIs). */
    fun release() {}
}

/** Compact, numbered text rendering of the visible UI for the pilot's LLM. */
object PilotTree {

    /** A numbered node. [path] = child indices from the root, used to find the live node again. */
    data class Entry(
        val n: Int,
        val path: List<Int>,
        val label: String,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        /** Raw node data kept for recipe selectors (label above is only the display text). */
        val text: String = "",
        val desc: String = "",
        val viewId: String = "",
        val cls: String = "",
        val focusable: Boolean = false
    ) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
    }

    /**
     * [progress] = a ProgressBar is visible (a list that is still loading). [width]/[height] = the root bounds,
     * used by region selectors ("right bar").
     */
    data class Result(
        val lines: List<String>,
        val entries: List<Entry>,
        val truncated: Boolean,
        val progress: Boolean = false,
        val width: Int = 0,
        val height: Int = 0
    )

    fun shortClass(name: String): String = name.substringAfterLast('.').ifEmpty { "View" }

    fun cleanLabel(raw: String?, max: Int): String {
        val t = raw.orEmpty().replace('\n', ' ').replace('\r', ' ').replace('|', '/').trim()
        return if (t.length > max) t.take(max - 1).trimEnd() + "…" else t
    }

    private fun flags(n: UiNode): String {
        val sb = StringBuilder()
        if (n.clickable) sb.append('C')
        if (n.focusable) sb.append('F')
        if (n.editable) sb.append('E')
        if (n.scrollable) sb.append('S')
        return if (sb.isEmpty()) "-" else sb.toString()
    }

    /**
     * Depth-first, pre-order. Invisible subtrees are skipped; a node is listed when it has a label or can be
     * clicked / edited / scrolled. Lines look like `3|Button|Matches|CF|120,40,360,100`.
     */
    fun serialize(root: UiNode, maxLines: Int = 120, maxText: Int = 40): Result {
        val lines = ArrayList<String>()
        val entries = ArrayList<Entry>()
        var truncated = false
        var progress = false

        fun visit(node: UiNode, path: List<Int>) {
            if (!node.visible) return
            if (entries.size >= maxLines) {
                truncated = true
                return
            }
            val label = cleanLabel(
                node.text?.takeIf { it.isNotBlank() }
                    ?: node.contentDescription?.takeIf { it.isNotBlank() }
                    ?: node.viewId?.substringAfter(":id/")?.takeIf { it.isNotBlank() && (node.clickable || node.editable) }
                        ?.let { "#$it" },
                maxText
            )
            if (node.className.contains("ProgressBar")) progress = true
            // Unlabeled focusable leaves are D-pad icon buttons (e.g. a side menu of icons): keep them reachable.
            val listed = label.isNotEmpty() || node.clickable || node.editable || node.scrollable ||
                (node.focusable && node.childCount == 0)
            if (listed) {
                val n = entries.size + 1
                entries.add(
                    Entry(
                        n, path, label, node.clickable, node.editable, node.scrollable,
                        node.left, node.top, node.right, node.bottom,
                        node.text.orEmpty().trim(), node.contentDescription.orEmpty().trim(),
                        node.viewId?.substringAfter(":id/").orEmpty(), shortClass(node.className), node.focusable
                    )
                )
                lines.add("$n|${shortClass(node.className)}|$label|${flags(node)}|${node.left},${node.top},${node.right},${node.bottom}")
            }
            for (i in 0 until node.childCount) {
                val c = node.child(i) ?: continue
                try {
                    visit(c, path + i)
                } finally {
                    c.release()
                }
                if (truncated) break
            }
        }

        visit(root, emptyList())
        return Result(lines, entries, truncated, progress, root.right - root.left, root.bottom - root.top)
    }
}
