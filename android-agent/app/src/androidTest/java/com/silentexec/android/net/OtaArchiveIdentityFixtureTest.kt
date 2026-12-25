package com.silentexec.android.net

import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

/** Uses only the disposable emulator's own debug APK. Never requests install permissions or opens an installer. */
class OtaArchiveIdentityFixtureTest {
    @Suppress("DEPRECATION")
    @Test fun realDebugArchiveCannotPassProductionIdentityGate() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("otaCacheFixture"))
        val context = inst.targetContext
        assertEquals("com.silentexec.android.debug", context.packageName)
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val archive = requireNotNull(context.packageManager.getPackageArchiveInfo(context.applicationInfo.sourceDir, flags))
        val signatures = if (Build.VERSION.SDK_INT >= 28) archive.signingInfo?.apkContentsSigners else archive.signatures
        val signer = requireNotNull(signatures).single()
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(signer.toByteArray())
            .joinToString("") { "%02x".format(it) }
        assertNotEquals(OtaManifest.SIGNER, hash)
        val candidate = ApkIdentity(archive.packageName,
            if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong(),
            archive.versionName, setOf(hash), (requireNotNull(archive.applicationInfo).flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        assertEquals(35L, candidate.versionCode)
        assertEquals("6.8.1", candidate.versionName)
        val manifest = OtaManifest("6.8.1", 35, "v6.8.1-android",
            OtaManifest.REPO + "/releases/download/v6.8.1-android/" + OtaManifest.APK_NAME, 100,
            "a".repeat(64), "")
        val installed = ApkIdentity(OtaManifest.APP_ID, 34, "6.8.0", setOf(OtaManifest.SIGNER), false)
        assertTrue(candidate.debuggable)
        assertTrue(runCatching { validateApkIdentity(installed, candidate, manifest) }.isFailure)
        // Independent wrong-signer assertion using the actual parsed certificate.
        val onlyWrongSigner = candidate.copy(packageName = OtaManifest.APP_ID,
            versionCode = manifest.versionCode.toLong(), versionName = manifest.versionName, debuggable = false)
        assertTrue(runCatching { validateApkIdentity(installed, onlyWrongSigner, manifest) }.isFailure)
        val onlyWrongPackage = onlyWrongSigner.copy(packageName = archive.packageName, signerHashes = setOf(OtaManifest.SIGNER))
        assertTrue(runCatching { validateApkIdentity(installed, onlyWrongPackage, manifest) }.isFailure)
        inst.sendStatus(2, Bundle().apply { putString("ota_archive", "actual_debug_archive_parsed_wrong_signer_package_rejected") })
    }
}
