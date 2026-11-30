package com.tv.smartassist

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager

/**
 * Translucent bottom-anchored overlay activity for ACTION_ASSIST, VOICE_COMMAND,
 * and direct test launches.
 */
class AssistActivity : Activity() {

    private var controller: AssistantController? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.overlay_assistant)

        window?.apply {
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
            setGravity(Gravity.BOTTOM)
        }

        val root = findViewById<android.view.View>(R.id.overlay_root)
        controller = AssistantController(this, root) {
            finish()
        }
        launchFlow()
    }

    private fun launchFlow() {
        // A picker handed over by Home or by the pilot fallback (items travel through PickerHub, not the intent).
        val token = intent?.getStringExtra(PickerHub.EXTRA_TOKEN)
        if (token != null) {
            intent?.removeExtra(PickerHub.EXTRA_TOKEN)
            val payload = PickerHub.take(token)
            if (payload != null) {
                controller?.showExternalPicker(payload.title, payload.items, payload.spoken, payload.language)
                return
            }
        }
        val test = TestHook.take()
        if (test != null) controller?.startText(test.first, test.second) else controller?.start()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        launchFlow()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (controller?.handleKeyEvent(keyCode, event) == true) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        controller?.destroy()
        controller = null
        super.onDestroy()
    }
}
