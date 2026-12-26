package com.silentexec.android.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelFreeResumeNoticeTest {
    @Test
    fun ordinaryCheckpointKeepsExistingResumeBannerInBothLanguages() {
        assertNull(modelFreeResumeNotice(modelFree = false, isArabic = false))
        assertNull(modelFreeResumeNotice(modelFree = false, isArabic = true))
    }

    @Test
    fun modelFreeCheckpointWarnsToReviewPriorEffectsWithoutClaimingFailure() {
        assertEquals(
            "Previous actions may already have taken effect. Review the current state before resuming.",
            modelFreeResumeNotice(modelFree = true, isArabic = false)
        )
        assertEquals(
            "قد تكون الإجراءات السابقة نُفّذت بالفعل. راجع الحالة الفعلية قبل الاستئناف.",
            modelFreeResumeNotice(modelFree = true, isArabic = true)
        )
    }
}
