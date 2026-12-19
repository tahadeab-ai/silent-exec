package com.silentexec.android

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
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
                assertBaselineTree(inst, context.packageName, checkNotNull(fixture), arabic)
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

    private fun assertBaselineTree(
        inst: android.app.Instrumentation,
        packageName: String,
        fixture: Fixture,
        arabic: Boolean,
    ) {
        val excluded = mutableListOf<Rect>()
        val labels = mutableListOf<String>()
        inst.runOnMainSync {
            excluded += fixture.screenBounds(fixture.target)
            excluded += fixture.screenBounds(fixture.distractor)
            labels += fixture.exposed.text.toString()
            labels += fixture.ambiguousA.text.toString()
        }
        val automation = inst.uiAutomation
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            val root = automation.rootInActiveWindow
            if (root == null || root.packageName?.toString() != packageName ||
                root.findAccessibilityNodeInfosByText(FIXTURE_LABEL).none {
                    it.isVisibleToUser && it.text?.toString() == FIXTURE_LABEL
                }) {
                SystemClock.sleep(100)
                continue
            }
            val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var inspected = 0
            var clickableTotal = 0
            var exposed = 0
            var ambiguous = 0
            var absent = 0
            var exposedCaseSensitive = 0
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                assertTrue(++inspected <= 128)
                if (node.packageName?.toString() != packageName) continue
                if (node.isVisibleToUser && node.isClickable) {
                    ++clickableTotal
                    val bounds = Rect().also { node.getBoundsInScreen(it) }
                    assertTrue(excluded.none { it == bounds })
                    val label = node.text?.toString()?.trim()
                    if (label == labels[0]) ++exposedCaseSensitive
                    if (label.equals(labels[0], ignoreCase = true)) ++exposed
                    if (label.equals(labels[1], ignoreCase = true)) ++ambiguous
                    if (label.equals("NONEXISTENT-201", ignoreCase = true)) ++absent
                }
                for (index in 0 until node.childCount) node.getChild(index)?.let(queue::add)
            }
            val locale = if (arabic) "ar" else "en"
            Log.i("SyntheticVisionFixture", "SILENTEXEC_VISION_TREE_COUNTS locale=$locale " +
                "visited=$inspected clickable=$clickableTotal strict=$exposedCaseSensitive folded=$exposed repeated=$ambiguous")
            assertEquals("Unexpected exact control count for $locale", 1, exposed)
            assertEquals("Unexpected repeated control count for $locale", 2, ambiguous)
            assertEquals("Absent control must not be clickable for $locale", 0, absent)
            Log.i("SyntheticVisionFixture", "SILENTEXEC_VISION_BASELINE locale=" +
                (if (arabic) "ar" else "en") + " exact=1 ambiguous=2 visual_clickable=0 absent=0")
            return
        }
        error("The owned synthetic fixture did not become the active accessibility window")
    }

    private companion object {
        const val FIXTURE_LABEL = "SilentExec synthetic vision fixture"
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
            root.addView(TextView(activity).apply { text = FIXTURE_LABEL })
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

        fun screenBounds(view: View): Rect {
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            return Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
        }

        fun bounds(view: View): Rect {
            val area = Rect()
            assertTrue(view.getGlobalVisibleRect(area))
            assertTrue(area.width() > 0 && area.height() > 0)
            return area
        }
    }
}
