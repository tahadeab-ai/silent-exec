package com.silentexec.android.exec

/** Narrow local launch intents only; never infer a compound or resumed goal. */
enum class FastIntent(val packageName: String, val displayName: String) {
    ANDROID_SETTINGS("com.android.settings", "Settings"),
    WHATSAPP("com.whatsapp", "WhatsApp")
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

    fun select(goal: String, enabled: Boolean, resumed: Boolean): FastIntent? {
        if (!enabled || resumed) return null
        return when {
            settingsGoal.matches(goal.trim()) -> FastIntent.ANDROID_SETTINGS
            whatsappGoal.matches(goal.trim()) -> FastIntent.WHATSAPP
            else -> null
        }
    }
}
