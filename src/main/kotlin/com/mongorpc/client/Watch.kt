package com.mongorpc.client

import com.google.protobuf.ByteString
import com.mongorpc.v1.ChangeEventType
import com.mongorpc.v1.WatchResponse
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import java.time.Instant
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** Options for [Collection.watch]. */
data class WatchOptions(
    /** Resume after this token (from [ChangeEvent.resumeToken] or [onResumeToken]). */
    val resumeAfter: ByteArray? = null,
    /** Like [resumeAfter], but also works after an `invalidate` event. */
    val startAfter: ByteArray? = null,
    /** Reconnect after network failures. When false, every error ends the flow. */
    val reconnect: Boolean = true,
    /** First delay before reconnecting. Doubles up to [maxDelay], with jitter. */
    val initialDelay: Duration = 500.milliseconds,
    /** Longest delay between reconnect attempts. */
    val maxDelay: Duration = 30.seconds,
    /** Give up after this many failed attempts in a row. Null: never give up. */
    val maxAttempts: Int? = null,
    /**
     * Called with each new resume token once the change before it has been
     * handled (the collector returned), and with heartbeat tokens. Persist it
     * to continue after a restart.
     */
    val onResumeToken: ((ByteArray) -> Unit)? = null,
)

/**
 * A change from [Collection.watch]. [operationType] is `insert`, `update`,
 * `replace`, `delete`, `drop`, `rename`, `dropDatabase` or `invalidate`, or
 * `resync` when the server could not resume and you should re-read the data
 * you show.
 */
data class ChangeEvent(
    val operationType: String,
    val documentId: String? = null,
    val fullDocument: Map<String, Any?>? = null,
    val database: String = "",
    val collection: String = "",
    val clusterTime: Instant? = null,
    val resumeToken: ByteArray? = null,
) {
    companion object {
        /** The event that asks you to re-read. */
        val RESYNC = ChangeEvent(operationType = "resync")
    }
}

/** Opens one server stream from a start point. */
internal typealias OpenWatch = (resumeAfter: ByteString?, startAfter: ByteString?) -> Flow<WatchResponse>

/** Errors a reconnect cannot fix. */
private val fatalCodes = setOf(
    Status.Code.UNAUTHENTICATED, Status.Code.PERMISSION_DENIED, Status.Code.INVALID_ARGUMENT,
    Status.Code.UNIMPLEMENTED, Status.Code.NOT_FOUND, Status.Code.FAILED_PRECONDITION,
)

private fun codeOf(e: Throwable): Status.Code? = when (e) {
    is StatusException -> e.status.code
    is StatusRuntimeException -> e.status.code
    else -> null
}

/** Wraps an exception thrown by the collector, so it is not taken for a stream failure. */
private class DownstreamException(cause: Throwable) : RuntimeException(cause)

private object StreamInvalidated : RuntimeException() {
    private fun readResolve(): Any = StreamInvalidated
    override fun fillInStackTrace(): Throwable = this
}

/** Jittered exponential backoff; bad option values are clamped. */
internal fun backoffDelay(attempt: Int, initial: Duration, max: Duration): Duration {
    val cap = 1.0 * 3600_000
    val initialMs = initial.inWholeMilliseconds.toDouble().coerceIn(0.0, cap)
    val maxMs = max.inWholeMilliseconds.toDouble().coerceIn(0.0, cap)
    val base = min(maxMs, initialMs * 2.0.pow(min(attempt - 1, 16).coerceAtLeast(0)))
    return (base / 2 + Random.nextDouble() * (base / 2)).milliseconds
}

/**
 * The resume loop behind `watch()`: keeps the latest token from every
 * response, reconnects with jittered backoff after transient failures, and
 * emits `resync` once a fresh stream answers after `OUT_OF_RANGE` (or after a
 * reconnect that had no resume point).
 *
 * Flows are consumer-paced: `emit` returns once the collector has handled
 * the event, so a token is reported only after its event was handled.
 */
internal fun resumableWatch(open: OpenWatch, options: WatchOptions, resyncOnOpen: Boolean = false): Flow<ChangeEvent> = flow {
    suspend fun deliver(event: ChangeEvent) {
        try {
            emit(event)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw DownstreamException(e)
        }
    }

    var resumeAfter = options.resumeAfter?.let(ByteString::copyFrom)
    var startAfter = options.startAfter?.let(ByteString::copyFrom)
    var attempts = 0
    var pendingResync = resyncOnOpen

    while (true) {
        var failure: Throwable? = null
        try {
            open(resumeAfter, startAfter).collect { resp ->
                attempts = 0
                val token = resp.resumeToken.takeUnless { it.isEmpty }
                if (token != null) {
                    resumeAfter = token
                    startAfter = null
                }
                if (pendingResync) {
                    // The fresh stream is open: a re-read now cannot miss a change.
                    pendingResync = false
                    deliver(ChangeEvent.RESYNC)
                }
                if (resp.hasEvent()) {
                    deliver(resp.toChangeEvent(token))
                }
                token?.let { options.onResumeToken?.invoke(it.toByteArray()) }
                if (resp.hasEvent() && resp.event.operationType == ChangeEventType.INVALIDATE) {
                    // The stream is over for good; a new watch must use startAfter.
                    throw StreamInvalidated
                }
            }
            // The server closed the stream cleanly; reconnect from the token.
        } catch (e: StreamInvalidated) {
            return@flow
        } catch (e: DownstreamException) {
            throw e.cause!!
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (codeOf(e) == null) throw e
            failure = e
        }

        if (failure != null && codeOf(failure) == Status.Code.OUT_OF_RANGE) {
            if (!options.reconnect) throw failure
            // The resume point left the oplog: start fresh, and say so once
            // the new stream answers.
            pendingResync = true
            if (resumeAfter != null || startAfter != null) {
                resumeAfter = null
                startAfter = null
                attempts = 0
                continue
            }
            // A fresh stream failed too: back off like any other failure.
        }
        if (failure != null && codeOf(failure) in fatalCodes) throw failure
        if (!options.reconnect) {
            if (failure != null) throw failure
            return@flow
        }
        attempts++
        if (resumeAfter == null && startAfter == null) {
            // No resume point: the next stream starts now, so re-read.
            pendingResync = true
        }
        val max = options.maxAttempts
        if (max != null && attempts > max) {
            throw failure ?: StatusException(Status.UNAVAILABLE.withDescription("change stream closed"))
        }
        delay(backoffDelay(attempts, options.initialDelay, options.maxDelay))
    }
}

internal fun operationTypeName(type: ChangeEventType): String = when (type) {
    ChangeEventType.INSERT -> "insert"
    ChangeEventType.UPDATE -> "update"
    ChangeEventType.REPLACE -> "replace"
    ChangeEventType.DELETE -> "delete"
    ChangeEventType.DROP -> "drop"
    ChangeEventType.RENAME -> "rename"
    ChangeEventType.DROP_DATABASE -> "dropDatabase"
    ChangeEventType.INVALIDATE -> "invalidate"
    else -> "unknown"
}

internal fun WatchResponse.toChangeEvent(token: ByteString?): ChangeEvent {
    val e = event
    return ChangeEvent(
        operationType = operationTypeName(e.operationType),
        documentId = if (e.hasDocumentKey() && e.documentKey.hex.isNotEmpty()) e.documentKey.hex.lowercase() else null,
        fullDocument = if (e.hasFullDocument()) fromDocument(e.fullDocument) else null,
        database = e.database,
        collection = e.collection,
        clusterTime = if (e.hasClusterTime()) e.clusterTime.toInstant() else null,
        resumeToken = token?.toByteArray(),
    )
}
