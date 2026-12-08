package com.blindnav.app.data.logging

import com.blindnav.app.domain.logging.JsonLine
import com.blindnav.app.domain.logging.SessionRecords
import com.blindnav.app.domain.logging.long
import com.blindnav.app.domain.logging.str
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class SessionRecorderTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `records are written one JSON object per line in order`() {
        val dir = File(folder.root, "s1")
        val recorder = SessionRecorder(dir) { 5_000L }
        recorder.log(SessionRecords.session(1, "navigation", "test", "1.0"))
        recorder.log(SessionRecords.gps(2, 2, 41.4, 2.17, 5f, 1.2f, 90f, "fused"))
        recorder.log(SessionRecords.imu(3, floatArrayOf(0f, 0f, 0f, 1f), floatArrayOf(0f, 9.8f, 0f), floatArrayOf(0f, 0f, 0f)))
        recorder.log(SessionRecords.say(4, "Gira a la \"derecha\"\nahora", "NAVIGATION"))
        recorder.log(SessionRecords.event(5, "mark", null))
        recorder.close()
        val lines = SessionRecorder.readLines(dir)
        assertEquals(5, lines.size)
        assertEquals(listOf("session", "gps", "imu", "say", "event"), lines.map { JsonLine.parse(it).str("t") })
        assertEquals("Gira a la \"derecha\"\nahora", JsonLine.parse(lines[3]).str("text"))
        assertEquals(5L, JsonLine.parse(lines[4]).long("ms"))
    }

    @Test fun `important events reach the disk without closing the session`() {
        val dir = File(folder.root, "s2")
        val recorder = SessionRecorder(dir) { 0L }
        recorder.log(SessionRecords.event(1, "mark", "acompañante"))
        // Sin cerrar: simula que la app muere justo después.
        assertEquals(1, SessionRecorder.readLines(dir).size)
        recorder.logNow(SessionRecords.event(2, "crash", "java.lang.IllegalStateException\n\tat X"))
        assertEquals(2, SessionRecorder.readLines(dir).size)
        recorder.close()
    }

    @Test fun `logging after close or on a broken path never throws`() {
        val recorder = SessionRecorder(File(folder.root, "s3"))
        recorder.close()
        recorder.log(SessionRecords.event(1, "late"))
        val blocker = folder.newFile("not-a-directory")
        val broken = SessionRecorder(File(blocker, "child"))
        broken.log(SessionRecords.event(1, "x"))
        broken.saveFrame(byteArrayOf(1), 1, 90, null)
        assertTrue(broken.failed)
    }

    @Test fun `frames are stored and referenced with their timestamp`() {
        val dir = File(folder.root, "s4")
        val recorder = SessionRecorder(dir)
        recorder.saveFrame(byteArrayOf(1, 2, 3), 1234L, 90, floatArrayOf(0f, 0f, 0f, 1f))
        recorder.close()
        assertArrayEquals(byteArrayOf(1, 2, 3), File(dir, "frames/1234.jpg").readBytes())
        val record = JsonLine.parse(SessionRecorder.readLines(dir).single())
        assertEquals("frames/1234.jpg", record.str("file"))
    }

    @Test fun `exported zip contains the log and the frames`() {
        val dir = File(folder.root, "sesion_20260101")
        val recorder = SessionRecorder(dir)
        recorder.log(SessionRecords.event(1, "mark"))
        recorder.saveFrame(byteArrayOf(9), 7L, 0, null)
        recorder.close()
        val zip = SessionRecorder.zip(dir, File(folder.root, "out/export.zip"))
        ZipFile(zip).use { file ->
            val names = file.entries().toList().map { it.name }.toSet()
            assertEquals(setOf("sesion_20260101/session.jsonl", "sesion_20260101/frames/7.jpg"), names)
        }
    }
}
