package com.silentexec.android.exec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ReadOnlyLauncherSelectionTest {
    private val host = "com.silentexec.android"
    private fun candidate(pkg: String, label: String) = LocalLauncherCandidate(
        pkg, "$pkg.Main", label, true, true, true, true, true, false, false)

    @Test fun exactActualSelectionIndependentOfKnownRoutes() {
        val rows = listOf(candidate("com.example.video", "YouTube"), candidate("com.example.other", "Other"))
        assertEquals(LocalLauncherIdentity("com.example.video", "com.example.video.Main"),
            ExplicitAppIdentitySelector.selectReadOnly("YouTube", host, rows))
        assertEquals("com.example.video", ExplicitAppIdentitySelector.readOnlyPackageScope("com.example.video"))
        assertNull(ExplicitAppIdentitySelector.readOnlyPackageScope("YouTube"))
    }

    @Test fun foreignSelfAmbiguityAndCompoundNotAccepted() {
        val one = candidate("com.example.alpha", "Alpha")
        assertNull(ExplicitAppIdentitySelector.selectReadOnly("Alpha", host,
            listOf(one, candidate("com.example.beta", "Alpha"))))
        assertNull(ExplicitAppIdentitySelector.selectReadOnly("Alpha", host,
            listOf(one.copy(currentProfile = false))))
        assertNull(ExplicitAppIdentitySelector.selectReadOnly("Host", host, listOf(candidate(host, "Host"))))
        assertFalse(ExplicitAppIdentitySelector.validReadOnlyName("Alpha and Beta"))
        assertNull(ExplicitAppIdentitySelector.selectReadOnly("Alph", host, listOf(one)))
    }
}
