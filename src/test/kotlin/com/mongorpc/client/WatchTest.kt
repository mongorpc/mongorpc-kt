package com.mongorpc.client

import com.google.protobuf.ByteString
import com.mongorpc.v1.ChangeEventType
import com.mongorpc.v1.WatchResponse
import com.mongorpc.v1.changeEvent
import com.mongorpc.v1.watchResponse
import io.grpc.Status
import io.grpc.StatusException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

private fun token(t: Int) = ByteString.copyFrom(byteArrayOf(t.toByte()))
private fun heartbeat(t: Int) = watchResponse { resumeToken = token(t) }
private fun event(t: Int, type: ChangeEventType = ChangeEventType.INSERT) = watchResponse {
    resumeToken = token(t)
    event = changeEvent { operationType = type }
}

/** Scripted server: each entry is one stream's responses and the error that ends it (null: stays open). */
private class Script(vararg streams: Pair<List<WatchResponse>, Throwable?>) {
    private val queue = ArrayDeque(streams.toList())
    val starts = mutableListOf<Int?>()
    val open: OpenWatch = { resumeAfter, _ ->
        starts += resumeAfter?.byteAt(0)?.toInt()
        val next = queue.removeFirstOrNull()
        flow {
            if (next == null) awaitCancellation()
            next.first.forEach { emit(it) }
            next.second?.let { throw it } ?: awaitCancellation()
        }
    }
}

private val fast = WatchOptions(initialDelay = 1.milliseconds, maxDelay = 2.milliseconds)
private fun unavailable() = StatusException(Status.UNAVAILABLE)
private fun outOfRange() = StatusException(Status.OUT_OF_RANGE)
private fun names(events: List<ChangeEvent>) = events.map {
    if (it.operationType == "resync") "resync" else "${it.operationType}:${it.resumeToken?.get(0)}"
}

class WatchTest {
    @Test
    fun resumesFromTheLastTokenIncludingHeartbeats() = runTest {
        val tokens = mutableListOf<Int>()
        val script = Script(
            listOf(heartbeat(1), event(2), heartbeat(3)) to unavailable(),
            listOf(event(4)) to null,
        )
        val events = resumableWatch(script.open, fast.copy(onResumeToken = { tokens += it[0].toInt() })).take(2).toList()
        assertEquals(listOf("insert:2", "insert:4"), names(events))
        assertEquals(listOf<Int?>(null, 3), script.starts)
        // Token 4 is not reported: the collector stopped while handling its event.
        assertEquals(listOf(1, 2, 3), tokens)
    }

    @Test
    fun tokensAreReportedOnlyAfterTheEventWasHandled() = runTest {
        val log = mutableListOf<String>()
        val script = Script(listOf(event(1), event(2)) to null)
        resumableWatch(script.open, fast.copy(onResumeToken = { log += "token ${it[0]}" })).take(2).collect {
            log += "handled ${it.resumeToken?.get(0)}"
        }
        assertEquals(listOf("handled 1", "token 1", "handled 2"), log)
    }

    @Test
    fun resyncComesAfterTheFreshStreamAnswers() = runTest {
        val script = Script(
            listOf(event(1)) to outOfRange(),
            listOf(heartbeat(5), event(6)) to null,
        )
        val events = resumableWatch(script.open, fast).take(3).toList()
        assertEquals(listOf("insert:1", "resync", "insert:6"), names(events))
        assertEquals(listOf<Int?>(null, null), script.starts)
    }

    @Test
    fun outOfRangeIsThrownWithoutReconnect() = runTest {
        val script = Script(emptyList<WatchResponse>() to outOfRange())
        val e = assertFailsWith<StatusException> { resumableWatch(script.open, fast.copy(reconnect = false)).toList() }
        assertEquals(Status.Code.OUT_OF_RANGE, e.status.code)
    }

    @Test
    fun fatalErrorsAreThrown() = runTest {
        val script = Script(emptyList<WatchResponse>() to StatusException(Status.PERMISSION_DENIED))
        val e = assertFailsWith<StatusException> { resumableWatch(script.open, fast).toList() }
        assertEquals(Status.Code.PERMISSION_DENIED, e.status.code)
    }

    @Test
    fun givesUpAfterMaxAttempts() = runTest {
        val script = Script(*Array(5) { emptyList<WatchResponse>() to unavailable() })
        assertFailsWith<StatusException> { resumableWatch(script.open, fast.copy(maxAttempts = 2)).toList() }
        assertEquals(3, script.starts.size)
    }

    @Test
    fun repeatedOutOfRangeOnFreshStreamsHitsTheLimit() = runTest {
        val script = Script(*Array(10) { emptyList<WatchResponse>() to outOfRange() })
        val opts = fast.copy(resumeAfter = byteArrayOf(7), maxAttempts = 2)
        assertFailsWith<StatusException> { resumableWatch(script.open, opts).toList() }
        // The saved token, then one fresh try plus two retries.
        assertEquals(4, script.starts.size)
    }

    @Test
    fun invalidateEndsTheFlow() = runTest {
        val script = Script(listOf(event(1), event(2, ChangeEventType.INVALIDATE), event(3)) to null)
        val events = resumableWatch(script.open, fast).toList()
        assertEquals(listOf("insert:1", "invalidate:2"), names(events))
    }

    @Test
    fun tokenlessReconnectAsksForAResync() = runTest {
        val script = Script(
            emptyList<WatchResponse>() to unavailable(),
            listOf(heartbeat(1), event(2)) to null,
        )
        assertEquals(listOf("resync", "insert:2"), names(resumableWatch(script.open, fast).take(2).toList()))
    }

    @Test
    fun resyncOnOpenWaitsForTheFirstResponse() = runTest {
        val script = Script(listOf(heartbeat(1), event(2)) to null)
        assertEquals(listOf("resync", "insert:2"), names(resumableWatch(script.open, fast, resyncOnOpen = true).take(2).toList()))
    }

    @Test
    fun serverCancelledIsAnError() = runTest {
        val script = Script(emptyList<WatchResponse>() to StatusException(Status.CANCELLED))
        assertFailsWith<StatusException> { resumableWatch(script.open, fast.copy(reconnect = false)).toList() }
    }

    @Test
    fun collectorErrorsAreNotTreatedAsStreamFailures() = runTest {
        val script = Script(listOf(event(1)) to null, listOf(event(2)) to null)
        val e = assertFailsWith<StatusException> {
            resumableWatch(script.open, fast).collect { throw StatusException(Status.UNAVAILABLE) }
        }
        assertEquals(Status.Code.UNAVAILABLE, e.status.code)
        assertEquals(1, script.starts.size)
    }

    @Test
    fun badDelaysAreClamped() {
        assertEquals(0.milliseconds, backoffDelay(1, (-1).milliseconds, 30.milliseconds))
        assert(backoffDelay(100, 1.milliseconds, kotlin.time.Duration.INFINITE).inWholeHours <= 1)
    }
}

