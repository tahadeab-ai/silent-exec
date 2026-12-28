package com.silentexec.android.exec

import com.silentexec.android.core.ActionCommand

/**
 * Sensitive Screen & TakeOver Guard (Open-AutoGLM Apache-2.0 pattern).
 * Detects FLAG_SECURE screens, password input fields, and payment/checkout flows,
 * pausing autonomous execution and emitting TakeOverRequired for user control.
 */
object SensitiveScreenGuard {

    private val PASSWORD_FIELD_KEYWORDS = listOf(
        "password", "passcode", "pin", "cvv", "cvc", "otp",
        "كلمة المرور", "كلمة السر", "الرمز السري", "رمز التحقق"
    )

    private val PAYMENT_SCREEN_KEYWORDS = listOf(
        "pay now", "checkout", "credit card", "debit card", "card number",
        "google pay", "apple pay", "billing", "confirm payment", "bank transfer",
        "الدفع", "ادفع الآن", "بطاقة ائتمان", "رقم البطاقة", "تأكيد الدفع", "تحويل بنكي", "سداد"
    )

    /** Full visible local planning tree, before compression or external use.
     * The structural collector rejects isPassword nodes before reading text.
     */
    internal fun hasSensitivePlanningContent(nodes: List<UiNodeSnapshot>): Boolean {
        // Machine identifiers can be the offered label when text is empty.
        // Keep raw cues and normalized cues (pay_now, cardNumber,
        // ConfirmPayment). Existing legacy guard remains unchanged.
        val camelBoundary = Regex("([a-z0-9])([A-Z])")
        val acronymBoundary = Regex("([A-Z])([A-Z][a-z])")
        val machineSeparator = Regex("[^\\p{L}\\p{N}]+")
        fun machineCues(value: String): List<String> = listOf(
            value.lowercase(),
            value.replace(camelBoundary, "$1 $2").replace(acronymBoundary, "$1 $2")
                .replace(machineSeparator, " ").trim().lowercase()
        )
        if (nodes.any { node ->
                if (!node.isEditable) return@any false
                val combined = "${node.text} ${node.contentDescription} ${node.resourceId}".lowercase()
                val cues = listOf(combined) + machineCues(node.resourceId) + machineCues(node.className)
                PASSWORD_FIELD_KEYWORDS.any { keyword -> cues.any { it.contains(keyword) } }
            }) return true
        // Strict-only cross-node credential context. Accessibility often
        // exposes the field label as a separate noneditable TextView while the
        // editable node itself is unflagged/blank. The complete raw visible
        // snapshot must fail closed before compression/model input. Requiring
        // an editable control avoids treating passive credential help screens
        // alone as an input flow; this is a conservative lexical cue, not proof
        // of a particular field relationship or FLAG_SECURE.
        val visible = nodes.filter { it.isVisible }
        if (visible.any { it.isEditable }) {
            val contextKeywords = PASSWORD_FIELD_KEYWORDS + listOf(
                "pass code", "pin code", "verification code", "security code",
                "one time code", "one time password", "كلمة مرور", "كلمة سر",
                "رمز المرور", "الرقم السري", "رمز الامان", "رمز تحقق", "كود التحقق"
            )
            val marks = Regex("\\p{M}+")
            val alef = Regex("[أإآ]")
            fun words(value: String): String = value.replace(marks, "").replace(alef, "ا")
                .replace(camelBoundary, "$1 $2").replace(acronymBoundary, "$1 $2")
                .replace(machineSeparator, " ").trim().lowercase()
            val normalizedKeywords = contextKeywords.map(::words)
            fun containsCue(value: String): Boolean {
                val bounded = " ${words(value)} "
                return normalizedKeywords.any { bounded.contains(" $it ") }
            }
            // Whole tokens only (e.g. PIN, not the substring in "shopping").
            // Resource entry names, not the package namespace, are cues.
            val visibleText = buildString {
                visible.forEach { append(it.text).append(' ').append(it.contentDescription).append(' ') }
            }
            if (containsCue(visibleText) || visible.any {
                    containsCue(it.resourceId.substringAfterLast('/'))
                }) return true
        }
        // Preserve cross-node visible text matching before compression.
        val screenBlob = buildString {
            nodes.forEach { append(it.text).append(' ').append(it.contentDescription).append(' ') }
        }.lowercase().replace(Regex("\\s+"), " ")
        if (PAYMENT_SCREEN_KEYWORDS.any { screenBlob.contains(it) }) return true
        return nodes.any { node ->
            val cues = machineCues(node.resourceId) + machineCues(node.className)
            PAYMENT_SCREEN_KEYWORDS.any { keyword -> cues.any { it.contains(keyword) } }
        }
    }

    fun evaluate(
        stepIndex: Int,
        cmd: ActionCommand?,
        phoneState: PhoneState?,
        uiElements: List<UiElementInfo> = emptyList(),
        uiStrings: List<String> = emptyList()
    ): TakeOverRequest? {
        // 1. Delegate base FLAG_SECURE & sensitive action checks to TakeOverGate
        TakeOverGate.evaluate(stepIndex, cmd, phoneState)?.let { return it }

        // 2. Password field detection via AccessibilityNodeInfo.isPassword or field labels
        val passwordNode = uiElements.firstOrNull { node ->
            if (node.isPassword) return@firstOrNull true
            if (node.isEditable) {
                val combined = "${node.text} ${node.contentDescription} ${node.resourceId}".lowercase()
                PASSWORD_FIELD_KEYWORDS.any { combined.contains(it) }
            } else {
                false
            }
        }
        if (passwordNode != null) {
            return TakeOverRequest(
                stepIndex = stepIndex,
                reason = "Password input field detected; user take-over required",
                isSecureScreen = false,
                sensitiveAction = cmd
            )
        }

        // 3. Payment / checkout screen detection across visible UI text
        val screenBlob = buildString {
            uiElements.forEach {
                append(it.text).append(' ').append(it.contentDescription).append(' ')
            }
            uiStrings.forEach { append(it).append(' ') }
        }.lowercase()

        val matchedPayment = PAYMENT_SCREEN_KEYWORDS.firstOrNull { screenBlob.contains(it) }
        if (matchedPayment != null) {
            return TakeOverRequest(
                stepIndex = stepIndex,
                reason = "Payment screen detected ('$matchedPayment'); user take-over required",
                isSecureScreen = false,
                sensitiveAction = cmd
            )
        }

        return null
    }
}
