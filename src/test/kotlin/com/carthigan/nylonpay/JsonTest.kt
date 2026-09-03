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

    @Test
    fun `spec conformance vectors V1 to V7 (S19)`() {
        val secret = "nps_test_conformance_secret"
        val fingerprint = "a".repeat(64)
        val nonce = "a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6"
        val timestamp = "1718976000000"

        val vectors = listOf(
            Triple(
                """{"amount":5000,"currency":"UGX","customer":{"name":"John Doe","phoneNumber":"+256700000000"},"description":"Test payment","reference":"ORDER-2026-001","metadata":{"orderId":"12345","items":"3"}}""",
                """{"amount":5000,"currency":"UGX","customer":{"name":"John Doe","phoneNumber":"+256700000000"},"description":"Test payment","metadata":{"items":"3","orderId":"12345"},"reference":"ORDER-2026-001"}""",
                "dc6e1717d7c37d7a3b334087d9882c07663edb2dfc8f2f06cd77c0d2d8a58686",
            ),
            Triple(
                """{"metadata":{"items":"3","orderId":"12345"},"reference":"ORDER-2026-001","description":"Test payment","customer":{"phoneNumber":"+256700000000","name":"John Doe"},"currency":"UGX","amount":5000}""",
                """{"amount":5000,"currency":"UGX","customer":{"name":"John Doe","phoneNumber":"+256700000000"},"description":"Test payment","metadata":{"items":"3","orderId":"12345"},"reference":"ORDER-2026-001"}""",
                "dc6e1717d7c37d7a3b334087d9882c07663edb2dfc8f2f06cd77c0d2d8a58686",
            ),
            Triple(
                """{"items":[{"unitPrice":2000,"name":"Zeta","quantity":1},{"name":"Alpha","quantity":2,"unitPrice":500}],"tags":["b","a","c"],"amount":4500}""",
                """{"amount":4500,"items":[{"name":"Zeta","quantity":1,"unitPrice":2000},{"name":"Alpha","quantity":2,"unitPrice":500}],"tags":["b","a","c"]}""",
                "98478585cf5ce0193a9aa6a6e86ff7f5dfc025945d03547dd548b9356b797e4b",
            ),
            Triple(
                """{"note":"café / 50% <b>&\"quoted\"</b>","path":"a/b/c","backslash":"x\\y","newline":"line1\nline2\ttab"}""",
                """{"backslash":"x\\y","newline":"line1\nline2\ttab","note":"café / 50% <b>&\"quoted\"</b>","path":"a/b/c"}""",
                "80eb3c6e35b8b3dcc67a57e056634b6f68f2f84b9454bea3aa5e86647eb47649",
            ),
            Triple(
                """{"Z":1,"_x":2,"a":3,"A":4,"z":5,"0":6}""",
                """{"0":6,"A":4,"Z":1,"_x":2,"a":3,"z":5}""",
                "7b9da2fccf0140a7b721715b7b61f17ad3407bd40659b54d983c8e8379108adc",
            ),
            Triple(
                """{"emptyObject":{},"emptyArray":[],"emptyString":"","zero":0}""",
                """{"emptyArray":[],"emptyObject":{},"emptyString":"","zero":0}""",
                "f1d8a628663cc9279c675b001e5142e10c6880c2713145f7ebb946c73af2e875",
            ),
            Triple(
                """{"ÿ":1,"Ā":2,"a":3,"注文":4}""",
                """{"a":3,"ÿ":1,"Ā":2,"注文":4}""",
                "f43182515649622666b920ac1274d6be5ee395d7c295a4eab6e914a48b212a3a",
            ),
        )

        for ((rawPayload, expectedCanonical, expectedSignature) in vectors) {
            val parsed = Json.parse(rawPayload)
            val canonical = Json.serialize(parsed)
            assertEquals(expectedCanonical, canonical)

            val sig = NylonPayClient.createSignature(fingerprint, nonce, timestamp, parsed, secret)
            assertEquals(expectedSignature, sig)
        }
    }
}
