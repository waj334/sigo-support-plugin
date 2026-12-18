package dev.sigo.plugin

import com.google.gson.JsonParser
import dev.sigo.plugin.debug.runtime.GoroutineReport
import dev.sigo.plugin.debug.runtime.HeapStats
import dev.sigo.plugin.debug.runtime.formatBytes
import junit.framework.TestCase

class SigoRuntimeModelTest : TestCase() {
    fun testGoroutineReport() {
        val report = GoroutineReport.parse(JsonParser.parseString("""
            {"goroutines": [
              {"id": 3, "threadId": 2, "address": 1611677808, "function": "main.worker", "state": "Running", "current": true, "core": 0,
               "stackBase": 1611673688, "stackSize": 4096, "stackUsed": 224, "stackPeak": 3800},
              {"id": 4, "address": 1611682408, "function": "runtime.gcmain", "state": "Parked", "idle": true,
               "stackBase": 1611678288, "stackSize": 4096, "pc": 41944, "location": "runtime.goparkRestore+0x20"}
            ], "peaks": false}
        """).asJsonObject)
        assertFalse(report.peaks)
        val (running, parked) = report.goroutines
        assertTrue(running.current)
        assertEquals(2, running.threadId)
        assertNull(parked.threadId)
        assertEquals("core 0", running.whereText)
        assertEquals(3800.0 / 4096, running.peakFraction!!, 1e-9)
        assertEquals("Parked, idle", parked.stateText)
        assertEquals("runtime.goparkRestore+0x20", parked.whereText)
        assertNull(parked.stackUsed)
        assertNull(parked.peakFraction)
    }

    fun testHeapStats() {
        val heap = HeapStats.parse(JsonParser.parseString("""{"total": 16777216, "used": 1079560, "arena": 1079560, "free": 0, "freeBlocks": 0}""").asJsonObject)
        assertEquals(16777216L, heap.total)
        assertEquals(1079560L, heap.used)
        assertEquals("", heap.message)
        assertEquals("Heap symbols missing", HeapStats.parse(JsonParser.parseString("""{"used": 0, "message": "Heap symbols missing"}""").asJsonObject).message)
    }

    fun testFormatBytes() {
        assertEquals("512 B", formatBytes(512))
        assertEquals("1 KB", formatBytes(1024))
        assertEquals("1.5 KB", formatBytes(1536))
        assertEquals("16 MB", formatBytes(16L * 1024 * 1024))
    }
}
