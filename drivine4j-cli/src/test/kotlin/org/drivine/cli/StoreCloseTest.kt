package org.drivine.cli

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A store closes without waiting for the Neo4j driver's threads to be quiet, which took 200 ms of each run on Neo4j and
 * Memgraph (#946). No store is needed: the driver connects at the first statement, not as it's made.
 */
class StoreCloseTest {

    @Test
    fun `a Bolt store's close begins the driver's close and doesn't wait for it to end`() {
        val store = Store.open(Plan(Address.parse("bolt://127.0.0.1:1", null, false), Source.Text("RETURN 1"), Format.JSON, "u", "p"))
        store.close()
        val closing = assertNotNull(store.closing).toCompletableFuture()
        // The driver's own close waits 200 ms for its Netty threads to be quiet: still going as close returns.
        assertFalse(closing.isDone, "close waited for the driver's close to end")
        // And it ends, with nothing left open.
        closing.get(15, TimeUnit.SECONDS)
        assertTrue(store.closed)
    }

    @Test
    fun `a SQL store closes as before`(@TempDir tmp: File) {
        val store = Store.open(Plan(Address.parse("sqlite:${File(tmp, "g.db").path}", null, false), Source.Text("RETURN 1"), Format.JSON, null, null))
        store.close()
        assertNull(store.closing)
        assertTrue(store.closed)
    }
}
