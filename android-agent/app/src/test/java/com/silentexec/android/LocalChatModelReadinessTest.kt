package com.silentexec.android

import com.silentexec.android.ui.localChatModelReady
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalChatModelReadinessTest {
    @Test
    fun rejectsMissingOrAlreadyChangedSelectionWithoutPreparing() {
        assertFalse(localChatModelReady("", { "" }) { error("Unexpected preparation") })
        assertFalse(localChatModelReady("a.gguf", { null }) { error("Unexpected preparation") })
        assertFalse(localChatModelReady("a.gguf", { "b.gguf" }) { error("Unexpected preparation") })
    }

    @Test
    fun rejectsFailedPreparationOrSelectionChangeWhilePreparing() {
        assertFalse(localChatModelReady("a.gguf", { "a.gguf" }) { false })
        var selected = "a.gguf"
        assertFalse(localChatModelReady("a.gguf", { selected }) {
            selected = "b.gguf"
            true
        })
    }

    @Test
    fun acceptsSuccessfullyPreparedOriginalSelection() {
        assertTrue(localChatModelReady("a.gguf", { "a.gguf" }) { true })
    }
}
