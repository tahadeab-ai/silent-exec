package com.silentexec.android

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/** Native Views in the instrumentation APK, not a YouTube impersonation. */
class YouTubeCompoundSyntheticActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showHome()
    }
    private fun id(name: String): Int = resources.getIdentifier("yt_fixture_$name", "id", packageName)
        .also { check(it != 0) }
    private fun layout(name: String? = null) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        if (name != null) id = this@YouTubeCompoundSyntheticActivity.id(name)
    }
    private fun button(key: String, label: String, action: () -> Unit) = Button(this).apply {
        id = this@YouTubeCompoundSyntheticActivity.id(key)
        text = label
        isAllCaps = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        setOnClickListener { action() }
    }
    private fun label(key: String, textValue: String) = TextView(this).apply {
        id = this@YouTubeCompoundSyntheticActivity.id(key)
        text = textValue
        textSize = 18f
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }
    private fun field(value: String) = EditText(this).apply {
        id = this@YouTubeCompoundSyntheticActivity.id("query")
        setSingleLine(true)
        setText(value)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }
    private fun showHome() {
        setContentView(layout().apply {
            addView(button("search", "Search fixture") { showSearch() })
        })
    }
    private fun showSearch() {
        val query = field("")
        setContentView(layout().apply {
            addView(query)
            addView(button("submit", "Submit fixture query") { showResults(query.text.toString()) })
        })
        // Keep the search field accessible without letting IME obscure results.
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
    }
    private fun showResults(queryText: String) {
        val query = field(queryText)
        setContentView(layout().apply {
            addView(query)
            addView(label("top", "Synthetic first results"))
            addView(layout("results").apply {
                if (queryText == "ambiguous") addView(label("unknown", "Unknown row"))
                if (queryText != "none") {
                    addView(label("ad", "Sponsored"))
                    addView(button("video", "Synthetic first video") { showPlayer("Synthetic first video", queryText == "adplay") })
                    addView(button("video", "Synthetic second video") { showPlayer("Synthetic second video", false) })
                }
            })
            addView(button("home", "Return home") { showHome() })
        })
    }
    private fun showPlayer(title: String, ad: Boolean) {
        setContentView(layout("player").apply {
            addView(label("title", title))
            if (ad) addView(label("player_ad", "Sponsored playback"))
            addView(button("home", "Return home") { showHome() })
        })
    }
}
