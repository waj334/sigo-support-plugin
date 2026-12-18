package dev.sigo.plugin

import dev.sigo.plugin.debug.memory.SigoMemoryPanel
import dev.sigo.plugin.debug.memory.Symbol
import dev.sigo.plugin.debug.memory.SymbolTable
import dev.sigo.plugin.debug.memory.hexAddress
import dev.sigo.plugin.debug.memory.parseAddress
import junit.framework.TestCase

class SigoMemoryModelTest : TestCase() {
    private val table = SymbolTable(listOf(
        Symbol("runtime.heap", 0x20000100, 0x100, "object"),
        Symbol("main.counter", 0x20000040, 4, "object"),
        Symbol("main.main", 0x7FF0, 244, "func"),
        Symbol("marker", 0x20000300, 0, "object"),
        // A large symbol holding a small one: the small one names it.
        Symbol("runtime.cpus", 0x20000400, 0x80, "object"),
        Symbol("runtime.cpus.core0", 0x20000400, 0x40, "object"),
    ))

    fun testDescribe() {
        assertEquals("main.counter", table.describe(0x20000040))
        assertEquals("main.counter+0x2", table.describe(0x20000042))
        assertNull(table.describe(0x20000044))
        assertEquals("runtime.heap+0x80", table.describe(0x20000180))
        assertEquals("main.main+0x4", table.describe(0x7FF4))
        assertEquals("marker", table.describe(0x20000300))
        assertNull(table.describe(0x20000301))
        assertEquals("runtime.cpus.core0+0x10", table.describe(0x20000410))
        assertEquals("runtime.cpus+0x50", table.describe(0x20000450))
        assertNull(table.describe(0x10))
        assertEquals(0x20000040L, table.find("main.counter")?.address)
    }

    fun testAddresses() {
        assertEquals(0x20000000L, parseAddress("0x2000_0000"))
        assertEquals(4096L, parseAddress(" 4096 "))
        assertEquals(0xE000ED00L, parseAddress("0XE000ED00"))
        assertNull(parseAddress("buf"))
        assertNull(parseAddress("&buf"))
        assertEquals("0x00007ff0", hexAddress(0x7FF0))
    }

    fun testWord() {
        val bytes = byteArrayOf(0x78, 0x56, 0x34, 0x12, 0xFF.toByte())
        assertEquals(0x12345678L, SigoMemoryPanel.word(bytes, 0, 4))
        assertEquals(0x5678L, SigoMemoryPanel.word(bytes, 0, 2))
        assertEquals(0xFF12L, SigoMemoryPanel.word(bytes, 3, 2))
        assertEquals(0xFFL, SigoMemoryPanel.word(bytes, 4, 1))
    }
}
