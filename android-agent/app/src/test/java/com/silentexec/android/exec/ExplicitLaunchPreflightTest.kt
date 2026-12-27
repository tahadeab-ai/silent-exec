package com.silentexec.android.exec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExplicitLaunchPreflightTest {
    private fun block(
        goal: String,
        offline: Boolean = true,
        interactive: Boolean = true,
        fastEnabled: Boolean = true,
        resumed: Boolean = false,
        connected: Boolean = true
    ) = FastIntentRouter.explicitLaunchBlock(goal, offline, interactive, fastEnabled, resumed, connected)

    @Test fun exactBilingualLaunchRequiresEnabledFastPathAndLiveControl() {
        for (goal in listOf("open YouTube", "open whatsapp", "افتح يوتيوب", "شغل واتساب", "open phone settings", "افتح الإعدادات")) {
            assertEquals(goal, ExplicitLaunchBlock.FAST_PATH_DISABLED, block(goal, fastEnabled = false))
            assertEquals(goal, ExplicitLaunchBlock.SCREEN_CONTROL_UNAVAILABLE, block(goal, connected = false))
            assertNull(goal, block(goal))
        }
    }

    @Test fun noNewAdmissionForCompoundAmbiguousOrOtherAppRequests() {
        for (goal in listOf(
            "open YouTube and search for llms", "open whatsapp and search for Ahmad",
            "افتح يوتيوب وابحث عن فيديو", "open YouTube or whatsapp",
            "open an app", "open Chrome", "send a message on WhatsApp", "open settings and disable wifi"
        )) {
            assertNull(goal, block(goal, fastEnabled = false, connected = false))
        }
    }

    @Test fun simulationRemoteAndResumeRetainTheirExistingAdmission() {
        val goal = "open YouTube"
        assertNull(block(goal, interactive = false, fastEnabled = false, connected = false))
        assertNull(block(goal, offline = false, fastEnabled = false, connected = false))
        assertNull(block(goal, resumed = true, fastEnabled = false, connected = false))
    }
}
