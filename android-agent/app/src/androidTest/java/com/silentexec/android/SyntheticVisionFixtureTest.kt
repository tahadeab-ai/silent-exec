package com.silentexec.android

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyntheticVisionFixtureTest {
    @Test
    fun fixtureDistinguishesAccessibilityAndVisualTargetsInBothDirections() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as MainActivity
        try {
            listOf(false, true).forEach { arabic ->
                var fixture: Fixture? = null
                inst.runOnMainSync {
                    fixture = Fixture(activity, arabic).also { activity.setContentView(it.root) }
                }
                inst.waitForIdleSync()
                inst.runOnMainSync {
                    val f = checkNotNull(fixture)
                    val first = f.bounds(f.target)
                    val second = f.bounds(f.distractor)
                    assertFalse(Rect.intersects(first, second))
                    f.assertFixtureOnlyPixels(first, second)
                    Log.i("SyntheticVisionFixture", "SILENTEXEC_VISION_RENDER locale=" + if (arabic) "ar" else "en")
                    assertTrue(if (arabic) first.centerX() > second.centerX()
                        else first.centerX() < second.centerX())
                    assertTrue(f.exposed.isImportantForAccessibility)
                    assertTrue(f.exposed.id != View.NO_ID)
                    assertEquals(f.ambiguousA.text, f.ambiguousB.text)
                    assertFalse(f.target.isImportantForAccessibility)
                    assertFalse(f.distractor.isImportantForAccessibility)
                    assertNull(f.exposed.contentDescription)
                    val absent = ArrayList<View>()
                    f.root.findViewsWithText(absent, "NONEXISTENT-201",
                        View.FIND_VIEWS_WITH_TEXT or View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                    assertTrue(absent.isEmpty())
                }
            }
        } finally {
            inst.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun fixtureCompletionRequiresObservedIntermediateStateAndExactToken() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val activity = inst.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as MainActivity
        try {
            inst.runOnMainSync {
                val f = Fixture(activity, arabic = true)
                activity.setContentView(f.root)
                assertEquals("home", f.state)
                f.confirm.performClick()
                assertNull(f.confirmedToken)
                assertEquals("home", f.state)
                f.exposed.performClick()
                assertEquals("details", f.state)
                assertEquals("FIX-729", f.code.text.toString())
                assertNull(f.confirmedToken)
                f.confirm.performClick()
                assertEquals("details", f.state)
                assertEquals("FIX-729", f.confirmedToken)
            }
        } finally {
            inst.runOnMainSync { activity.finish() }
        }
    }

    private class Fixture(activity: MainActivity, arabic: Boolean) {
        private val scale = activity.resources.displayMetrics.density
        private fun dp(v: Int) = (v * scale + 0.5f).toInt()
        var state = "home"
            private set
        var confirmedToken: String? = null
            private set
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setBackgroundColor(Color.WHITE)
        }
        val code = TextView(activity).apply { setTextColor(Color.BLACK); visibility = View.GONE }
        val confirm = Button(activity).apply {
            text = if (arabic) "تأكيد الرمز" else "Confirm code"
            visibility = View.GONE
            setOnClickListener { if (state == "details") confirmedToken = code.text.toString() }
        }
        val exposed = Button(activity).apply {
            id = View.generateViewId()
            text = if (arabic) "تفاصيل المخزون" else "Inventory details"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            setOnClickListener {
                state = "details"
                code.text = "FIX-729"
                code.visibility = View.VISIBLE
                confirm.visibility = View.VISIBLE
            }
        }
        val ambiguousA = Button(activity).apply { text = if (arabic) "عرض" else "View" }
        val ambiguousB = Button(activity).apply { text = ambiguousA.text }
        private fun shape(activity: MainActivity, circle: Boolean) = View(activity).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background = GradientDrawable().also {
                it.shape = if (circle) GradientDrawable.OVAL else GradientDrawable.RECTANGLE
                it.setColor(if (circle) Color.rgb(26, 103, 158) else Color.rgb(181, 89, 40))
            }
        }
        val target = shape(activity, true)
        val distractor = shape(activity, false)

        init {
            root.addView(exposed)
            root.addView(TextView(activity).apply { text = if (arabic) "الرف الأول" else "First shelf" })
            root.addView(ambiguousA)
            root.addView(TextView(activity).apply { text = if (arabic) "الرف الثاني" else "Second shelf" })
            root.addView(ambiguousB)
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutDirection = root.layoutDirection
            }
            row.addView(target, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(12) })
            row.addView(distractor, LinearLayout.LayoutParams(dp(48), dp(48)))
            root.addView(row, LinearLayout.LayoutParams(-1, -2))
            root.addView(code)
            root.addView(confirm)
        }

        fun assertFixtureOnlyPixels(first: Rect, second: Rect) {
            // Draw the synthetic view tree only, not the device screen; no file or upload.
            val w = root.width
            val h = root.height
            assertTrue(w > 0 && h > 0 && w.toLong() * h <= 4_194_304L)
            val rootBounds = bounds(root)
            val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                root.draw(Canvas(image))
                fun centerPixel(box: Rect): Int {
                    val x = box.centerX() - rootBounds.left
                    val y = box.centerY() - rootBounds.top
                    assertTrue(x in 0 until w && y in 0 until h)
                    return image.getPixel(x, y)
                }
                assertEquals(Color.rgb(26, 103, 158), centerPixel(first))
                assertEquals(Color.rgb(181, 89, 40), centerPixel(second))
            } finally {
                image.recycle()
            }
        }

        fun bounds(view: View): Rect {
            val area = Rect()
            assertTrue(view.getGlobalVisibleRect(area))
            assertTrue(area.width() > 0 && area.height() > 0)
            return area
        }
    }
}
