package io.github.byshadow64.tgproxy.core

/** Configuration is a snapshot. Credentials are deliberately absent from toString(). */
class HelperSettings(
    val host: String,
    val port: Int = 8444,
    val fingerprintHex: String,
    val token: String,
) {
    override fun toString() = "HelperSettings(<private>)"
}

/** Fresh lease for a new Helper connection only. Implementations must observe cancellation promptly. */
fun interface HelperConnectionProvider {
    fun settings(cancelled: () -> Boolean): HelperSettings

    /** A managed provider may return a different signed lease before any relay bytes have been sent. */
    fun refreshRejected(used: HelperSettings, expired: Boolean, cancelled: () -> Boolean): HelperSettings? = null
}

/** Local proxy owned by the foreground service. Start and stop may perform blocking I/O. */
interface ProxyEngineController : AutoCloseable {
    fun start()
    fun stop()
    fun networkChanged()
    fun refreshRoutes()
    fun snapshot(): EngineStats
    override fun close() = stop()
}

/** A transient route hint only. No SSID, carrier, address or other network identifier. */
enum class NetworkClass { UNKNOWN, WIFI, CELLULAR, ETHERNET }

class EngineConfig(
    val port: Int = 1443,
    val secretHex: String,
    val helper: HelperSettings? = null,
    val maxConnections: Int = 32,
    val automaticHelper: Boolean = false,
    val backupHelper: HelperSettings? = null,
    val backupHelperProvider: HelperConnectionProvider? = null,
    val networkClass: () -> NetworkClass = { NetworkClass.UNKNOWN },
) {
    override fun toString() = "EngineConfig(port=$port, maxConnections=$maxConnections)"
}

enum class EngineState { STOPPED, RUNNING }
enum class RouteKind { DIRECT_WSS, RELAY_WSS, HELPER_TLS }
/** Fixed public diagnostic labels; these never contain hostnames, account data or credentials. */
enum class RouteStrategy { OFFICIAL_DNS, FIXED_IP, FRONTED_IP, RELAY_WSS }
/** Parser categories only; no decrypted bytes, secret values or guessed client identity. */
enum class HandshakeFailure { INVALID_LENGTH, SECRET_OR_PROTOCOL, ZERO_DC, RESERVED_DC }
enum class EngineStage { CLIENT_HANDSHAKE, DNS, CONNECT, TLS, WEBSOCKET_HANDSHAKE, HELPER_SETUP, HELPER_LEASE, HELPER_AUTH, FIRST_REPLY, FRAME_PROGRESS, WRITE }
enum class EventCode {
    STARTED, STOPPED, CONNECTION_OPENED, CLIENT_READY, ROUTE_CONNECTED, CONNECTION_CLOSED,
    /** One candidate failed; other routes may still connect. This is not a session failure. */
    ROUTE_ATTEMPT_FAILED,
    CONNECTION_LIMIT, INVALID_HANDSHAKE, UNSUPPORTED_DC, UPSTREAM_UNAVAILABLE,
    HELPER_PIN_MISMATCH, HELPER_REJECTED, HELPER_BUSY, HELPER_BUSY_RETRY, HELPER_LEASE_EXPIRED,
    HELPER_ROUTE_REJECTED, HELPER_INVALID_SETTINGS, HELPER_DISCONNECTED, PROTOCOL_ERROR, TIMEOUT,
}

/** Safe structured events: never include credentials, payloads, hostnames or exceptions. */
data class EngineEvent(
    val code: EventCode,
    val activeConnections: Int = 0,
    val dc: Int? = null,
    val media: Boolean = false,
    val route: RouteKind? = null,
    val stage: EngineStage? = null,
    val routeStrategy: RouteStrategy? = null,
    val relayCatalogIndex: Int? = null,
    val handshakeFailure: HandshakeFailure? = null,
)

data class EngineStats(
    val state: EngineState = EngineState.STOPPED,
    val port: Int = 0,
    val activeConnections: Int = 0,
    val totalConnections: Long = 0,
    val bytesUp: Long = 0,
    val bytesDown: Long = 0,
    val directConnections: Long = 0,
    val helperConnections: Long = 0,
    val relayConnections: Long = 0,
    /** Kotlin can distinguish payload replies by route. Native counters are aggregate only. */
    val replies: RouteReplies? = null,
    /** Lifetime native payload, separate from wire bytes which include Quick ACK. */
    val nativeReplyBytes: Long? = null,
)

data class RouteReplies(val bytes: Long, val chat: RouteKind?, val media: RouteKind?)

/** Public failures have fixed messages so UI can display a code without leaking input. */
enum class EngineFailureCode { INVALID_CONFIGURATION, PORT_UNAVAILABLE, ALREADY_RUNNING, RUST_UNSUPPORTED_HELPER, RUST_UNAVAILABLE }
class EngineException(val code: EngineFailureCode) : Exception(code.name)
