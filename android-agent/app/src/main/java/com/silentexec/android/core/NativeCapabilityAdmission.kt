package com.silentexec.android.core

import android.provider.Settings
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.util.Locale

/**
 * The reserved args.intent_type selects an Android native capability, never
 * an alternate action tier. Validate its complete contract before dispatch,
 * including when a command is a child of an approved batch.
 */
internal object NativeCapabilityAdmission {
    const val SETTINGS_PACKAGE = "com.android.settings"
    const val YOUTUBE_PACKAGE = "com.google.android.youtube"

    val settingsSections: Map<String, String> = mapOf(
        "wifi" to Settings.ACTION_WIFI_SETTINGS,
        "wi-fi" to Settings.ACTION_WIFI_SETTINGS,
        "واي فاي" to Settings.ACTION_WIFI_SETTINGS,
        "الواي فاي" to Settings.ACTION_WIFI_SETTINGS,
        "bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS,
        "بلوتوث" to Settings.ACTION_BLUETOOTH_SETTINGS,
        "البلوتوث" to Settings.ACTION_BLUETOOTH_SETTINGS,
        "display" to Settings.ACTION_DISPLAY_SETTINGS,
        "الشاشة" to Settings.ACTION_DISPLAY_SETTINGS,
        "sound" to Settings.ACTION_SOUND_SETTINGS,
        "الصوت" to Settings.ACTION_SOUND_SETTINGS,
        "battery" to Settings.ACTION_BATTERY_SAVER_SETTINGS,
        "البطارية" to Settings.ACTION_BATTERY_SAVER_SETTINGS,
        "location" to Settings.ACTION_LOCATION_SOURCE_SETTINGS,
        "الموقع" to Settings.ACTION_LOCATION_SOURCE_SETTINGS
    )

    enum class Kind(val wire: String, val allowedActions: Set<ActionType>, val keys: Set<String>) {
        DIAL("dial_number", setOf(ActionType.LAUNCH_APP), setOf("number")),
        SETTINGS("open_settings_section", setOf(ActionType.TOGGLE_SETTING), setOf("settings_action")),
        ALARM("set_alarm", setOf(ActionType.LAUNCH_APP), setOf("hour", "minute")),
        SHARE("share_text", setOf(ActionType.LAUNCH_APP), setOf("text")),
        YOUTUBE_SEARCH("youtube_search", setOf(ActionType.LAUNCH_APP), setOf("query")),
        OPEN_APP("open_app", setOf(ActionType.OPEN_ANDROID_APP, ActionType.LAUNCH_APP), setOf("app_label"))
    }

    sealed interface Decision {
        object NotRequested : Decision
        data class Accepted(val kind: Kind, val args: JsonObject) : Decision
        data class Rejected(val reason: String) : Decision
    }

    private val numberPattern = Regex("""^\+?[0-9]{4,15}$""")
    private val packagePattern = Regex("""^[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)+$""")

    fun isExplicitPackageName(value: String): Boolean = packagePattern.matches(value)

    fun evaluate(cmd: ActionCommand): Decision {
        val args = cmd.args as? JsonObject ?: return Decision.NotRequested
        if ("intent_type" !in args) return Decision.NotRequested
        val type = text(args, "intent_type")
        val kind = Kind.entries.firstOrNull { it.wire == type }
            ?: return Decision.Rejected("Unknown or invalid native capability")
        if (cmd.action !in kind.allowedActions || cmd.platform == Platform.PC) {
            return Decision.Rejected("Native capability is incompatible with the requested action or platform")
        }
        if (cmd.folder != null || cmd.actions != null || cmd.batch != null ||
            args.keys.any { it != "intent_type" && it !in kind.keys }) {
            return Decision.Rejected("Unexpected fields in native capability request")
        }

        val target = cmd.target
        val valid = when (kind) {
            Kind.DIAL -> {
                val number = text(args, "number")
                number != null && numberPattern.matches(number) && target == "tel:$number"
            }
            Kind.SETTINGS -> {
                val expected = target?.trim()?.lowercase(Locale.ROOT)?.let(settingsSections::get)
                expected != null && text(args, "settings_action") == expected
            }
            Kind.ALARM -> {
                val hour = integer(args, "hour")
                val minute = integer(args, "minute")
                hour != null && hour in 0..23 && minute != null && minute in 0..59 &&
                    target == String.format(Locale.US, "%02d:%02d", hour, minute)
            }
            Kind.SHARE -> {
                val value = text(args, "text")
                !value.isNullOrBlank() && target == value
            }
            Kind.YOUTUBE_SEARCH -> target == YOUTUBE_PACKAGE && !text(args, "query").isNullOrBlank()
            Kind.OPEN_APP -> target != null && isExplicitPackageName(target) &&
                ("app_label" !in args || !text(args, "app_label").isNullOrBlank())
        }
        return if (valid) Decision.Accepted(kind, args)
            else Decision.Rejected("Missing, invalid, or inconsistent native capability arguments")
    }

    private fun text(args: JsonObject, key: String): String? =
        (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun integer(args: JsonObject, key: String): Int? =
        (args[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
}
