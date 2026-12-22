package com.silentexec.android.exec

/** Narrow local launch intents only; never infer a compound or resumed goal. */
enum class FastIntent(val packageName: String, val displayName: String) {
    ANDROID_SETTINGS("com.android.settings", "Settings")
}

object FastIntentRouter {
    private val settingsGoal = Regex(
        """(?:open (?:android |phone )?settings|[اأ]فتح (?:الإعدادات|الاعدادات|إعدادات الهاتف|اعدادات الهاتف))[.!؟]?""",
        RegexOption.IGNORE_CASE
    )

    fun select(goal: String, enabled: Boolean, resumed: Boolean): FastIntent? =
        FastIntent.ANDROID_SETTINGS.takeIf { enabled && !resumed && settingsGoal.matches(goal.trim()) }
}
