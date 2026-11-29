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
        GeminiClient.warmUp()
        Handler(Looper.getMainLooper()).post { tts }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Drop heavy in-memory catalogs; they reload from the disk cache on demand (A4)
        if (level == TRIM_MEMORY_RUNNING_LOW || level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_BACKGROUND) {
            WizziCatalog.trim()
            MovieCatalog.trim()
            PosterCache.clear()
        }
    }

    override fun onTerminate() {
        tts.shutdown()
        super.onTerminate()
    }
}
