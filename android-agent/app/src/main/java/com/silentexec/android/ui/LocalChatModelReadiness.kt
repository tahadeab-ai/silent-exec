package com.silentexec.android.ui

/** Only admit a local Chat request after its original model prepared successfully. */
internal fun localChatModelReady(
    expectedModel: String,
    currentModel: () -> String?,
    prepare: () -> Boolean
): Boolean {
    if (expectedModel.isBlank() || currentModel() != expectedModel) return false
    return prepare() && currentModel() == expectedModel
}
