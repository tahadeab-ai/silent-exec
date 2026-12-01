package com.silentexec.android.core

/**
 * Compact per-app skill hints (inspired by ClosePaw app-skills, Apache-2.0).
 * Injects 2-3 concise lines ONLY when the foreground package matches a known app.
 */
object AppSkillHints {

    private val PACKAGE_HINTS: Map<String, String> = mapOf(
        "com.google.android.youtube" to
            "App Hint (YouTube):\n" +
            "- Search icon contentDescription is \"Search\" or \"بحث\".\n" +
            "- After typing in EditText, send ENTER/SEARCH IME action or tap search suggestion, then tap first video title.",
        "com.whatsapp" to
            "App Hint (WhatsApp):\n" +
            "- Use top \"Search\" / \"بحث\" icon to find a contact or chat quickly.\n" +
            "- Type message in the bottom message EditText, then tap the Send button.",
        "com.android.settings" to
            "App Hint (Settings):\n" +
            "- Use the search bar at top (\"Search settings\" / \"البحث في الضبط\") if the target toggle is not visible.\n" +
            "- Scroll down if \"more-below\" is shown on the main list.",
        "com.android.chrome" to
            "App Hint (Chrome):\n" +
            "- Tap the address/search bar (EditText), type URL or query, and submit.\n" +
            "- Dismiss cookie/sign-in banners if they block page content.",
        "com.google.android.gm" to
            "App Hint (Gmail):\n" +
            "- Tap \"Compose\" / \"إنشاء\" to write a new email, or use \"Search in mail\" at the top."
    )

    fun hintsForPackage(packageName: String?): String? {
        if (packageName.isNullOrBlank()) return null
        return PACKAGE_HINTS[packageName.trim()]
    }
}
