package com.silentexec.android.exec

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout

/**
 * Test APK only. The activity owns its entire synthetic view tree; it does
 * not query other applications, receive real user data, or perform actions.
 */
class ReadinessProbeActivity : Activity() {
    private val timer = Handler(Looper.getMainLooper())
    private lateinit var container: LinearLayout
    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action != PROBE_ACTION) {
            finish()
            return
        }
        container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        setContentView(container)
        replaceControl("Fixture transition 0")
        // Cleanup even if the runner fails. No persistent task or data.
        timer.postDelayed({ finish() }, 5_000L)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || started || !::container.isInitialized) return
        started = true
        // Natural node replacement/content events, not injected accessibility
        // events. Rapid changes model a screen settling after a transition.
        for (step in 1..8) {
            timer.postDelayed({
                replaceControl(if (step == 8) FINAL_LABEL else "Fixture transition ${step}")
            }, step * 80L)
        }
    }

    private fun replaceControl(label: String) {
        val button = Button(this).apply {
            text = label
            isClickable = true
            // No listener: the experiment never dispatches a click.
        }
        container.removeAllViews()
        container.addView(button, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    override fun onDestroy() {
        timer.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        const val PROBE_ACTION = "com.silentexec.android.test.READINESS_PROBE"
        const val FINAL_LABEL = "Fixture stable"
    }
}
