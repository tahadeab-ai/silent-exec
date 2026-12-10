package com.silentexec.android.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encodeToString
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable
enum class ActionType {
    @SerialName("open_folder")
    OPEN_FOLDER,

    @SerialName("open_file")
    OPEN_FILE,

    @SerialName("launch_app")
    LAUNCH_APP,

    @SerialName("search_files")
    SEARCH_FILES,

    @SerialName("set_volume")
    SET_VOLUME,

    @SerialName("set_brightness")
    SET_BRIGHTNESS,

    @SerialName("create_note")
    CREATE_NOTE,

    @SerialName("copy_to_clipboard")
    COPY_TO_CLIPBOARD,

    @SerialName("delete_file")
    DELETE_FILE,

    @SerialName("move_file")
    MOVE_FILE,

    @SerialName("system_power")
    SYSTEM_POWER,

    @SerialName("open_android_app")
    OPEN_ANDROID_APP,

    @SerialName("toggle_setting")
    TOGGLE_SETTING,

    @SerialName("send_message")
    SEND_MESSAGE,

    @SerialName("open_url")
    OPEN_URL,

    @SerialName("ui_click")
    UI_CLICK,

    @SerialName("ui_type")
    UI_TYPE,

    @SerialName("ui_scroll")
    UI_SCROLL,

    @SerialName("ui_back")
    UI_BACK,

    @SerialName("ui_home")
    UI_HOME,

    @SerialName("wait")
    WAIT,

    @SerialName("done")
    DONE,

    @SerialName("reply")
    REPLY,

    @SerialName("read_file")
    READ_FILE,

    @SerialName("write_file")
    WRITE_FILE,

    @SerialName("memory_save")
    MEMORY_SAVE,

    @SerialName("web_fetch")
    WEB_FETCH,

    @SerialName("batch_actions")
    BATCH_ACTIONS;

    val tier: SafetyTier
        get() = when (this) {
            DELETE_FILE,
            MOVE_FILE,
            SYSTEM_POWER,
            TOGGLE_SETTING,
            SEND_MESSAGE,
            WRITE_FILE -> SafetyTier.TIER_2_CONFIRM
            else -> SafetyTier.TIER_1_SILENT
        }

    val wireName: String
        get() = when (this) {
            OPEN_FOLDER -> "open_folder"
            OPEN_FILE -> "open_file"
            LAUNCH_APP -> "launch_app"
            SEARCH_FILES -> "search_files"
            SET_VOLUME -> "set_volume"
            SET_BRIGHTNESS -> "set_brightness"
            CREATE_NOTE -> "create_note"
            COPY_TO_CLIPBOARD -> "copy_to_clipboard"
            DELETE_FILE -> "delete_file"
            MOVE_FILE -> "move_file"
            SYSTEM_POWER -> "system_power"
            OPEN_ANDROID_APP -> "open_android_app"
            TOGGLE_SETTING -> "toggle_setting"
            SEND_MESSAGE -> "send_message"
            OPEN_URL -> "open_url"
            UI_CLICK -> "ui_click"
            UI_TYPE -> "ui_type"
            UI_SCROLL -> "ui_scroll"
            UI_BACK -> "ui_back"
            UI_HOME -> "ui_home"
            WAIT -> "wait"
            DONE -> "done"
            REPLY -> "reply"
            READ_FILE -> "read_file"
            WRITE_FILE -> "write_file"
            MEMORY_SAVE -> "memory_save"
            WEB_FETCH -> "web_fetch"
            BATCH_ACTIONS -> "batch_actions"
        }
}

object PlatformSerializer : KSerializer<Platform> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("Platform", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: Platform) {
        val str = when (value) {
            Platform.PC -> "pc"
            Platform.ANDROID -> "android"
            Platform.ANY -> "any"
        }
        encoder.encodeString(str)
    }

    override fun deserialize(decoder: Decoder): Platform {
        val str = decoder.decodeString().trim().lowercase()
        return when (str) {
            "pc" -> Platform.PC
            "android", "mobile" -> Platform.ANDROID
            "any" -> Platform.ANY
            "windows", "linux", "macos" -> Platform.PC
            else -> Platform.ANY
        }
    }
}

@Serializable(with = PlatformSerializer::class)
enum class Platform {
    @SerialName("pc")
    PC,

    @SerialName("android")
    ANDROID,

    @SerialName("any")
    ANY
}

enum class SafetyTier {
    TIER_1_SILENT,
    TIER_2_CONFIRM
}

@Serializable
data class ActionCommand(
    val action: ActionType,
    val target: String? = null,
    val folder: String? = null,
    val args: JsonElement? = null,
    val actions: List<ActionCommand>? = null,
    val batch: List<ActionCommand>? = null,
    val platform: Platform = Platform.ANDROID,
    val confidence: Double = 0.85,
    val thought: String? = null
) {
    init {
        require(confidence in 0.0..1.0) {
            "Confidence score $confidence is out of valid range [0.0, 1.0]"
        }
    }

    fun effectiveBatchActions(): List<ActionCommand>? =
        batch?.takeIf { it.isNotEmpty() } ?: actions?.takeIf { it.isNotEmpty() }
}

@Serializable
data class MultiStepPlan(
    val steps: List<ActionCommand>
) {
    init {
        require(steps.isNotEmpty()) { "Steps cannot be empty" }
        require(steps.size <= 6) { "MultiStepPlan exceeds maximum step limit of 6 (found ${steps.size})" }
    }
}

val StrictActionJson: Json = Json {
    ignoreUnknownKeys = false
    isLenient = false
    encodeDefaults = true
}

val RuntimeActionJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
    encodeDefaults = true
}

object ActionJson {
    val strict: Json = StrictActionJson
    val runtime: Json = RuntimeActionJson

    fun fromJson(jsonStr: String): ActionCommand {
        return strict.decodeFromString<ActionCommand>(jsonStr)
    }

    fun planFromJson(jsonStr: String): MultiStepPlan {
        return strict.decodeFromString<MultiStepPlan>(jsonStr)
    }

    fun fromLlmJson(jsonStr: String): ActionCommand {
        val elem = runtime.parseToJsonElement(jsonStr)
        val obj = elem as? JsonObject ?: return runtime.decodeFromString<ActionCommand>(jsonStr)
        return decodeLenientCommand(obj)
    }

    fun planFromLlmJson(jsonStr: String): MultiStepPlan {
        val elem = runtime.parseToJsonElement(jsonStr)
        val obj = elem as? JsonObject ?: return runtime.decodeFromString<MultiStepPlan>(jsonStr)
        val stepsArr = obj["steps"] as? JsonArray
            ?: return runtime.decodeFromString<MultiStepPlan>(jsonStr)
        val steps = stepsArr.map { stepElem ->
            val stepObj = stepElem as? JsonObject
                ?: throw IllegalArgumentException("Plan step is not a JSON object")
            decodeLenientCommand(stepObj)
        }
        return MultiStepPlan(steps)
    }

    private fun decodeLenientCommand(obj: JsonObject, inBatch: Boolean = false): ActionCommand {
        val rawAction = (obj["action"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
            ?: throw IllegalArgumentException("Missing 'action' field")

        val actionType = normalizeActionType(rawAction)
        val rawId = extractNodeIdString(obj["id"]) ?: extractNodeIdString(obj["node_id"])
        val rawTarget = (obj["target"] as? JsonPrimitive)?.contentOrNull?.trim()
        val normalizedTargetId = rawTarget?.let { t ->
            val bracketMatch = Regex("^\\[?#?(\\d+)]?$").matchEntire(t)
            if (bracketMatch != null) "#${bracketMatch.groupValues[1]}" else t
        }
        val rawText = (obj["text"] as? JsonPrimitive)?.contentOrNull
            ?: (obj["args"] as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull
        val rawMsg = (obj["msg"] as? JsonPrimitive)?.contentOrNull
            ?: (obj["message"] as? JsonPrimitive)?.contentOrNull
        val rawDir = (obj["dir"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
            ?: (obj["direction"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
        val enterFlag = (obj["enter"] as? JsonPrimitive)?.booleanOrNull
            ?: (obj["args"] as? JsonObject)?.get("enter")?.jsonPrimitive?.booleanOrNull

        val resolvedTarget: String? = when (actionType) {
            ActionType.UI_CLICK -> rawId ?: normalizedTargetId
            ActionType.UI_TYPE -> rawText ?: rawTarget
            ActionType.UI_SCROLL -> when {
                rawAction.contains("up") -> "up"
                rawAction.contains("down") -> "down"
                else -> rawDir ?: rawTarget ?: "down"
            }
            ActionType.DONE -> rawMsg ?: rawTarget
            else -> rawTarget ?: rawId
        }

        val resolvedArgs: JsonElement? = when {
            actionType == ActionType.UI_TYPE && (rawId != null || enterFlag != null || rawText != null) -> {
                buildJsonObject {
                    val existing = obj["args"] as? JsonObject
                    existing?.forEach { (k, v) -> put(k, v) }
                    if (rawId != null) put("field", JsonPrimitive(rawId))
                    if (enterFlag != null) put("enter", JsonPrimitive(enterFlag))
                    if (rawText != null) put("text", JsonPrimitive(rawText))
                }
            }
            else -> obj["args"]
        }

        val platform = (obj["platform"] as? JsonPrimitive)?.contentOrNull?.let { p ->
            when (p.trim().lowercase()) {
                "pc", "windows", "linux", "macos" -> Platform.PC
                "any" -> Platform.ANY
                else -> Platform.ANDROID
            }
        } ?: Platform.ANDROID

        val confidence = (obj["confidence"] as? JsonPrimitive)?.doubleOrNull?.coerceIn(0.0, 1.0) ?: 0.85
        val thought = (obj["thought"] as? JsonPrimitive)?.contentOrNull
        val folder = (obj["folder"] as? JsonPrimitive)?.contentOrNull

        val actionsField = obj["actions"]?.takeUnless { it is JsonNull }
        val batchField = obj["batch"]?.takeUnless { it is JsonNull }
        require(actionsField == null || batchField == null) { "Use either actions or batch, not both" }
        require(!inBatch || (actionType != ActionType.BATCH_ACTIONS && actionsField == null && batchField == null)) {
            "Batch sub-actions may not be nested"
        }
        val childrenField = actionsField ?: batchField
        val children = if (actionType == ActionType.BATCH_ACTIONS) {
            val array = childrenField as? JsonArray ?: throw IllegalArgumentException("Batch requires an array of actions")
            require(array.size in 1..4) { "Batch requires 1..4 sub-actions" }
            array.map { child ->
                val childObj = child as? JsonObject ?: throw IllegalArgumentException("Batch child must be an object")
                decodeLenientCommand(childObj, inBatch = true)
            }
        } else {
            require(childrenField == null) { "Only batch_actions may contain sub-actions" }
            null
        }

        return ActionCommand(
            action = actionType,
            target = resolvedTarget,
            folder = folder,
            args = resolvedArgs,
            actions = children,
            platform = platform,
            confidence = confidence,
            thought = thought
        )
    }

    private fun extractNodeIdString(elem: JsonElement?): String? {
        val prim = elem as? JsonPrimitive ?: return null
        val content = prim.contentOrNull?.trim() ?: return null
        if (content.isEmpty()) return null
        val match = Regex("^\\[?#?(\\d+)]?$").matchEntire(content)
        return if (match != null) "#${match.groupValues[1]}" else content
    }

    private fun normalizeActionType(raw: String): ActionType {
        return when (raw) {
            "tap", "click", "press", "tap_node", "click_node", "ui_click" -> ActionType.UI_CLICK
            "type", "input", "input_text", "set_text", "search", "type_text", "ui_type" -> ActionType.UI_TYPE
            "launch_app" -> ActionType.LAUNCH_APP
            "open_app", "open", "launch", "open_android_app" -> ActionType.OPEN_ANDROID_APP
            "scroll", "scroll_down", "scroll_up", "swipe_down", "swipe_up", "swipe", "ui_scroll" -> ActionType.UI_SCROLL
            "back", "ui_back" -> ActionType.UI_BACK
            "home", "ui_home" -> ActionType.UI_HOME
            "wait", "sleep", "pause" -> ActionType.WAIT
            "done", "finish", "complete", "stop" -> ActionType.DONE
            else -> ActionType.entries.find { it.wireName == raw }
                ?: throw IllegalArgumentException("Unknown action '$raw'")
        }
    }

    fun toJson(cmd: ActionCommand): String {
        return strict.encodeToString(cmd)
    }
}
