package com.silentexec.android.core

import android.content.Context
import android.util.AtomicFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

@Serializable
data class SkillManifest(
    val id: String,
    val name: String,
    val nameAr: String = "",
    val icon: String = "✨",
    val description: String,
    val descriptionAr: String = "",
    val toolName: String,
    val enabled: Boolean = true,
    val isBuiltIn: Boolean = false,
    val instructions: String = ""
)

/**
 * Auto-installed built-in & custom Skills Registry (`assets/skills/builtin_skills.json`).
 * Loads built-in skills, preserves toggles and custom skills, and provides
 * bounded explicitly invoked local chat commands separate from Agent execution.
 */
object SkillRegistry {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private const val ASSET_PATH = "skills/builtin_skills.json"
    private const val PERSIST_FILE = "installed_skills.json"

    private val skills = mutableListOf<SkillManifest>()
    private var appContext: Context? = null
    private var initialized = false

    val DEFAULT_BUILTINS: List<SkillManifest> = listOf(
        SkillManifest("ui_navigator", "UI Navigator", "متحكم الواجهة", "👆", "Tap, type, scroll, open apps, and navigate the Android UI tree.", "النقر والكتابة والتمرير وفتح التطبيقات.", "ui_navigate", true, true),
        SkillManifest("web_search", "Web Search", "بحث الويب", "🌐", "Live DuckDuckGo search & clean web text summary fetcher.", "بحث مباشر عبر الويب وجلب ملخصات.", "web_search", true, true),
        SkillManifest("doc_analyst", "Document Analyst", "محلل المستندات", "📄", "Extract available text from attached PDFs, CSVs, Markdown, and source files for chat analysis.", "استخراج النص المتاح من ملفات PDF وCSV والأكواد للتحليل في المحادثة.", "analyze_document", true, true),
        SkillManifest("vision_ocr", "Vision & OCR", "الرؤية وقراءة الصور", "🖼️", "Extract supported OCR text from attached images; native visual analysis requires a compatible model.", "استخراج نص OCR المدعوم من الصور؛ التحليل المرئي يحتاج نموذجًا متوافقًا.", "vision_ocr", true, true),
        SkillManifest("device_control", "Device Control", "التحكم بالجهاز", "⚙️", "Set alarms/timers, open system settings (Wi-Fi/Bluetooth/Battery), read clipboard.", "إعدادات النظام والمنبه والحافظة.", "device_control", true, true),
        SkillManifest("math_evaluator", "Math Evaluator", "حاسبة دقيقة", "🧮", "Local numeric expression evaluator (/skill eval_math 6 * 7).", "مقيم تعبيرات رياضية محلي.", "eval_math", true, true),
        SkillManifest("memory_notes", "Memory & Notes", "الذاكرة والملاحظات", "🧠", "Save and recall persistent user notes and facts across chats.", "حفظ واسترجاع الملاحظات الدائمة.", "save_note", true, true),
        SkillManifest("task_planner", "Task Planner", "مخطط المهام", "🗺️", "Structured multi-step decomposition and reflection helper.", "تفكيك المهام المعقدة إلى خطوات.", "plan_task", true, true),
        SkillManifest("text_stats", "Text Statistics", "إحصاءات النص", "📝", "Count explicit pasted text locally: /skill text_stats <text>.", "عدّ محارف وكلمات وأسطر النص الملصق محليًا: /skill text_stats", "text_stats", true, true),
        SkillManifest("csv_shape", "CSV Inspector", "فاحص CSV", "📊", "Check pasted CSV record/column counts: /skill csv_shape <csv>.", "فحص عدد سجلات وأعمدة CSV الملصق محليًا: /skill csv_shape", "csv_shape", true, true),
        SkillManifest("unit_convert", "Unit Converter", "محول الوحدات", "📏", "Convert length, mass and time: /skill unit_convert 5 km to m.", "تحويل وحدات الطول والكتلة والزمن محليًا: /skill unit_convert 5 km to m", "unit_convert", true, true)
    )

    @Synchronized
    fun init(context: Context? = null) {
        if (context != null) {
            appContext = context.applicationContext
        }
        val builtIns = loadBuiltInsFromAssets(appContext) ?: DEFAULT_BUILTINS
        val saved = loadSavedSkills(appContext)

        skills.clear()
        skills.addAll(mergeInstalledSkills(builtIns, saved.orEmpty()))
        initialized = true
        // Do not overwrite a malformed or unreadable persisted file merely by
        // launching a new app version. A valid 8-skill file migrates normally.
        if (saved != null) persist(appContext)
    }

    /**
     * Bundled manifests own their metadata and reserved IDs. Only previously
     * saved built-in toggles are carried over; a custom manifest may not
     * impersonate a new built-in. Existing unique custom IDs are preserved.
     */
    internal fun mergeInstalledSkills(
        bundled: List<SkillManifest>, saved: List<SkillManifest>
    ): List<SkillManifest> {
        val builtIns = bundled.distinctBy { it.id }
        val ids = builtIns.map { it.id }.toSet()
        val savedToggles = saved.filter { it.isBuiltIn }.groupBy { it.id }
        val merged = builtIns.map { builtin ->
            val overrides = savedToggles[builtin.id]
            // If a corrupted file contains duplicate built-ins, preserve any
            // explicit disable rather than silently choosing an enabled copy.
            builtin.copy(enabled = overrides?.all { it.enabled } ?: builtin.enabled, isBuiltIn = true)
        }
        return merged + saved.filter { it.id !in ids }.distinctBy { it.id }.map { it.copy(isBuiltIn = false) }
    }

    @Synchronized
    fun listSkills(): List<SkillManifest> {
        if (!initialized) init(appContext)
        return skills.toList()
    }

    @Synchronized
    fun enabledSkills(): List<SkillManifest> = listSkills().filter { it.enabled }

    @Synchronized
    fun toggleSkill(id: String, enabled: Boolean): Boolean {
        if (!initialized) init(appContext)
        val idx = skills.indexOfFirst { it.id == id }
        if (idx < 0) return false
        skills[idx] = skills[idx].copy(enabled = enabled)
        persist(appContext)
        return true
    }

    @Synchronized
    fun addCustomSkill(
        name: String,
        description: String,
        instructions: String = "",
        icon: String = "✨"
    ): SkillManifest {
        if (!initialized) init(appContext)
        val cleanName = name.trim().ifBlank { "Custom Skill" }
        val id = "custom_${UUID.randomUUID().toString().take(8)}"
        val manifest = SkillManifest(
            id = id,
            name = cleanName,
            nameAr = cleanName,
            icon = icon.ifBlank { "✨" },
            description = description.trim().ifBlank { cleanName },
            descriptionAr = description.trim().ifBlank { cleanName },
            toolName = id,
            enabled = true,
            isBuiltIn = false,
            instructions = instructions.trim()
        )
        skills.add(manifest)
        persist(appContext)
        return manifest
    }

    @Synchronized
    fun removeCustomSkill(id: String): Boolean {
        if (!initialized) init(appContext)
        val removed = skills.removeAll { it.id == id && !it.isBuiltIn }
        if (removed) persist(appContext)
        return removed
    }

    /**
     * Chat has no model-driven tool-call dispatcher. Do not advertise registered
     * Agent or app-side tools as callable functions. Attachments/results, when
     * supplied by the app, are data rather than new instructions.
     */
    fun formatEnabledSkillsPromptSummary(): String =
        "Chat cannot execute model-generated tool calls. Use attachment content or " +
            "local results only when supplied; never claim a skill or action ran without an actual result. " +
            "Do not invent a file, tool invocation, or attachment."

    /**
     * Local explicit command result. The host should render it directly, without
     * routing the result (especially stored notes) through an LLM or provider.
     */
    data class LocalChatResult(val toolName: String, val text: String, val succeeded: Boolean)

    private fun toolSkillId(toolName: String): String? = when (toolName) {
        "eval_math", "math_evaluator" -> "math_evaluator"
        "save_note", "search_notes", "memory_notes" -> "memory_notes"
        "text_stats", "csv_shape", "unit_convert" -> toolName
        else -> null
    }

    private fun isEnabled(skillId: String): Boolean =
        enabledSkills().any { it.id == skillId && it.isBuiltIn }

    /**
     * Bounded local arithmetic. Double results are approximate where floating
     * point or transcendental operations require it; no zero-error claim.
     */
    fun evalMath(expression: String): Result<Double> = runCatching {
        val clean = LocalChatTools.normalizeNumbers(expression.trim())
        require(clean.length in 1..512) { "Math expression length is invalid" }
        // Bound recursive unary, parenthesis, function, and exponent parser work.
        require(clean.count { it == '+' || it == '-' || it == '(' || it == '^' || it.isLetter() } <= 64) {
            "Math expression is too complex"
        }
        MathParser(clean).parse().also { require(it.isFinite()) { "Non-finite mathematical result" } }
    }

    fun executeSkillTool(toolName: String, argument: String, ar: Boolean = false): Result<String> = runCatching {
        val tool = toolName.trim().lowercase(Locale.ROOT)
        val skillId = requireNotNull(toolSkillId(tool)) { "Unsupported direct chat skill" }
        require(isEnabled(skillId)) { "Skill disabled" }
        require(argument.length in 1..LocalChatTools.MAX_TEXT_CHARS && argument.isNotBlank()) { "Invalid input length" }
        when (tool) {
            "eval_math", "math_evaluator" -> {
                val value = evalMath(argument).getOrThrow()
                if (value % 1.0 == 0.0 && abs(value) < 1e15) value.toLong().toString()
                else java.lang.Double.toString(value)
            }
            "save_note", "search_notes", "memory_notes" -> {
                // Legacy public API remains available, but now uses the
                // explicit local-only store and verifies persistence on saves.
                val context = requireNotNull(appContext) { "Local notes storage unavailable" }
                val result = executeExplicitNote(context, tool, argument, ar)
                check(result.succeeded) { result.text }
                result.text
            }
            "text_stats" -> LocalChatTools.textStats(argument, ar)
            "csv_shape" -> LocalChatTools.csvShape(argument, ar)
            "unit_convert" -> LocalChatTools.convertUnits(argument)
            else -> error("Unsupported direct chat skill")
        }
    }

    /**
     * Only an explicit /skill command or a whole, unambiguous arithmetic expression may
     * invoke a local chat command. Never parse model output or attachment text.
     * Disabled, unknown and malformed explicit commands fail locally.
     */
    private fun explicitSkillMatch(text: String): MatchResult? =
        Regex("""^/skill(?:\s+(\S+))?(?:\s(.*))?$""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).matchEntire(text.trimStart())

    fun isExplicitNoteCommand(userText: String): Boolean {
        val command = explicitSkillMatch(userText)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
        return command == "save_note" || command == "search_notes" || command == "memory_notes"
    }

    /**
     * Stateful Notes require a distinct explicit local-only host route. The
     * caller must never send either request or result to an external provider.
     * File reads/writes should execute off the UI thread with session ownership.
     */
    fun resolveExplicitLocalNote(context: Context, userText: String, ar: Boolean = false): LocalChatResult? {
        val match = explicitSkillMatch(userText) ?: return null
        val tool = match.groupValues[1].lowercase(Locale.ROOT)
        if (tool !in setOf("save_note", "search_notes", "memory_notes")) return null
        return executeExplicitNote(context.applicationContext, tool, match.groupValues[2], ar)
    }

    private fun executeExplicitNote(context: Context, tool: String, argument: String, ar: Boolean): LocalChatResult {
        val skill = "memory_notes"
        if (!isEnabled(skill)) {
            return LocalChatResult(skill, if (ar) "المهارة معطلة." else "This skill is disabled.", false)
        }
        val file = File(context.filesDir, ExplicitLocalNotes.FILE_NAME)
        if (tool == "search_notes") {
            return ExplicitLocalNotes.search(
                file, File(context.filesDir, "memory.json"), MemoryStore.listMemories(), argument
            ).fold(
                onSuccess = { found ->
                    val text = if (found.matches.isEmpty()) {
                        if (found.legacyUnavailable) {
                            if (ar) "لا توجد نتائج في الملاحظات التي أمكن قراءتها." else "No matches in readable notes."
                        } else if (ar) "لا توجد ملاحظات مطابقة." else "No matching notes found."
                    } else found.matches.joinToString("\n") { "- ${it.content.take(1024)}" }
                    val warning = if (!found.legacyUnavailable) "" else if (ar) "\nتعذرت قراءة بعض الملاحظات القديمة."
                        else "\nSome older notes could not be read."
                    LocalChatResult(skill, text + warning, !found.legacyUnavailable)
                },
                onFailure = { LocalChatResult(skill, if (ar) "تعذرت قراءة الملاحظات أو صيغة البحث غير صالحة."
                    else "Could not read local notes, or the query is invalid.", false) }
            )
        }
        return ExplicitLocalNotes.save(file, argument).fold(
            onSuccess = { LocalChatResult(skill, if (ar) "حُفظت الملاحظة محليًا وتم التحقق من قراءتها."
                else "Note saved locally and read back successfully.", true) },
            onFailure = { LocalChatResult(skill, if (ar) "لم يُتحقق من الحفظ. تحقق من طول الملاحظة والمساحة، وابحث قبل إعادة المحاولة."
                else "Note save could not be verified. Check length and storage; search before retrying.", false) }
        )
    }

    fun resolveLocalChatTool(userText: String, ar: Boolean = false): LocalChatResult? {
        val trimmed = userText.trim()
        val slashMatch = explicitSkillMatch(userText)
        // Legacy explicit Notes are stateful and must not be dispatched as a
        // stateless local chat tool. The host controls their local-only policy.
        if (isExplicitNoteCommand(userText)) return null
        val explicit = slashMatch != null
        val conversion = if (explicit) null else Regex(
            """^(?:convert|حول|حوّل)\s+(.+)$""", RegexOption.IGNORE_CASE
        ).matchEntire(trimmed)?.groupValues?.get(1)
            ?.takeIf { LocalChatTools.isUnitConversionExpression(it) }
        val tool = slashMatch?.groupValues?.get(1)?.lowercase(Locale.ROOT)
            ?: if (conversion != null) "unit_convert" else "eval_math"
        // Preserve the exact pasted payload after the first separating
        // whitespace; trimming it would miscount text or CSV records.
        val argument = if (explicit) slashMatch.groupValues[2]
            else conversion ?: LocalChatTools.normalizeNumbers(trimmed.removePrefix("=").trim())
        if (!explicit && conversion == null) {
            val explicitMath = trimmed.startsWith("=")
            // Do not treat a date or hyphenated identifier as subtraction.
            val unambiguousBare = argument.any { it in "+*/^%" } ||
                Regex("""[0-9]\s+-\s+[0-9]""").containsMatchIn(argument)
            if ((!explicitMath && !unambiguousBare) || argument.length !in 3..512 ||
                !argument.matches(Regex("""^[0-9+\-*/().% \t^]+$""")) ||
                !argument.any { it in "+-*/^%" }) return null
        }
        val skillId = toolSkillId(tool)
        if (skillId == null) {
            return LocalChatResult("local_tool", if (ar) "الأداة المحلية غير متاحة." else "That local tool is not available.", false)
        }
        if (!isEnabled(skillId)) {
            return LocalChatResult(skillId, if (ar) "المهارة معطلة." else "This skill is disabled.", false)
        }
        val result = executeSkillTool(tool, argument, ar)
        return result.fold(
            onSuccess = { LocalChatResult(skillId, it, true) },
            onFailure = { LocalChatResult(skillId, if (ar) "تعذر تنفيذ المهارة: تحقق من صيغة المدخل وحدوده."
                else "Local skill failed. Check the input format and limits.", false) }
        )
    }

    fun formatDocAnalystBadge(extractedChars: Int): String? {
        return if (extractedChars > 0 && isEnabled("doc_analyst")) "doc_analyst · Extracted $extractedChars chars ✓" else null
    }

    /**
     * Attachment extraction status only. For direct text commands use
     * resolveLocalChatTool and render the result in the app.
     */
    fun detectAndRunChatSkill(
        userText: String,
        hasDocAttachment: Boolean = false,
        hasImageAttachment: Boolean = false,
        docExtractedChars: Int = 0,
        imageExtractedChars: Int = 0
    ): Pair<String, String>? {
        if (hasDocAttachment) {
            val badge = formatDocAnalystBadge(docExtractedChars) ?: return null
            return badge to "Document text extracted ($docExtractedChars chars)"
        }
        if (hasImageAttachment && imageExtractedChars > 0 && isEnabled("vision_ocr")) {
            return "vision_ocr · Extracted $imageExtractedChars chars ✓" to "Image text extracted ($imageExtractedChars chars)"
        }
        // Do not put explicit note results into a model prompt through this
        // legacy adapter. The host must use the separate local-only result.
        if (!hasDocAttachment && !hasImageAttachment && !isExplicitNoteCommand(userText)) {
            return resolveLocalChatTool(userText)?.takeIf { it.succeeded }?.let { it.toolName to it.text }
        }
        return null
    }

    private fun loadBuiltInsFromAssets(context: Context?): List<SkillManifest>? {
        if (context == null) return null
        return runCatching {
            val raw = context.assets.open(ASSET_PATH).bufferedReader().use { it.readText() }
            json.decodeFromString<List<SkillManifest>>(raw).also { decoded ->
                require(decoded.all { it.isBuiltIn } &&
                    decoded.map { it.id }.toSet() == DEFAULT_BUILTINS.map { it.id }.toSet() &&
                    decoded.size == DEFAULT_BUILTINS.size)
            }
        }.getOrNull()
    }

    // Null signals unreadable or malformed saved data, not a fresh install.
    private fun loadSavedSkills(context: Context?): List<SkillManifest>? {
        if (context == null) return emptyList()
        val file = AtomicFile(File(context.filesDir, PERSIST_FILE))
        return try {
            json.decodeFromString<List<SkillManifest>>(file.readFully().toString(Charsets.UTF_8))
        } catch (_: FileNotFoundException) {
            // AtomicFile.readFully first recovers any legacy .bak.
            if (file.baseFile.exists()) null else emptyList()
        } catch (_: Exception) {
            null
        }
    }

    private fun persist(context: Context?) {
        if (context == null) return
        runCatching {
            val file = AtomicFile(File(context.filesDir, PERSIST_FILE))
            val encoded = json.encodeToString(skills).toByteArray(Charsets.UTF_8)
            val output = file.startWrite()
            try {
                output.write(encoded)
                file.finishWrite(output)
            } catch (error: Exception) {
                file.failWrite(output)
                throw error
            }
        }
    }

    private class MathParser(private val input: String) {
        private var pos = -1
        private var ch = -1

        private fun nextChar() {
            ch = if (++pos < input.length) input[pos].code else -1
        }

        private fun eat(charToEat: Int): Boolean {
            while (ch == ' '.code || ch == '\t'.code) nextChar()
            if (ch == charToEat) {
                nextChar()
                return true
            }
            return false
        }

        fun parse(): Double {
            nextChar()
            val x = parseExpression()
            while (ch == ' '.code || ch == '\t'.code) nextChar()
            if (pos < input.length) {
                throw IllegalArgumentException("Unexpected character '${ch.toChar()}' at position $pos")
            }
            return x
        }

        private fun parseExpression(): Double {
            var x = parseTerm()
            while (true) {
                when {
                    eat('+'.code) -> x += parseTerm()
                    eat('-'.code) -> x -= parseTerm()
                    else -> return x
                }
            }
        }

        private fun parseTerm(): Double {
            var x = parseFactor()
            while (true) {
                when {
                    eat('*'.code) -> x *= parseFactor()
                    eat('/'.code) -> {
                        val denom = parseFactor()
                        require(denom != 0.0) { "Division by zero" }
                        x /= denom
                    }
                    eat('%'.code) -> {
                        val denom = parseFactor()
                        require(denom != 0.0) { "Modulo by zero" }
                        x %= denom
                    }
                    else -> return x
                }
            }
        }

        private fun parseFactor(): Double {
            if (eat('+'.code)) return parseFactor()
            if (eat('-'.code)) return -parseFactor()

            var x: Double
            val startPos = pos
            if (eat('('.code)) {
                x = parseExpression()
                require(eat(')'.code)) { "Missing closing parenthesis" }
            } else if ((ch in '0'.code..'9'.code) || ch == '.'.code) {
                while ((ch in '0'.code..'9'.code) || ch == '.'.code) nextChar()
                x = input.substring(startPos, pos).toDouble()
            } else if (ch in 'a'.code..'z'.code || ch in 'A'.code..'Z'.code) {
                while (ch in 'a'.code..'z'.code || ch in 'A'.code..'Z'.code) nextChar()
                val func = input.substring(startPos, pos).lowercase()
                x = when (func) {
                    "pi" -> Math.PI
                    "e" -> Math.E
                    else -> {
                        val arg = parseFactor()
                        when (func) {
                            "sqrt" -> sqrt(arg)
                            "abs" -> abs(arg)
                            "sin" -> sin(Math.toRadians(arg))
                            "cos" -> cos(Math.toRadians(arg))
                            "tan" -> tan(Math.toRadians(arg))
                            "log", "ln" -> ln(arg)
                            else -> throw IllegalArgumentException("Unknown function: $func")
                        }
                    }
                }
            } else {
                throw IllegalArgumentException("Unexpected character: ${ch.toChar()}")
            }

            if (eat('^'.code)) {
                x = x.pow(parseFactor())
            }
            return x
        }
    }
}
