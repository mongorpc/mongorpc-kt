package com.mongorpc.client

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** The document's state now and after each change to it. */
internal fun snapshotFlow(col: Collection, id: String, changes: Flow<ChangeEvent>): Flow<Map<String, Any?>?> = flow {
    emit(col.findById(id))
    changes.collect { change ->
        when {
            change.operationType == "resync" -> emit(col.findById(id))
            change.documentId != id -> Unit
            change.operationType == "delete" -> emit(null)
            change.operationType in setOf("insert", "update", "replace") ->
                // An update whose document was deleted since has no post-image; its delete follows.
                change.fullDocument?.let { emit(it) }
        }
    }
}

/** The documents matching a filter now and after each change that affects them. */
internal fun querySnapshotFlow(col: Collection, filter: Map<String, Any?>, changes: Flow<ChangeEvent>): Flow<List<Map<String, Any?>>> = flow {
    val state = LinkedHashMap<String, Map<String, Any?>>()
    suspend fun reload() {
        state.clear()
        for (doc in col.find(filter)) (doc["_id"] as? String)?.let { state[it.lowercase()] = doc }
        emit(state.values.toList())
    }
    reload()
    changes.collect { change ->
        if (change.operationType == "resync") {
            reload()
            return@collect
        }
        val id = change.documentId ?: return@collect
        val changed = when (change.operationType) {
            "delete" -> state.remove(id) != null
            "insert", "update", "replace" -> {
                val doc = change.fullDocument
                if (doc != null && matches(col, filter, id, doc)) {
                    state[id] = doc
                    true
                } else {
                    state.remove(id) != null
                }
            }
            else -> false
        }
        if (changed) emit(state.values.toList())
    }
}

/**
 * Whether [doc] matches [filter]. Plain equality filters are checked here;
 * anything with operators is asked of the server, so every MongoDB query
 * behaves exactly as it does in [Collection.find].
 */
private suspend fun matches(col: Collection, filter: Map<String, Any?>, id: String, doc: Map<String, Any?>): Boolean {
    if (filter.isEmpty()) return true
    val simple = filter.all { (k, v) -> !k.startsWith("$") && !k.contains('.') && v !is Map<*, *> && v !is Iterable<*> }
    if (simple) return filter.all { (k, v) -> sameValue(doc[k], v) }
    return col.find(mapOf("\$and" to listOf(filter, mapOf("_id" to id))), limit = 1).isNotEmpty()
}

private fun sameValue(a: Any?, b: Any?): Boolean = when {
    a is Number && b is Number -> a.toDouble() == b.toDouble()
    a is String && b is String && isObjectIdHex(a) && isObjectIdHex(b) -> a.equals(b, ignoreCase = true)
    else -> a == b
}
