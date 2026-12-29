package com.silentexec.android

import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.ModelCatalog
import com.silentexec.android.ui.screens.ChatThinkingControlState
import com.silentexec.android.ui.screens.resolveChatThinkingControlState
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatThinkingControlStateTest {
    @Test fun curatedLocalGgufReflectsExistingThinkingRequest() {
        assertEquals(ChatThinkingControlState.REQUEST_OFF,
            resolveChatThinkingControlState(InferenceSource.OFFLINE, "Qwen3.5-2B-Q4_K_M.gguf", false))
        assertEquals(ChatThinkingControlState.REQUEST_ON,
            resolveChatThinkingControlState(InferenceSource.OFFLINE, "Qwen3.5-2B-Q4_K_M.gguf", true))
        assertEquals(ChatThinkingControlState.REQUEST_ON,
            resolveChatThinkingControlState(InferenceSource.OFFLINE, "LFM3-1.7B-Q4_K_M.gguf", true))
    }

    @Test fun forcedAndUnknownModelsNeverMisrepresentSavedSetting() {
        assertEquals(ChatThinkingControlState.MODEL_REQUIRES_THINKING,
            resolveChatThinkingControlState(InferenceSource.OFFLINE, ModelCatalog.ARA_REASON_FILENAME, false))
        for (filename in listOf("", "gemma-3-1b-it-Q4_K_M.gguf", "unknown.gguf", "test.litertlm",
            "LFM2.5-2.6B-Q4_K_M.gguf", "Qwen3-4B-Instruct-2507-Q4_K_M.gguf")) {
            assertEquals(ChatThinkingControlState.UNVERIFIED,
                resolveChatThinkingControlState(InferenceSource.OFFLINE, filename, true))
        }
        for (source in listOf(InferenceSource.OPENAI_COMPAT, InferenceSource.LAN_BRIDGE)) {
            assertEquals(ChatThinkingControlState.UNVERIFIED,
                resolveChatThinkingControlState(source, "Qwen3.5-2B-Q4_K_M.gguf", true))
        }
    }
}
