package com.silentexec.android.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProcessVersionSummaryTest {
    @Test fun fixedSchemaCarriesOnlyTheOriginatingVersion() {
        assertArrayEquals(byteArrayOf(0x53, 0x45, 0x56, 0x31, 0, 0, 0, 36),
            ProcessVersionSummary.encode(36))
        for (code in listOf(1, 36, 37, Int.MAX_VALUE)) {
            assertEquals(code, ProcessVersionSummary.decode(ProcessVersionSummary.encode(code)))
        }
    }

    @Test fun unknownOldOrMalformedStateNeverFallsBackToInstalledVersion() {
        val data = ProcessVersionSummary.encode(36)
        assertNull(ProcessVersionSummary.decode(null))
        assertNull(ProcessVersionSummary.decode(data.copyOf(7)))
        assertNull(ProcessVersionSummary.decode(data.copyOf(9)))
        assertNull(ProcessVersionSummary.decode(data.copyOf().apply { this[0] = 0 }))
        assertNull(ProcessVersionSummary.decode(data.copyOf().apply { this[7] = 0 }))
        assertNull(ProcessVersionSummary.decode(data.copyOf().apply { this[4] = -1 }))
        assertNull(ProcessVersionSummary.decode("unrelated".toByteArray()))
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidVersionCannotBeRegistered() {
        ProcessVersionSummary.encode(0)
    }
}
