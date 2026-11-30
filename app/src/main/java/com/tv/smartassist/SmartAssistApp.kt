package com.tv.smartassist

import android.app.Application
import android.os.Handler
import android.os.Looper

/**
 * Pre-warms AppCatalog, local GoogleTtsService, and OkHttp DNS/TLS pool on startup
 * so pressing the remote Mic button has minimal bind delay.
 */
class SmartAssistApp : Application() {

    val tts: TtsSpeaker by lazy { TtsSpeaker(this) }

    override fun onCreate() {
        super.onCreate()
        AppCatalog.warmUp(this)
        WizziCatalog.warmUp(this)
        EpgManager.warmUp(this)
        MovieCatalog.warmUp(this)
        TeamSync.ensureScheduled(this)
        AppIndexer.ensureScheduled(this)
        PopupWatcher.loadSettings(this)
        GeminiClient.warmUp()
        Handler(Looper.getMainLooper()).post { tts }
        // After standby the Wi-Fi reconnects and pooled sockets are dead: reset them when the screen comes back.
        registerReceiver(object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, i: android.content.Intent?) {
                GeminiClient.resetConnections()
            }
        }, android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_SCREEN_ON)
            addAction(android.content.Intent.ACTION_USER_PRESENT)
        })
        // Same on any network change (Wi-Fi reconnect).
        try {
            val cm = getSystemService(android.net.ConnectivityManager::class.java)
            cm.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) { GeminiClient.resetConnections() }
            })
        } catch (_: Exception) {
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Drop heavy in-memory catalogs; they reload from the disk cache on demand (A4)
        if (level == TRIM_MEMORY_RUNNING_LOW || level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_BACKGROUND) {
            WizziCatalog.trim()
            MovieCatalog.trim()
            PosterCache.clear()
            AppIndex.trim()
            RecipeStore.trim()
        }
    }

    override fun onTerminate() {
        tts.shutdown()
        super.onTerminate()
    }
}
