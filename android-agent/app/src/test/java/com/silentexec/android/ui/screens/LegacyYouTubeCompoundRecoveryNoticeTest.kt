package com.silentexec.android.ui.screens

import org.junit.Assert.*
import org.junit.Test

class LegacyYouTubeCompoundRecoveryNoticeTest {
    private val compounds = listOf(
        "open YouTube and search for llms and open the first video",
        "افتح يوتيوب وابحث عن الذكاء ثم افتح أول فيديو"
    )

    @Test fun olderModelBackedCompoundIsReviewOnlyInBothLanguages() {
        for (goal in compounds) {
            val en = checkNotNull(youTubeCheckpointReviewOnlyNotice(goal, false, false))
            val ar = checkNotNull(youTubeCheckpointReviewOnlyNotice(goal, false, true))
            assertTrue(en.contains("cannot be resumed safely"))
            assertTrue(en.contains("may have taken effect"))
            assertTrue(en.contains("finish manually"))
            assertTrue(en.contains("neither undoes nor replays"))
            assertTrue(ar.contains("لا يمكن استئناف"))
            assertTrue(ar.contains("ربما نُفّذت إجراءات سابقة"))
            assertTrue(ar.contains("يدوياً"))
            assertTrue(ar.contains("لا يتراجع عن الإجراءات ولا يعيد تنفيذها"))
        }
    }

    @Test fun modelFreeSimpleAndCompoundRetainOneShotReviewNotice() {
        for (goal in compounds + listOf("open YouTube and search for llms", "افتح يوتيوب وابحث عن الذكاء")) {
            for (ar in listOf(false, true)) {
                assertEquals(oneShotCheckpointNotice(ar), youTubeCheckpointReviewOnlyNotice(goal, true, ar))
            }
        }
    }

    @Test fun ordinaryModelBackedAndOtherModelFreeRoutesRetainResumeBehavior() {
        for (lang in listOf(false, true)) {
            for (goal in listOf("open YouTube and search for llms", "افتح يوتيوب وابحث عن الذكاء")) {
                assertNull(youTubeCheckpointReviewOnlyNotice(goal, false, lang))
            }
            for (goal in listOf("Open Settings", "Open WhatsApp and search for Ahmad",
                "افتح واتساب وابحث عن أحمد", "Unknown interrupted task",
                "open YouTube and search for llms and send a message")) {
                for (modelFree in listOf(false, true)) {
                    assertNull(youTubeCheckpointReviewOnlyNotice(goal, modelFree, lang))
                }
            }
        }
    }
}
