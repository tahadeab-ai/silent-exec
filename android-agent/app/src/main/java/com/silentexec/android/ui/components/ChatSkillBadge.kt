package com.silentexec.android.ui.components

/** Historical extraction metadata is not evidence of model comprehension. */
internal fun chatSkillBadgeText(skill: String, ar: Boolean): String {
    val extraction = Regex("""^(doc_analyst|vision_ocr) · (?:Read|Extracted) (\d{1,8}) chars(?: ✓)?$""")
        .matchEntire(skill)
    if (extraction != null) {
        val document = extraction.groupValues[1] == "doc_analyst"
        val count = extraction.groupValues[2]
        return if (ar) {
            if (document) "نص المستند المستخرج: $count حرف" else "نص OCR المستخرج: $count حرف"
        } else {
            if (document) "Document text extracted: $count chars" else "OCR text extracted: $count chars"
        }
    }
    val name = when (skill) {
        "math_evaluator" -> if (ar) "الحاسبة" else "Calculator"
        "text_stats" -> if (ar) "إحصاءات النص" else "Text statistics"
        "csv_shape" -> if (ar) "فاحص CSV" else "CSV inspector"
        "unit_convert" -> if (ar) "محول الوحدات" else "Unit converter"
        "memory_notes" -> if (ar) "الملاحظات المحلية" else "Local notes"
        else -> null
    }
    return if (name != null) {
        if (ar) "نتيجة محلية: $name" else "Local result: $name"
    } else {
        // Older badges may not represent successfully executed tools.
        val historical = skill.trim().trimEnd('✓').trimEnd().take(160)
        if (ar) "سجل المهارة: $historical" else "Recorded skill: $historical"
    }
}
