package com.silentexec.android.net

import org.junit.Assert.*
import org.junit.Test
import java.net.URI
import java.io.ByteArrayInputStream

class OtaManifestTest {
    private val valid = """
        {"schemaVersion":1,"applicationId":"com.silentexec.android","tag":"v6.9.0-android",
        "apkFilename":"silent-exec-android-arm64.apk","versionCode":35,"versionName":"6.9.0",
        "apkUrl":"https://github.com/tahadeab-ai/silent-exec/releases/download/v6.9.0-android/silent-exec-android-arm64.apk",
        "sha256":"${"a".repeat(64)}","sizeBytes":100,"signerSha256":"${OtaManifest.SIGNER}",
        "changelog":"Release notes"}
    """.trimIndent()
    @Test fun manifestIsStrictAndRejectsArbitraryUrlsOrRc() {
        val manifest = OtaManifest.parse(valid)
        assertEquals(35, manifest.versionCode)
        for (bad in listOf(valid.replace("https://github.com", "http://github.com"),
            valid.replace("tahadeab-ai", "other-owner"), valid.replace("v6.9.0-android", "v6.9.0-android-rc1"),
            valid.replace("com.silentexec.android", "com.other.android"),
            valid.replace("100,", "0,"), valid.replace(OtaManifest.SIGNER, "b".repeat(64)),
            valid.replace("35,", "\"35\","), valid.replace("silent-exec-android-arm64.apk", "../bad.apk"),
            valid.replace("a".repeat(64), "corrupt"), valid.replace("\"changelog\":\"Release notes\"", "\"extra\":1"))) {
            assertTrue(runCatching { OtaManifest.parse(bad) }.isFailure)
        }
    }
    @Test fun redirectsNotAllowedOutsideExactAssetAndCdn() {
        val manifest = OtaManifest.parse(valid)
        assertTrue(OtaManifest.allowed(URI(OtaManifest.LATEST), null))
        assertTrue(OtaManifest.allowed(URI(manifest.apkUrl), manifest))
        assertTrue(OtaManifest.allowed(URI("https://release-assets.githubusercontent.com/github-production-release-asset/123/a?sig=s"), manifest))
        for (url in listOf("http://github.com/a", "https://evil.example/file.apk",
            "https://release-assets.githubusercontent.com.evil.example/github-production-release-asset/1",
            "https://github.com@evil.example/a", "https://github.com:444/a",
            "https://github.com/other/repo/releases/download/v1/a.apk",
            manifest.apkUrl + "?extra=1", manifest.apkUrl + "#fragment")) {
            assertFalse(url, OtaManifest.allowed(URI(url), manifest))
        }
    }
    @Test fun wrongSignerPackageCodeOrDowngradeRejectedBeforeInstaller() {
        val manifest = OtaManifest.parse(valid)
        val installed = ApkIdentity(OtaManifest.APP_ID, 34, "6.8.0", setOf(OtaManifest.SIGNER), false)
        val candidate = ApkIdentity(OtaManifest.APP_ID, 35, "6.9.0", setOf(OtaManifest.SIGNER), false)
        validateApkIdentity(installed, candidate, manifest)
        for (bad in listOf(candidate.copy(packageName = "other"), candidate.copy(versionCode = 36),
            candidate.copy(versionName = "6.8.0"), candidate.copy(debuggable = true),
            candidate.copy(signerHashes = setOf("b".repeat(64))),
            candidate.copy(signerHashes = setOf(OtaManifest.SIGNER, "b".repeat(64))))) {
            assertTrue(runCatching { validateApkIdentity(installed, bad, manifest) }.isFailure)
        }
        assertTrue(runCatching { validateApkIdentity(installed.copy(versionCode=35), candidate, manifest) }.isFailure)
        assertTrue(runCatching { validateApkIdentity(installed.copy(signerHashes=setOf("bad")), candidate, manifest) }.isFailure)
    }
    @Test fun exactBytesAndHashAreBothRequired() {
        val manifest = OtaManifest.parse(valid)
        val digest = ByteArray(32) { 0xaa.toByte() }
        assertTrue(verifiedBytes(100, digest, manifest))
        assertFalse(verifiedBytes(99, digest, manifest))
        assertFalse(verifiedBytes(100, ByteArray(32), manifest))
    }
    @Test fun autoDiscoveryRequiresOptInValidatedWifiAndDailyBudget() {
        val day = 24 * 60 * 60_000L
        assertTrue(automaticCheckDue(true, true, 1000, 0))
        assertFalse(automaticCheckDue(false, true, 1000, 0))
        assertFalse(automaticCheckDue(true, false, 1000, 0))
        assertFalse(automaticCheckDue(true, true, 1000+day-1, 1000))
        assertTrue(automaticCheckDue(true, true, 1000+day, 1000))
        assertFalse(automaticCheckDue(true, true, 1000, 2000))
    }
    @Test fun metadataBoundAndCancellation() {
        assertArrayEquals(byteArrayOf(1,2), readBounded(ByteArrayInputStream(byteArrayOf(1,2)),2) {})
        assertTrue(runCatching { readBounded(ByteArrayInputStream(ByteArray(3)),2) {} }.isFailure)
        assertTrue(runCatching { readBounded(ByteArrayInputStream(byteArrayOf(1)),2) { error("cancel") } }.isFailure)
    }
}
