package com.mongorpc.client

import com.mongorpc.v1.ChangeStreamOptions
import com.mongorpc.v1.FullDocument
import com.mongorpc.v1.ObjectId
import com.mongorpc.v1.countDocumentsRequest
import com.mongorpc.v1.createDocumentRequest
import com.mongorpc.v1.deleteDocumentRequest
import com.mongorpc.v1.deleteManyRequest
import com.mongorpc.v1.getDocumentRequest
import com.mongorpc.v1.insertManyRequest
import com.mongorpc.v1.listDocumentsRequest
import com.mongorpc.v1.updateDocumentRequest
import com.mongorpc.v1.updateManyRequest
import com.mongorpc.v1.watchRequest
import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.flow.Flow

/** Result of an update. */
data class UpdateResult(val matchedCount: Long, val modifiedCount: Long, val upsertedId: String?)

/**
 * A collection. Documents are `Map<String, Any?>`; `_id` is a 24-character
 * hex string.
 *
 * Every write takes an optional `idempotencyKey`: a v2.0 server applies a
 * write with a given key at most once (per user, for 24 hours by default) and
 * returns the first result to retries, so `$inc` is safe to retry. Use a new
 * random key per logical write, such as `UUID.randomUUID().toString()`, and
 * send the same key when you retry it.
 */
class Collection internal constructor(private val db: Database, val name: String) {
    private val stub get() = db.client.stub
    private val database get() = db.name

    /** The document with this id, or null. */
    suspend fun findById(id: String): Map<String, Any?>? {
        val resp = try {
            stub.getDocument(getDocumentRequest {
                database = this@Collection.database
                collection = name
                this.id = objectId(id)
            })
        } catch (e: StatusException) {
            if (e.status.code == Status.Code.NOT_FOUND) return null
            throw e
        }
        if (!resp.found && !resp.hasDocument()) return null
        return fromDocument(resp.document).takeIf { it.isNotEmpty() }
    }

    /**
     * Documents matching [filter], a MongoDB query such as
     * `mapOf("done" to false)`. Reads every page unless [limit] is set.
     */
    suspend fun find(filter: Map<String, Any?> = emptyMap(), limit: Int? = null): List<Map<String, Any?>> {
        val out = ArrayList<Map<String, Any?>>()
        var pageToken = ""
        do {
            val resp = stub.listDocuments(listDocumentsRequest {
                database = this@Collection.database
                collection = name
                this.filter = toFilter(filter)
                if (limit != null) pageSize = (limit - out.size).coerceAtLeast(1)
                this.pageToken = pageToken
            })
            resp.documentsList.mapTo(out, ::fromDocument)
            pageToken = resp.nextPageToken
        } while (pageToken.isNotEmpty() && (limit == null || out.size < limit))
        return if (limit != null && out.size > limit) out.subList(0, limit) else out
    }

    /** The first document matching [filter], or null. */
    suspend fun findOne(filter: Map<String, Any?>): Map<String, Any?>? = find(filter, limit = 1).firstOrNull()

    /** Number of documents matching [filter]. */
    suspend fun countDocuments(filter: Map<String, Any?> = emptyMap()): Long =
        stub.countDocuments(countDocumentsRequest {
            database = this@Collection.database
            collection = name
            this.filter = toFilter(filter)
        }).count

    /** Inserts a document and returns its `_id`. */
    suspend fun insertOne(document: Map<String, Any?>, idempotencyKey: String? = null): String {
        val resp = stub.createDocument(createDocumentRequest {
            database = this@Collection.database
            collection = name
            this.document = toDocument(document)
            idempotencyKey?.let { this.idempotencyKey = it }
        })
        return resp.document.id.hex.ifEmpty { (fromDocument(resp.document)["_id"] as? String).orEmpty() }
    }

    /** Inserts documents and returns their ids. */
    suspend fun insertMany(documents: List<Map<String, Any?>>, idempotencyKey: String? = null): List<String> =
        stub.insertMany(insertManyRequest {
            database = this@Collection.database
            collection = name
            this.documents.addAll(documents.map(::toDocument))
            idempotencyKey?.let { this.idempotencyKey = it }
        }).insertedIdsList.map { it.hex }

    /** Updates the document with this id: `mapOf("\$set" to mapOf("done" to true))`. */
    suspend fun updateById(id: String, update: Map<String, Any?>, idempotencyKey: String? = null): UpdateResult {
        val resp = stub.updateDocument(updateDocumentRequest {
            database = this@Collection.database
            collection = name
            this.id = objectId(id)
            this.update = toUpdate(update)
            idempotencyKey?.let { this.idempotencyKey = it }
        })
        return resp.writeResult.let { UpdateResult(it.matchedCount, it.modifiedCount, it.upsertedId.hex.ifEmpty { null }) }
    }

    /** Updates every document matching [filter]. */
    suspend fun updateMany(filter: Map<String, Any?>, update: Map<String, Any?>, idempotencyKey: String? = null): UpdateResult {
        val resp = stub.updateMany(updateManyRequest {
            database = this@Collection.database
            collection = name
            this.filter = toFilter(filter)
            this.update = toUpdate(update)
            idempotencyKey?.let { this.idempotencyKey = it }
        })
        return resp.writeResult.let { UpdateResult(it.matchedCount, it.modifiedCount, it.upsertedId.hex.ifEmpty { null }) }
    }

    /** Deletes the document with this id; returns how many were deleted. */
    suspend fun deleteById(id: String, idempotencyKey: String? = null): Long =
        stub.deleteDocument(deleteDocumentRequest {
            database = this@Collection.database
            collection = name
            this.id = objectId(id)
            idempotencyKey?.let { this.idempotencyKey = it }
        }).writeResult.deletedCount

    /** Deletes every document matching [filter]; returns how many were deleted. */
    suspend fun deleteMany(filter: Map<String, Any?>, idempotencyKey: String? = null): Long =
        stub.deleteMany(deleteManyRequest {
            database = this@Collection.database
            collection = name
            this.filter = toFilter(filter)
            idempotencyKey?.let { this.idempotencyKey = it }
        }).writeResult.deletedCount

    /**
     * Streams changes to this collection and survives disconnects: it keeps
     * the latest resume token, reconnects with backoff, and emits a
     * [ChangeEvent] with `operationType == "resync"` when the server can no
     * longer resume, so you know to re-read. Pass
     * [WatchOptions.onResumeToken] to save the token and continue after a
     * restart. Cancelling the collecting coroutine closes the stream.
     *
     * [pipeline] holds `$match` stages, such as
     * `listOf(mapOf("\$match" to mapOf("operationType" to "insert")))`.
     */
    fun watch(pipeline: List<Map<String, Any?>> = emptyList(), options: WatchOptions = WatchOptions()): Flow<ChangeEvent> =
        resumableWatch(openWatch(pipeline), options)

    /**
     * The document with this id now and after every change: `null` while it
     * does not exist. Re-reads after a resync, and once the stream opens so a
     * write during startup is not missed (so the first state can come twice).
     */
    fun onSnapshot(id: String, options: WatchOptions = WatchOptions()): Flow<Map<String, Any?>?> =
        snapshotFlow(this, id.lowercase(), resumableWatch(openWatch(emptyList()), options, resyncOnOpen = true))

    /**
     * The documents matching [filter] now and after every change that
     * affects them. Matching is re-checked with the server on each change.
     */
    fun onQuerySnapshot(filter: Map<String, Any?> = emptyMap(), options: WatchOptions = WatchOptions()): Flow<List<Map<String, Any?>>> =
        querySnapshotFlow(this, filter, resumableWatch(openWatch(emptyList()), options, resyncOnOpen = true))

    private fun openWatch(pipeline: List<Map<String, Any?>>): OpenWatch = { resumeAfter, startAfter ->
        stub.watch(watchRequest {
            database = this@Collection.database
            collection = name
            this.pipeline.addAll(pipeline.map(::toPipelineStage))
            options = ChangeStreamOptions.newBuilder().apply {
                fullDocument = FullDocument.UPDATE_LOOKUP
                resumeAfter?.let { setResumeAfter(it) }
                startAfter?.let { setStartAfter(it) }
            }.build()
        })
    }

    private fun objectId(id: String): ObjectId {
        require(isObjectIdHex(id)) { "not a 24-character hex ObjectId: $id" }
        return ObjectId.newBuilder().setHex(id.lowercase()).build()
    }
}
