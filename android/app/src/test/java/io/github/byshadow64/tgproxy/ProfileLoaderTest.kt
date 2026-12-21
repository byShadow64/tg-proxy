package io.github.byshadow64.tgproxy

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ProfileLoaderTest {
    @Test fun transientFailureThenOneSharedRetryKeepsTheEntireProfile() = runBlocking {
        val profile = AppSettings(2345, "12".repeat(16), true, "192.0.2.10", 8444,
            "ab".repeat(32), helperRegistryManaged = true)
        var reads = 0
        var failures = 0
        var loaded: AppSettings? = null
        val loader = ProfileLoader(this,
            read = { if (++reads == 1) throw StoreException() else profile },
            create = { error("must not create another profile") },
            onLoaded = { loaded = it },
            onFailure = { failures++ })
        loader.start()
        try { loader.await(); fail() } catch (_: StoreException) {}
        assertNull(loaded)
        assertEquals(1, failures)
        repeat(10) { loader.start() }
        assertEquals(1, reads)
        repeat(10) { loader.start(retry = true) }
        loader.await()
        assertEquals(2, reads)
        assertSame(profile, loaded)
        loader.start(retry = true)
        loader.await()
        assertEquals(2, reads)
    }

    @Test fun missingRecordAfterFailureNeverReplacesItAndNeverLoops() = runBlocking {
        var reads = 0
        var writes = 0
        var failures = 0
        val loader = ProfileLoader(this,
            read = { if (++reads == 1) throw StoreException() else null },
            create = { writes++; AppSettings.fresh() }, onLoaded = { fail() }, onFailure = { failures++ })
        repeat(3) { attempt ->
            loader.start(retry = attempt != 0)
            try { loader.await(); fail() } catch (_: StoreException) {}
        }
        assertEquals(3, reads)
        assertEquals(3, failures)
        assertEquals(0, writes)
    }

    @Test fun firstRunCreatesOneProfile() = runBlocking {
        var created = 0
        val loader = ProfileLoader(this, { null }, { created++; AppSettings.fresh() }, {}, { fail() })
        repeat(10) { loader.start() }
        loader.await()
        assertEquals(1, created)
    }
}
