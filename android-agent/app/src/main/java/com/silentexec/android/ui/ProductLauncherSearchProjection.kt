package com.silentexec.android.ui

import com.silentexec.android.exec.LocalLauncherChoice
import com.silentexec.android.exec.LocalLauncherChooserSnapshot
import java.text.Normalizer
import java.util.Collections
import java.util.Locale

/**
 * Immutable presentation-only filter of one already issued launcher snapshot.
 * It does not obtain inventory, resolve a goal, mint consent, or dispatch.
 * Rows retain the original referents required by LocalLauncherLookup.
 */
internal class ProductLauncherSearchProjection private constructor(
    val snapshot: LocalLauncherChooserSnapshot,
    val revision: Long,
    val queryValid: Boolean,
    choices: List<LocalLauncherChoice>
) {
    val choices: List<LocalLauncherChoice> = Collections.unmodifiableList(choices.toList())

    fun contains(choice: LocalLauncherChoice): Boolean = choices.any { it === choice }

    override fun toString() = "ProductLauncherSearchProjection(redacted)"

    companion object {
        const val MAX_QUERY_CHARS = 256

        private fun safe(query: String): Boolean =
            query.length <= MAX_QUERY_CHARS && query.none { c ->
                Character.isISOControl(c) || Character.getType(c) == Character.FORMAT.toInt() ||
                    Character.getType(c) == Character.LINE_SEPARATOR.toInt() ||
                    Character.getType(c) == Character.PARAGRAPH_SEPARATOR.toInt()
            }

        private fun normalized(value: String): String =
            Normalizer.normalize(value, Normalizer.Form.NFC).lowercase(Locale.ROOT)

        /** Literal user filter, preserving original sort order and exact row identity. */
        fun create(snapshot: LocalLauncherChooserSnapshot, revision: Long,
                   query: String): ProductLauncherSearchProjection? {
            if (revision < 0L) return null
            if (!safe(query)) return ProductLauncherSearchProjection(snapshot, revision, false, emptyList())
            val needle = normalized(query.trim())
            val rows = if (needle.isEmpty()) snapshot.choices else snapshot.choices.filter { choice ->
                normalized(choice.displayedLabel).contains(needle) ||
                    normalized(choice.identity.packageName).contains(needle) ||
                    normalized(choice.identity.activityName).contains(needle)
            }
            return ProductLauncherSearchProjection(snapshot, revision, true, rows)
        }
    }
}

/** Binding produced only while rendering a row of one exact native list and projection. */
internal class ProductLauncherSearchRowBinding private constructor(
    val owner: Any,
    val projection: ProductLauncherSearchProjection,
    val choice: LocalLauncherChoice,
    val position: Int,
    val shownText: String
) {
    override fun toString() = "ProductLauncherSearchRowBinding(redacted)"

    companion object {
        fun bind(owner: Any, projection: ProductLauncherSearchProjection, position: Int,
                 item: LocalLauncherChoice, shownText: String): ProductLauncherSearchRowBinding? {
            if (!projection.queryValid || projection.choices.getOrNull(position) !== item) return null
            return ProductLauncherSearchRowBinding(owner, projection, item, position, shownText)
        }
    }
}

/** A user-checked row in one exact projection, never a launch capability. */
internal class ProductLauncherSearchSelection private constructor(
    val binding: ProductLauncherSearchRowBinding
) {
    val choice: LocalLauncherChoice get() = binding.choice

    fun current(owner: Any, actual: ProductLauncherSearchProjection?, checkedPosition: Int,
                actualItem: Any?): Boolean =
        owner === binding.owner && actual != null && actual === binding.projection && actual.queryValid &&
            binding.position == checkedPosition && actualItem === choice &&
            actual.choices.getOrNull(binding.position) === choice

    override fun toString() = "ProductLauncherSearchSelection(redacted)"

    companion object {
        fun fromCheckedRow(owner: Any, projection: ProductLauncherSearchProjection, position: Int,
                           checkedPosition: Int, actualItem: Any?, actualBinding: Any?,
                           actualText: String): ProductLauncherSearchSelection? {
            val binding = actualBinding as? ProductLauncherSearchRowBinding ?: return null
            val choice = actualItem as? LocalLauncherChoice ?: return null
            if (!projection.queryValid || position < 0 || position != checkedPosition ||
                binding.owner !== owner || binding.projection !== projection ||
                binding.position != position || binding.choice !== choice ||
                binding.shownText != actualText || projection.choices.getOrNull(position) !== choice) return null
            return ProductLauncherSearchSelection(binding)
        }
    }
}
