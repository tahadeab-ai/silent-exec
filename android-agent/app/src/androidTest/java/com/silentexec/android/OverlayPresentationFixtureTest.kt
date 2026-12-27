package com.silentexec.android

import android.content.res.Configuration
import android.text.TextUtils
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ThemeMode
import com.silentexec.android.ui.OverlayPresentation
import org.junit.Assert.*
import org.junit.Test

/** Inflates the actual production layouts; does not grant overlays or execute a task. */
class OverlayPresentationFixtureTest {
    @Test
    fun actualFloatingViewsRetainDraftAndAdaptConfirmation() {
        assertEquals("true", InstrumentationRegistry.getArguments().getString("overlayPresentationFixture"))
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val settings = AppSettings(context)
        val oldLanguage = settings.language
        val oldTheme = settings.themeMode
        try {
            inst.runOnMainSync {
                settings.language = "en"
                settings.themeMode = ThemeMode.LIGHT
                val bubble = LayoutInflater.from(OverlayPresentation.visualContext(context))
                    .inflate(R.layout.layout_floating_bubble, null)
                OverlayPresentation.refresh(bubble, context)
                assertEquals(View.LAYOUT_DIRECTION_LTR, bubble.layoutDirection)
                val input = bubble.findViewById<EditText>(R.id.etFloatingCommand)
                input.setText("Review editable fixture")
                bubble.findViewById<View>(R.id.flBubbleIcon).visibility = View.GONE
                bubble.findViewById<View>(R.id.cardMiniConsole).visibility = View.VISIBLE
                settings.language = "ar"
                settings.themeMode = ThemeMode.DARK
                OverlayPresentation.refresh(bubble, context)
                assertEquals(View.LAYOUT_DIRECTION_RTL, bubble.layoutDirection)
                assertEquals("Review editable fixture", input.text.toString())
                assertEquals(
                    OverlayPresentation.visualContext(context).getColor(R.color.overlay_text),
                    input.currentTextColor
                )
                val scaled = context.createConfigurationContext(
                    Configuration(context.resources.configuration).apply { fontScale = 2f }
                )
                OverlayPresentation.refresh(bubble, scaled)
                val expectedSpPixels = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP, 16f,
                    OverlayPresentation.visualContext(scaled).resources.displayMetrics
                )
                assertEquals(expectedSpPixels, input.textSize, 0.1f)
                assertEquals("Review editable fixture", input.text.toString())
                val live = LayoutInflater.from(OverlayPresentation.visualContext(scaled))
                    .inflate(R.layout.layout_floating_pill, null)
                OverlayPresentation.refresh(live, scaled)
                val status = live.findViewById<TextView>(R.id.tvPillStatus)
                val confirm = live.findViewById<LinearLayout>(R.id.llPillConfirmActions)
                confirm.visibility = View.VISIBLE
                assertEquals(LinearLayout.VERTICAL, confirm.orientation)
                assertEquals("سماح", live.findViewById<Button>(R.id.btnPillAllow).text.toString())
                assertEquals("رفض", live.findViewById<Button>(R.id.btnPillDeny).text.toString())
                val action = "Synthetic action. ".repeat(40)
                OverlayPresentation.showStatus(status, scaled, action, confirmation = true)
                assertEquals(OverlayPresentation.wrapStatus(scaled, action).toString(), status.text.toString())
                assertNull(status.ellipsize)
                assertNotNull(status.movementMethod)
                val width = OverlayPresentation.panelWidthPx(scaled, 280)
                live.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                )
                live.layout(0, 0, live.measuredWidth, live.measuredHeight)
                val minTouch = OverlayPresentation.dp(48, scaled.resources.displayMetrics.density)
                for (id in listOf(R.id.btnPillStop, R.id.btnPillAllow, R.id.btnPillDeny)) {
                    val button = live.findViewById<Button>(id)
                    assertTrue("min width $id", button.measuredWidth >= minTouch)
                    assertTrue("min height $id", button.measuredHeight >= minTouch)
                    assertTrue("inside parent $id", button.right <= (button.parent as View).width)
                }
                assertFalse(live.findViewById<Button>(R.id.btnPillStop).contentDescription.isNullOrBlank())
                OverlayPresentation.showStatus(status, scaled, "done", confirmation = false)
                assertEquals(3, status.maxLines)
                assertEquals(TextUtils.TruncateAt.END, status.ellipsize)
                assertNull(status.movementMethod)
            }
        } finally {
            settings.language = oldLanguage
            settings.themeMode = oldTheme
        }
    }
}
