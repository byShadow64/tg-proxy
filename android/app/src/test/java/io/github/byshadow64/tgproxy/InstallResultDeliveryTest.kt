package io.github.byshadow64.tgproxy

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class InstallResultDeliveryTest {
    @Test fun slowRestoreReleasesReceiverAndStillDeliversResultOnce() = runBlocking {
        val restored = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val job = deliverInstallResult(
            done = { events += "finish"; finished.complete(Unit) },
            receiverBudgetMs = 10,
        ) {
            restored.await()
            events += "result"
        }
        try {
            withTimeout(5_000) { finished.await() }
            assertEquals(listOf("finish"), events)
        } finally {
            restored.complete(Unit)
        }
        job.join()
        assertEquals(listOf("finish", "result"), events)
    }

    @Test fun warmStartFinishesAsSoonAsDeliveryCompletes() = runBlocking {
        val events = mutableListOf<String>()
        withTimeout(5_000) {
            deliverInstallResult(done = { events += "finish" }) { events += "result" }.join()
        }
        assertEquals(listOf("result", "finish"), events)
    }
}
