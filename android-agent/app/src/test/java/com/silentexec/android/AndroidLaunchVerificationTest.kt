package com.silentexec.android

import com.silentexec.android.exec.foregroundMatchesResolvedPackage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidLaunchVerificationTest {
    @Test
    fun foregroundVerificationRequiresExactResolvedPackage() {
        val fixture = "com.example.silentexec.fixture"
        assertTrue(foregroundMatchesResolvedPackage(fixture, fixture))
        assertFalse(foregroundMatchesResolvedPackage("$fixture.preview", fixture))
        assertFalse(foregroundMatchesResolvedPackage("org.example.$fixture", fixture))
        assertFalse(foregroundMatchesResolvedPackage("Fixture", fixture))
        assertFalse(foregroundMatchesResolvedPackage("", fixture))
        assertFalse(foregroundMatchesResolvedPackage("", ""))
    }
}
