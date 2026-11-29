package com.tv.smartassist

import android.content.Context
import android.content.Intent
import android.media.tv.TvContract
import android.media.tv.TvInputInfo
import android.media.tv.TvInputManager
import android.util.Log

/** Auto-detects HDMI (passthrough) inputs that currently have a device/signal connected (B6). */
object HdmiDetector {
    data class Input(val id: String, val label: String)

    fun connectedInputs(context: Context): List<Input> {
        return try {
            val tim = context.getSystemService(Context.TV_INPUT_SERVICE) as TvInputManager
            tim.tvInputList
                .filter { it.isPassthroughInput && it.type == TvInputInfo.TYPE_HDMI }
                .filter { tim.getInputState(it.id) == TvInputManager.INPUT_STATE_CONNECTED }
                .map { info ->
                    val label = info.loadCustomLabel(context)?.toString()?.takeIf { it.isNotBlank() }
                        ?: info.loadLabel(context)?.toString().orEmpty().ifBlank { info.id }
                    Input(info.id, label)
                }
        } catch (e: Exception) {
            Log.w("SmartAssistHdmi", "detect failed: ${e.message}")
            emptyList()
        }
    }

    fun launch(context: Context, inputId: String): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_VIEW, TvContract.buildChannelUriForPassthroughInput(inputId))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.w("SmartAssistHdmi", "launch failed: ${e.message}")
            false
        }
    }
}
