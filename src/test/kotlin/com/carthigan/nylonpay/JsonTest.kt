package com.carthigan.nylonpay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JsonTest {

    @Test
    fun `serialize primitives`() {
        assertEquals("null", Json.serialize(null))
        assertEquals("true", Json.serialize(true))
        assertEquals("false", Json.serialize(false))
        assertEquals("123", Json.serialize(123))
        assertEquals("12.34", Json.serialize(12.34))
        assertEquals("\"hello\"", Json.serialize("hello"))
        assertEquals("\"hello \\\"world\\\"\"", Json.serialize("hello \"world\""))
    }

    @Test
    fun `serialize map sorts keys alphabetically`() {
        val map = mapOf("z" to 1, "a" to 2, "m" to 3)
        val json = Json.serialize(map)
        assertEquals("""{"a":2,"m":3,"z":1}""", json)
    }

    @Test
    fun `serialize nested map and list`() {
        val data = mapOf(
            "b" to listOf(1, 2, 3),
            "a" to mapOf("nested" to "value"),
        )
        val json = Json.serialize(data)
        assertEquals("""{"a":{"nested":"value"},"b":[1,2,3]}""", json)
    }

    @Test
    fun `parse flat json object`() {
        val json = """{"status":"success","reference":"ref_123","amount":500,"rate":12.34,"active":true,"data":null}"""
        val parsed = Json.parse(json)

        assertEquals("success", parsed["status"])
        assertEquals("ref_123", parsed["reference"])
        assertEquals(500L, parsed["amount"])
        assertEquals(12.34, parsed["rate"])
        assertEquals(true, parsed["active"])
        assertNull(parsed["data"])
    }

    @Test
    fun `parse nested json object and array`() {
        val json = """
        {
            "delivery_id": "del_123",
            "timestamp": 1700000000,
            "data": {
                "reference": "ref_999",
                "items": ["item1", "item2"]
            }
        }
        """.trimIndent()
        val parsed = Json.parse(json)

        assertEquals("del_123", parsed["delivery_id"])
        val data = parsed["data"] as Map<*, *>
        assertEquals("ref_999", data["reference"])
        val items = data["items"] as List<*>
        assertEquals(listOf("item1", "item2"), items)
    }

    @Test
    fun `parse json with escaped strings`() {
        val json = """{"message":"Line 1\nLine 2 with \"quotes\""}"""
        val parsed = Json.parse(json)
        assertEquals("Line 1\nLine 2 with \"quotes\"", parsed["message"])
    }
}
