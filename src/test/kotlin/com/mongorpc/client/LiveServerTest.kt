package com.mongorpc.client

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Runs against a real server when MONGORPC_TEST_TARGET (host:port) is set,
 * with MONGORPC_TEST_TOKEN as the JWT. Skipped otherwise.
 */
class LiveServerTest {
    private val target: String? = System.getenv("MONGORPC_TEST_TARGET")
    private val token: String? = System.getenv("MONGORPC_TEST_TOKEN")

    private fun live(block: suspend (Collection) -> Unit) {
        val target = target ?: return
        MongoRPC(target, token = token).use { client ->
            runBlocking { withTimeout(30.seconds) { block(client.database("kt_live").collection("c" + UUID.randomUUID().toString().take(8))) } }
        }
    }

    @Test
    fun crudAndIdempotentUpdate() = live { col ->
        val id = col.insertOne(mapOf("title" to "a", "n" to 0, "tags" to listOf("x")))
        assertEquals("a", col.findById(id)?.get("title"))
        val key = UUID.randomUUID().toString()
        repeat(2) { col.updateById(id, mapOf("\$inc" to mapOf("n" to 1)), idempotencyKey = key) }
        assertEquals(1, (col.findById(id)?.get("n") as Number).toInt())
        assertEquals(1, col.find(mapOf("title" to "a")).size)
        assertEquals(1L, col.countDocuments())
        assertEquals(1L, col.deleteById(id))
        assertNull(col.findById(id))
    }

    @Test
    fun watchAndSnapshots() = live { col ->
        val id = col.insertOne(mapOf("title" to "first"))
        coroutineScopeTest(col, id)
    }

    private suspend fun coroutineScopeTest(col: Collection, id: String) = kotlinx.coroutines.coroutineScope {
        val changes = async { col.watch().take(1).toList() }
        val snapshots = async { col.onSnapshot(id).take(3).toList() }
        delay(1000)
        col.updateById(id, mapOf("\$set" to mapOf("title" to "second")))
        val event = changes.await().single()
        assertEquals("update", event.operationType)
        assertEquals(id, event.documentId)
        assertEquals("second", event.fullDocument?.get("title"))
        // Initial read, the re-read when the stream opens, then the change.
        assertEquals("second", snapshots.await().last()?.get("title"))
        val query = col.onQuerySnapshot(mapOf("title" to "second")).first()
        assertEquals(1, query.size)
    }
}
