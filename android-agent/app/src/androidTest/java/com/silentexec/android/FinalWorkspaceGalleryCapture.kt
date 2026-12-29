package com.silentexec.android

import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.ui.MainActivity
import java.io.File

/** Opt-in screenshot evidence at established real fixture gates, never at production runtime. */
internal fun captureFinalWorkspaceGallery(
    inst: Instrumentation,
    activity: MainActivity,
    language: String,
    dark: Boolean,
    screen: String
) {
    val ctx = inst.targetContext
    check(InstrumentationRegistry.getArguments().getString("finalWorkspaceGallery") == "true")
    check(ctx.packageName == "com.silentexec.android.debug")
    check(language in setOf("ar", "en"))
    check(screen in setOf("agent-draft-review", "agent-idle", "agent-prefill",
        "chat-thinking-on", "chat-thinking-off", "chat-thinking-ime"))
    val network = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
    fun pin(): Int {
        check(network.activeNetwork == null && SilentExecAccessibilityService.get() == null)
        inst.runOnMainSync {
            check(MainActivity.activeInstance === activity && !activity.isFinishing &&
                activity.lifecycle.currentState == Lifecycle.State.RESUMED)
            check(activity.resources.configuration.locales[0].language == language)
            check(activity.resources.configuration.fontScale == 1f)
        }
        val root = checkNotNull(inst.uiAutomation.rootInActiveWindow)
        check(root.refresh() && root.packageName?.toString() == ctx.packageName && root.isVisibleToUser)
        return root.windowId
    }
    inst.waitForIdleSync()
    SystemClock.sleep(300)
    val before = pin()
    val bitmap = checkNotNull(inst.uiAutomation.takeScreenshot())
    try {
        check(pin() == before)
        check(bitmap.width == 480 && bitmap.height == 960)
        val maxY = if (screen == "chat-thinking-ime") 300 else bitmap.height - 35
        var sum = 0L
        var count = 0
        for (y in 35 until maxY step 16) for (x in 8 until bitmap.width - 8 step 16) {
            val px = bitmap.getPixel(x, y)
            sum += (Color.red(px) * 299 + Color.green(px) * 587 + Color.blue(px) * 114) / 1000
            count++
        }
        val mean = (sum / count).toInt()
        check(if (dark) mean < 128 else mean > 128) { "Unexpected theme luminance: $mean" }
        val appearance = if (dark) "dark" else "light"
        val file = File(ctx.filesDir, "workspace-$language-$appearance-$screen.png")
        check(!file.exists())
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        inst.sendStatus(2, Bundle().apply { putString("workspace_gallery", "$language:$appearance:$screen") })
    } finally {
        bitmap.recycle()
    }
}
