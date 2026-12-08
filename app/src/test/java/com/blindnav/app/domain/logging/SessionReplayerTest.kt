package com.blindnav.app.domain.logging

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class SessionReplayerTest {
    private val recordedSentences = listOf(SyntheticSession.TURN, SyntheticSession.CROSSING, SyntheticSession.CROSSING_END)

    private fun assertFaithful(result: SessionReplayer.Result) {
        assertTrue(result.steps.size > 60)
        assertTrue("diferencias: ${result.mismatches.take(3)}", result.matches)
        assertEquals(result.loggedMessages, result.replayedMessages)
        // Las frases grabadas por el usuario salen tal cual y en el mismo orden.
        assertEquals(recordedSentences, result.replayedMessages.filter { it in recordedSentences })
        assertEquals("Has llegado al final de la ruta grabada.", result.replayedMessages.last())
        assertEquals(1, result.problemMarks.size)
        assertEquals(1, result.unreliableEvents.size)
        assertTrue(result.replayedMessages.any { it.startsWith("Guía en pausa") })
    }

    @Test fun `session written by the app replays with the same instructions in the same order`() {
        assertFaithful(SessionReplayer.replay(SyntheticSession.lines().asSequence()))
    }

    @Test fun `exported example session file replays identically`() {
        val stream = javaClass.getResourceAsStream("/sessions/sesion_sintetica.jsonl")
        assertNotNull("falta src/test/resources/sessions/sesion_sintetica.jsonl", stream)
        val lines = stream!!.bufferedReader(Charsets.UTF_8).readLines()
        assertFaithful(SessionReplayer.replay(lines.asSequence()))
    }

    @Test fun `a changed input is detected as a different outcome`() {
        // Si el móvil hubiera apuntado a otro lado en el giro, la guía habría dicho otra cosa.
        val tampered = SyntheticSession.lines().map {
            if (it.contains("\"t\":\"nav\"") && it.contains("\"hdg\":88.0")) it.replace("\"hdg\":88.0", "\"hdg\":40.0") else it
        }
        assertFalse(SessionReplayer.replay(tampered.asSequence()).matches)
    }

    @Test fun `a line cut by a crash is skipped and the rest still replays`() {
        val lines = SyntheticSession.lines().toMutableList()
        lines += "{\"t\":\"nav\",\"ms\":17000"
        val result = SessionReplayer.replay(lines.asSequence())
        assertEquals(1, result.skippedLines)
        assertTrue(result.matches)
    }

    /** Regenera el archivo de ejemplo: gradlew testDebugUnitTest -DwriteSessionFixture=true */
    @Test fun `write fixture when requested`() {
        if (System.getProperty("writeSessionFixture") != "true") return
        val file = File("src/test/resources/sessions/sesion_sintetica.jsonl")
        file.parentFile.mkdirs()
        file.writeText(SyntheticSession.lines().joinToString("\n") + "\n", Charsets.UTF_8)
    }
}
