/* Derived from GoBal (79a256a615255cad87abc3f708f11bc2c51c0327); only ChatApiResult DTO; root/loopback logic excluded. Original MIT license retained in docs/third-party/gobal-LICENSE.md. */
package com.danielealbano.androidremotecontrolmcp.services.chat

data class ChatApiResult(
    val ok: Boolean,
    val content: String = "",
    val error: String = "",
    /** What a reasoning model thought before answering, when the service sends it; never part of [content]. */
    val reasoning: String = "",
)
