package com.pocketnode.server.engine

import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StrictJsonTest {
    @Test
    fun `standard JSON is accepted`() {
        listOf("{}", "[]", "null", "true", "-1.5e3", "\"text\"", """{"a":[1,{"b":null,"c":"ü"}],"d":false}""").forEach {
            assertNotNull(parseStrictJsonOrNull(it), it)
        }
        assertEquals(JsonPrimitive("x"), parseStrictJsonOrNull("\"x\""))
    }

    @Test
    fun `bare words and malformed JSON are rejected`() {
        listOf("sunny", "", "{", """{"a":sunny}""", "[1,maybe]", "{'a':1}", "01", "NaN", "{\"a\":1} trailing").forEach {
            assertNull(parseStrictJsonOrNull(it), it)
        }
    }

    @Test
    fun `JSON numbers follow RFC 8259`() {
        listOf("0", "-0", "12", "1.25", "1e5", "1E+5", "1.0E-5").forEach { assertTrue(isJsonNumber(it), it) }
        listOf("01", "1.", ".5", "+1", "NaN", "Infinity", "0x10", "").forEach { assertFalse(isJsonNumber(it), it) }
    }
}
