package io.github.byshadow64.tgproxy

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import io.github.byshadow64.tgproxy.core.*
import io.github.byshadow64.tgproxy.ui.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** A shortcut can only change the mode of the exact profile already in use. */
internal fun TgProxyUiState.savedHelperRecovery(applied: AppSettings?, saved: AppSettings?): ProxySettingsUi? {
    if (applied == null || saved == null || status != ProxyStatus.RUNNING || !hasSavedSettings || isSaving ||
        pairingStatus == PairingStatus.CONNECTING || metrics.quality.lastReplyAgeSeconds != null ||
        settings.helperEnabled || !settings.helperRegistryManaged || settings.helperToken.isNotEmpty() ||
        applied.secretHex != saved.secretHex || saved.ui() != settings ||
        applied.ui() != settings || runningPort != applied.port) return null
    val enabled = settings.copy(helperEnabled = true)
    return enabled.takeIf { SettingsValidation.parse(enabled, applied).settings != null }
}

internal fun TgProxyUiState.savedHelperStart(saved: AppSettings?): AppSettings? {
    if (saved == null || status != ProxyStatus.STOPPED || runningPort != null ||
        !hasSavedSettings || isSaving || checkingHelper || pairingStatus == PairingStatus.CONNECTING ||
        sshSetup.phase !in setOf(SshSetupPhase.INPUT, SshSetupPhase.ERROR, SshSetupPhase.CANCELLED, SshSetupPhase.SUCCESS) ||
        settings.helperEnabled || !settings.helperRegistryManaged || settings.helperToken.isNotEmpty() ||
        settings != saved.ui()) return null
    return SettingsValidation.parse(settings.copy(helperEnabled = true), saved).settings
}

/** A null session denotes a stopped proxy. Only the original profile can be enabled. */
internal class HelperAttempt(
    val offer: Long, val session: String?, val original: AppSettings, val enabled: AppSettings,
) {
    fun current(state: TgProxyUiState, activeSession: String?, saved: AppSettings?) =
        state.checkingHelper && state.helperRecoveryId == offer && session == activeSession &&
            (if (session == null) state.status == ProxyStatus.STOPPED && state.runningPort == null
             else state.status == ProxyStatus.RUNNING && state.metrics.quality.lastReplyAgeSeconds == null) &&
            original === saved && state.settings == original.ui() && !state.isSaving

    fun persist(saveResume: (AppSettings) -> Unit, saveProfile: (AppSettings) -> Unit, clearResume: () -> Unit) {
        // A failed SharedPreferences commit may already have changed the in-memory value.
        try {
            saveResume(enabled)
            try {
                saveProfile(enabled)
            } catch (failure: Exception) {
                runCatching { saveProfile(original) }.onFailure(failure::addSuppressed)
                throw failure
            }
        } catch (failure: Exception) {
            runCatching { if (session == null) clearResume() else saveResume(original) }
                .onFailure(failure::addSuppressed)
            throw failure
        }
    }
}

internal fun EngineEvent.failedUpstream() = code == EventCode.UPSTREAM_UNAVAILABLE ||
    (code == EventCode.TIMEOUT && stage in setOf(EngineStage.DNS, EngineStage.CONNECT, EngineStage.TLS,
        EngineStage.WEBSOCKET_HANDSHAKE, EngineStage.FIRST_REPLY))

/** Process-local state. It never persists logs, an active session or plaintext credentials. */
object AppRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutable = MutableStateFlow(TgProxyUiState(status = ProxyStatus.STARTING))
    val state = mutable.asStateFlow()
    private val visibleActivities = MutableStateFlow(0)
    internal val visibleMainActivities = visibleActivities.asStateFlow()

    internal fun mainActivityStarted() { visibleActivities.update { it + 1 } }
    internal fun mainActivityStopped() { visibleActivities.update { (it - 1).coerceAtLeast(0) } }

    private lateinit var profiles: ProfileLoader
    private val saveMutex = Mutex()
    private val ids = AtomicLong()
    private val feedbackIds = AtomicLong()
    private val trafficSampler = ProxyTrafficSampler()
    private var helperRoute: HelperRouteMonitor? = null
    // Permission prompts and service dispatch can outlive the displayed profile.
    private var preparedHelperStart: Pair<Long, AppSettings>? = null
    private lateinit var context: Context
    private lateinit var store: SecureSettingsStore
    @Volatile private var saved: AppSettings? = null
    @Volatile private var applied: AppSettings? = null
    // A restart queued during save or a permission dialog belongs to this listener only.
    private var appliedSession: String? = null
    private val eventTimes = mutableMapOf<String, Long>()
    @Volatile private var enrollmentCancel: AtomicBoolean? = null
    private val enrollmentGeneration = AtomicLong()
    private class PendingEnrollmentTask(val run: Long, val cancel: AtomicBoolean, val block: suspend () -> Unit) {
        val phase = AtomicInteger(0) // queued, claimed, running, complete, abandoned
    }
    @Volatile private var pendingEnrollmentTask: PendingEnrollmentTask? = null
    @Volatile private var registry: HelperRegistryClient? = null
    private val registryLock = Any()
    private val registryErrorTimes = mutableMapOf<RegistryFailureCode, Long>()
    private val sshGeneration = AtomicLong()
    @Volatile private var sshCancel: AtomicBoolean? = null
    @Volatile private var sshEndpoint: SshEndpoint? = null
    @Volatile private var sshKey: SshHostKey? = null
    @Volatile private var sshKeyConfirmed = false
    @Volatile private var installedHelper: InstalledHelperCheck? = null
    private class PendingSshTask(val run: Long, val block: suspend () -> Unit, val abandoned: () -> Unit) {
        val phase = AtomicInteger(0) // queued, claimed, running, complete, abandoned
    }
    @Volatile private var pendingSshTask: PendingSshTask? = null

    private fun enqueueEnrollment(cancel: AtomicBoolean, block: suspend () -> Unit) {
        val pending = PendingEnrollmentTask(enrollmentGeneration.incrementAndGet(), cancel, block)
        pendingEnrollmentTask = pending
        try {
            HelperEnrollmentService.start(context, pending.run)
            scope.launch {
                delay(5_000)
                if (pendingEnrollmentTask === pending && pending.phase.get() in 0..1) abandonEnrollment(pending.run)
            }
        } catch (_: Exception) { abandonEnrollment(pending.run) }
    }

    @Synchronized internal fun hasQueuedEnrollment(run: Long): Boolean =
        pendingEnrollmentTask?.let { it.run == run && it.phase.get() == 0 } == true

    @Synchronized internal fun takeEnrollment(run: Long): (suspend () -> Unit)? {
        val pending = pendingEnrollmentTask ?: return null
        if (pending.run != run || !pending.phase.compareAndSet(0, 1)) return null
        return task@ {
            if (!pending.phase.compareAndSet(1, 2)) return@task
            try { pending.block() }
            finally {
                pending.phase.set(3)
                synchronized(this) {
                    if (pendingEnrollmentTask === pending) {
                        pendingEnrollmentTask = null
                        if (enrollmentCancel === pending.cancel) enrollmentCancel = null
                        mutable.update { it.copy(isSaving = false) }
                    }
                }
            }
        }
    }

    @Synchronized internal fun cancelEnrollment(run: Long) {
        pendingEnrollmentTask?.takeIf { it.run == run }?.cancel?.set(true)
    }

    @Synchronized internal fun abandonEnrollment(run: Long) {
        val pending = pendingEnrollmentTask?.takeIf { it.run == run } ?: return
        pending.cancel.set(true)
        val phase = pending.phase.get()
        if (phase in 0..1 && pending.phase.compareAndSet(phase, 4)) {
            pendingEnrollmentTask = null
            if (enrollmentCancel === pending.cancel) enrollmentCancel = null
            mutable.update { it.copy(isSaving = false, pairingStatus = PairingStatus.ERROR,
                pairingMessage = text(R.string.service_registry_cancelled), registrySetupRequired = false) }
        }
    }

    private fun enqueueSshTask(run: Long, abandoned: () -> Unit = {}, block: suspend () -> Unit) {
        val pending = PendingSshTask(run, block, abandoned)
        pendingSshTask = pending
        try {
            HelperSetupService.start(context, run)
            scope.launch {
                delay(5_000)
                if (pendingSshTask === pending && pending.phase.get() in 0..1) abandonSshTask(run)
            }
        }
        catch (_: Exception) {
            abandonSshTask(run)
            finishSshFailure(run, SshFailureCode.CONNECTION_FAILED)
        }
    }

    /** Only the private foreground service can claim a user-created, process-memory task. */
    @Synchronized internal fun hasQueuedSshTask(run: Long): Boolean = pendingSshTask?.let { it.run == run && it.phase.get() == 0 } == true

    @Synchronized internal fun takeSshTask(run: Long): (suspend () -> Unit)? {
        val pending = pendingSshTask ?: return null
        if (pending.run != run || !pending.phase.compareAndSet(0, 1)) return null
        return task@ {
            if (!pending.phase.compareAndSet(1, 2)) return@task
            try { pending.block() }
            finally {
                pending.phase.set(3); pending.abandoned()
                if (pendingSshTask === pending) pendingSshTask = null
                if (run == sshGeneration.get()) {
                    sshCancel = null; sshKeyConfirmed = false
                    mutable.update { it.copy(isSaving = false) }
                }
            }
        }
    }

    @Synchronized internal fun abandonSshTask(run: Long) {
        val pending = pendingSshTask ?: return
        if (pending.run != run) return
        cancelHelperSsh(run)
        val phase = pending.phase.get()
        if (phase in 0..1 && pending.phase.compareAndSet(phase, 4)) {
            pending.abandoned(); pendingSshTask = null
            if (run == sshGeneration.get()) {
                sshCancel = null; sshKeyConfirmed = false
                finishSshFailure(run, SshFailureCode.CANCELLED)
                mutable.update { it.copy(isSaving = false) }
            }
        }
    }

    private fun registryClient(): HelperRegistryClient = registry ?: synchronized(registryLock) {
        registry ?: HelperRegistryClient(HttpsRegistryTransport(HelperRegistryConfig.BASE_URL),
            HelperRegistryConfig.signingPublicKey(), RegistryDeviceIdentityProvider()).also { registry = it }
    }

    /** Called for each new Helper socket; existing transports keep their established connection. */
    fun helperConnectionProvider(snapshot: AppSettings): HelperConnectionProvider? {
        if (!snapshot.helperEnabled || !snapshot.helperRegistryManaged) return null
        return registeredProvider(snapshot.helperHost)
    }

    internal fun networkClass(): NetworkClass = try {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val caps = manager.getNetworkCapabilities(manager.activeNetwork)
        when {
            caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> NetworkClass.UNKNOWN
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkClass.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkClass.CELLULAR
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkClass.ETHERNET
            else -> NetworkClass.UNKNOWN
        }
    } catch (_: Exception) { NetworkClass.UNKNOWN }

    internal fun registeredProvider(host: String): HelperConnectionProvider {
        return object : HelperConnectionProvider {
            override fun settings(cancelled: () -> Boolean) = withRegistryErrors {
                registryClient().lease(host, cancelled = cancelled).settings()
            }

            override fun refreshRejected(used: HelperSettings, expired: Boolean, cancelled: () -> Boolean) = withRegistryErrors {
                registryClient().refreshRejected(used, expired, cancelled)
            }

            private fun <T> withRegistryErrors(action: () -> T): T = try { action() }
            catch (e: RegistryException) {
                // An individual Telegram socket closing is not a cancelled user enrollment.
                if (e.code == RegistryFailureCode.CANCELLED) throw e
                synchronized(registryErrorTimes) {
                    val now = System.nanoTime()
                    if (now - (registryErrorTimes[e.code] ?: 0L) >= 1_000_000_000L) {
                        registryErrorTimes[e.code] = now
                        append(LogLevel.WARNING, registryMessage(e.code))
                    }
                }
                throw e
            }
        }
    }

    internal fun helperNetworkChanged() {
        clearConnectionCheck()
        registry?.networkChanged()
    }

    private var connectionJob: Job? = null

    private fun clearConnectionCheck() = synchronized(trafficSampler) {
        connectionJob?.cancel()
        connectionJob = null
        mutable.update { it.copy(connectionCheck = null) }
    }

    /** One explicit check per listener. Ignore completion after cancellation or a network switch. */
    internal fun checkConnection(network: ConnectionAvailability) = synchronized(trafficSampler) {
        if (connectionJob != null) {
            clearConnectionCheck()
            return@synchronized
        }
        val settings = runningSettings()
        val check = when {
            network == ConnectionAvailability.OFFLINE -> ConnectionCheck.OFFLINE
            settings == null -> ConnectionCheck.STOPPED
            else -> ConnectionCheck.RUNNING
        }
        mutable.update { it.copy(connectionCheck = check) }
        if (settings == null || check != ConnectionCheck.RUNNING) return@synchronized
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext.job
            fun probe(media: Boolean) = async {
                LocalConnectionCheck.check(settings.port, settings.secretHex, media) { !isActive }
            }
            val chat = probe(false)
            val media = probe(true)
            val result = ConnectionCheck.result(chat.await(), media.await(),
                settings.helperEnabled && !settings.automaticHelper)
            synchronized(trafficSampler) {
                if (connectionJob === owner) {
                    connectionJob = null
                    helperRoute?.checked(result)
                    mutable.update { it.copy(connectionCheck = result, helperUnavailable = helperRoute?.unavailable == true) }
                }
            }
        }
        connectionJob = job
        job.start()
        Unit
    }

    private fun registryMessage(code: RegistryFailureCode) = text(when (code) {
        RegistryFailureCode.INVALID_ADDRESS -> R.string.service_registry_address
        RegistryFailureCode.UNKNOWN_HELPER -> R.string.service_registry_unknown
        RegistryFailureCode.DEVICE_DENIED -> R.string.service_registry_denied
        RegistryFailureCode.RATE_LIMITED -> R.string.service_registry_rate_limited
        RegistryFailureCode.CANCELLED -> R.string.service_registry_cancelled
        RegistryFailureCode.TIMEOUT -> R.string.service_registry_timeout
        else -> R.string.service_registry_failed
    })

    @Synchronized fun initialize(ctx: Context) {
        if (::profiles.isInitialized) return
        context = ctx.applicationContext
        store = SecureSettingsStore(context)
        profiles = ProfileLoader(scope, store::load,
            create = { AppSettings.fresh().also(store::save) },
            onLoaded = { s ->
                saved = s
                mutable.update { it.copy(settings = s.ui(), status = ProxyStatus.STOPPED,
                    statusMessage = null, hasSavedSettings = true, settingsUnavailable = false) }
            },
            onFailure = {
                mutable.update { it.copy(status = ProxyStatus.ERROR, statusMessage = text(R.string.service_store_error),
                    settingsUnavailable = true) }
            }
        )
        profiles.start()
    }
    @Synchronized fun retrySettings() {
        if (!mutable.value.settingsUnavailable || mutable.value.isSaving) return
        mutable.update { it.copy(status = ProxyStatus.STARTING, statusMessage = null, settingsUnavailable = false) }
        profiles.start(retry = true)
    }
    private fun text(id: Int) = context.getString(id)
    suspend fun settings(): AppSettings { profiles.await(); return saved ?: throw StoreException() }
    fun setStatus(status: ProxyStatus, message: String? = null) = synchronized(trafficSampler) {
        clearConnectionCheck()
        preparedHelperStart = null
        if (status != ProxyStatus.RUNNING) {
            trafficSampler.reset()
            helperRoute = null
        }
        mutable.update {
            it.copy(
                status = status,
                statusMessage = message,
                helperUnavailable = helperRoute?.unavailable == true,
                pendingApply = status == ProxyStatus.RUNNING && it.pendingApply,
                helperRecoveryId = null, checkingHelper = false,
                runningPort = if (status == ProxyStatus.RUNNING) it.runningPort else null,
                metrics = if (status == ProxyStatus.RUNNING) it.metrics else it.metrics.copy(
                    activeConnections = 0, trafficHistory = emptyList(), quality = ConnectionQuality()),
            )
        }
    }
    fun showMessage(id: Int) {
        val feedback = UiFeedback(feedbackIds.incrementAndGet(), text(id))
        mutable.update { it.copy(feedback = feedback) }
    }
    fun consumeFeedback(id: Long) {
        mutable.update { if (it.feedback?.id == id) it.copy(feedback = null) else it }
    }
    fun running(settings: AppSettings) = synchronized(trafficSampler) {
        clearConnectionCheck()
        applied = settings
        appliedSession = java.util.UUID.randomUUID().toString()
        helperRoute = if (settings.helperEnabled && !settings.automaticHelper)
            HelperRouteMonitor(android.os.SystemClock::elapsedRealtime) else null
        trafficSampler.reset()
        mutable.update {
            it.copy(status = ProxyStatus.RUNNING, statusMessage = null, runningPort = settings.port, metrics = UiMetrics(),
                pendingApply = settings.ui() != it.settings, helperUnavailable = false,
                helperRecoveryId = null, checkingHelper = false)
        }
    }
    fun stopped() = synchronized(trafficSampler) {
        clearConnectionCheck()
        preparedHelperStart = null
        applied = null
        appliedSession = null
        helperRoute = null
        trafficSampler.reset()
        mutable.update {
            it.copy(status = ProxyStatus.STOPPED, statusMessage = null, runningPort = null, helperRecoveryId = null,
                helperUnavailable = false, checkingHelper = false, pendingApply = false,
                metrics = it.metrics.copy(activeConnections = 0, trafficHistory = emptyList(), quality = ConnectionQuality()))
        }
    }
    fun metrics(s: EngineStats, quality: ConnectionQuality = ConnectionQuality(), newNetwork: Boolean = false) = synchronized(trafficSampler) {
        if (newNetwork) {
            trafficSampler.reset()
            helperRoute?.reset()
        }
        helperRoute?.sample(s.replies?.bytes ?: 0L)
        val history = trafficSampler.sample(s.bytesDown, s.bytesUp)
        mutable.update {
            val recovery = when {
                newNetwork || quality.lastReplyAgeSeconds != null -> null
                it.helperRecoveryId != null -> it.helperRecoveryId
                quality.firstReplyDelayed && it.savedHelperRecovery(applied, saved) != null -> ids.incrementAndGet()
                else -> null
            }
            it.copy(helperRecoveryId = recovery, checkingHelper = it.checkingHelper && recovery != null,
                helperUnavailable = helperRoute?.unavailable == true,
                metrics = UiMetrics(s.activeConnections, s.bytesDown, s.bytesUp,
                s.directConnections + s.relayConnections, s.helperConnections, history, quality))
        }
    }
    fun failure(code: EngineFailureCode?) {
        applied = null
        val message = text(when (code) {
            EngineFailureCode.PORT_UNAVAILABLE -> R.string.service_port_busy
            EngineFailureCode.RUST_UNSUPPORTED_HELPER -> R.string.service_rust_helper_unsupported
            EngineFailureCode.RUST_UNAVAILABLE -> R.string.service_rust_unavailable
            else -> R.string.service_start_error
        })
        setStatus(ProxyStatus.ERROR, message)
        append(LogLevel.ERROR, message)
    }
    fun append(level: LogLevel, message: String) {
        val entry = JournalEntry(ids.incrementAndGet(), LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")), level, message)
        mutable.update { it.copy(journal = (it.journal.takeLast(199) + entry)) }
    }
    fun event(e: EngineEvent) {
        if (e.failedHelperRoute()) synchronized(trafficSampler) {
            helperRoute?.let { route ->
                route.failed()
                if (route.unavailable != mutable.value.helperUnavailable)
                    mutable.update { it.copy(helperUnavailable = route.unavailable) }
            }
        }
        // A failed candidate can still lose to a working route. Only terminal upstream
        // failures qualify, and never a malformed local handshake or an idle listener.
        if (e.failedUpstream()) mutable.update {
            if (it.helperRecoveryId == null && it.savedHelperRecovery(applied, saved) != null)
                it.copy(helperRecoveryId = ids.incrementAndGet()) else it
        }
        // Prevent a local client flood from producing unbounded UI update work.
        synchronized(eventTimes) {
            val now = System.nanoTime()
            // Fixed route enums/DC/media keep this key space bounded while distinguishing cold routes.
            val key = if (e.handshakeFailure != null) "${e.code}:${e.handshakeFailure}" else if (e.routeStrategy != null || e.code == EventCode.ROUTE_CONNECTED)
                "${e.code}:${e.dc}:${e.media}:${e.routeStrategy}:${e.relayCatalogIndex}:${e.stage}" else e.code.name
            val interval = if (e.code == EventCode.HELPER_BUSY || e.code == EventCode.HELPER_BUSY_RETRY)
                15_000_000_000L else 1_000_000_000L
            if (e.code !in setOf(EventCode.STARTED, EventCode.STOPPED) && eventTimes[key]?.let { now - it < interval } == true) return
            eventTimes[key] = now
        }
        val id = when (e.code) {
            EventCode.STARTED -> R.string.event_started
            EventCode.STOPPED -> R.string.event_stopped
            EventCode.CONNECTION_OPENED -> R.string.event_connection_opened
            EventCode.CLIENT_READY -> return // Internal power-management signal, no new journal entry.
            EventCode.ROUTE_CONNECTED -> when (e.route) {
                RouteKind.HELPER_TLS -> R.string.event_helper_connected
                RouteKind.RELAY_WSS -> R.string.event_relay_connected
                else -> R.string.event_direct_connected
            }
            EventCode.CONNECTION_CLOSED -> R.string.event_connection_closed
            EventCode.CONNECTION_LIMIT -> R.string.event_connection_limit
            EventCode.INVALID_HANDSHAKE -> when (e.handshakeFailure) {
                null -> R.string.connection_check_link
                HandshakeFailure.SECRET_OR_PROTOCOL -> if (mutable.value.metrics.quality.lastReplyAgeSeconds?.let { it < 30 } == true)
                    R.string.event_handshake_active else R.string.event_invalid_handshake
                else -> R.string.event_invalid_handshake
            }
            EventCode.UNSUPPORTED_DC -> R.string.event_unsupported_dc
            EventCode.ROUTE_ATTEMPT_FAILED -> when (e.stage) {
                EngineStage.DNS -> R.string.connection_fallback_dns
                EngineStage.CONNECT -> R.string.connection_fallback_connect
                EngineStage.TLS -> R.string.connection_fallback_tls
                EngineStage.WEBSOCKET_HANDSHAKE -> R.string.connection_fallback_wss
                else -> R.string.event_route_attempt_failed
            }
            EventCode.UPSTREAM_UNAVAILABLE -> if (e.stage == EngineStage.TLS &&
                runningSettings()?.let { it.helperEnabled && !it.automaticHelper } == true)
                R.string.event_helper_tls else R.string.event_unavailable
            EventCode.HELPER_PIN_MISMATCH -> R.string.event_pin_mismatch
            EventCode.HELPER_REJECTED -> R.string.event_helper_rejected
            EventCode.HELPER_BUSY -> R.string.event_helper_busy
            EventCode.HELPER_BUSY_RETRY -> R.string.connection_helper_retry
            EventCode.HELPER_LEASE_EXPIRED -> R.string.event_helper_lease_expired
            EventCode.HELPER_ROUTE_REJECTED -> R.string.event_helper_route_rejected
            EventCode.HELPER_INVALID_SETTINGS -> R.string.event_helper_invalid_settings
            EventCode.HELPER_DISCONNECTED -> R.string.event_helper_disconnected
            EventCode.PROTOCOL_ERROR -> R.string.event_protocol_error
            EventCode.TIMEOUT -> when (e.stage) {
                EngineStage.FIRST_REPLY -> R.string.event_first_reply_timeout
                EngineStage.CLIENT_HANDSHAKE -> R.string.event_client_timeout
                EngineStage.FRAME_PROGRESS -> R.string.event_frame_timeout
                else -> R.string.event_timeout
            }
        }
        val level = when (e.code) {
            EventCode.HELPER_PIN_MISMATCH, EventCode.HELPER_REJECTED, EventCode.HELPER_INVALID_SETTINGS,
            EventCode.HELPER_ROUTE_REJECTED, EventCode.PROTOCOL_ERROR -> LogLevel.ERROR
            EventCode.HELPER_BUSY, EventCode.HELPER_LEASE_EXPIRED, EventCode.HELPER_DISCONNECTED -> LogLevel.WARNING
            EventCode.CONNECTION_LIMIT, EventCode.INVALID_HANDSHAKE, EventCode.UNSUPPORTED_DC, EventCode.UPSTREAM_UNAVAILABLE, EventCode.TIMEOUT -> LogLevel.WARNING
            else -> LogLevel.INFO
        }
        val handshakeDetail = when (e.handshakeFailure) {
            null -> ""
            HandshakeFailure.SECRET_OR_PROTOCOL -> if (id == R.string.event_handshake_active) "" else " " + text(R.string.event_handshake_secret)
            HandshakeFailure.INVALID_LENGTH -> text(R.string.event_handshake_length)
            HandshakeFailure.ZERO_DC -> text(R.string.event_handshake_zero_dc)
            HandshakeFailure.RESERVED_DC -> text(R.string.event_handshake_reserved_dc)
        }
        // The native aggregate event has no DC or traffic class. Do not label it as chat.
        val trafficClass = if (e.dc == null) "" else text(if (e.media) R.string.connection_media else R.string.connection_chats) + " · "
        val routeDetail = e.routeStrategy?.let {
            " · $it" + (e.relayCatalogIndex?.let { index -> " · relay=$index" } ?: "")
        } ?: ""
        append(level, trafficClass + text(id) + handshakeDetail + (e.dc?.let { " · DC $it" } ?: "") + routeDetail + (e.stage?.let { " · $it" } ?: ""))
    }
    internal fun prepareHelperStart(): Long? = synchronized(trafficSampler) {
        val previous = saved ?: return null
        mutable.value.savedHelperStart(previous) ?: return null
        ids.incrementAndGet().also { preparedHelperStart = it to previous }
    }

    internal fun beginHelperStart(ticket: Long): HelperAttempt? = synchronized(trafficSampler) {
        val request = preparedHelperStart ?: return null
        if (request.first != ticket) return null
        preparedHelperStart = null
        val previous = request.second
        if (saved !== previous || applied != null) return null
        val state = mutable.value
        val enabled = state.savedHelperStart(previous) ?: return null
        if (!mutable.compareAndSet(state, state.copy(checkingHelper = true, helperRecoveryId = ticket))) return null
        HelperAttempt(ticket, null, previous, enabled)
    }

    @Synchronized internal fun beginHelperCheck(offer: Long): HelperAttempt? {
        val current = mutable.value
        if (offer != current.helperRecoveryId || !canStart()) return null
        val session = runningSession() ?: return null
        val previous = saved ?: return null
        val ui = current.savedHelperRecovery(applied, previous) ?: return null
        val enabled = SettingsValidation.parse(ui, previous).settings ?: return null
        mutable.update { if (it.helperRecoveryId == offer) it.copy(checkingHelper = true) else it }
        return HelperAttempt(offer, session, previous, enabled).takeIf(::checking)
    }

    internal fun checking(attempt: HelperAttempt) =
        attempt.current(mutable.value, runningSession(), saved)

    internal fun cancelSavedHelper() {
        // Rotate the offer even on Cancel so a late callback cannot complete a second tap.
        mutable.update {
            if (it.checkingHelper) it.copy(checkingHelper = false,
                helperRecoveryId = if (it.status == ProxyStatus.RUNNING) ids.incrementAndGet() else null)
            else it
        }
    }

    internal fun helperCheckFailed(attempt: HelperAttempt, failure: Exception) {
        if (!checking(attempt)) return
        cancelSavedHelper()
        val reason = when (failure) {
            is RegistryException -> registryMessage(failure.code)
            is SavedHelperProbeException -> text(when (failure.code) {
                EventCode.HELPER_PIN_MISMATCH -> R.string.event_pin_mismatch
                EventCode.HELPER_BUSY -> R.string.event_helper_busy
                EventCode.HELPER_REJECTED -> R.string.event_helper_rejected
                EventCode.HELPER_ROUTE_REJECTED -> R.string.event_helper_route_rejected
                else -> R.string.service_helper_check_failed
            })
            else -> text(R.string.service_helper_check_failed)
        }
        if (failure !is RegistryException) append(LogLevel.WARNING, reason)
        showMessage(R.string.service_helper_check_failed)
    }

    /** Called only by the live service after the replacement listener has bound its port. */
    internal suspend fun saveCheckedHelper(attempt: HelperAttempt, resume: SecureSettingsStore,
                                            stillCurrent: () -> Boolean) = saveMutex.withLock {
        check(saved === attempt.original && mutable.value.status == ProxyStatus.STARTING)
        check(stillCurrent())
        attempt.persist(resume::save, { settings ->
            if (settings === attempt.enabled) check(stillCurrent())
            store.save(settings)
            if (settings === attempt.enabled) check(stillCurrent())
        }, resume::clear)
        saved = attempt.enabled
        mutable.update { it.copy(settings = attempt.enabled.ui(), validationErrors = emptyMap(), rejectedDraft = null,
            pairingStatus = PairingStatus.SUCCESS, pairingMessage = text(R.string.service_helper_access_verified)) }
    }

    internal class Restart(val working: AppSettings, val requested: AppSettings)

    internal fun restartProfiles(session: String?): Restart? = synchronized(trafficSampler) {
        if (!canRestart(session)) return null
        Restart(runningSettings() ?: return null, saved ?: return null)
    }

    /** The recovery record still owns the working profile until the replacement binds. */
    internal suspend fun rejectRestart(restart: Restart, failure: EngineFailureCode?,
                                       current: () -> Boolean): Int = saveMutex.withLock {
        if (!current() || saved !== restart.requested) return@withLock R.string.service_saved_restart
        val message = if (failure == EngineFailureCode.PORT_UNAVAILABLE)
            R.string.service_port_busy else R.string.service_start_error
        try {
            store.save(restart.working)
        } catch (_: StoreException) {
            // Still bring the old listener back. Show that the saved profile differs.
            return@withLock R.string.service_rollback_store_error
        }
        saved = restart.working
        mutable.update {
            it.copy(settings = restart.working.ui(), rejectedDraft = restart.requested.ui(),
                validationErrors = if (failure == EngineFailureCode.PORT_UNAVAILABLE)
                    mapOf(SettingsFields.LOCAL_PORT to text(message)) else emptyMap())
        }
        message
    }

    @Synchronized fun save(ui: ProxySettingsUi, onRestart: (() -> Unit)? = null) {
        if (!canStart() || mutable.value.status in setOf(ProxyStatus.STARTING, ProxyStatus.STOPPING)) return
        mutable.update { it.copy(isSaving = true) }
        scope.launch {
            var persisted = false
            try {
                saveMutex.withLock {
                    val previous = settings()
                    val validation = try {
                        SettingsValidation.forSave(ui, previous) { ip ->
                            registryClient().lease(ip, forceRefresh = true)
                        }
                    } catch (error: RegistryException) {
                        mutable.update { it.copy(validationErrors = mapOf(SettingsFields.BACKUP_HOST to registryMessage(error.code))) }
                        showMessage(R.string.routes_backup_failed)
                        return@withLock
                    }
                    if (validation.settings == null) {
                        val errors = validation.errors.mapValues { (_, code) -> text(when (code) {
                            "port" -> R.string.service_validation_port
                            "host" -> R.string.service_validation_host
                            "pin" -> R.string.service_validation_pin
                            "backup" -> R.string.routes_backup_invalid
                            else -> R.string.service_validation_token
                        }) }
                        mutable.update { it.copy(validationErrors = errors) }
                        showMessage(R.string.service_validation_failed)
                        return@withLock
                    }
                    store.save(validation.settings)
                    saved = validation.settings
                    mutable.update { it.copy(settings = validation.settings.ui(), validationErrors = emptyMap(),
                        rejectedDraft = null, pendingApply = it.status == ProxyStatus.RUNNING &&
                            applied?.ui() != validation.settings.ui(), hasSavedSettings = true, helperRecoveryId = null) }
                    if (onRestart == null) showMessage(if (mutable.value.status == ProxyStatus.RUNNING)
                        R.string.service_saved_restart else R.string.service_saved)
                    append(LogLevel.INFO, text(R.string.service_saved))
                    persisted = true
                }
            } catch (_: Exception) { showMessage(R.string.service_store_error) }
            finally {
                // The Activity's restart action uses canStart(). Clear the completed save
                // before invoking it, on the same UI turn, and after releasing saveMutex.
                withContext(Dispatchers.Main) {
                    mutable.update { it.copy(isSaving = false) }
                    if (persisted) onRestart?.invoke()
                }
            }
        }
    }
    /** Enrollment never runs against a live engine and never saves unverified fields. */
    @Synchronized fun connectHelperIp(input: String) {
        val current = mutable.value
        if (current.settingsUnavailable || current.isSaving || current.pairingStatus == PairingStatus.CONNECTING ||
            current.status !in setOf(ProxyStatus.STOPPED, ProxyStatus.ERROR)) return
        val host = try { HelperRegistryClient.numericIp(input) } catch (_: RegistryException) {
            mutable.update { it.copy(pairingStatus = PairingStatus.ERROR, pairingMessage = null,
                pairingValidationErrors = mapOf(PairingFields.HOST to text(R.string.service_registry_address)), registrySetupRequired = false) }
            return
        }
        val cancel = AtomicBoolean(false); enrollmentCancel = cancel
        mutable.update { it.copy(isSaving = true, pairingStatus = PairingStatus.CONNECTING, pairingMessage = null,
            pairingValidationErrors = emptyMap(), registrySetupRequired = false) }
        enqueueEnrollment(cancel) {
            try {
                saveMutex.withLock {
                    if (cancel.get()) throw RegistryException(RegistryFailureCode.CANCELLED)
                    val previous = settings()
                    val verified = registryClient().lease(host, forceRefresh = true) { cancel.get() }
                    if (cancel.get()) throw RegistryException(RegistryFailureCode.CANCELLED)
                    // Persist only the verified endpoint and a mode flag, never a bearer lease.
                    val next = previous.withRegisteredHelper(verified)
                    store.save(next)
                    saved = next
                    installedHelper = null
                    mutable.update { it.copy(settings = next.ui(), hasSavedSettings = true, validationErrors = emptyMap(),
                        rejectedDraft = null, sshSetup = SshSetupUiState(),
                        pairingStatus = PairingStatus.SUCCESS, pairingMessage = text(R.string.service_registry_success),
                        pairingValidationErrors = emptyMap(), registrySetupRequired = false) }
                    append(LogLevel.INFO, text(R.string.service_registry_success))
                }
            } catch (e: RegistryException) {
                val message = registryMessage(e.code)
                mutable.update { it.copy(pairingStatus = PairingStatus.ERROR, pairingMessage = message,
                    registrySetupRequired = e.code == RegistryFailureCode.UNKNOWN_HELPER) }
                append(LogLevel.WARNING, message)
            } catch (_: Exception) {
                mutable.update { it.copy(pairingStatus = PairingStatus.ERROR,
                    pairingMessage = text(if (cancel.get()) R.string.service_registry_cancelled else R.string.service_registry_failed), registrySetupRequired = false) }
            }
        }
    }
    fun cancelHelperConnect() { enrollmentCancel?.set(true) }

    @Synchronized fun openSavedHelperUpdate() {
        val current = mutable.value
        val savedHost = saved?.takeIf { it.helperRegistryManaged }?.helperHost ?: return
        if (!canStart() || current.status !in setOf(ProxyStatus.STOPPED, ProxyStatus.ERROR) ||
            current.sshSetup.phase != SshSetupPhase.INPUT || current.settings.helperHost != savedHost) return
        mutable.update { it.copy(sshSetup = SshSetupUiState(host = savedHost, updatingSaved = true)) }
    }

    @Synchronized fun probeHelperSsh(host: String, port: String, user: String) {
        val wizard = mutable.value.sshSetup
        if (mutable.value.settingsUnavailable || mutable.value.isSaving || mutable.value.checkingHelper ||
            mutable.value.status !in setOf(ProxyStatus.STOPPED, ProxyStatus.ERROR) || wizard.retryVerification ||
            (wizard.updatingSaved && (host != wizard.host || host != saved?.helperHost))) return
        val endpoint = try {
            val ip = HelperRegistryClient.numericIp(host)
            val number = port.toInt(); require(number in 1..65535 && user.matches(Regex("[A-Za-z_][A-Za-z0-9_.-]{0,31}")))
            SshEndpoint(ip, number, user)
        } catch (_: Exception) {
            mutable.update { it.copy(sshSetup = wizard.copy(phase = SshSetupPhase.ERROR, progressMessage = text(R.string.ssh_invalid_input))) }
            return
        }
        sshEndpoint = null; sshKey = null; sshKeyConfirmed = false; installedHelper = null
        val run = sshGeneration.incrementAndGet(); val cancel = AtomicBoolean(false); sshCancel = cancel
        mutable.update { it.copy(isSaving = true, sshSetup = SshSetupUiState(SshSetupPhase.PROBING, endpoint.ip,
            endpoint.port, endpoint.username, progressMessage = text(R.string.ssh_connecting), updatingSaved = wizard.updatingSaved)) }
        enqueueSshTask(run) {
            try {
                val observed = SshHelperInstaller.preflight(endpoint, cancelled = { cancel.get() })
                if (cancel.get()) throw SshException(SshFailureCode.CANCELLED)
                if (run != sshGeneration.get()) return@enqueueSshTask
                sshEndpoint = endpoint; sshKey = observed
                mutable.update { it.copy(sshSetup = it.sshSetup.copy(phase = SshSetupPhase.CONFIRM_HOST_KEY,
                    keyType = observed.keyType, fingerprint = observed.sha256Fingerprint, progressMessage = text(R.string.ssh_key_ready))) }
            } catch (e: SshException) { finishSshFailure(run, e.code) }
            catch (_: Exception) { finishSshFailure(run, if (cancel.get()) SshFailureCode.CANCELLED else SshFailureCode.CONNECTION_FAILED) }
        }
    }

    @Synchronized fun confirmHelperSshKey() {
        if (mutable.value.isSaving || mutable.value.sshSetup.phase != SshSetupPhase.CONFIRM_HOST_KEY || sshEndpoint == null || sshKey == null) return
        sshKeyConfirmed = true
        mutable.update { it.copy(sshSetup = it.sshSetup.copy(phase = SshSetupPhase.READY, progressMessage = null)) }
    }

    @Synchronized fun deployHelperSsh(password: CharArray, allowRegisteredDevices: Boolean, allowExistingUpgrade: Boolean) {
        val endpoint = sshEndpoint; val accepted = sshKey
        if (mutable.value.isSaving || mutable.value.sshSetup.phase != SshSetupPhase.READY || !sshKeyConfirmed ||
            endpoint == null || accepted == null || !allowRegisteredDevices ||
            (mutable.value.sshSetup.updatingSaved && (!allowExistingUpgrade || endpoint.ip != saved?.helperHost)) ||
            mutable.value.status !in setOf(ProxyStatus.STOPPED, ProxyStatus.ERROR)) {
            password.fill('\u0000'); return
        }
        val input = password.copyOf(); password.fill('\u0000')
        val run = sshGeneration.incrementAndGet(); val cancel = AtomicBoolean(false); sshCancel = cancel
        mutable.update { it.copy(isSaving = true, sshSetup = it.sshSetup.copy(phase = SshSetupPhase.DEPLOYING,
            progressMessage = text(R.string.ssh_connecting), percent = null)) }
        enqueueSshTask(run, abandoned = { input.fill('\u0000') }) {
            try {
                settings() // Do not change a server if the saved local profile cannot be opened.
                val payload = HelperPayloadAssets.load(context.assets)
                val options = SshInstallOptions(HelperRegistryConfig.BASE_URL, HelperRegistryConfig.SIGNING_PUBLIC_KEY_SPKI,
                    endpoint.ip, allowRegisteredDevices = true, allowExistingPrivateUpgrade = allowExistingUpgrade)
                val installed = SshHelperInstaller.deploy(endpoint, input, accepted, payload, options, cancelled = { cancel.get() }, progress = { event ->
                    if (run == sshGeneration.get()) {
                        val message = when (event.stage) {
                            SshInstallStage.UPLOADING -> R.string.ssh_uploading
                            SshInstallStage.INSTALLING -> R.string.ssh_installing
                            SshInstallStage.VERIFYING_RESULT, SshInstallStage.COMPLETE -> R.string.ssh_verifying
                            else -> R.string.ssh_connecting
                        }
                        val percent = if (event.stage == SshInstallStage.UPLOADING && event.totalBytes > 0)
                            ((event.sentBytes.coerceIn(0, event.totalBytes) * 100) / event.totalBytes).toInt() else null
                        mutable.update { it.copy(sshSetup = it.sshSetup.copy(progressMessage = text(message), percent = percent)) }
                    }
                })
                input.fill('\u0000')
                if (run != sshGeneration.get()) return@enqueueSshTask
                val check = InstalledHelperCheck(installed)
                installedHelper = check
                verifyInstallation(check, run, cancel)
            } catch (e: SshException) { finishSshFailure(run, e.code) }
            catch (_: Exception) { finishSshFailure(run, if (cancel.get()) SshFailureCode.CANCELLED else SshFailureCode.INVALID_PAYLOAD) }
            finally {
                input.fill('\u0000')
            }
        }
    }

    @Synchronized fun retrySshVerification() {
        val check = installedHelper ?: return
        val current = mutable.value
        if (!canStart() || !current.sshSetup.retryVerification ||
            current.status !in setOf(ProxyStatus.STOPPED, ProxyStatus.ERROR)) return
        val run = sshGeneration.incrementAndGet()
        val cancel = AtomicBoolean(false)
        sshCancel = cancel
        mutable.update { it.copy(isSaving = true, sshSetup = it.sshSetup.copy(phase = SshSetupPhase.VERIFYING,
            progressMessage = text(R.string.ssh_verifying))) }
        enqueueSshTask(run) { verifyInstallation(check, run, cancel) }
    }

    private suspend fun verifyInstallation(check: InstalledHelperCheck, run: Long, cancel: AtomicBoolean) {
        val cancelled = { cancel.get() || run != sshGeneration.get() || installedHelper !== check }
        mutable.update { it.copy(sshSetup = it.sshSetup.copy(phase = SshSetupPhase.VERIFYING,
            progressMessage = text(R.string.ssh_installed_checking), percent = null)) }
        try {
            val verified = check.verify({ host -> registryClient().lease(host, forceRefresh = true, cancelled = cancelled) }, cancelled)
            saveMutex.withLock {
                val previous = settings()
                if (cancelled()) throw SshException(SshFailureCode.CANCELLED)
                val next = previous.withRegisteredHelper(verified)
                try {
                    store.save(next)
                    if (cancelled()) throw SshException(SshFailureCode.CANCELLED)
                } catch (failure: Exception) {
                    store.save(previous)
                    throw failure
                }
                saved = next
                installedHelper = null
                mutable.update { it.copy(settings = next.ui(), hasSavedSettings = true, validationErrors = emptyMap(),
                    rejectedDraft = null, registrySetupRequired = false, pairingStatus = PairingStatus.SUCCESS,
                    pairingMessage = text(R.string.ssh_success), pairingValidationErrors = emptyMap(),
                    sshSetup = it.sshSetup.copy(phase = SshSetupPhase.SUCCESS, retryVerification = false,
                        progressMessage = text(R.string.ssh_success))) }
                append(LogLevel.INFO, text(R.string.ssh_success))
            }
        } catch (failure: Exception) {
            if (run != sshGeneration.get()) return
            val message = when {
                failure is StoreException -> R.string.service_store_error
                cancel.get() -> R.string.ssh_check_cancelled
                failure is RegistryException || failure is SshException -> R.string.ssh_registry_unverified
                else -> R.string.ssh_unreachable
            }
            mutable.update { it.copy(sshSetup = it.sshSetup.copy(
                phase = if (cancel.get()) SshSetupPhase.CANCELLED else SshSetupPhase.ERROR,
                retryVerification = true, progressMessage = text(message), percent = null)) }
            append(LogLevel.WARNING, text(message))
        }
    }

    private fun finishSshFailure(run: Long, code: SshFailureCode) {
        if (run != sshGeneration.get()) return
        val id = when (code) {
            SshFailureCode.CANCELLED -> R.string.ssh_cancelled
            SshFailureCode.HOST_KEY_CHANGED -> R.string.ssh_key_changed
            SshFailureCode.INVALID_REQUEST -> R.string.ssh_invalid_input
            SshFailureCode.ROOT_REQUIRED -> R.string.ssh_root_required
            else -> R.string.ssh_failed
        }
        mutable.update { it.copy(sshSetup = it.sshSetup.copy(phase = if (code == SshFailureCode.CANCELLED) SshSetupPhase.CANCELLED else SshSetupPhase.ERROR,
            progressMessage = text(id), percent = null)) }
        append(LogLevel.WARNING, text(id))
    }

    fun cancelHelperSsh(expectedRun: Long? = null) { if (expectedRun == null || expectedRun == sshGeneration.get()) sshCancel?.set(true) }
    @Synchronized fun resetHelperSsh() {
        if (mutable.value.isSaving) return
        sshGeneration.incrementAndGet(); sshEndpoint = null; sshKey = null; sshKeyConfirmed = false; installedHelper = null
        mutable.update { it.copy(sshSetup = SshSetupUiState()) }
    }

    @Synchronized fun pairHelper(host: String, code: String) {
        val current = mutable.value
        if (current.isSaving || current.pairingStatus == PairingStatus.CONNECTING || current.status !in setOf(ProxyStatus.STOPPED, ProxyStatus.ERROR)) return
        val errors = mutableMapOf<String, String>()
        try { HelperPairingClient.endpoint(host) } catch (_: PairingException) { errors[PairingFields.HOST] = text(R.string.service_pair_address) }
        if (!Regex("TG1\\.[A-Za-z0-9_-]{11}\\.[A-Za-z0-9_-]{22}").matches(code.trim())) errors[PairingFields.CODE] = text(R.string.service_pair_code)
        if (errors.isNotEmpty()) {
            mutable.update { it.copy(pairingStatus = PairingStatus.ERROR, pairingMessage = null, pairingValidationErrors = errors) }
            return
        }
        val cancel = AtomicBoolean(false); enrollmentCancel = cancel
        mutable.update { it.copy(isSaving = true, pairingStatus = PairingStatus.CONNECTING, pairingMessage = null, pairingValidationErrors = emptyMap(), registrySetupRequired = false) }
        enqueueEnrollment(cancel) {
            try {
                saveMutex.withLock {
                    if (cancel.get()) throw PairingException(PairingFailureCode.CANCELLED)
                    val previous = settings()
                    val paired = HelperPairingClient.pair(host, code, cancelled = { cancel.get() })
                    if (cancel.get()) throw PairingException(PairingFailureCode.CANCELLED)
                    val next = AppSettings(port = previous.port, secretHex = previous.secretHex, helperEnabled = true, helperHost = paired.host, helperPort = paired.port,
                        helperFingerprint = paired.fingerprintHex, helperToken = paired.token)
                    store.save(next)
                    saved = next
                    installedHelper = null
                    mutable.update { it.copy(settings = next.ui(), hasSavedSettings = true, validationErrors = emptyMap(),
                        rejectedDraft = null, sshSetup = SshSetupUiState(),
                        pairingStatus = PairingStatus.SUCCESS, pairingMessage = text(R.string.service_pair_success), pairingValidationErrors = emptyMap()) }
                    append(LogLevel.INFO, text(R.string.service_pair_success))
                }
            } catch (e: PairingException) {
                val message = text(when (e.code) {
                    PairingFailureCode.INVALID_ADDRESS -> R.string.service_pair_address
                    PairingFailureCode.INVALID_CODE -> R.string.service_pair_code
                    PairingFailureCode.TIMEOUT -> R.string.service_pair_timeout
                    PairingFailureCode.CANCELLED -> R.string.service_pair_cancelled
                    else -> R.string.service_pair_failed
                })
                mutable.update { it.copy(pairingStatus = PairingStatus.ERROR, pairingMessage = message) }
                append(LogLevel.WARNING, message)
            } catch (_: Exception) {
                mutable.update { it.copy(pairingStatus = PairingStatus.ERROR,
                    pairingMessage = text(if (cancel.get()) R.string.service_pair_cancelled else R.string.service_store_error)) }
            }
        }
    }
    fun canStart(): Boolean = mutable.value.let { !it.settingsUnavailable && !it.isSaving && !it.checkingHelper && it.pairingStatus != PairingStatus.CONNECTING &&
        it.sshSetup.phase !in setOf(SshSetupPhase.PROBING, SshSetupPhase.DEPLOYING, SshSetupPhase.VERIFYING) }
    /** Reconnect the current listener without applying a different saved profile. */
    internal fun runningSettings(): AppSettings? = applied?.takeIf { mutable.value.status == ProxyStatus.RUNNING }
    internal fun runningSession(): String? = synchronized(trafficSampler) {
        if (runningSettings() != null) appliedSession else null
    }
    /** A delayed notification must never pick up a replacement listener, even on the same port. */
    internal fun reconnectSettings(session: String?, listenerRunning: Boolean): AppSettings? = synchronized(trafficSampler) {
        if (listenerRunning && session != null && session == appliedSession && canStart()) runningSettings() else null
    }
    internal fun canRestart(session: String?): Boolean = session != null && session == runningSession()
    fun telegramUri(web: Boolean = false): Uri? {
        val s = applied ?: return null
        if (mutable.value.status != ProxyStatus.RUNNING) return null
        val builder = if (web) Uri.Builder().scheme("https").authority("t.me").path("/proxy")
            else Uri.Builder().scheme("tg").authority("proxy")
        return builder.appendQueryParameter("server", "127.0.0.1")
            .appendQueryParameter("port", s.port.toString()).appendQueryParameter("secret", "dd" + s.secretHex).build()
    }
    fun clearJournal() { mutable.update { it.copy(journal = emptyList()) } }
    fun journalReport(): String = "TG Proxy Android ${BuildConfig.VERSION_NAME}\n" + mutable.value.journal.joinToString("\n") { "${it.timestamp} ${it.level} ${it.message}" }
}
