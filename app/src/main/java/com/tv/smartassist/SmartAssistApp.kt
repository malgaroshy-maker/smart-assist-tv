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

    override fun onTerminate() {
        tts.shutdown()
        super.onTerminate()
    }
}
