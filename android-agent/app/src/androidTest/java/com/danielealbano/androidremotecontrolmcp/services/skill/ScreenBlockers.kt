/* Derived from GoBal (79a256a615255cad87abc3f708f11bc2c51c0327); only text blocker; platform traversal and replay not imported. Original MIT license retained in docs/third-party/gobal-LICENSE.md. */
package com.danielealbano.androidremotecontrolmcp.services.skill


/**
 * Screens a replay must hand to the user instead of working around: a risk-control check
 * (美团 Yoda slider, "依次点击" puzzles) or a login page. A replay never solves either; it stops
 * and says so, rather than timing out on "control not found" or swiping across a slider.
 */
object ScreenBlockers {
    private val CAPTCHA =
        listOf("滑块验证", "向右滑动", "拖动滑块", "完成拼图", "安全验证", "人机验证", "请完成验证", "请依次点击", "最短线连接")
    private val LOGIN = listOf("欢迎登录", "获取短信验证码")

    const val CAPTCHA_REASON = "App 弹出了人机验证，需要你自己完成，完成后再说一遍"
    const val LOGIN_REASON = "App 要求登录，需要你自己登录，登录后再说一遍"

    /** [reason] for a screen given as its words alone (the in-app agent reads the screen as text). */
    fun reasonInText(text: String): String? {
        val shown = text.filterNot { it.isWhitespace() }.lowercase()
        return when {
            CAPTCHA.any { shown.contains(it.filterNot { c -> c.isWhitespace() }.lowercase()) } -> CAPTCHA_REASON
            LOGIN.any { shown.contains(it.filterNot { c -> c.isWhitespace() }.lowercase()) } -> LOGIN_REASON
            else -> null
        }
    }

}
