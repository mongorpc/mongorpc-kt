package com.mongorpc.client

import com.mongorpc.v1.Value
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ValuesTest {
    @Test
    fun scalarsRoundTrip() {
        val now = Instant.ofEpochSecond(1_700_000_000, 123_000_000)
        for (v in listOf(null, true, 42, 7_000_000_000L, 1.5, "hi", now)) {
            assertEquals(v, fromValue(toValue(v)))
        }
        assertContentEquals(byteArrayOf(1, 2), fromValue(toValue(byteArrayOf(1, 2))) as ByteArray)
    }

    @Test
    fun nestedValuesRoundTrip() {
        val doc = mapOf("tags" to listOf("a", "b"), "meta" to mapOf("n" to 1, "deep" to mapOf("ok" to true)))
        assertEquals(doc, fromDocument(toDocument(doc)))
    }

    @Test
    fun idHexIsSentAsObjectId() {
        val id = "65a1b2c3d4e5f60718293a4b"
        val doc = toDocument(mapOf("_id" to id, "ref" to id))
        assertEquals(Value.ValueTypeCase.OBJECT_ID_VALUE, doc.fieldsMap["_id"]!!.valueTypeCase)
        assertEquals(Value.ValueTypeCase.STRING_VALUE, doc.fieldsMap["ref"]!!.valueTypeCase)
        assertEquals(id, doc.id.hex)
        assertEquals(id, fromDocument(doc)["_id"])

        val filter = toFilter(mapOf("_id" to mapOf("\$in" to listOf(id))))
        val inList = filter.raw.fieldsMap["_id"]!!.mapValue.fieldsMap["\$in"]!!.arrayValue.valuesList
        assertEquals(Value.ValueTypeCase.OBJECT_ID_VALUE, inList.single().valueTypeCase)
    }

    @Test
    fun updatesMapToOperators() {
        val spec = toUpdate(mapOf("\$set" to mapOf("done" to true), "\$inc" to mapOf("n" to 1), "\$unset" to mapOf("old" to "")))
        assertEquals(true, fromValue(spec.operators.setMap["done"]!!))
        assertEquals(1, fromValue(spec.operators.incMap["n"]!!))
        assertEquals(listOf("old"), spec.operators.unsetList)
        assertFailsWith<IllegalArgumentException> { toUpdate(mapOf("\$push" to mapOf("tags" to "x"))) }
    }
}
