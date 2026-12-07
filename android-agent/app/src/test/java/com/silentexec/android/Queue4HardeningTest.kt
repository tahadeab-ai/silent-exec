package com.silentexec.android

import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InMemorySharedPreferences
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.silentexec.android.nlp.ModelPromptFamily
import com.silentexec.android.nlp.PromptFormatter
import com.silentexec.android.ui.ChatMessage
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.ChatUiState
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Queue4HardeningTest {

    // =========================================================================
    // SLICE 1: Screen Rotation Survival & ViewModel Lifecycle
    // =========================================================================

    @Test
    fun slice1_rotationDoesNotUnloadEngineAndViewModelHoldsState() {
        val vm = SilentExecSessionViewModel()
        var unloaded = false
        vm.onClearedHookForTest = { unloaded = true }

        // Rotating / configuration change must NOT unload the engine
        vm.handleActivityDestroy(isChangingConfigurations = true)
        assertFalse("Rotating screen (isChangingConfigurations=true) must NOT unload engine", unloaded)

        // Real activity finish (not changing configurations) unloads via ViewModel/destroy
        vm.handleActivityDestroy(isChangingConfigurations = false)
        assertTrue("Final destroy (!isChangingConfigurations) must allow engine cleanup", unloaded)

        val candidates = listOf(
            File("src/main/java/com/silentexec/android/ui/MainActivity.kt"),
            File("app/src/main/java/com/silentexec/android/ui/MainActivity.kt"),
            File("android-agent/app/src/main/java/com/silentexec/android/ui/MainActivity.kt")
        )
        val mainActivitySrc = candidates.firstOrNull { it.exists() }?.readText()
            ?: error("Could not locate MainActivity.kt")
        assertTrue(
            "MainActivity.onDestroy must guard llamaEngine.unload() with !isChangingConfigurations",
            mainActivitySrc.contains("!isChangingConfigurations")
        )
        assertTrue(
            "MainActivity must use SilentExecSessionViewModel",
            mainActivitySrc.contains("SilentExecSessionViewModel")
        )
    }

    // =========================================================================
    // SLICE 2: Native GGUF chat_template & estimatedUsedTokens Caching
    // =========================================================================

    @Test
    fun slice2_ggufChatTemplateDetectionAndFamilyFormatting() {
        // Embedded template detection
        assertEquals(
            ModelPromptFamily.GEMMA,
            PromptFormatter.detectFamily(
                embeddedTemplate = "{{ bos_token }}<start_of_turn>user\n{{ message }}<end_of_turn>",
                modelNameOrPath = "unknown.gguf"
            )
        )
        assertEquals(
            ModelPromptFamily.LLAMA3,
            PromptFormatter.detectFamily(
                embeddedTemplate = "<|begin_of_text|><|start_header_id|>system<|end_header_id|>",
                modelNameOrPath = "unknown.gguf"
            )
        )
        assertEquals(
            ModelPromptFamily.LFM,
            PromptFormatter.detectFamily(
                embeddedTemplate = "<|startoftext|><|im_start|>system\n",
                modelNameOrPath = "LFM2.5-1.2B-Thinking-Q4_K_M.gguf"
            )
        )
        assertEquals(
            ModelPromptFamily.CHATML,
            PromptFormatter.detectFamily(
                embeddedTemplate = "<|im_start|>system\n{{ content }}<|im_end|>",
                modelNameOrPath = "Qwen3.5-2B-Q4_K_M.gguf"
            )
        )
        // Fallback by model filename when embedded template is blank
        assertEquals(
            ModelPromptFamily.GEMMA,
            PromptFormatter.detectFamily(embeddedTemplate = "", modelNameOrPath = "gemma-3-1b-it-Q4_K_M.gguf")
        )
        assertEquals(
            ModelPromptFamily.LLAMA3,
            PromptFormatter.detectFamily(embeddedTemplate = "", modelNameOrPath = "Llama-3.2-1B-Instruct.gguf")
        )
        assertEquals(
            ModelPromptFamily.LFM,
            PromptFormatter.detectFamily(embeddedTemplate = "", modelNameOrPath = "LFM2.5-1.2B-Thinking-Q4_K_M.gguf")
        )

        val gemmaPrompt = PromptFormatter.buildMultiTurnPromptForFamily(
            family = ModelPromptFamily.GEMMA,
            systemPrompt = "Be helpful",
            history = listOf("user" to "Hi", "assistant" to "Hello"),
            currentUserQuery = "How are you?",
            enableThinking = false
        )
        assertTrue(gemmaPrompt.contains("<start_of_turn>user\n"))
        assertTrue(gemmaPrompt.contains("<start_of_turn>model\n"))
        assertTrue(gemmaPrompt.contains("<end_of_turn>"))

        val llama3Prompt = PromptFormatter.buildMultiTurnPromptForFamily(
            family = ModelPromptFamily.LLAMA3,
            systemPrompt = "Be helpful",
            history = listOf("user" to "Hi", "assistant" to "Hello"),
            currentUserQuery = "How are you?",
            enableThinking = false
        )
        assertTrue(llama3Prompt.contains("<|start_header_id|>system<|end_header_id|>"))
        assertTrue(llama3Prompt.contains("<|start_header_id|>user<|end_header_id|>"))
        assertTrue(llama3Prompt.contains("<|start_header_id|>assistant<|end_header_id|>"))
        assertTrue(llama3Prompt.contains("<|eot_id|>"))

        val lfmPrompt = PromptFormatter.buildMultiTurnPromptForFamily(
            family = ModelPromptFamily.LFM,
            systemPrompt = "Be helpful",
            history = emptyList(),
            currentUserQuery = "Hello",
            enableThinking = true
        )
        assertTrue(lfmPrompt.startsWith("<|startoftext|><|im_start|>system\n"))
        assertTrue(lfmPrompt.endsWith("<|im_start|>assistant\n"))

        val jniCandidates = listOf(
            File("src/main/cpp/llama_jni.cpp"),
            File("app/src/main/cpp/llama_jni.cpp"),
            File("android-agent/app/src/main/cpp/llama_jni.cpp")
        )
        val jniSrc = jniCandidates.firstOrNull { it.exists() }?.readText()
            ?: error("Could not locate llama_jni.cpp")
        assertTrue(
            "llama_jni.cpp must expose nativeGetChatTemplate using llama_model_chat_template",
            jniSrc.contains("nativeGetChatTemplate") && jniSrc.contains("llama_model_chat_template")
        )
    }

    @Test
    fun slice2_chatStateCachesEstimatedUsedTokensViaDerivedState() {
        val state = ChatUiState()
        val initial = state.cachedEstimatedUsedTokens
        state.messages.add(ChatMessage(role = ChatRole.USER, content = "Hello world from test"))
        val afterUser = state.cachedEstimatedUsedTokens
        assertTrue("cachedEstimatedUsedTokens must increase when message added", afterUser > initial)
        assertEquals(state.estimatedUsedTokens(), afterUser)

        val screenCandidates = listOf(
            File("src/main/java/com/silentexec/android/ui/screens/ChatScreen.kt"),
            File("app/src/main/java/com/silentexec/android/ui/screens/ChatScreen.kt"),
            File("android-agent/app/src/main/java/com/silentexec/android/ui/screens/ChatScreen.kt")
        )
        val chatScreenSrc = screenCandidates.firstOrNull { it.exists() }?.readText()
            ?: error("Could not locate ChatScreen.kt")
        assertTrue(
            "ChatScreen must read chatState.cachedEstimatedUsedTokens instead of calling estimatedUsedTokens() per recomposition",
            chatScreenSrc.contains("chatState.cachedEstimatedUsedTokens")
        )
    }

    // =========================================================================
    // SLICE 3: First-Launch Onboarding Gate & strings.xml Localization
    // =========================================================================

    @Test
    fun slice3_firstLaunchOnboardingGateAndLocalizedStrings() {
        val settings = AppSettings(injectedPrefs = InMemorySharedPreferences())
        assertFalse(settings.onboardingReadinessShown)
        assertTrue(
            "First launch with missing Accessibility must trigger readiness sheet",
            settings.shouldShowFirstLaunchReadiness(accessibilityEnabled = false, overlayEnabled = true)
        )
        assertTrue(
            "First launch with missing Overlay must trigger readiness sheet",
            settings.shouldShowFirstLaunchReadiness(accessibilityEnabled = true, overlayEnabled = false)
        )
        assertFalse(
            "When both critical permissions are granted, sheet is not auto-shown",
            settings.shouldShowFirstLaunchReadiness(accessibilityEnabled = true, overlayEnabled = true)
        )
        settings.onboardingReadinessShown = true
        assertFalse(
            "Once shown/dismissed, readiness sheet must not auto-popup again",
            settings.shouldShowFirstLaunchReadiness(accessibilityEnabled = false, overlayEnabled = false)
        )

        val hubCandidates = listOf(
            File("src/main/java/com/silentexec/android/ui/components/PermissionsHubSheet.kt"),
            File("app/src/main/java/com/silentexec/android/ui/components/PermissionsHubSheet.kt"),
            File("android-agent/app/src/main/java/com/silentexec/android/ui/components/PermissionsHubSheet.kt")
        )
        val hubSrc = hubCandidates.firstOrNull { it.exists() }?.readText()
            ?: error("Could not locate PermissionsHubSheet.kt")
        assertTrue("PermissionsHubSheet must use stringResource(...)", hubSrc.contains("stringResource("))
        assertFalse(
            "PermissionsHubSheet must not contain hardcoded if (ar) or if (isArabic) UI strings",
            hubSrc.contains("if (ar)") || hubSrc.contains("if (isArabic)")
        )

        val enStrings = listOf(
            File("src/main/res/values/strings.xml"),
            File("app/src/main/res/values/strings.xml"),
            File("android-agent/app/src/main/res/values/strings.xml")
        ).firstOrNull { it.exists() }?.readText() ?: error("Could not locate values/strings.xml")
        val arStrings = listOf(
            File("src/main/res/values-ar/strings.xml"),
            File("app/src/main/res/values-ar/strings.xml"),
            File("android-agent/app/src/main/res/values-ar/strings.xml")
        ).firstOrNull { it.exists() }?.readText() ?: error("Could not locate values-ar/strings.xml")

        assertTrue(enStrings.contains("perm_hub_title") && enStrings.contains("perm_hub_dismiss"))
        assertTrue(arStrings.contains("perm_hub_title") && arStrings.contains("perm_hub_dismiss"))
    }

    // =========================================================================
    // SLICE 4: ActionSchema <-> JSON Schema & Safety Policy Parity
    // =========================================================================

    @Test
    fun slice4_schemaParityBetweenKotlinAndJsonSchemas() {
        val actionSchemaFile = listOf(
            File("../schemas/action_schema.json"),
            File("../../schemas/action_schema.json"),
            File("schemas/action_schema.json")
        ).firstOrNull { it.exists() } ?: error("Could not locate schemas/action_schema.json")

        val safetyPolicyFile = listOf(
            File("../schemas/safety_policy.json"),
            File("../../schemas/safety_policy.json"),
            File("schemas/safety_policy.json")
        ).firstOrNull { it.exists() } ?: error("Could not locate schemas/safety_policy.json")

        val actionJson = Json.parseToJsonElement(actionSchemaFile.readText()).jsonObject
        val schemaEnums = actionJson["\$defs"]!!
            .jsonObject["ActionCommand"]!!
            .jsonObject["properties"]!!
            .jsonObject["action"]!!
            .jsonObject["enum"]!!
            .jsonArray
            .map { it.jsonPrimitive.content }
            .toSet()

        val safetyJson = Json.parseToJsonElement(safetyPolicyFile.readText()).jsonObject
        val tier1 = safetyJson["tier_1_silent"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
        val tier2 = safetyJson["tier_2_confirm"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
        val tier3 = safetyJson["tier_3_hard_block"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
        val allPolicyActions = tier1 + tier2 + tier3

        assertTrue("action_schema.json must include wait", "wait" in schemaEnums)
        assertTrue("action_schema.json must include web_fetch", "web_fetch" in schemaEnums)
        assertTrue("safety_policy.json must include wait in tier_1_silent", "wait" in tier1)
        assertTrue("safety_policy.json must include web_fetch in tier_1_silent", "web_fetch" in tier1)

        val kotlinActions = ActionType.entries.map { it.wireName }.toSet()
        val missingFromActionSchema = kotlinActions - schemaEnums
        val missingFromSafetyPolicy = kotlinActions - allPolicyActions
        assertTrue(
            "Actions missing from schemas/action_schema.json: $missingFromActionSchema",
            missingFromActionSchema.isEmpty()
        )
        assertTrue(
            "Actions missing from schemas/safety_policy.json: $missingFromSafetyPolicy",
            missingFromSafetyPolicy.isEmpty()
        )

        val gradleFile = listOf(
            File("build.gradle.kts"),
            File("app/build.gradle.kts"),
            File("android-agent/app/build.gradle.kts")
        ).firstOrNull { it.exists() } ?: error("Could not locate app/build.gradle.kts")
        val gradleText = gradleFile.readText()
        assertTrue("versionCode must be 29", gradleText.contains("versionCode = 29"))
        assertTrue("versionName must be 6.4.0", gradleText.contains("versionName = \"6.4.0\""))
    }
}
