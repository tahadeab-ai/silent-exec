package com.silentexec.android.exec

/** Narrow local launch intents only; never infer a compound or resumed goal. */
enum class FastIntent(val packageName: String, val displayName: String) {
    ANDROID_SETTINGS("com.android.settings", "Settings"),
    DISPLAY_SETTINGS("com.android.settings", "Display settings"),
    WHATSAPP("com.whatsapp", "WhatsApp"),
    YOUTUBE("com.google.android.youtube", "YouTube")
}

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

    private fun displaySettingsGoal(goal: String): Boolean =
        goal.equals("Open Settings and show display settings", ignoreCase = true) ||
            goal == "افتح الإعدادات واعرض إعدادات الشاشة"

    /** Exact known package routes may never fall through to app-name matching. */
    fun requiresExactPackage(target: String): Boolean = FastIntent.entries.any { it.packageName == target }

    fun select(goal: String, enabled: Boolean, resumed: Boolean): FastIntent? {
        if (!enabled || resumed) return null
        return when {
            displaySettingsGoal(goal.trim()) -> FastIntent.DISPLAY_SETTINGS
            settingsGoal.matches(goal.trim()) -> FastIntent.ANDROID_SETTINGS
            whatsappGoal.matches(goal.trim()) -> FastIntent.WHATSAPP
            youtubeGoal.matches(goal.trim()) -> FastIntent.YOUTUBE
            else -> null
        }
    }
}
