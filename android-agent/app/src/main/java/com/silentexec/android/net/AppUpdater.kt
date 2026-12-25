package com.silentexec.android.net

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** This channel accepts stable releases from the Android project only, never model/PC releases. */
data class OtaManifest(
    val versionName: String,
    val versionCode: Int,
    val tag: String,
    val apkUrl: String,
    val sizeBytes: Long,
    val sha256: String,
    val changelog: String
) {
    companion object {
        const val APP_ID = "com.silentexec.android"
        const val APK_NAME = "silent-exec-android-arm64.apk"
        const val SIGNER = "440ee7e95d6a0d83ab05346261adf69c057c27561f60fed5b919edae8b38cd49"
        const val REPO = "https://github.com/tahadeab-ai/silent-exec"
        const val LATEST = "$REPO/releases/latest/download/release.json"
        const val MAX_METADATA = 16 * 1024
        const val MAX_APK = 512L * 1024 * 1024
        private val stableTag = Regex("v[0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6}-android")
        private val shaPattern = Regex("[0-9a-f]{64}")
        private val keys = setOf("schemaVersion", "applicationId", "versionName", "versionCode",
            "tag", "apkFilename", "apkUrl", "sizeBytes", "sha256", "signerSha256", "changelog")

        internal fun isStableTag(tag: String) = stableTag.matches(tag)

        internal fun parse(text: String): OtaManifest {
            require(text.toByteArray(Charsets.UTF_8).size <= MAX_METADATA)
            val obj = Json.parseToJsonElement(text) as? JsonObject ?: error("Invalid manifest")
            require(obj.keys == keys)
            fun primitive(key: String) = obj[key] as? JsonPrimitive ?: error("Invalid manifest")
            fun string(key: String) = primitive(key).also { require(it.isString) }.content
            fun integer(key: String) = primitive(key).also { require(!it.isString) }.intOrNull ?: error("Invalid manifest")
            fun long(key: String) = primitive(key).also { require(!it.isString) }.longOrNull ?: error("Invalid manifest")
            require(integer("schemaVersion") == 1)
            require(string("applicationId") == APP_ID && string("apkFilename") == APK_NAME)
            require(string("signerSha256") == SIGNER)
            val tag = string("tag")
            val version = string("versionName")
            require(isStableTag(tag) && tag == "v$version-android")
            val versionCode = integer("versionCode")
            val size = long("sizeBytes")
            val hash = string("sha256")
            val changelog = string("changelog")
            require(versionCode > 0 && size in 1..MAX_APK && shaPattern.matches(hash))
            require(changelog.length <= 2000 && changelog.all { it == '\n' || !it.isISOControl() })
            val fixedUrl = "$REPO/releases/download/$tag/$APK_NAME"
            require(string("apkUrl") == fixedUrl)
            return OtaManifest(version, versionCode, tag, fixedUrl, size, hash, changelog)
        }

        internal fun allowed(uri: URI, manifest: OtaManifest?): Boolean {
            if (uri.scheme != "https" || uri.rawUserInfo != null || uri.rawFragment != null ||
                uri.port !in listOf(-1, 443)) return false
            val path = uri.rawPath ?: return false
            if (uri.host == "release-assets.githubusercontent.com") {
                return path.startsWith("/github-production-release-asset/") && path.length <= 4096
            }
            if (uri.host != "github.com" || uri.rawQuery != null) return false
            if (manifest != null) return uri.toString() == manifest.apkUrl
            if (uri.toString() == LATEST) return true
            val prefix = "/tahadeab-ai/silent-exec/releases/download/"
            if (!path.startsWith(prefix) || !path.endsWith("/release.json")) return false
            return isStableTag(path.removePrefix(prefix).removeSuffix("/release.json"))
        }
    }
}

sealed interface AppUpdateStatus {
    data object Idle : AppUpdateStatus
    data object Checking : AppUpdateStatus
    data object NoEligible : AppUpdateStatus
    data object Current : AppUpdateStatus
    data class Available(val manifest: OtaManifest) : AppUpdateStatus
    data class Downloading(val percent: Int) : AppUpdateStatus
    data class Ready(val manifest: OtaManifest, val file: File) : AppUpdateStatus
    data object Verifying : AppUpdateStatus
    data object InstallerOpened : AppUpdateStatus
    data object Cancelled : AppUpdateStatus
    data class Failed(val reason: UpdateFailure) : AppUpdateStatus
}
enum class UpdateFailure { CHECK, DOWNLOAD, NETWORK, VERIFY, PERMISSION, INSTALLER }

internal data class ApkIdentity(val packageName: String, val versionCode: Long, val versionName: String?,
    val signerHashes: Set<String>, val debuggable: Boolean)

internal fun validateApkIdentity(installed: ApkIdentity, candidate: ApkIdentity, manifest: OtaManifest) {
    require(installed.packageName == OtaManifest.APP_ID && candidate.packageName == installed.packageName)
    require(candidate.versionCode == manifest.versionCode.toLong() && candidate.versionCode > installed.versionCode)
    require(candidate.versionName == manifest.versionName && !candidate.debuggable)
    require(installed.signerHashes == setOf(OtaManifest.SIGNER) && candidate.signerHashes == installed.signerHashes)
}

/** No stage opens the installer except the explicit UI handoff after a second validation. */
class AppUpdater(context: Context) {
    private val app = context.applicationContext
    private val updatesDir = File(app.cacheDir, "updates")
    private val mutableStatus = MutableStateFlow<AppUpdateStatus>(AppUpdateStatus.Idle)
    val status = mutableStatus.asStateFlow()
    private val connectivity get() = app.getSystemService(ConnectivityManager::class.java)

    fun isUnmetered(): Boolean = runCatching {
        val cm = connectivity ?: return false
        cm.activeNetwork != null && !cm.isActiveNetworkMetered
    }.getOrDefault(false)

    suspend fun discardReady() {
        val ready = status.value as? AppUpdateStatus.Ready ?: return
        withContext(Dispatchers.IO) { ready.file.delete() }
        cancelStatus()
    }
    fun cancelStatus() { mutableStatus.value = AppUpdateStatus.Cancelled }
    fun installerOpened() { mutableStatus.value = AppUpdateStatus.InstallerOpened }
    fun installationFailed() { mutableStatus.value = AppUpdateStatus.Failed(UpdateFailure.INSTALLER) }

    suspend fun check() {
        mutableStatus.value = AppUpdateStatus.Checking
        try {
            val result = withContext(Dispatchers.IO) {
                val coroutine = currentCoroutineContext()
                val deadline = android.os.SystemClock.elapsedRealtime() + 60_000L
                fun checkpoint() {
                    coroutine.ensureActive()
                    require(android.os.SystemClock.elapsedRealtime() <= deadline)
                }
                val response = open(URI(OtaManifest.LATEST), null, ::checkpoint)
                if (response == null) return@withContext AppUpdateStatus.NoEligible
                val (connection, expectedTag) = response
                try {
                    val bytes = connection.inputStream.use { readBounded(it, OtaManifest.MAX_METADATA, ::checkpoint) }
                    val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
                    val manifest = OtaManifest.parse(text)
                    require(expectedTag == null || expectedTag == manifest.tag)
                    val installed = installedIdentity()
                    require(installed.packageName == OtaManifest.APP_ID && installed.signerHashes == setOf(OtaManifest.SIGNER))
                    when {
                        manifest.versionCode.toLong() == installed.versionCode -> AppUpdateStatus.Current
                        manifest.versionCode.toLong() < installed.versionCode -> AppUpdateStatus.NoEligible
                        else -> AppUpdateStatus.Available(manifest)
                    }
                } finally { connection.disconnect() }
            }
            mutableStatus.value = result
        } catch (cancelled: CancellationException) { cancelStatus(); throw cancelled }
        catch (_: Exception) { mutableStatus.value = AppUpdateStatus.Failed(UpdateFailure.CHECK) }
    }

    suspend fun download(manifest: OtaManifest, meteredConsent: Boolean) {
        if (status.value != AppUpdateStatus.Available(manifest)) return
        mutableStatus.value = AppUpdateStatus.Downloading(0)
        try {
            val ready = withContext(Dispatchers.IO) {
                val coroutine = currentCoroutineContext()
                val deadline = android.os.SystemClock.elapsedRealtime() + 15 * 60_000L
                fun checkpoint() {
                    coroutine.ensureActive()
                    if (!meteredConsent && !isUnmetered()) throw MeteredNetwork()
                    require(android.os.SystemClock.elapsedRealtime() <= deadline)
                }
                checkpoint()
                require(updatesDir.isDirectory || updatesDir.mkdirs())
                // Per-attempt unique temporary file. No resumable partial reuse or overwriting
                // a differently identified download; expired staged files are private.
                val now = System.currentTimeMillis()
                updatesDir.listFiles()?.filter { it.isFile && it.name.matches(Regex("ota-[0-9a-f-]+\\.(part\\.apk|apk)")) &&
                    now - it.lastModified() > 24 * 60 * 60_000L }?.forEach { it.delete() }
                require(updatesDir.listFiles().orEmpty().count { it.name.startsWith("ota-") } < 3)
                val part = File.createTempFile("ota-", ".part.apk", updatesDir)
                var published: File? = null
                try {
                    val (connection, _) = open(URI(manifest.apkUrl), manifest, ::checkpoint)
                        ?: error("Release asset missing")
                    try {
                        val length = connection.contentLengthLong
                        require(length == -1L || length == manifest.sizeBytes)
                        val digest = MessageDigest.getInstance("SHA-256")
                        var total = 0L
                        connection.inputStream.use { input ->
                            FileOutputStream(part).use { output ->
                                val buffer = ByteArray(65536)
                                var progress = -1
                                while (true) {
                                    checkpoint()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    total += count
                                    require(total <= manifest.sizeBytes)
                                    output.write(buffer, 0, count)
                                    digest.update(buffer, 0, count)
                                    val pct = (total * 100 / manifest.sizeBytes).toInt().coerceAtMost(99)
                                    if (pct != progress) {
                                        progress = pct
                                        mutableStatus.value = AppUpdateStatus.Downloading(pct)
                                    }
                                }
                                output.fd.sync()
                            }
                        }
                        require(verifiedBytes(total, digest.digest(), manifest))
                    } finally { connection.disconnect() }
                    mutableStatus.value = AppUpdateStatus.Verifying
                    checkpoint()
                    validateApkIdentity(installedIdentity(), archiveIdentity(part), manifest)
                    checkpoint()
                    val target = File(updatesDir, "ota-${java.util.UUID.randomUUID()}.apk")
                    Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    published = target
                    checkpoint()
                    AppUpdateStatus.Ready(manifest, target)
                } catch (failure: Exception) {
                    published?.delete()
                    throw failure
                } finally { part.delete() }
            }
            mutableStatus.value = ready
        } catch (cancelled: CancellationException) { cancelStatus(); throw cancelled }
        catch (_: MeteredNetwork) { mutableStatus.value = AppUpdateStatus.Failed(UpdateFailure.NETWORK) }
        catch (_: Exception) { mutableStatus.value = AppUpdateStatus.Failed(UpdateFailure.DOWNLOAD) }
    }

    suspend fun prepareInstaller(): Intent? {
        val ready = status.value as? AppUpdateStatus.Ready ?: return null
        if (!app.packageManager.canRequestPackageInstalls()) {
            // Keep the verified stage; user must manually enable the OS setting.
            return null
        }
        mutableStatus.value = AppUpdateStatus.Verifying
        try {
            return withContext(Dispatchers.IO) {
                val coroutine = currentCoroutineContext()
                require(ready.file.canonicalFile.parentFile == updatesDir.canonicalFile &&
                    ready.file.isFile && ready.file.length() == ready.manifest.sizeBytes)
                val digest = MessageDigest.getInstance("SHA-256")
                ready.file.inputStream().use { input ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        coroutine.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                    }
                }
                require(verifiedBytes(ready.file.length(), digest.digest(), ready.manifest))
                validateApkIdentity(installedIdentity(), archiveIdentity(ready.file), ready.manifest)
                require(app.packageManager.canRequestPackageInstalls())
                val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", ready.file)
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    val handlers = app.packageManager.queryIntentActivities(this, PackageManager.MATCH_SYSTEM_ONLY)
                        .mapNotNull { it.activityInfo }
                        .filter { (it.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 }
                        .map { android.content.ComponentName(it.packageName, it.name) }.distinct()
                    // Never grant the update URI to a third-party APK viewer or chooser.
                    component = handlers.singleOrNull() ?: error("No unique system installer")
                }
            }
        } catch (cancelled: CancellationException) { cancelStatus(); throw cancelled }
        catch (_: Exception) {
            mutableStatus.value = AppUpdateStatus.Failed(UpdateFailure.VERIFY)
            return null
        }
    }

    fun canRequestInstall(): Boolean = app.packageManager.canRequestPackageInstalls()

    private fun installedIdentity() = identity(app.packageManager.getPackageInfo(app.packageName, signingFlags()))
    private fun archiveIdentity(file: File): ApkIdentity = identity(
        requireNotNull(app.packageManager.getPackageArchiveInfo(file.absolutePath, signingFlags())))
    @Suppress("DEPRECATION")
    private fun signingFlags() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    @Suppress("DEPRECATION")
    private fun identity(info: PackageInfo): ApkIdentity {
        val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        require(signatures?.size == 1)
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        val hashes = requireNotNull(signatures).map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).toHex() }.toSet()
        return ApkIdentity(info.packageName, code, info.versionName, hashes,
            (requireNotNull(info.applicationInfo).flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
    }

    private fun open(initial: URI, manifest: OtaManifest?, checkpoint: () -> Unit): Pair<HttpURLConnection, String?>? {
        var uri = initial
        var expectedTag: String? = null
        repeat(6) {
            checkpoint()
            require(OtaManifest.allowed(uri, manifest))
            if (manifest == null && uri.host == "github.com" && uri.toString() != OtaManifest.LATEST) {
                val tag = uri.rawPath.substringAfter("/releases/download/").substringBefore("/")
                require(expectedTag == null || expectedTag == tag)
                expectedTag = tag
            }
            val connection = uri.toURL().openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.requestMethod = "GET"
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("User-Agent", "SilentExec-Android-OTA")
            connection.setRequestProperty("Accept-Encoding", "identity")
            try {
                val code = connection.responseCode
                if (code == 200) {
                    require(connection.contentEncoding == null || connection.contentEncoding.equals("identity", true))
                    checkpoint()
                    return connection to expectedTag
                }
                if (code == 404 && manifest == null && uri.host == "github.com") {
                    connection.disconnect()
                    return null
                }
                require(code in listOf(301, 302, 303, 307, 308))
                val next = requireNotNull(connection.getHeaderField("Location"))
                require(next.length <= 8192)
                val resolved = uri.resolve(URI(next))
                if (manifest == null && resolved.scheme == "https" && resolved.host == "github.com" &&
                    resolved.rawUserInfo == null && resolved.rawFragment == null && resolved.rawQuery == null &&
                    resolved.port in listOf(-1, 443) &&
                    resolved.rawPath.startsWith("/tahadeab-ai/silent-exec/releases/download/") &&
                    resolved.rawPath.endsWith("/release.json") && !OtaManifest.allowed(resolved, null)) {
                    connection.disconnect()
                    return null // Latest points to a non-Android or prerelease tag.
                }
                uri = resolved
                connection.disconnect()
            } catch (failure: Exception) { connection.disconnect(); throw failure }
        }
        error("Too many redirects")
    }

    private class MeteredNetwork : Exception()
}

internal fun readBounded(input: InputStream, limit: Int, checkpoint: () -> Unit): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(4096)
    while (true) {
        checkpoint()
        val count = input.read(buffer)
        if (count < 0) return output.toByteArray()
        require(output.size() + count <= limit)
        output.write(buffer, 0, count)
    }
}
internal fun verifiedBytes(length: Long, digest: ByteArray, manifest: OtaManifest): Boolean =
    length == manifest.sizeBytes && digest.toHex() == manifest.sha256

private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
