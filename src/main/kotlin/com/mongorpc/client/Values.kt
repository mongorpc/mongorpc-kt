package com.mongorpc.client

import com.google.protobuf.ByteString
import com.google.protobuf.NullValue
import com.google.protobuf.Timestamp
import com.mongorpc.v1.ArrayValue
import com.mongorpc.v1.Document
import com.mongorpc.v1.Filter
import com.mongorpc.v1.MapValue
import com.mongorpc.v1.ObjectId
import com.mongorpc.v1.PipelineStage
import com.mongorpc.v1.UpdateOperators
import com.mongorpc.v1.UpdateSpec
import com.mongorpc.v1.Value
import java.time.Instant
import java.util.Date

private val objectIdPattern = Regex("^[0-9a-fA-F]{24}$")

/** True if [s] looks like a hex ObjectId. */
internal fun isObjectIdHex(s: String): Boolean = objectIdPattern.matches(s)

/**
 * Converts a Kotlin value to a proto [Value].
 *
 * Supported: null, Boolean, Int, Long, Short, Byte, Double, Float, String,
 * ByteArray, Instant, Date, [ObjectIdValue], List/Array, and Map with String
 * keys.
 */
fun toValue(v: Any?): Value {
    val b = Value.newBuilder()
    when (v) {
        null -> b.nullValue = NullValue.NULL_VALUE
        is Value -> return v
        is Boolean -> b.booleanValue = v
        is Int -> b.int32Value = v
        is Short -> b.int32Value = v.toInt()
        is Byte -> b.int32Value = v.toInt()
        is Long -> b.int64Value = v
        is Double -> b.doubleValue = v
        is Float -> b.doubleValue = v.toDouble()
        is String -> b.stringValue = v
        is ObjectIdValue -> b.objectIdValue = ObjectId.newBuilder().setHex(v.hex).build()
        is ByteArray -> b.bytesValue = ByteString.copyFrom(v)
        is Instant -> b.timestampValue = v.toTimestamp()
        is Date -> b.timestampValue = v.toInstant().toTimestamp()
        is Map<*, *> -> b.mapValue = toMapValue(v)
        is Iterable<*> -> b.arrayValue = ArrayValue.newBuilder().addAllValues(v.map(::toValue)).build()
        is Array<*> -> b.arrayValue = ArrayValue.newBuilder().addAllValues(v.map(::toValue)).build()
        else -> throw IllegalArgumentException("unsupported value type: ${v::class.qualifiedName}")
    }
    return b.build()
}

/** Converts a proto [Value] to a Kotlin value. ObjectIds come back as hex strings. */
fun fromValue(v: Value): Any? = when (v.valueTypeCase) {
    Value.ValueTypeCase.NULL_VALUE, Value.ValueTypeCase.VALUETYPE_NOT_SET, null -> null
    Value.ValueTypeCase.BOOLEAN_VALUE -> v.booleanValue
    Value.ValueTypeCase.INT32_VALUE -> v.int32Value
    Value.ValueTypeCase.INT64_VALUE -> v.int64Value
    Value.ValueTypeCase.DOUBLE_VALUE -> v.doubleValue
    Value.ValueTypeCase.STRING_VALUE -> v.stringValue
    Value.ValueTypeCase.BYTES_VALUE -> v.bytesValue.toByteArray()
    Value.ValueTypeCase.TIMESTAMP_VALUE -> v.timestampValue.toInstant()
    Value.ValueTypeCase.OBJECT_ID_VALUE -> v.objectIdValue.hex
    Value.ValueTypeCase.ARRAY_VALUE -> v.arrayValue.valuesList.map(::fromValue)
    Value.ValueTypeCase.MAP_VALUE -> fromMapValue(v.mapValue)
    Value.ValueTypeCase.DECIMAL128_VALUE -> v.decimal128Value.value
    Value.ValueTypeCase.UUID_VALUE -> v.uuidValue.value
    Value.ValueTypeCase.GEO_POINT_VALUE -> mapOf("longitude" to v.geoPointValue.longitude, "latitude" to v.geoPointValue.latitude)
    Value.ValueTypeCase.REGEX_VALUE -> Regex(v.regexValue.pattern)
    else -> null
}

/** An ObjectId to send as such, rather than as a string. */
@JvmInline
value class ObjectIdValue(val hex: String) {
    init {
        require(isObjectIdHex(hex)) { "not a 24-character hex ObjectId: $hex" }
    }
}

internal fun toMapValue(m: Map<*, *>): MapValue =
    MapValue.newBuilder().putAllFields(m.entries.associate { (k, v) -> k.toString() to idAware(k, v) }).build()

internal fun fromMapValue(m: MapValue): Map<String, Any?> = m.fieldsMap.mapValues { fromValue(it.value) }

/** `_id` hex strings are sent as ObjectIds so they match stored ids. */
private fun idAware(key: Any?, v: Any?): Value =
    if (key == "_id" && v is String && isObjectIdHex(v)) toValue(ObjectIdValue(v)) else toValue(v)

/** Converts a document map to a proto [Document]. */
fun toDocument(doc: Map<String, Any?>): Document {
    val b = Document.newBuilder()
    for ((k, v) in doc) b.putFields(k, idAware(k, v))
    val id = doc["_id"]
    if (id is String && isObjectIdHex(id)) b.id = ObjectId.newBuilder().setHex(id).build()
    if (id is ObjectIdValue) b.id = ObjectId.newBuilder().setHex(id.hex).build()
    return b.build()
}

/** Converts a proto [Document] to a map; `_id` is a hex string. */
fun fromDocument(doc: Document): Map<String, Any?> {
    val out = doc.fieldsMap.mapValuesTo(LinkedHashMap()) { fromValue(it.value) }
    if (!out.containsKey("_id") && doc.hasId() && doc.id.hex.isNotEmpty()) out["_id"] = doc.id.hex
    return out
}

/** A MongoDB query filter, sent as a raw map. */
internal fun toFilter(filter: Map<String, Any?>): Filter = Filter.newBuilder().setRaw(toMapValue(filter.mapValues { (k, v) -> filterIds(k, v) })).build()

/** In a filter, `_id` may be compared with operators: `{_id: {$in: [hex, ...]}}`. */
private fun filterIds(key: String, v: Any?): Any? = when {
    key != "_id" -> v
    v is String && isObjectIdHex(v) -> ObjectIdValue(v)
    v is Map<*, *> -> v.mapValues { (_, arg) ->
        when (arg) {
            is String -> if (isObjectIdHex(arg)) ObjectIdValue(arg) else arg
            is Iterable<*> -> arg.map { if (it is String && isObjectIdHex(it)) ObjectIdValue(it) else it }
            else -> arg
        }
    }
    else -> v
}

/**
 * Converts an update map such as `mapOf("\$set" to mapOf("done" to true))`.
 * MongoRPC supports `$set`, `$unset` and `$inc`.
 */
internal fun toUpdate(update: Map<String, Any?>): UpdateSpec {
    val ops = UpdateOperators.newBuilder()
    for ((op, arg) in update) {
        val fields = arg as? Map<*, *> ?: throw IllegalArgumentException("$op takes a map of fields")
        when (op) {
            "\$set" -> fields.forEach { (k, v) -> ops.putSet(k.toString(), toValue(v)) }
            "\$unset" -> fields.keys.forEach { ops.addUnset(it.toString()) }
            "\$inc" -> fields.forEach { (k, v) -> ops.putInc(k.toString(), toValue(v)) }
            else -> throw IllegalArgumentException("update operator $op is not supported; use \$set, \$unset or \$inc")
        }
    }
    return UpdateSpec.newBuilder().setOperators(ops).build()
}

internal fun Instant.toTimestamp(): Timestamp =
    Timestamp.newBuilder().setSeconds(epochSecond).setNanos(nano).build()

internal fun Timestamp.toInstant(): Instant = Instant.ofEpochSecond(seconds, nanos.toLong())

/** A pipeline stage map, such as `mapOf("\$match" to ...)`, sent as a raw stage. */
internal fun toPipelineStage(stage: Map<String, Any?>): PipelineStage =
    PipelineStage.newBuilder().setRaw(toMapValue(stage)).build()
