package com.tv.smartassist

import android.os.Bundle
import android.service.voice.VoiceInteractionService

/**
 * Registers Smart Assist as the system's default VoiceInteractionService on Android TV.
 */
class AssistantVoiceInteractionService : VoiceInteractionService() {

    override fun onLaunchVoiceAssistFromKeyguard() {
        showSession(Bundle(), 0)
    }
}
