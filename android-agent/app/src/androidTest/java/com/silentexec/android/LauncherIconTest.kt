package com.silentexec.android

import android.graphics.drawable.AdaptiveIconDrawable
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherIconTest {
    @Test
    fun launcherIconsExposeAdaptiveLayers() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manifestIcons = setOf(R.mipmap.ic_launcher, R.mipmap.ic_launcher_round)
        assertTrue("Manifest should resolve to a SilentExec launcher icon",
            context.applicationInfo.icon in manifestIcons)
        for (id in manifestIcons) {
            val drawable = context.getDrawable(id)
            assertTrue("Launcher resource must be adaptive", drawable is AdaptiveIconDrawable)
            val icon = drawable as AdaptiveIconDrawable
            assertNotNull(icon.foreground)
            assertNotNull(icon.background)
            if (Build.VERSION.SDK_INT >= 33) assertNotNull(icon.monochrome)
        }
    }
}
