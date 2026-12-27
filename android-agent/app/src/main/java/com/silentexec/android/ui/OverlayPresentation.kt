package com.silentexec.android.ui

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.text.method.ScrollingMovementMethod
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.text.BidiFormatter
import com.google.android.material.button.MaterialButton
import com.silentexec.android.R
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.ThemeMode
import java.util.Locale
import kotlin.math.roundToInt

/** Presentation only. Neither the selected mode nor any overlay admission/action state is mutated. */
internal object OverlayPresentation {
    private const val EDGE_DP = 12

    fun visualContext(base: Context): Context {
        val settings = AppSettings(base)
        val locale = Locale.forLanguageTag(if (settings.language == "ar") "ar" else "en")
        val config = Configuration(base.resources.configuration).apply {
            setLocale(locale)
            setLayoutDirection(locale)
            val night = when (settings.themeMode) {
                ThemeMode.DARK -> Configuration.UI_MODE_NIGHT_YES
                ThemeMode.LIGHT -> Configuration.UI_MODE_NIGHT_NO
                ThemeMode.SYSTEM -> uiMode and Configuration.UI_MODE_NIGHT_MASK
            }
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
        }
        return ContextThemeWrapper(base.createConfigurationContext(config), R.style.Theme_SilentExec_FloatingOverlay)
    }

    fun dp(value: Int, density: Float): Int = (value * density).roundToInt()

    fun panelWidthPx(screenWidth: Int, density: Float, requestedDp: Int): Int =
        minOf(dp(requestedDp, density), (screenWidth - dp(EDGE_DP * 2, density)).coerceAtLeast(1))

    fun panelWidthPx(context: Context, requestedDp: Int): Int =
        panelWidthPx(
            context.resources.displayMetrics.widthPixels,
            context.resources.displayMetrics.density,
            requestedDp
        )

    fun clampStartOffset(start: Int, screenWidth: Int, panelWidth: Int, margin: Int): Int {
        val max = (screenWidth - panelWidth).coerceAtLeast(0)
        val low = margin.coerceAtMost(max / 2)
        return start.coerceIn(low, max - low)
    }

    fun horizontalDelta(physicalDelta: Int, rtl: Boolean): Int =
        if (rtl) -physicalDelta else physicalDelta

    fun wrapStatus(context: Context, text: String): CharSequence {
        val isArabic = AppSettings(context).language == "ar"
        return BidiFormatter.getInstance(isArabic).unicodeWrap(text)
    }

    fun modeLabel(base: Context): String {
        val context = visualContext(base)
        val settings = AppSettings(base)
        val mode = when (settings.executionMode) {
            ExecutionMode.SILENT -> R.string.overlay_mode_silent
            ExecutionMode.INTERACTIVE -> R.string.overlay_mode_interactive
            ExecutionMode.DRY_RUN -> R.string.overlay_mode_dry_run
        }
        val source = when (settings.inferenceSource) {
            InferenceSource.OFFLINE -> R.string.overlay_source_offline
            InferenceSource.LAN_BRIDGE -> R.string.overlay_source_lan
            InferenceSource.OPENAI_COMPAT -> R.string.overlay_source_cloud
        }
        return context.getString(R.string.overlay_mode_format, context.getString(mode), context.getString(source))
    }

    private fun shape(fill: Int, radius: Int, density: Float, outline: Int? = null) =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radius, density).toFloat()
            outline?.let { setStroke(dp(1, density), it) }
        }

    /** Reapply on theme, locale or size changes without replacing the active view/draft. */
    fun refresh(root: View, base: Context) {
        val context = visualContext(base)
        val config = context.resources.configuration
        val metrics = context.resources.displayMetrics
        val direction = config.layoutDirection
        val key = "${config.uiMode}|${direction}|${config.fontScale}|${metrics.widthPixels}|${metrics.heightPixels}|${metrics.density}"
        if (root.getTag(R.id.overlay_appearance_key) == key) return
        root.setTag(R.id.overlay_appearance_key, key)
        root.layoutDirection = direction
        val density = metrics.density
        val surface = context.getColor(R.color.overlay_surface)
        val variant = context.getColor(R.color.overlay_variant)
        val outline = context.getColor(R.color.overlay_outline)
        val text = context.getColor(R.color.overlay_text)
        val secondary = context.getColor(R.color.overlay_secondary)
        val primary = context.getColor(R.color.overlay_primary)
        val onPrimary = context.getColor(R.color.overlay_on_primary)
        val error = context.getColor(R.color.overlay_error)
        val ripple = ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, 28))

        fun view(id: Int): View? = root.findViewById(id)
        // Existing overlay views keep their original inflation context. Resolve SP against
        // the current configuration's metrics (including platform font scaling) once,
        // then assign PX to avoid scaling a second time via that old view context.
        fun setScaledTextSize(label: TextView, sp: Float) {
            label.setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, metrics)
            )
        }
        fun label(id: Int, stringId: Int? = null, color: Int = text, sizeSp: Float = 14f) {
            (view(id) as? TextView)?.apply {
                textLocale = config.locales[0]
                setTextColor(color)
                setScaledTextSize(this, sizeSp)
                if (stringId != null) setText(context.getString(stringId))
                if (movementMethod is ScrollingMovementMethod) {
                    maxHeight = confirmationMaxHeight(base)
                }
            }
        }
        fun panel(id: Int, widthDp: Int) {
            view(id)?.let {
                it.background = shape(surface, 16, density, outline)
                val lp = it.layoutParams
                if (lp != null) {
                    lp.width = panelWidthPx(base, widthDp)
                    it.layoutParams = lp
                }
            }
        }

        view(R.id.flBubbleIcon)?.apply {
            val fill = shape(surface, 16, density, outline)
            background = RippleDrawable(ripple, fill, null)
            contentDescription = context.getString(R.string.overlay_open_console)
        }
        listOf(R.id.ivFloatingBubbleIcon, R.id.ivFloatingConsoleIcon).forEach {
            (view(it) as? ImageView)?.setColorFilter(primary)
        }
        panel(R.id.cardMiniConsole, 300)
        panel(R.id.llFloatingPill, 280)
        // The live root's WindowManager LayoutParams width is owned by its controller.
        if (root.id == R.id.llLivePillRoot) {
            root.background = shape(surface, 16, density, outline)
        }
        listOf(R.id.vFloatingPillStatusDot, R.id.vPillStatusDot).forEach {
            view(it)?.background = shape(primary, 16, density)
        }
        label(R.id.tvFloatingConsoleTitle, R.string.app_name, sizeSp = 16f)
        label(R.id.tvFloatingModeBadge, color = secondary)
        view(R.id.tvFloatingModeBadge)?.background = shape(variant, 10, density)
        label(R.id.tvFloatingPillStatus)
        label(R.id.tvPillStatus)
        (view(R.id.etFloatingCommand) as? EditText)?.apply {
            textLocale = config.locales[0]
            background = shape(variant, 12, density, outline)
            setTextColor(text)
            setHintTextColor(secondary)
            setScaledTextSize(this, 16f)
            hint = context.getString(R.string.command_hint)
        }

        fun action(id: Int, stringId: Int, iconOnly: Boolean, color: Int, fill: Int, stroke: Int? = null) {
            (view(id) as? MaterialButton)?.apply {
                textLocale = config.locales[0]
                if (iconOnly) contentDescription = context.getString(stringId) else setText(context.getString(stringId))
                setTextColor(color)
                setScaledTextSize(this, 14f)
                iconTint = ColorStateList.valueOf(color)
                backgroundTintList = ColorStateList.valueOf(fill)
                rippleColor = ripple
                strokeWidth = if (stroke != null) dp(1, density) else 0
                strokeColor = ColorStateList.valueOf(stroke ?: Color.TRANSPARENT)
                cornerRadius = dp(12, density)
            }
        }

        action(R.id.btnFloatingClose, R.string.overlay_close_console, true, secondary, Color.TRANSPARENT)
        action(R.id.btnFloatingMic, R.string.overlay_voice, true, primary, Color.TRANSPARENT)
        action(R.id.btnFloatingExecute, R.string.execute_btn, false, onPrimary, primary)
        listOf(R.id.btnFloatingPillStop, R.id.btnPillStop).forEach {
            action(it, R.string.overlay_stop, true, error, Color.TRANSPARENT)
        }
        listOf(R.id.btnFloatingPillAllow, R.id.btnPillAllow).forEach {
            action(it, R.string.overlay_allow, false, onPrimary, primary)
        }
        listOf(R.id.btnFloatingPillDeny, R.id.btnPillDeny).forEach {
            action(it, R.string.overlay_deny, false, error, surface, outline)
        }

        // Two 48dp actions remain reachable at large font sizes and narrow widths.
        val stack = config.fontScale >= 1.8f || panelWidthPx(base, 280) < dp(240, density)
        listOf(R.id.llFloatingPillConfirmActions, R.id.llPillConfirmActions).forEach { id ->
            (view(id) as? LinearLayout)?.apply {
                orientation = if (stack) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                for (i in 0 until childCount) {
                    getChildAt(i).layoutParams = LinearLayout.LayoutParams(
                        if (stack) LinearLayout.LayoutParams.MATCH_PARENT else 0,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        if (stack) 0f else 1f
                    ).apply {
                        if (i > 0) {
                            if (stack) topMargin = dp(4, density)
                            else marginStart = dp(8, density)
                        }
                    }
                }
            }
        }
    }

    private fun confirmationMaxHeight(base: Context): Int =
        (base.resources.displayMetrics.heightPixels * 0.35f).toInt()
            .coerceAtLeast(dp(48, base.resources.displayMetrics.density))

    /** A confirmation is scrollable instead of obscuring or truncating its requested action. */
    fun showStatus(status: TextView?, base: Context, message: String, confirmation: Boolean) {
        status ?: return
        status.text = wrapStatus(base, message)
        status.scrollTo(0, 0)
        if (confirmation) {
            status.ellipsize = null
            status.maxHeight = confirmationMaxHeight(base)
            status.movementMethod = ScrollingMovementMethod.getInstance()
            status.isVerticalScrollBarEnabled = true
        } else {
            status.maxLines = 3
            status.ellipsize = TextUtils.TruncateAt.END
            status.movementMethod = null
            status.isVerticalScrollBarEnabled = false
        }
    }
}
