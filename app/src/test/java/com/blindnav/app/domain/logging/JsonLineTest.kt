package com.blindnav.app.domain.logging

import org.junit.Assert.*
import org.junit.Test

class JsonLineTest {
    @Test fun `values survive a round trip`() {
        val line = JsonLine.encode(mapOf("t" to "gps", "ms" to 1_700_000_000_123L, "lat" to 41.400045,
            "acc" to 4.5f, "ok" to true, "none" to null, "q" to floatArrayOf(0.1f, -0.2f),
            "text" to "Paso de \"cebra\" \\ ñ\n", "nested" to mapOf("a" to listOf(1, 2))))
        assertFalse(line.contains("\n"))
        val parsed = JsonLine.parse(line)
        assertEquals(1_700_000_000_123L, parsed.long("ms"))
        assertEquals(41.400045, parsed.num("lat")!!, 0.0)
        assertEquals(4.5f, parsed.num("acc")!!.toFloat(), 0f)
        assertEquals(true, parsed.bool("ok"))
        assertTrue(parsed.containsKey("none") && parsed["none"] == null)
        assertEquals(listOf(0.1f, -0.2f), (parsed["q"] as List<*>).map { (it as Double).toFloat() })
        assertEquals("Paso de \"cebra\" \\ ñ\n", parsed.str("text"))
        assertEquals(listOf(1.0, 2.0), (parsed["nested"] as Map<*, *>)["a"])
    }

    @Test fun `non finite numbers are stored as null`() {
        assertNull(JsonLine.parse(JsonLine.encode(mapOf("x" to Float.NaN, "y" to Double.POSITIVE_INFINITY)))["x"])
    }

    @Test(expected = IllegalArgumentException::class)
    fun `truncated line is rejected`() {
        JsonLine.parse("{\"t\":\"nav\",\"ms\":12")
    }
}
