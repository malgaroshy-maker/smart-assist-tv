package com.tv.smartassist

import android.content.Context
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.view.KeyEvent
import android.view.View

/**
 * Provides AssistantSession instances when Android TV triggers the assistant button.
 */
class AssistantSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return AssistantSession(this)
    }
}

class AssistantSession(context: Context) : VoiceInteractionSession(context) {

    private var controller: AssistantController? = null

    override fun onCreateContentView(): View {
        val view = layoutInflater.inflate(R.layout.overlay_assistant, null)
        controller = AssistantController(context, view) {
            finish()
        }
        return view
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        controller?.start()
    }

    override fun onHide() {
        super.onHide()
        controller?.cancelAndDismiss()
    }

    override fun onDestroy() {
        controller?.destroy()
        controller = null
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (controller?.handleKeyEvent(keyCode, event) == true) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
