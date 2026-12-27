package com.silentexec.android.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Eight bytes owned by this app; the OS associates them with the exiting
 * process through ActivityManager.setProcessStateSummary (API 30+).
 * No per-user ID, model, prompt, path, or transient task state.
 * Absence or malformed data is unknown, never the installed app version.
 */
internal object ProcessVersionSummary {
    private const val MAGIC = 0x53455631 // SEV1, fixed schema
    private const val SIZE = 8

    fun encode(versionCode: Int): ByteArray {
        require(versionCode > 0)
        return ByteBuffer.allocate(SIZE).order(ByteOrder.BIG_ENDIAN)
            .putInt(MAGIC).putInt(versionCode).array()
    }

    fun decode(data: ByteArray?): Int? {
        if (data == null || data.size != SIZE) return null
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        if (buffer.int != MAGIC) return null
        return buffer.int.takeIf { it > 0 }
    }
}
