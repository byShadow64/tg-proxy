package io.github.byshadow64.tgproxy

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobScheduler
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import io.github.byshadow64.tgproxy.core.AndroidUpdateManifest
import io.github.byshadow64.tgproxy.core.AndroidUpdateChannel
import io.github.byshadow64.tgproxy.core.AndroidUpdateProtocol
import io.github.byshadow64.tgproxy.core.HttpsUpdateTransport
import io.github.byshadow64.tgproxy.core.UpdateException
import io.github.byshadow64.tgproxy.core.UpdateFailureCode
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

enum class UpdatePhase { IDLE, CHECKING, CURRENT, AVAILABLE, DOWNLOADING, VERIFYING, READY, INSTALLING, CONFIRM, ERROR }
data class UpdateUiState(
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val version: String = "", val notes: String = "", val bytes: Long = 0, val total: Long = 0,
    val automatic: Boolean = true, val wifiDownload: Boolean = true,
    val errorRes: Int = 0, val lastChecked: Long = 0,
    val stableChannel: Boolean = BuildConfig.STABLE,
    val taskActive: Boolean = false,
) {
    val busy get() = phase in setOf(UpdatePhase.CHECKING, UpdatePhase.DOWNLOADING, UpdatePhase.VERIFYING, UpdatePhase.INSTALLING)
    val canChangeChannel get() = !taskActive && !busy && phase != UpdatePhase.CONFIRM
}

internal object UpdatePolicy {
    // Older Dev versions also persisted stable_channel=false. Only a choice
    // made on this installed Stable build is consent to receive Dev updates.
    fun channel(stableBuild: Boolean, stableSelected: Boolean, devSelectedOn: Int = -1): AndroidUpdateChannel =
        if (stableSelected || (stableBuild && devSelectedOn != BuildConfig.VERSION_CODE))
            AndroidUpdateChannel.STABLE else AndroidUpdateChannel.DEV

    fun isLauncherStart(action: String?, launcherCategory: Boolean, restoring: Boolean): Boolean =
        action == Intent.ACTION_MAIN && launcherCategory && !restoring

    fun acceptsVersion(code: Long, hash: String, highestCode: Long, highestHash: String?): Boolean =
        highestCode >= 0 && code >= highestCode &&
            (highestCode == 0L || code > highestCode || hash == highestHash)
}

internal fun UpdateUiState.channelSaveFailed() = copy(errorRes = R.string.update_channel_save_error)

internal fun UpdateUiState.installationFailed(hasVerifiedApk: Boolean) = copy(
    phase = if (hasVerifiedApk) UpdatePhase.READY else UpdatePhase.ERROR,
    errorRes = R.string.update_install_error,
)

private val UpdateFailureCode?.isTransientConnectionFailure: Boolean
    get() = this == UpdateFailureCode.NETWORK || this == UpdateFailureCode.TIMEOUT

private val UpdateUiState.hasCachedAction: Boolean
    get() = phase == UpdatePhase.AVAILABLE || phase == UpdatePhase.READY

internal fun UpdateUiState.transferFailed(code: UpdateFailureCode?, cachedPhase: UpdatePhase? = null): UpdateUiState {
    val phase = if (code.isTransientConnectionFailure) cachedPhase ?: UpdatePhase.ERROR else UpdatePhase.ERROR
    return copy(
        phase = phase,
        bytes = if (phase == UpdatePhase.READY) total else 0,
        errorRes = when (code) {
            UpdateFailureCode.NETWORK, UpdateFailureCode.TIMEOUT, UpdateFailureCode.HTTP -> R.string.update_network_error
            UpdateFailureCode.TLS -> R.string.update_tls_error
            UpdateFailureCode.FILE -> R.string.update_file_error
            else -> R.string.update_verification_error
        },
    )
}

/** Limit the receiver lifetime without cancelling delivery during slow cold-start verification. */
internal fun CoroutineScope.deliverInstallResult(
    done: () -> Unit,
    receiverBudgetMs: Long = 8_000,
    deliver: suspend () -> Unit,
): Job = launch {
    val delivery = launch { deliver() }
    try {
        withTimeoutOrNull(receiverBudgetMs) { delivery.join() }
    } finally {
        done()
    }
}

/** Separate from the proxy profile/lifecycle. Only authenticated public update metadata is persisted. */
object UpdateManager {
    private const val NOTIFICATION_ID = 6107
    private const val DEV_SELECTED_ON = "dev_selected_on_stable_build"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutable = MutableStateFlow(UpdateUiState(taskActive = true))
    val state = mutable.asStateFlow()
    private lateinit var context: Context
    private val initializedReady = CompletableDeferred<Unit>()
    internal val isInitializedReady get() = initializedReady.isCompleted
    private val busy = AtomicBoolean(false)
    @Volatile private var cancel: AtomicBoolean? = null
    @Volatile private var owner: String? = null
    @Volatile private var manifest: AndroidUpdateManifest? = null
    @Volatile private var verifiedApkSha: String? = null
    @Volatile private var installerActive = false
    private val confirmation = InstallConfirmation<Intent>()
    private val preferences get() = context.getSharedPreferences("verified_updates", Context.MODE_PRIVATE)
    // Android's credential-encrypted path may contain an alias; the transport requires a canonical parent.
    private val directory get(): File {
        val parent = context.noBackupFilesDir.canonicalFile
        val target = File(parent, "updates")
        kotlin.check(!java.nio.file.Files.isSymbolicLink(target.toPath()))
        kotlin.check(target.isDirectory || target.mkdirs())
        return target.canonicalFile.also { kotlin.check(it.parentFile == parent) }
    }
    private val apk get() = File(directory, "verified.apk")
    private val metadata get() = File(directory, "manifest.json")
    private val channel get() = if (state.value.stableChannel) AndroidUpdateChannel.STABLE else AndroidUpdateChannel.DEV

    internal fun cancelLegacyJobs(cancelJob: (Int) -> Unit) {
        // Jobs persisted by older releases can survive a package update.
        cancelJob(6106)
        cancelJob(6108)
    }

    @Synchronized fun initialize(value: Context, incomingSession: Int? = null) {
        if (::context.isInitialized) return
        cancelLegacyJobs(value.getSystemService(JobScheduler::class.java)::cancel)
        if (value.packageName != AndroidUpdateProtocol.PACKAGE_NAME) {
            // A side-by-side build must never offer an APK for a different package.
            return
        }
        context = value.applicationContext
        val selected = preferences.getBoolean("stable_channel", false)
        val restored = UpdatePolicy.channel(BuildConfig.STABLE, selected, preferences.getInt(DEV_SELECTED_ON, -1))
        mutable.value = UpdateUiState(taskActive = true, automatic = preferences.getBoolean("automatic", true),
            stableChannel = restored == AndroidUpdateChannel.STABLE,
            wifiDownload = preferences.getBoolean("wifi", true), lastChecked = preferences.getLong("checked", 0))
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("updates", context.getString(R.string.update_title), NotificationManager.IMPORTANCE_DEFAULT))
        launchTask("restore", done = { initializedReady.complete(Unit) }, allowInstalling = true) { token ->
            try {
                // A cold receiver may be delivering a committed session's result. Keep only its matching record.
                reconcileSessions(incomingSession)
                // A manual APK upgrade can replace a dev build with a stable one.
                // Discard the previous channel's pending offer before restoring it.
                if (restored == AndroidUpdateChannel.STABLE && !selected) {
                    cleanupFiles()
                    kotlin.check(preferences.edit().putBoolean("stable_channel", true)
                        .remove(DEV_SELECTED_ON).remove("checked").commit())
                    mutable.update { it.copy(lastChecked = 0) }
                }
                // No transfer exists in a newly created process; remove partials left by process death.
                clearPartialFiles()
                if (metadata.isFile && metadata.length() in 1..AndroidUpdateProtocol.MAX_METADATA_BYTES.toLong()) {
                    val candidate = AndroidUpdateProtocol.verify(metadata.readBytes(), channel = channel)
                    acceptVersion(candidate)
                    if (candidate.versionCode > installedCode() && candidate.minSdk <= Build.VERSION.SDK_INT) {
                        manifest = candidate
                        show(candidate, UpdatePhase.AVAILABLE)
                        if (apk.isFile) {
                            validateApk(apk, candidate, token)
                            verifiedApkSha = candidate.sha256
                            show(candidate, UpdatePhase.READY)
                        }
                    } else {
                        cleanupFiles()
                        mutable.update { it.copy(phase = UpdatePhase.CURRENT) }
                    }
                } else cleanupFiles()
                if (installerActive) mutable.update { it.copy(phase = UpdatePhase.INSTALLING) }
            } catch (_: Exception) {
                runCatching { cleanupFiles() }
                mutable.update { it.copy(phase = UpdatePhase.ERROR, errorRes = R.string.update_verification_error) }
            }
        }
    }

    fun startup() {
        if (!::context.isInitialized) return
        scope.launch {
            initializedReady.await()
            if (state.value.automatic) {
                launchTask("automatic-startup") { token -> checkOffer(token, atStartup = true) }
            }
        }
    }

    fun options(automatic: Boolean, wifi: Boolean) {
        if (!::context.isInitialized) return
        preferences.edit().putBoolean("automatic", automatic).putBoolean("wifi", wifi).apply()
        mutable.update { it.copy(automatic = automatic, wifiDownload = wifi) }
        if (!automatic && owner == "automatic-startup") cancel?.set(true)
    }

    fun cancel() { cancel?.set(true) }

    private fun installing() = installerActive || state.value.phase in setOf(UpdatePhase.INSTALLING, UpdatePhase.CONFIRM)
    private fun canAutoDownload() = state.value.automatic && state.value.wifiDownload && wifiUnmetered()

    @Synchronized private fun launchTask(
        source: String,
        done: () -> Unit = {},
        allowInstalling: Boolean = false,
        block: suspend (AtomicBoolean) -> Unit,
    ): Boolean {
        if (!allowInstalling && installing() || !busy.compareAndSet(false, true)) return false
        // AVAILABLE and READY can be intermediate states during verification or automatic installation.
        mutable.update { it.copy(taskActive = true) }
        val token = AtomicBoolean(false)
        cancel = token; owner = source
        scope.launch {
            try { block(token) }
            finally {
                synchronized(this@UpdateManager) {
                    cancel = null; owner = null; busy.set(false)
                    mutable.update { it.copy(taskActive = false) }
                }
                done()
            }
        }
        return true
    }

    fun check(done: () -> Unit = {}): Boolean {
        if (!initializedReady.isCompleted) return false
        return launchTask("manual", done) { checkOffer(it, atStartup = false) }
    }

    fun selectChannel(stable: Boolean) {
        if (!initializedReady.isCompleted || !state.value.canChangeChannel || state.value.stableChannel == stable) return
        launchTask("channel") { token ->
            try {
                val previous = state.value
                val oldOptIn = preferences.getInt(DEV_SELECTED_ON, -1)
                val choice = preferences.edit().putBoolean("stable_channel", stable).remove("checked")
                if (BuildConfig.STABLE && !stable) choice.putInt(DEV_SELECTED_ON, BuildConfig.VERSION_CODE)
                else choice.remove(DEV_SELECTED_ON)
                if (!choice.commit()) {
                    preferences.edit().putBoolean("stable_channel", previous.stableChannel)
                        .putInt(DEV_SELECTED_ON, oldOptIn)
                        .putLong("checked", previous.lastChecked).apply()
                    mutable.update { it.channelSaveFailed() }
                    return@launchTask
                }
                mutable.update { UpdateUiState(automatic = it.automatic, wifiDownload = it.wifiDownload,
                    stableChannel = stable, phase = UpdatePhase.CHECKING, taskActive = true) }
                cleanupFiles()
                checkOffer(token, atStartup = false)
            } catch (error: Exception) {
                failure(error, token)
            }
        }
    }

    private fun checkOffer(cancellation: AtomicBoolean, atStartup: Boolean) {
        var keepCachedAction = state.value.hasCachedAction
        mutable.update { it.copy(phase = UpdatePhase.CHECKING, errorRes = 0) }
        try {
            val requested = channel
            val candidate = AndroidUpdateProtocol.verify(HttpsUpdateTransport(requested).fetchManifest {
                if (atStartup && !state.value.automatic) cancellation.set(true)
                cancellation.get()
            }, channel = requested)
            kotlin.check(!cancellation.get())
            require(candidate.minSdk <= Build.VERSION.SDK_INT)
            acceptVersion(candidate)
            val now = System.currentTimeMillis()
            kotlin.check(preferences.edit().putLong("checked", now).commit())
            mutable.update { it.copy(lastChecked = now) }
            if (candidate.versionCode <= installedCode()) {
                cleanupFiles()
                mutable.update { it.copy(phase = UpdatePhase.CURRENT, version = "", notes = "", bytes = 0, total = 0) }
            } else {
                val previous = manifest
                if (previous?.sha256 != candidate.sha256) discardApk()
                val temp = File(directory, "manifest.tmp")
                try {
                    temp.writeBytes(candidate.encoded())
                    if (!temp.renameTo(metadata)) throw UpdateException(UpdateFailureCode.FILE)
                } catch (_: java.io.IOException) {
                    throw UpdateException(UpdateFailureCode.FILE)
                } finally {
                    temp.delete()
                }
                manifest = candidate
                show(candidate, UpdatePhase.AVAILABLE)
                keepCachedAction = true
                if (apk.isFile) {
                    try {
                        validateApk(apk, candidate, cancellation)
                        verifiedApkSha = candidate.sha256
                        show(candidate, UpdatePhase.READY)
                    } catch (error: Exception) { discardApk(); throw error }
                } else if (atStartup && canAutoDownload()) fetch(candidate, cancellation, automatic = true)
                if (atStartup && state.value.automatic && !cancellation.get() && hasVerifiedApk() &&
                    context.packageManager.canRequestPackageInstalls()) {
                    installVerifiedOffer(candidate, cancellation, automatic = true)
                }
                if (state.value.phase in setOf(UpdatePhase.AVAILABLE, UpdatePhase.READY)) notifyAvailable()
            }
        } catch (error: Exception) { failure(error, cancellation, keepCachedAction) }
    }

    fun download() {
        if (!initializedReady.isCompleted) return
        launchTask("manual") { token ->
            val candidate = manifest ?: return@launchTask
            val keepCachedAction = state.value.hasCachedAction
            try { fetch(candidate, token, automatic = false); notifyAvailable() }
            catch (error: Exception) { failure(error, token, keepCachedAction) }
        }
    }

    private fun fetch(candidate: AndroidUpdateManifest, token: AtomicBoolean, automatic: Boolean) {
        reverifyOffer(candidate)
        if (apk.isFile) {
            try {
                validateApk(apk, candidate, token)
                verifiedApkSha = candidate.sha256
                show(candidate, UpdatePhase.READY)
                return
            } catch (error: Exception) {
                discardApk()
                if (token.get()) throw error
            }
        }
        verifiedApkSha = null
        fun cancelled(): Boolean {
            if (automatic && !canAutoDownload()) token.set(true)
            return token.get()
        }
        kotlin.check(!cancelled())
        mutable.update { it.copy(phase = UpdatePhase.DOWNLOADING, bytes = 0, total = candidate.size, errorRes = 0) }
        var lastProgress = SystemClock.elapsedRealtime()
        HttpsUpdateTransport(channel).download(candidate, apk, ::cancelled) { received, total ->
            // A TLS record can be much smaller than the copy buffer. Keep
            // cancellation checks per read, but coalesce intermediate UI work.
            val now = SystemClock.elapsedRealtime()
            if (received == total || now - lastProgress >= 100) {
                lastProgress = now
                mutable.update { it.copy(bytes = received, total = total) }
            }
        }
        mutable.update { it.copy(phase = UpdatePhase.VERIFYING) }
        try {
            kotlin.check(!cancelled())
            validateApk(apk, candidate, token)
            verifiedApkSha = candidate.sha256
        } catch (error: Exception) { discardApk(); throw error }
        show(candidate, UpdatePhase.READY)
    }

    private fun acceptVersion(candidate: AndroidUpdateManifest) {
        // Keep the original dev high-water mark. Builds share an increasing
        // installed versionCode, while each signed feed advances independently.
        val prefix = if (channel == AndroidUpdateChannel.STABLE) "stable_" else ""
        val highest = preferences.getLong(prefix + "highest_code", 0)
        val hash = preferences.getString(prefix + "highest_hash", null)
        require(UpdatePolicy.acceptsVersion(candidate.versionCode, candidate.sha256, highest, hash))
        if (candidate.versionCode > highest) {
            kotlin.check(preferences.edit().putLong(prefix + "highest_code", candidate.versionCode)
                .putString(prefix + "highest_hash", candidate.sha256).commit())
        }
    }

    private fun reverifyOffer(candidate: AndroidUpdateManifest): AndroidUpdateManifest =
        AndroidUpdateProtocol.verify(candidate.encoded(), channel = channel).also {
            require(it.versionCode > installedCode() && it.minSdk <= Build.VERSION.SDK_INT)
            acceptVersion(it)
        }

    private fun hasVerifiedApk(): Boolean {
        val candidate = manifest ?: return false
        return verifiedApkSha == candidate.sha256 && apk.isFile && apk.length() == candidate.size
    }

    private fun show(candidate: AndroidUpdateManifest, phase: UpdatePhase) {
        val language = context.resources.configuration.locales[0].language
        mutable.update { it.copy(phase = phase, version = candidate.versionName,
            notes = if (language == "ru") candidate.notesRu else candidate.notesEn,
            bytes = if (phase == UpdatePhase.READY) candidate.size else 0, total = candidate.size, errorRes = 0) }
    }

    private fun failure(error: Exception, token: AtomicBoolean, keepCachedAction: Boolean = false) {
        if (token.get()) {
            mutable.update { it.copy(phase = when {
                hasVerifiedApk() -> UpdatePhase.READY
                manifest != null -> UpdatePhase.AVAILABLE
                else -> UpdatePhase.IDLE
            }, bytes = 0, errorRes = 0) }
            return
        }
        val code = (error as? UpdateException)?.code
        val resumePhase = try {
            if (keepCachedAction && code.isTransientConnectionFailure) manifest?.let {
                reverifyOffer(it)
                if (hasVerifiedApk()) UpdatePhase.READY else UpdatePhase.AVAILABLE
            } else null
        } catch (_: Exception) {
            mutable.update { it.transferFailed(null) }
            return
        }
        mutable.update { it.transferFailed(code, resumePhase) }
    }

    @Suppress("DEPRECATION")
    private fun packageInfo(file: File? = null): PackageInfo {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        return if (file == null) context.packageManager.getPackageInfo(context.packageName, flags)
        else requireNotNull(context.packageManager.getPackageArchiveInfo(file.absolutePath, flags))
    }
    @Suppress("DEPRECATION") private fun code(info: PackageInfo) = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    private fun installedCode() = code(packageInfo())
    @Suppress("DEPRECATION") private fun signers(info: PackageInfo): Set<String> {
        val values = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        return requireNotNull(values).map { digest(it.toByteArray()) }.toSet()
    }
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    internal fun validateApk(file: File, candidate: AndroidUpdateManifest, token: AtomicBoolean = AtomicBoolean(false)) {
        require(file.isFile && file.length() == candidate.size)
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) { kotlin.check(!token.get()); val n = input.read(buffer); if (n < 0) break; hash.update(buffer, 0, n) }
        }
        require(hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == candidate.sha256)
        val archive = packageInfo(file); val installed = packageInfo()
        require(archive.packageName == context.packageName && code(archive) == candidate.versionCode && code(archive) > code(installed))
        require(archive.versionName == candidate.versionName && archive.applicationInfo?.minSdkVersion == candidate.minSdk)
        val flags = requireNotNull(archive.applicationInfo).flags
        require(flags and (ApplicationInfo.FLAG_DEBUGGABLE or ApplicationInfo.FLAG_TEST_ONLY) == 0)
        require(signers(archive) == setOf(candidate.signerSha256) && signers(archive) == signers(installed))
    }

    fun install() {
        if (!initializedReady.isCompleted || installing() || !context.packageManager.canRequestPackageInstalls()) return
        val candidate = manifest ?: return
        if (state.value.phase !in setOf(UpdatePhase.READY, UpdatePhase.ERROR)) return
        launchTask("install") { installVerifiedOffer(candidate, it, automatic = false) }
    }

    private fun installVerifiedOffer(candidate: AndroidUpdateManifest, token: AtomicBoolean, automatic: Boolean) {
        var sessionId: Int? = null
        var validatedApk = false
        try {
            mutable.update { it.copy(phase = UpdatePhase.VERIFYING, errorRes = 0) }
            val offer = reverifyOffer(candidate)
            validateApk(apk, offer, token)
            verifiedApkSha = offer.sha256
            validatedApk = true
            reconcileSessions(null)
            val installer = context.packageManager.packageInstaller
            val parameters = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName); setSize(offer.size)
                if (Build.VERSION.SDK_INT >= 31) {
                    setRequireUserAction(if (automatic) PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
                        else PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                }
            }
            val newSession = installer.createSession(parameters)
            sessionId = newSession
            installer.openSession(newSession).use { session ->
                session.openWrite("base.apk", 0, offer.size).use { output ->
                    apk.inputStream().use { input ->
                        val buffer = ByteArray(65536)
                        while (true) { kotlin.check(!token.get()); val n = input.read(buffer); if (n < 0) break; output.write(buffer, 0, n) }
                    }
                    session.fsync(output)
                }
                kotlin.check(!token.get())
                kotlin.check(preferences.edit().putInt("session", newSession).commit())
                installerActive = true
                mutable.update { it.copy(phase = UpdatePhase.INSTALLING) }
                val intent = Intent(context, UpdateInstallReceiver::class.java).setAction(context.packageName + ".UPDATE_RESULT")
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                runCatching { ProxyUpdateResume.arm(context, newSession, offer.versionCode) }
                kotlin.check(!token.get())
                session.commit(PendingIntent.getBroadcast(context, newSession, intent, flags).intentSender)
            }
        } catch (error: Exception) {
            sessionId?.let {
                abandonOwnedSession(it)
                runCatching { ProxyUpdateResume.cancel(context, it) }
            }
            preferences.edit().remove("session").apply()
            installerActive = false
            if (!validatedApk && !token.get()) verifiedApkSha = null
            if (validatedApk && !token.get()) showInstallFailure() else failure(error, token)
        }
    }

    /** Retain only a matching cold receiver result. Ordinary process recovery abandons orphaned own sessions. */
    private fun reconcileSessions(incomingSession: Int?) {
        val saved = preferences.getInt("session", -1)
        val keep = incomingSession?.takeIf { it >= 0 && it == saved }
        for (session in context.packageManager.packageInstaller.mySessions) {
            if (session.appPackageName == context.packageName && session.sessionId != keep) abandonOwnedSession(session.sessionId)
        }
        if (keep == null) {
            runCatching { if (!ProxyUpdateResume.pending(context)) ProxyUpdateResume.cancel(context, saved) }
            preferences.edit().remove("session").apply()
            installerActive = false
            confirmation.replace(null)
        } else installerActive = true
    }

    private fun abandonOwnedSession(id: Int) {
        try {
            val installer = context.packageManager.packageInstaller
            if (installer.mySessions.any { it.sessionId == id && it.appPackageName == context.packageName }) installer.abandonSession(id)
        } catch (_: Exception) { /* Session can already have completed or been removed by Android. */ }
    }

    fun installerResultWhenReady(intent: Intent, done: () -> Unit = {}) {
        if (!::context.isInitialized) { done(); return }
        scope.deliverInstallResult(done) {
            try {
                initializedReady.await()
                installerResult(intent)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                val session = preferences.getInt("session", -1)
                if (session >= 0 && intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -2) == session) {
                    runCatching { finishFailedInstallation(session) }
                }
            }
        }
    }

    private fun installerResult(intent: Intent) {
        val session = preferences.getInt("session", -1)
        if (session < 0 || intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -2) != session) return
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") val next = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (next == null) { finishFailedInstallation(session); return }
                confirmation.replace(next)
                installerActive = true
                mutable.update { it.copy(phase = UpdatePhase.CONFIRM) }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                preferences.edit().remove("session").apply()
                installerActive = false
                confirmation.replace(null)
                cleanupFiles()
                context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
                mutable.update { it.copy(phase = UpdatePhase.CURRENT, version = "", notes = "", bytes = 0, total = 0) }
            }
            else -> finishFailedInstallation(session)
        }
    }

    private fun finishFailedInstallation(session: Int) {
        abandonOwnedSession(session)
        runCatching { ProxyUpdateResume.cancel(context, session) }
        preferences.edit().remove("session").apply()
        installerActive = false
        confirmation.replace(null)
        showInstallFailure()
    }

    private fun showInstallFailure() {
        val canRetry = hasVerifiedApk()
        mutable.update { it.installationFailed(canRetry) }
    }

    fun confirmationForLaunch(automatic: Boolean): Intent? = confirmation.forLaunch(automatic)?.let(::Intent)
    fun confirmationUnavailable() {
        if (!::context.isInitialized) return
        scope.launch {
            initializedReady.await()
            finishFailedInstallation(preferences.getInt("session", -1))
        }
    }

    private fun wifiUnmetered(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun discardApk() { verifiedApkSha = null; apk.delete() }
    private fun cleanupFiles() {
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        manifest = null; discardApk(); metadata.delete(); File(directory, "manifest.tmp").delete()
        clearPartialFiles()
    }
    private fun clearPartialFiles() {
        directory.listFiles()?.filter { it.isFile && it.name.startsWith("tg-update-") && it.name.endsWith(".part") }?.forEach { it.delete() }
    }

    private fun notifyAvailable() {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return
        val pending = PendingIntent.getActivity(context, NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).putExtra("show_updates", true), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        try {
            nm.notify(NOTIFICATION_ID, NotificationAppearance(context).applyTo(NotificationCompat.Builder(context, "updates"))
                .setContentTitle(context.getString(R.string.update_available, state.value.version))
                .setContentText(context.getString(if (state.value.phase == UpdatePhase.READY) R.string.update_ready else R.string.update_notification_available))
                .setContentIntent(pending).setAutoCancel(true).setOnlyAlertOnce(true).build())
        } catch (_: SecurityException) { /* Notification permission is optional; the in-app card remains. */ }
    }
}
