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
        val test = TestHook.take()
        if (test != null) controller?.startText(test.first, test.second) else controller?.start()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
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
