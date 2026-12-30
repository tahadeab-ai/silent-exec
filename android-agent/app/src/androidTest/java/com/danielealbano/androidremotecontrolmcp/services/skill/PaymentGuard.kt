/* Derived from GoBal (79a256a615255cad87abc3f708f11bc2c51c0327); only lexical payment guard; inlined upstream SelectorMatcher.squeeze. Original MIT license retained in docs/third-party/gobal-LICENSE.md. */
package com.danielealbano.androidremotecontrolmcp.services.skill

/**
 * Replays never spend money: a tap on a control that submits an order or pays is not made, the
 * run stops there and the user takes over, however the skill was recorded or written.
 */
object PaymentGuard {
    private val KEYWORDS =
        listOf(
            "提交订单",
            "确认下单",
            "立即下单",
            "去支付",
            "立即支付",
            "确认支付",
            "确认付款",
            "立即付款",
            "支付",
            "付款",
            "买单",
            "pay now",
            "place order",
            "submit order",
            "confirm payment",
        )

    fun blocks(label: String): Boolean {
        val squeezed = label.filterNot { it.isWhitespace() }.lowercase()
        return squeezed.isNotEmpty() && KEYWORDS.any { squeezed.contains(it.filterNot { c -> c.isWhitespace() }.lowercase()) }
    }
}
