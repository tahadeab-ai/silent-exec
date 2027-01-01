package com.silentexec.android.nlp

import com.silentexec.android.core.AppSettings
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException

internal enum class ProviderFailureKind {
    AUTH, ACCESS, MODEL_OR_ENDPOINT, QUOTA, INVALID_REQUEST, SERVER, REDIRECT,
    NETWORK, TIMEOUT, SECURITY, INVALID_CONFIG, INVALID_RESPONSE, INVALID_DISCOVERY, INCOMPLETE_DISCOVERY, CANCELLED, UNKNOWN
}

/** Safe error boundary: never includes response bodies, prompt, URL or key. */
internal class ProviderFailure(
    val kind: ProviderFailureKind,
    val httpStatus: Int? = null,
) : IOException(kind.name + (httpStatus?.let { " (HTTP $it)" } ?: ""))

internal fun providerHttpFailure(status: Int): ProviderFailure = ProviderFailure(
    when (status) {
        400, 422 -> ProviderFailureKind.INVALID_REQUEST
        401 -> ProviderFailureKind.AUTH
        403 -> ProviderFailureKind.ACCESS
        404 -> ProviderFailureKind.MODEL_OR_ENDPOINT
        429 -> ProviderFailureKind.QUOTA
        in 300..399 -> ProviderFailureKind.REDIRECT
        in 500..599 -> ProviderFailureKind.SERVER
        else -> ProviderFailureKind.INVALID_REQUEST
    }, status
)

internal fun providerFailure(error: Throwable): ProviderFailure = when (error) {
    is ProviderFailure -> error
    is CancellationException -> ProviderFailure(ProviderFailureKind.CANCELLED)
    is SocketTimeoutException -> ProviderFailure(ProviderFailureKind.TIMEOUT)
    is SSLException -> ProviderFailure(ProviderFailureKind.SECURITY)
    is UnknownHostException, is IOException -> ProviderFailure(ProviderFailureKind.NETWORK)
    is IllegalArgumentException -> ProviderFailure(ProviderFailureKind.INVALID_CONFIG)
    else -> ProviderFailure(ProviderFailureKind.UNKNOWN)
}

internal fun providerErrorMessage(error: Throwable, ar: Boolean): String {
    val failure = providerFailure(error)
    val message = when (failure.kind) {
        ProviderFailureKind.AUTH -> if (ar) "لم يُقبل مفتاح API. راجع المفتاح والمزود." else "API key rejected. Check the key and provider."
        ProviderFailureKind.ACCESS -> if (ar) "الوصول غير مسموح. تحقق من صلاحيات حسابك والمنطقة." else "Access denied. Check account and region permissions."
        ProviderFailureKind.MODEL_OR_ENDPOINT -> if (ar) "النموذج أو الرابط غير متاح لهذا الحساب. اكتشف النماذج واختر نموذجًا آخر." else "Model or endpoint unavailable for this account. Discover models and choose another."
        ProviderFailureKind.QUOTA -> if (ar) "تم بلوغ حد الاستخدام أو الحصة. راجع مزودك." else "Usage limit or quota reached. Check your provider."
        ProviderFailureKind.INVALID_REQUEST -> if (ar) "المزود رفض الطلب. تحقق من توافق النموذج وإعداداته." else "Provider rejected the request. Check model and request compatibility."
        ProviderFailureKind.SERVER -> if (ar) "المزود غير متاح مؤقتًا." else "Provider temporarily unavailable."
        ProviderFailureKind.REDIRECT -> if (ar) "أُوقف تحويل الرابط لحماية مفتاحك. راجع الرابط الأساسي." else "Redirect blocked to protect your key. Check the base URL."
        ProviderFailureKind.NETWORK -> if (ar) "تعذر الاتصال بالمزود. تحقق من الشبكة والرابط." else "Could not reach the provider. Check your network and URL."
        ProviderFailureKind.TIMEOUT -> if (ar) "انتهت مهلة الاتصال بالمزود." else "Provider request timed out."
        ProviderFailureKind.SECURITY -> if (ar) "تعذر التحقق من الاتصال الآمن." else "Could not verify the secure connection."
        ProviderFailureKind.INVALID_CONFIG -> if (ar) "أدخل رابط HTTPS ونموذجًا ومفتاحًا عند الحاجة. HTTP المحلي دون مفتاح فقط." else "Enter a valid HTTPS URL, model and required key. Only keyless loopback HTTP is allowed."
        ProviderFailureKind.INVALID_RESPONSE -> if (ar) "لم يُرجع المزود رد محادثة مكتملًا وصحيحًا؛ ربما بلغ حد رموز الإخراج." else "Provider did not return a complete, valid chat response; it may have reached the output token limit."
        ProviderFailureKind.INVALID_DISCOVERY -> if (ar) "أرجع المزود قائمة نماذج غير صالحة. أدخل اسم النموذج يدويًا ثم اختبر المحادثة." else "Provider returned an invalid model list. Enter a model ID manually, then test chat."
        ProviderFailureKind.INCOMPLETE_DISCOVERY -> if (ar) "أرجع المزود جزءًا من قائمة النماذج فقط. أدخل اسم النموذج يدويًا ثم اختبر المحادثة." else "Provider returned only part of its model list. Enter a model ID manually, then test chat."
        ProviderFailureKind.CANCELLED -> if (ar) "أُلغي الاختبار." else "Request cancelled."
        ProviderFailureKind.UNKNOWN -> if (ar) "تعذر إكمال طلب المزود." else "Could not complete the provider request."
    }
    return failure.httpStatus?.let { "$message (HTTP $it)" } ?: message
}

/** One explicit test must remain bounded even when normal Chat is unlimited. */
internal fun providerVerificationOutputLimit(configuredMaxTokens: Int): Int = when {
    configuredMaxTokens == 0 -> 8192
    configuredMaxTokens < 0 -> AppSettings.DEFAULT_MAX_OUTPUT_TOKENS
    else -> configuredMaxTokens.coerceAtMost(8192)
}

/** Verifies the exact production Chat SSE path, with synthetic input only. */
internal fun CloudApiClient.verifyChatStream(
    configuredMaxTokens: Int = AppSettings.DEFAULT_MAX_OUTPUT_TOKENS,
    isCancelled: () -> Boolean = { false }
): Result<Unit> {
    if (model.isBlank()) return Result.failure(ProviderFailure(ProviderFailureKind.INVALID_CONFIG))
    return generateChatStream(
        messages = listOf("user" to "Reply briefly with OK."),
        systemPrompt = "This is a connection test.",
        temperature = 0.0f,
        // Test once at the captured Chat preference (bounded even for
        // unlimited Chat). Reasoning exhaustion never grants a receipt.
        maxTokens = providerVerificationOutputLimit(configuredMaxTokens),
        onToken = {},
        isCancelled = isCancelled,
        requireStreamingProtocol = true
    ).map { Unit }
}
