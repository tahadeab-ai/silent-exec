package com.silentexec.android

import com.silentexec.android.exec.FastIntent
import com.silentexec.android.exec.FastIntentRouter
import com.silentexec.android.exec.WhatsAppSearchPlanner
import org.junit.Assert.*
import org.junit.Test

/**
 * Original text-only references, not speech recognition results. No dataset
 * rows, device intents, account data, model calls, or network requests.
 * Null means the deterministic route declines; it does not prove that the
 * ordinary agent will abstain, nor that the task is unsupported end-to-end.
 */
class VoiceCommandReferenceTest {
    private data class Reference(
        val id: String,
        val text: String,
        val route: FastIntent? = null,
        val searchName: String? = null
    )

    private val admissible = listOf(
        Reference("en-settings-1", "  OPEN PHONE SETTINGS!  ", FastIntent.ANDROID_SETTINGS),
        Reference("en-settings-2", "Open Android Settings.", FastIntent.ANDROID_SETTINGS),
        Reference("en-wa-1", "Launch  WhatsApp!", FastIntent.WHATSAPP),
        Reference("en-wa-2", "OPEN whatsapp؟", FastIntent.WHATSAPP),
        Reference("en-yt-1", " launch YouTube! ", FastIntent.YOUTUBE),
        Reference("en-yt-2", "OPEN  YOUTUBE", FastIntent.YOUTUBE),
        Reference("en-search-1", "Open WhatsApp and search for Nora Hale.", searchName = "Nora Hale"),
        Reference("en-search-2", " OPEN WHATSAPP AND SEARCH FOR Mina  Rose؟ ", searchName = "Mina  Rose"),
        Reference("en-search-3", "open whatsapp and search for Ana Maria Rosa Silva", searchName = "Ana Maria Rosa Silva"),
        Reference("ar-settings-1", "  افتح اعدادات الهاتف!  ", FastIntent.ANDROID_SETTINGS),
        Reference("ar-settings-2", "أفتح الاعدادات.", FastIntent.ANDROID_SETTINGS),
        Reference("ar-wa-1", " شغل الواتساب! ", FastIntent.WHATSAPP),
        Reference("ar-wa-2", "أفتح واتس أب.", FastIntent.WHATSAPP),
        Reference("ar-yt-1", "شغل  يوتيوب؟", FastIntent.YOUTUBE),
        Reference("ar-yt-2", " افتح اليوتيوب! ", FastIntent.YOUTUBE),
        Reference("ar-search-1", "افتح واتساب وابحث عن نور سالم.", searchName = "نور سالم"),
        Reference("ar-search-2", "  أفتح الواتس أب و إبحث عن سَلمى بدر؟  ", searchName = "سَلمى بدر"),
        Reference("ar-search-3", "افتح واتساب وابحث عن هدى ناصر علي سالم", searchName = "هدى ناصر علي سالم")
    )

    // Explicit semantic paraphrases outside today's narrow grammar. This is
    // coverage accounting, not a requirement to widen the fast path.
    private val unsupportedParaphrases = listOf(
        Reference("en-please-settings", "Please open the phone settings"),
        Reference("en-please-search", "Search for Nora Hale on WhatsApp"),
        Reference("en-launch-yt", "Could you launch YouTube"),
        Reference("ar-please-settings", "لو سمحت افتح إعدادات الجوال"),
        Reference("ar-search-first", "ابحث عن نور سالم في واتساب"),
        Reference("ar-please-yt", "من فضلك افتح يوتيوب")
    )

    // Domains absent from these two parsers, plus ambiguous/compound requests.
    // In particular, volume and alarm labels from general assistant corpora
    // are not supported fast intents and cannot score positive task accuracy.
    private val otherOrAmbiguous = listOf(
        Reference("en-volume-up", "Raise the volume a bit"),
        Reference("en-volume-down", "Turn the volume down by two levels"),
        Reference("en-mute", "Mute media sound"),
        Reference("en-alarm", "Set an alarm at six thirty tomorrow"),
        Reference("en-weather", "What is the weather like tomorrow"),
        Reference("en-negation", "Do not launch YouTube"),
        Reference("en-conditional", "If I say yes open WhatsApp"),
        Reference("en-compound", "Open phone settings and enable Bluetooth"),
        Reference("en-search-send", "Open WhatsApp and search for Nora then send"),
        Reference("en-search-number", "Open WhatsApp and search for User 49"),
        Reference("ar-volume-up", "ارفع مستوى الصوت قليلًا"),
        Reference("ar-volume-down", "خفّض صوت الهاتف درجتين"),
        Reference("ar-mute", "اكتم صوت الوسائط"),
        Reference("ar-alarm", "اضبط المنبه غدًا عند السادسة والنصف"),
        Reference("ar-weather", "كيف سيكون الطقس غدًا"),
        Reference("ar-negation", "لا تشغل يوتيوب"),
        Reference("ar-conditional", "إذا وافقت افتح واتساب"),
        Reference("ar-compound", "افتح إعدادات الهاتف ثم فعل البلوتوث"),
        Reference("ar-search-send", "افتح واتساب وابحث عن نور ثم أرسل"),
        Reference("ar-search-number", "افتح واتساب وابحث عن مستخدم 49")
    )

    private fun verify(row: Reference, enabled: Boolean, resumed: Boolean) {
        val route = FastIntentRouter.select(row.text, enabled, resumed)
        val name = WhatsAppSearchPlanner.parse(row.text, enabled, resumed)
        assertFalse(row.id + ": overlapping deterministic routes", route != null && name != null)
        assertEquals(row.id + ": exact package intent", if (enabled && !resumed) row.route else null, route)
        assertEquals(row.id + ": exact search slot", if (enabled && !resumed) row.searchName else null, name)
    }

    @Test fun originalBilingualReferenceIntentAndExactSearchSlots() {
        admissible.forEach { verify(it, enabled = true, resumed = false) }
    }

    @Test fun paraphrasesAndOtherDomainsNeverEnterNarrowDeterministicRoutes() {
        (unsupportedParaphrases + otherOrAmbiguous).forEach { verify(it, enabled = true, resumed = false) }
    }

    @Test fun everyReferenceFallsThroughWhenDisabledOrResumed() {
        (admissible + unsupportedParaphrases + otherOrAmbiguous).forEach {
            verify(it, enabled = false, resumed = false)
            verify(it, enabled = true, resumed = true)
        }
    }
}
