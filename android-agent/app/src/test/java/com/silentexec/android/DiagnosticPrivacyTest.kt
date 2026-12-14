package com.silentexec.android

import com.silentexec.android.core.CrashDiagnosticStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticPrivacyTest {
    @Test
    fun stackExportUsesExceptionTypesWithoutFreeText() {
        val error = IllegalStateException(
            "fixture-private-outer",
            IllegalArgumentException("fixture-private-cause")
        )
        val output = CrashDiagnosticStore.formatDiagnosticStack(error)
        assertTrue(output.contains("java.lang.IllegalStateException"))
        assertTrue(output.contains("Caused by: java.lang.IllegalArgumentException"))
        assertTrue(output.contains("at com.silentexec.android.DiagnosticPrivacyTest."))
        assertFalse(output.contains("fixture-private"))
    }
}
