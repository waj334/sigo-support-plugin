package dev.sigo.plugin

import com.google.gson.JsonParser
import dev.sigo.plugin.debug.SigoFault
import junit.framework.TestCase

class SigoFaultTest : TestCase() {
    fun testHardFault() {
        val fault = SigoFault.parse(JsonParser.parseString("""
            {"kind": "busfault", "arch": "cortexm", "summary": "precise data bus error at 0xf0000000",
             "causes": ["precise data bus error at 0xf0000000", "fault escalated to a hard fault"],
             "address": "0xf0000000", "pc": "0x00000408",
             "location": {"function": "main.poke", "file": "/p/main.go", "line": 9},
             "caller": {"function": "main.main", "file": "/p/main.go", "line": 13},
             "registers": {"pc": "0x00000408", "CFSR": "0x00008200", "r0": "0xf0000000", "HFSR": "0x40000000"}}
        """).asJsonObject)
        assertFalse(fault.isPanic)
        assertEquals("precise data bus error at 0xf0000000", fault.title)
        assertEquals("main.poke (main.go:9)", fault.location.toString())
        val report = fault.report()
        assertTrue(report, report.startsWith("Stopped on a fault (busfault): precise data bus error at 0xf0000000\n"))
        assertTrue(report, report.contains("  also: fault escalated to a hard fault\n"))
        assertTrue(report, report.contains("  at main.poke (main.go:9)  [pc 0x00000408]\n"))
        assertTrue(report, report.contains("  called from main.main (main.go:13)\n"))
        // Status registers lead, then the frame in stacking order.
        assertTrue(report, report.contains("    CFSR=0x00008200  HFSR=0x40000000  r0=0xf0000000  pc=0x00000408\n"))
    }

    fun testPanic() {
        val fault = SigoFault.parse(JsonParser.parseString("""
            {"kind": "panic", "summary": "Go panic", "value": "\"index out of range\"", "pc": "0x1000"}
        """).asJsonObject)
        assertTrue(fault.isPanic)
        assertEquals("panic: \"index out of range\"", fault.title)
        assertNull(fault.location)
        assertEquals("Stopped on a Go panic: \"index out of range\"\n  pc: 0x1000\n", fault.report())
    }
}
