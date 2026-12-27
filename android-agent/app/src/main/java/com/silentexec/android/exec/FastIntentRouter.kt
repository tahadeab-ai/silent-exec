package com.silentexec.android.exec

/** Narrow local launch intents only; never infer a compound or resumed goal. */
enum class FastIntent(val packageName: String, val displayName: String) {
    ANDROID_SETTINGS("com.android.settings", "Settings"),
    WHATSAPP("com.whatsapp", "WhatsApp"),
    YOUTUBE("com.google.android.youtube", "YouTube")
}

enum class ExplicitLaunchBlock { FAST_PATH_DISABLED, SCREEN_CONTROL_UNAVAILABLE }

object FastIntentRouter {
    private val settingsGoal = Regex(
        """(?:open (?:android |phone )?settings|[اأ]فتح (?:الإعدادات|الاعدادات|إعدادات الهاتف|اعدادات الهاتف))[.!؟]?""",
        RegexOption.IGNORE_CASE
    )

    private val whatsappGoal = Regex(
        """(?:open|launch|[اأ]فتح|شغل)\s+(?:ال)?(?:whatsapp|واتس\s*[اأ]ب)[.!؟]?""",
        RegexOption.IGNORE_CASE
    )

    private val youtubeGoal = Regex(
        """(?:open|launch|[اأ]فتح|شغل)\s+(?:ال)?(?:youtube|يوتيوب)[.!؟]?""",
        RegexOption.IGNORE_CASE
    )

    /**
     * A fresh, explicitly named local interactive launch does not need model planning.
     * Preserve the persisted Fast Path choice: when disabled, request an explicit
     * Settings change without starting a task or silently overriding that preference.
     * Other sources, modes, resumed tasks and compound goals retain their own admission.
     */
    fun explicitLaunchBlock(
        goal: String,
        offline: Boolean,
        interactive: Boolean,
        fastEnabled: Boolean,
        resumed: Boolean,
        screenConnected: Boolean
    ): ExplicitLaunchBlock? {
        if (!offline || !interactive || resumed || select(goal, enabled = true, resumed = false) == null) return null
        return when {
            !fastEnabled -> ExplicitLaunchBlock.FAST_PATH_DISABLED
            !screenConnected -> ExplicitLaunchBlock.SCREEN_CONTROL_UNAVAILABLE
            else -> null
        }
    }

    /** Exact known package routes may never fall through to app-name matching. */
    fun requiresExactPackage(target: String): Boolean = FastIntent.entries.any { it.packageName == target }

    fun select(goal: String, enabled: Boolean, resumed: Boolean): FastIntent? {
        if (!enabled || resumed) return null
        return when {
            settingsGoal.matches(goal.trim()) -> FastIntent.ANDROID_SETTINGS
            whatsappGoal.matches(goal.trim()) -> FastIntent.WHATSAPP
            youtubeGoal.matches(goal.trim()) -> FastIntent.YOUTUBE
            else -> null
        }
    }
}
