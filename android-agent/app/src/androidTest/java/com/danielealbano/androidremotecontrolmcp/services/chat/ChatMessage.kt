/* Derived from GoBal (79a256a615255cad87abc3f708f11bc2c51c0327); only ChatMessage DTO; provider/network excluded. Original MIT license retained in docs/third-party/gobal-LICENSE.md. */
package com.danielealbano.androidremotecontrolmcp.services.chat

import java.io.File

/** One conversation turn on its way to a model: text plus image files (shown to vision models). */
data class ChatMessage(
    val role: String,
    val text: String,
    val images: List<File> = emptyList(),
)

