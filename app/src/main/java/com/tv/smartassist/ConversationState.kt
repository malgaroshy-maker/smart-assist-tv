package com.tv.smartassist

/**
 * Short-term conversation memory (B1): last 4 turns, a "now playing" record and the last picker list,
 * all valid for 10 minutes. Injected into the system prompt as a compact context block.
 */
object ConversationState {
    private const val TTL_MS = 10L * 60_000L
    private const val MAX_TURNS = 4

    data class Turn(val user: String, val assistant: String, val atMs: Long)

    data class NowPlaying(
        val title: String,
        val type: String,
        val id: String,
        val seriesId: String,
        val season: Int,
        val episode: Int,
        val channel: String,
        val atMs: Long
    )

    /** Snapshot of the built-in player while it is on screen (set by PlayerBus). */
    data class PlayerContext(
        val title: String,
        val mode: String,
        val positionMs: Long,
        val durationMs: Long,
        val paused: Boolean
    )

    @Volatile
    var player: PlayerContext? = null

    private val turns = ArrayDeque<Turn>()

    @Volatile
    var nowPlaying: NowPlaying? = null
        private set

    private var lastList: List<PickerItem> = emptyList()
    private var lastListAt = 0L

    @Synchronized
    fun addTurn(user: String, assistant: String, now: Long = System.currentTimeMillis()) {
        if (user.isBlank()) return
        turns.addLast(Turn(user.take(160), assistant.take(200), now))
        while (turns.size > MAX_TURNS) turns.removeFirst()
    }

    fun setNowPlaying(
        title: String, type: String, id: String = "", seriesId: String = "",
        season: Int = 0, episode: Int = 0, channel: String = "", now: Long = System.currentTimeMillis()
    ) {
        nowPlaying = NowPlaying(title, type, id, seriesId, season, episode, channel, now)
    }

    @Synchronized
    fun setList(items: List<PickerItem>, now: Long = System.currentTimeMillis()) {
        lastList = items
        lastListAt = now
    }

    /** 1-based index into the last shown list, null when expired / out of range. */
    @Synchronized
    fun pickFromList(index: Int, now: Long = System.currentTimeMillis()): PickerItem? {
        if (now - lastListAt > TTL_MS) return null
        return lastList.getOrNull(index - 1)
    }

    @Synchronized
    fun clear() {
        turns.clear()
        nowPlaying = null
        lastList = emptyList()
    }

    @Synchronized
    fun promptBlock(now: Long = System.currentTimeMillis()): String {
        val sb = StringBuilder()
        val np = nowPlaying
        if (np != null && now - np.atMs <= TTL_MS) {
            sb.append("Now playing: ").append(np.title).append(" (").append(np.type)
            if (np.season > 0) sb.append(", season ").append(np.season).append(" episode ").append(np.episode)
            if (np.channel.isNotEmpty()) sb.append(", channel ").append(np.channel)
            sb.append(")\n")
        }
        val pc = player
        if (pc != null) {
            sb.append("Player is in the FOREGROUND: ").append(pc.title).append(" (").append(pc.mode).append(")")
            if (pc.durationMs > 0) {
                sb.append(", position ").append(pc.positionMs / 60_000L).append(" of ")
                    .append(pc.durationMs / 60_000L).append(" min")
            }
            sb.append(if (pc.paused) ", paused" else ", playing")
            sb.append(". Pause/play/seek/subtitle/audio/speed/next-episode commands -> player_control.\n")
        }
        val recent = turns.filter { now - it.atMs <= TTL_MS }
        for (t in recent) {
            sb.append("User: ").append(t.user.replace('\n', ' ')).append('\n')
            if (t.assistant.isNotBlank()) sb.append("Assistant: ").append(t.assistant.replace('\n', ' ')).append('\n')
        }
        if (now - lastListAt <= TTL_MS && lastList.isNotEmpty()) {
            sb.append("Last list shown: ")
            sb.append(lastList.mapIndexed { i, it -> "${i + 1}. ${it.title}" }.joinToString("; "))
            sb.append('\n')
        }
        return sb.toString().trim()
    }
}
