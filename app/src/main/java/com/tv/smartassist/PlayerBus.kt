package com.tv.smartassist

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.suspendCancellableCoroutine
import java.lang.ref.WeakReference
import kotlin.coroutines.resume

/**
 * Small in-process bridge between the assistant (voice / TEST_TEXT) and the built-in player.
 * Holds only a WeakReference to the active [TvPlayerActivity]; every call is marshalled to the main thread.
 */
object PlayerBus {

    data class Result(val ok: Boolean, val message: String = "")

    private var ref: WeakReference<TvPlayerActivity>? = null
    private val main by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var foreground = false

    fun attach(activity: TvPlayerActivity) {
        ref = WeakReference(activity)
    }

    fun detach(activity: TvPlayerActivity) {
        if (ref?.get() === activity) {
            ref = null
            foreground = false
            ConversationState.player = null
        }
    }

    /** True while a TvPlayerActivity exists and is not finishing. */
    fun isActive(): Boolean = ref?.get()?.let { !it.isFinishing } == true

    /** True between onStart and onStop (the translucent assistant overlay keeps the player "in front"). */
    fun isForeground(): Boolean = foreground && isActive()

    fun setForeground(on: Boolean) {
        foreground = on
        if (!on) ConversationState.player = null
    }

    fun publish(ctx: ConversationState.PlayerContext) {
        if (foreground) ConversationState.player = ctx
    }

    fun parse(param: String): PlayerCommand? = PlayerCommand.parse(param)

    /** "close this app": finishes the player if one is open. */
    fun finishActive() {
        val a = ref?.get() ?: return
        a.runOnUiThread { if (!a.isFinishing) a.finish() }
    }

    /** Runs [cmd] on the main thread and returns its result; null when no player is active. */
    suspend fun send(cmd: PlayerCommand): Result? {
        val activity = ref?.get()?.takeIf { !it.isFinishing } ?: return null
        return suspendCancellableCoroutine { cont ->
            val job = Runnable {
                val r = try {
                    activity.handlePlayerCommand(cmd)
                } catch (e: Exception) {
                    Result(false, e.message.orEmpty())
                }
                if (cont.isActive) cont.resume(r)
            }
            if (Looper.myLooper() === Looper.getMainLooper()) job.run() else main.post(job)
        }
    }
}
