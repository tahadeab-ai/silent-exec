package com.silentexec.android.net

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.ComponentName
import android.content.pm.ResolveInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Network
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import java.util.concurrent.atomic.AtomicBoolean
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
    data class Ready(val manifest: OtaManifest, val file: File, val protectedHandoff: Boolean = false,
        val installerFailed: Boolean = false) : AppUpdateStatus
    data class CleanupRequired(val files: List<File>) : AppUpdateStatus
    data object Verifying : AppUpdateStatus
    data object InstallerOpened : AppUpdateStatus
    data object Cancelled : AppUpdateStatus
    data class Failed(val reason: UpdateFailure) : AppUpdateStatus
}
enum class UpdateFailure { CHECK, DOWNLOAD, NETWORK, VERIFY, PERMISSION, INSTALLER, CACHE_LIMIT }

internal data class ApkIdentity(val packageName: String, val versionCode: Long, val versionName: String?,
    val signerHashes: Set<String>, val debuggable: Boolean)

internal fun validateApkIdentity(installed: ApkIdentity, candidate: ApkIdentity, manifest: OtaManifest) {
    require(installed.packageName == OtaManifest.APP_ID && candidate.packageName == installed.packageName)
    require(candidate.versionCode == manifest.versionCode.toLong() && candidate.versionCode > installed.versionCode)
    require(candidate.versionName == manifest.versionName && !candidate.debuggable)
    require(installed.signerHashes == setOf(OtaManifest.SIGNER) && candidate.signerHashes == installed.signerHashes)
}

/** No stage opens the installer except the explicit UI handoff after a second validation. */
class AppUpdater private constructor(context: Context) {
    companion object {
        @Volatile private var instance: AppUpdater? = null
        @Synchronized fun obtain(context: Context): AppUpdater = instance ?: AppUpdater(context.applicationContext).also { instance = it }
    }
    private val app = context.applicationContext
    private val updatesDir = File(app.cacheDir, "updates")
    private val operation = AtomicBoolean(false)
    private val cache = OtaCacheOwnership(updatesDir)
    @Volatile private var firstMaintenance = true
    private var pendingInstaller: AppUpdateStatus.Ready? = null
    private val mutableStatus = MutableStateFlow<AppUpdateStatus>(AppUpdateStatus.Idle)
    val status = mutableStatus.asStateFlow()
    private val autoPrefs = app.getSharedPreferences("ota_discovery", Context.MODE_PRIVATE)
    fun autoDiscoveryEnabled(): Boolean = autoPrefs.getBoolean("enabled", false)
    fun setAutoDiscoveryEnabled(enabled: Boolean) { autoPrefs.edit().putBoolean("enabled", enabled).apply() }
    private val connectivity get() = app.getSystemService(ConnectivityManager::class.java)

    fun isUnmetered(): Boolean = admittedNetwork(wifiOnly = false) != null

    /** Exact never-shared stages only; an installer handoff is conservatively protected. */
    suspend fun discardReady() {
        val ready = status.value as? AppUpdateStatus.Ready ?: return
        if (!operation.compareAndSet(false, true)) return
        try {
            if (ready.protectedHandoff) cancelStatus()
            else cleanupOr(AppUpdateStatus.Cancelled, listOf(ready.file))
        } finally { operation.set(false) }
    }

    suspend fun retryCleanup() {
        val pending = status.value as? AppUpdateStatus.CleanupRequired ?: return
        if (!operation.compareAndSet(false, true)) return
        try { cleanupOr(AppUpdateStatus.Cancelled, pending.files) }
        finally { operation.set(false) }
    }

    private suspend fun cleanupOr(next: AppUpdateStatus, files: List<File>) {
        // Prompt cancellation of withContext can occur *after* an atomic move.
        // Retire exact caller-owned files independently of the cancelled UI job.
        withContext(NonCancellable + Dispatchers.IO) {
            val unresolved = cache.deleteUnhanded(files)
            mutableStatus.value = if (unresolved.isEmpty()) next else AppUpdateStatus.CleanupRequired(unresolved)
        }
    }

    private fun cancelStatus() { mutableStatus.value = AppUpdateStatus.Cancelled }
    fun installerOpened() {
        pendingInstaller = null
        mutableStatus.value = AppUpdateStatus.InstallerOpened
    }
    fun installationFailed() {
        val ready = pendingInstaller
        pendingInstaller = null
        mutableStatus.value = ready?.copy(installerFailed = true) ?: AppUpdateStatus.Failed(UpdateFailure.INSTALLER)
    }

    fun automaticDue(): Boolean = automaticCheckDue(autoDiscoveryEnabled(), admittedNetwork(wifiOnly = true) != null,
        System.currentTimeMillis(), autoPrefs.getLong("last_attempt", 0L))

    private fun admittedNetwork(wifiOnly: Boolean): Network? = runCatching {
        val cm = connectivity ?: return null
        val network = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(network) ?: return null
        if ((!wifiOnly || caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) && !cm.isActiveNetworkMetered) network
        else null
    }.getOrNull()

    /** Local cache maintenance is independent of automatic discovery or connectivity. */
    fun localMaintenanceDue(): Boolean = firstMaintenance && status.value !is AppUpdateStatus.CleanupRequired

    suspend fun maintainLocalCache() {
        if (!localMaintenanceDue() || !operation.compareAndSet(false, true)) return
        try {
            val failure = withContext(Dispatchers.IO) {
                val coroutine = currentCoroutineContext()
                val deadline = android.os.SystemClock.elapsedRealtime() + 60_000L
                fun checkpoint() {
                    coroutine.ensureActive()
                    require(android.os.SystemClock.elapsedRealtime() <= deadline)
                }
                checkpoint()
                val installed = installedIdentity()
                requireInstalledSigner(installed)
                maintainPriorProcess(installed, ::checkpoint)
            }
            if (failure != null) mutableStatus.value = failure
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // An incomplete local sweep remains due for a later foreground/check.
            // No network error or installer action is inferred.
        } finally { operation.set(false) }
    }

    private fun requireInstalledSigner(installed: ApkIdentity) {
        require(installed.packageName == OtaManifest.APP_ID && installed.signerHashes == setOf(OtaManifest.SIGNER))
    }

    /** Only with operation held, after establishing the installed signer's identity. */
    private fun maintainPriorProcess(installed: ApkIdentity, checkpoint: () -> Unit): AppUpdateStatus.CleanupRequired? {
        if (!firstMaintenance) return null
        val failures = cache.maintainPriorProcess(installed.versionCode, checkpoint) { (file, code, hash) ->
            try {
                if (file.length() !in 1..OtaManifest.MAX_APK) false
                else {
                    checkpoint()
                    val correctArchive = runCatching { archiveIdentity(file) }.getOrNull()
                    checkpoint()
                    file.length() in 1..OtaManifest.MAX_APK &&
                        correctArchive?.let { archive ->
                            archive.packageName == OtaManifest.APP_ID && archive.versionCode == code &&
                                archive.signerHashes == setOf(OtaManifest.SIGNER) && !archive.debuggable
                        } == true && fileHash(file, checkpoint) == hash
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (metered: MeteredNetwork) { throw metered }
            catch (_: Exception) { false }
        }
        if (failures.isNotEmpty()) return AppUpdateStatus.CleanupRequired(failures)
        checkpoint()
        firstMaintenance = false
        return null
    }

    suspend fun check(automatic: Boolean = false) {
        if (automatic && (!automaticDue() || status.value is AppUpdateStatus.Available || status.value == AppUpdateStatus.InstallerOpened)) return
        if (status.value is AppUpdateStatus.Ready || status.value is AppUpdateStatus.CleanupRequired ||
            status.value == AppUpdateStatus.Verifying || !operation.compareAndSet(false, true)) return
        val prior = status.value
        mutableStatus.value = AppUpdateStatus.Checking
        try {
            val result = withContext(Dispatchers.IO) {
                val coroutine = currentCoroutineContext()
                val admitted = if (automatic) admittedNetwork(wifiOnly = true) ?: return@withContext prior else null
                if (automatic && (!automaticDue() || !autoPrefs.edit().putLong("last_attempt", System.currentTimeMillis()).commit())) return@withContext prior
                val deadline = android.os.SystemClock.elapsedRealtime() + 60_000L
                fun checkpoint() {
                    coroutine.ensureActive()
                    if (automatic && (!autoDiscoveryEnabled() || admittedNetwork(wifiOnly = true) != admitted)) throw MeteredNetwork()
                    require(android.os.SystemClock.elapsedRealtime() <= deadline)
                }
                val installed = installedIdentity()
                requireInstalledSigner(installed)
                maintainPriorProcess(installed, ::checkpoint)?.let { return@withContext it }
                val response = open(URI(OtaManifest.LATEST), null, admitted, ::checkpoint)
                if (response == null) return@withContext AppUpdateStatus.NoEligible
                val (connection, expectedTag) = response
                try {
                    val bytes = connection.inputStream.use { readBounded(it, OtaManifest.MAX_METADATA, ::checkpoint) }
                    val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
                    val manifest = OtaManifest.parse(text)
                    require(expectedTag == null || expectedTag == manifest.tag)
                    when {
                        manifest.versionCode.toLong() == installed.versionCode -> AppUpdateStatus.Current
                        manifest.versionCode.toLong() < installed.versionCode -> AppUpdateStatus.NoEligible
                        else -> {
                            val protected = cache.handoff(manifest)
                            if (protected.exists()) {
                                verifyStaged(protected, manifest, ::checkpoint)
                                AppUpdateStatus.Ready(manifest, protected, protectedHandoff = true)
                            } else AppUpdateStatus.Available(manifest)
                        }
                    }
                } finally { connection.disconnect() }
            }
            mutableStatus.value = result
        } catch (cancelled: CancellationException) { if (automatic) mutableStatus.value = prior else cancelStatus(); throw cancelled }
        catch (_: MeteredNetwork) { mutableStatus.value = prior }
        catch (_: Exception) { mutableStatus.value = if (automatic) prior else AppUpdateStatus.Failed(UpdateFailure.CHECK) }
        finally { operation.set(false) }
    }

    suspend fun download(manifest: OtaManifest, meteredConsent: Boolean) {
        if (status.value != AppUpdateStatus.Available(manifest) || !operation.compareAndSet(false, true)) return
        val owned = mutableListOf<File>()
        mutableStatus.value = AppUpdateStatus.Downloading(0)
        try {
            val ready = withContext(Dispatchers.IO) {
                val coroutine = currentCoroutineContext()
                val admitted = if (meteredConsent) null else admittedNetwork(wifiOnly = false) ?: throw MeteredNetwork()
                val deadline = android.os.SystemClock.elapsedRealtime() + 15 * 60_000L
                fun checkpoint() {
                    coroutine.ensureActive()
                    if (!meteredConsent && admittedNetwork(wifiOnly = false) != admitted) throw MeteredNetwork()
                    require(android.os.SystemClock.elapsedRealtime() <= deadline)
                }
                checkpoint()
                require(updatesDir.isDirectory || updatesDir.mkdirs())
                if (cache.countStages() >= 3) throw CacheLimit()
                // Paths are recorded before creating/moving anything; cancellation
                // between IO return and main delivery still knows both exact files.
                val stage = cache.newStage(manifest)
                owned.add(stage.part)
                owned.add(stage.ready)
                val part = stage.part
                require(part.createNewFile())
                run {
                    val (connection, _) = open(URI(manifest.apkUrl), manifest, admitted, ::checkpoint)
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
                    Files.move(part.toPath(), stage.ready.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    checkpoint()
                    AppUpdateStatus.Ready(manifest, stage.ready)
                }
            }
            // This non-suspending handover follows withContext, so prompt
            // cancellation cannot silently orphan the staged file.
            mutableStatus.value = ready
            owned.clear()
        } catch (cancelled: CancellationException) {
            cleanupOr(AppUpdateStatus.Cancelled, owned)
            throw cancelled
        } catch (_: MeteredNetwork) {
            cleanupOr(AppUpdateStatus.Failed(UpdateFailure.NETWORK), owned)
        } catch (_: CacheLimit) {
            cleanupOr(AppUpdateStatus.Failed(UpdateFailure.CACHE_LIMIT), owned)
        } catch (_: Exception) {
            cleanupOr(AppUpdateStatus.Failed(UpdateFailure.DOWNLOAD), owned)
        } finally { operation.set(false) }
    }

    suspend fun prepareInstaller(): Intent? {
        val ready = status.value as? AppUpdateStatus.Ready ?: return null
        if (!app.packageManager.canRequestPackageInstalls() || !operation.compareAndSet(false, true)) return null
        var exact = ready
        mutableStatus.value = AppUpdateStatus.Verifying
        try {
            val intent = withContext(Dispatchers.IO) {
                val coroutine = currentCoroutineContext()
                verifyStaged(ready.file, ready.manifest) { coroutine.ensureActive() }
                require(app.packageManager.canRequestPackageInstalls())
                // Resolve the exact prospective URI before claiming a protected slot.
                // Constructing/querying this Intent grants nothing. A missing or
                // ambiguous installer must leave a never-shared stage discardable.
                val selected = cache.resolveThenProtect(ready.file, ready.manifest, ready.protectedHandoff) { target ->
                    val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", target)
                    val candidate = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val component = selectUniqueSystemInstaller(app.packageManager.queryIntentActivities(
                        candidate, PackageManager.MATCH_SYSTEM_ONLY)) ?: return@resolveThenProtect null
                    coroutine.ensureActive()
                    candidate.setComponent(component)
                } ?: return@withContext null
                // No suspension between the atomic promotion and tracking ownership.
                exact = ready.copy(file = selected.first, protectedHandoff = true)
                selected.second
            }
            if (intent == null) {
                mutableStatus.value = exact.copy(installerFailed = true)
                return null
            }
            pendingInstaller = exact
            return intent
        } catch (cancelled: CancellationException) {
            mutableStatus.value = exact
            throw cancelled
        } catch (_: Exception) {
            // A protected file may have a prior installer consumer. Preserve
            // exact identity and allow retry (which re-verifies every byte).
            if (exact.protectedHandoff) mutableStatus.value = exact.copy(installerFailed = true)
            else cleanupOr(AppUpdateStatus.Failed(UpdateFailure.VERIFY), listOf(exact.file))
            return null
        } finally { operation.set(false) }
    }

    private fun fileHash(file: File, checkpoint: () -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                checkpoint()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().toHex()
    }

    private fun verifyStaged(file: File, manifest: OtaManifest, checkpoint: () -> Unit) {
        require(file.canonicalFile.parentFile == updatesDir.canonicalFile &&
            file.isFile && file.length() == manifest.sizeBytes)
        require(fileHash(file, checkpoint) == manifest.sha256)
        checkpoint()
        validateApkIdentity(installedIdentity(), archiveIdentity(file), manifest)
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

    private fun open(initial: URI, manifest: OtaManifest?, admitted: Network?, checkpoint: () -> Unit): Pair<HttpURLConnection, String?>? {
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
            // Bind the socket and DNS for every redirect hop; never fall back to the default network.
            val connection = (if (admitted == null) uri.toURL().openConnection()
                else admitted.openConnection(uri.toURL())) as HttpURLConnection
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
    private class CacheLimit : Exception()
}

/** Reject arbitrary system APK viewers: only known platform installer package identities are eligible.
 * Unknown OEM handlers require separate compatibility evidence; never fall through to a chooser.
 */
internal fun selectUniqueSystemInstaller(candidates: List<ResolveInfo>): ComponentName? {
    val known = setOf("com.android.packageinstaller", "com.google.android.packageinstaller")
    return candidates.mapNotNull { it.activityInfo }
        .filter { it.packageName in known && !it.name.isNullOrBlank() && it.enabled && it.exported &&
            it.applicationInfo?.let { app -> app.enabled && (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                app.packageName == it.packageName } == true }
        .map { ComponentName(it.packageName, it.name) }
        .distinct().singleOrNull()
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
internal fun automaticCheckDue(enabled: Boolean, validatedUnmeteredWifi: Boolean, now: Long, last: Long): Boolean =
    enabled && validatedUnmeteredWifi && now > 0 && (last == 0L || (last in 1..now && now - last >= 24 * 60 * 60_000L))

internal fun verifiedBytes(length: Long, digest: ByteArray, manifest: OtaManifest): Boolean =
    length == manifest.sizeBytes && digest.toHex() == manifest.sha256

private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
