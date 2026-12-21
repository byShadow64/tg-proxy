package io.github.byshadow64.tgproxy

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** One read shared by the UI and services. A failed read requires an explicit retry. */
internal class ProfileLoader(
    private val scope: CoroutineScope,
    private val read: () -> AppSettings?,
    private val create: () -> AppSettings,
    private val onLoaded: (AppSettings) -> Unit,
    private val onFailure: () -> Unit,
) {
    @Volatile private var ready = CompletableDeferred<Unit>()
    private var started = false

    @Synchronized fun start(retry: Boolean = false) {
        if (retry) {
            if (!ready.isCancelled) return
            ready = CompletableDeferred()
        } else if (started) return
        started = true
        val attempt = ready
        scope.launch {
            try {
                // Missing data on a retry could be a temporarily inaccessible profile.
                // Only an ordinary first launch may generate new settings.
                val profile = read() ?: if (retry) throw StoreException() else create()
                onLoaded(profile)
                attempt.complete(Unit)
            } catch (_: Exception) {
                synchronized(this@ProfileLoader) {
                    attempt.completeExceptionally(StoreException())
                    onFailure()
                }
            }
        }
    }

    suspend fun await() = ready.await()
}
