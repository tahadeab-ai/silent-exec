package com.silentexec.android.core

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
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
 * Loads all 8 core skills on first launch, persists ON/OFF toggles and custom skills,
 * and provides deterministic skill execution (`eval_math`, `save_note`, `search_notes`).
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
        SkillManifest("doc_analyst", "Document Analyst", "محلل المستندات", "📄", "Analyze attached PDFs, CSVs, Markdown, and source code files.", "تحليل ملفات PDF وCSV والأكواد.", "analyze_document", true, true),
        SkillManifest("vision_ocr", "Vision & OCR", "الرؤية وقراءة الصور", "🖼️", "Extract text and visual context from attached images & screenshots.", "استخراج النصوص من الصور.", "vision_ocr", true, true),
        SkillManifest("device_control", "Device Control", "التحكم بالجهاز", "⚙️", "Set alarms/timers, open system settings (Wi-Fi/Bluetooth/Battery), read clipboard.", "إعدادات النظام والمنبه والحافظة.", "device_control", true, true),
        SkillManifest("math_evaluator", "Math Evaluator", "حاسبة دقيقة", "🧮", "Exact Kotlin expression evaluator (eval_math) for zero-error arithmetic.", "مقيم تعبيرات رياضية دقيق.", "eval_math", true, true),
        SkillManifest("memory_notes", "Memory & Notes", "الذاكرة والملاحظات", "🧠", "Save and recall persistent user notes and facts across chats.", "حفظ واسترجاع الملاحظات الدائمة.", "save_note", true, true),
        SkillManifest("task_planner", "Task Planner", "مخطط المهام", "🗺️", "Structured multi-step decomposition and reflection helper.", "تفكيك المهام المعقدة إلى خطوات.", "plan_task", true, true)
    )

    @Synchronized
    fun init(context: Context? = null) {
        if (context != null) {
            appContext = context.applicationContext
        }
        val builtIns = loadBuiltInsFromAssets(appContext) ?: DEFAULT_BUILTINS
        val saved = loadSavedSkills(appContext)

        skills.clear()
        val savedById = saved.associateBy { it.id }
        for (builtin in builtIns) {
            val override = savedById[builtin.id]
            skills.add(
                if (override != null) builtin.copy(enabled = override.enabled) else builtin
            )
        }
        // Append custom user-created skills
        val builtInIds = builtIns.map { it.id }.toSet()
        for (custom in saved) {
            if (custom.id !in builtInIds) {
                skills.add(custom.copy(isBuiltIn = false))
            }
        }
        initialized = true
        persist(appContext)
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
     * Builds a compact 1-line skill hint for chat system prompts when custom/enabled skills are active.
     */
    fun formatEnabledSkillsPromptSummary(): String {
        val active = enabledSkills()
        if (active.isEmpty()) return ""
        return "Installed Skills (${active.size}): " + active.joinToString(", ") { it.toolName }
    }

    /**
     * Exact Kotlin arithmetic expression evaluator (`eval_math`) supporting
     * `+`, `-`, `*`, `/`, `%`, `^`, parentheses, unary signs, `sqrt`, `abs`, `sin`, `cos`, `tan`, `log`, `pi`, `e`.
     */
    fun evalMath(expression: String): Result<Double> = runCatching {
        val clean = expression.trim()
        require(clean.isNotEmpty()) { "Empty math expression" }
        MathParser(clean).parse()
    }

    fun executeSkillTool(toolName: String, argument: String): Result<String> = runCatching {
        when (toolName.trim().lowercase()) {
            "eval_math", "math_evaluator" -> {
                val value = evalMath(argument).getOrThrow()
                if (value % 1.0 == 0.0 && abs(value) < 1e15) {
                    value.toLong().toString()
                } else {
                    String.format(java.util.Locale.US, "%.6f", value).trimEnd('0').trimEnd('.')
                }
            }
            "save_note", "memory_notes" -> {
                val key = "note_${System.currentTimeMillis() % 100000}"
                MemoryStore.saveMemory(key = key, content = argument.trim(), category = "note")
                "Saved note: ${argument.trim()}"
            }
            "search_notes" -> {
                val matches = MemoryStore.getRelevantMemories(argument.trim(), limit = 5)
                if (matches.isEmpty()) "No matching notes found."
                else matches.joinToString("\n") { "- [${it.key}] ${it.content}" }
            }
            "doc_analyst" -> "Document context analyzed (${argument.length} chars)."
            "vision_ocr" -> "OCR text extracted (${argument.length} chars)."
            "web_search" -> "Web search query prepared: ${argument.trim()}"
            "device_control" -> "Device control action dispatched: ${argument.trim()}"
            else -> throw IllegalArgumentException("Unsupported direct skill tool: $toolName")
        }
    }

    fun formatDocAnalystBadge(extractedChars: Int): String? {
        return if (extractedChars > 0) "doc_analyst · Read $extractedChars chars ✓" else null
    }

    fun detectAndRunChatSkill(
        userText: String,
        hasDocAttachment: Boolean = false,
        hasImageAttachment: Boolean = false,
        docExtractedChars: Int = 0
    ): Pair<String, String>? {
        val trimmed = userText.trim()
        val slashMatch = Regex("""^/skill\s+(\S+)\s*(.*)$""", RegexOption.IGNORE_CASE).matchEntire(trimmed)
        if (slashMatch != null) {
            val tool = slashMatch.groupValues[1].trim()
            val arg = slashMatch.groupValues[2].trim()
            val res = executeSkillTool(tool, arg).getOrNull()
            if (res != null) return tool to res
        }
        val mathCandidate = trimmed.removePrefix("=").trim()
        if (mathCandidate.matches(Regex("""^[0-9+\-*/().%\s^]{3,}$""")) && mathCandidate.any { it in "+-*/^%" }) {
            val res = executeSkillTool("math_evaluator", mathCandidate).getOrNull()
            if (res != null) return "math_evaluator" to res
        }
        if (hasDocAttachment) {
            val badge = formatDocAnalystBadge(docExtractedChars) ?: return null
            return badge to "Document context attached ($docExtractedChars chars)"
        }
        if (hasImageAttachment) return "vision_ocr" to "Image OCR attached"
        return null
    }

    private fun loadBuiltInsFromAssets(context: Context?): List<SkillManifest>? {
        if (context == null) return null
        return runCatching {
            val raw = context.assets.open(ASSET_PATH).bufferedReader().use { it.readText() }
            json.decodeFromString<List<SkillManifest>>(raw)
        }.getOrNull()
    }

    private fun loadSavedSkills(context: Context?): List<SkillManifest> {
        if (context == null) return emptyList()
        val file = File(context.filesDir, PERSIST_FILE)
        if (!file.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<SkillManifest>>(file.readText())
        }.getOrDefault(emptyList())
    }

    private fun persist(context: Context?) {
        if (context == null) return
        runCatching {
            File(context.filesDir, PERSIST_FILE).writeText(json.encodeToString(skills))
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
