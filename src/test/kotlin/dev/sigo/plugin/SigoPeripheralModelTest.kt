package dev.sigo.plugin

import com.google.gson.JsonParser
import dev.sigo.plugin.debug.peripherals.PeripheralMap
import dev.sigo.plugin.debug.peripherals.composeFieldWrite
import dev.sigo.plugin.debug.peripherals.parseNumber
import dev.sigo.plugin.debug.peripherals.parseRegisterValue
import junit.framework.TestCase

class SigoPeripheralModelTest : TestCase() {
    // As 'sigoc ide peripherals' prints it; descriptions and enums may be left out.
    private val json = """
        {"cpu": "stm32h747xi-cm7", "series": "STM32H7x7", "peripherals": [
          {"name": "TIM1", "description": "Advanced timer", "type": "TIM1_8", "base": 1073807360, "registers": [
            {"name": "SR", "address": 1073807376, "size": 32, "access": "RW", "fields": [
              {"name": "UIF", "offset": 0, "width": 1, "access": "RW0C"},
              {"name": "CC1IF", "offset": 1, "width": 1, "access": "RW0C"},
              {"name": "CMS", "description": "Mode", "offset": 5, "width": 2, "access": "RW", "enums": [
                {"name": "EDGE", "value": 0}, {"name": "CENTER1", "value": 1, "description": "Center 1"}]},
              {"name": "CLR", "offset": 8, "width": 1, "access": "W1C"},
              {"name": "TRIG", "offset": 9, "width": 1, "access": "W"},
              {"name": "DIR", "offset": 31, "width": 1, "access": "R"}
            ]}
          ]},
          {"name": "SCB", "type": "SCB", "base": 3758157052, "core": true, "registers": [
            {"name": "KEY", "address": 3758157056, "size": 16, "access": "W", "fields": []}
          ]}
        ]}
    """.trimIndent()

    private val map = PeripheralMap.parse(JsonParser.parseString(json).asJsonObject)

    fun testParse() {
        assertEquals("stm32h747xi-cm7", map.cpu)
        val (tim, scb) = map.peripherals
        assertEquals(0x40010000L, tim.base)
        assertFalse(tim.core)
        assertTrue(scb.core)
        assertEquals(0xE000ECFCL, scb.base)
        val sr = tim.registers.single()
        assertEquals(0x40010010L, sr.address)
        assertEquals(6, sr.fields.size)
        val cms = sr.fields[2]
        assertEquals("[6:5]", cms.bits)
        assertEquals("[0]", sr.fields[0].bits)
        assertEquals("Center 1", cms.enums[1].description)
        assertEquals("", sr.fields[0].description)
        assertTrue(sr.fields[0].enums.isEmpty())
        val key = scb.registers.single()
        assertFalse(key.readable)
        assertTrue(key.writable)
    }

    fun testFieldDecode() {
        val cms = map.peripherals[0].registers[0].fields[2]
        assertEquals(1L, cms.extract(0x20L))
        assertEquals("CENTER1 (1)", cms.format(1))
        assertEquals("3", cms.format(3))
        assertEquals("0x0000FFFF", map.peripherals[0].registers[0].format(0xFFFF))
        assertEquals("0x00FF", map.peripherals[1].registers[0].format(0xFF))
    }

    fun testFieldParse() {
        val cms = map.peripherals[0].registers[0].fields[2]
        assertEquals(1L, cms.parse("center1"))
        assertEquals(1L, cms.parse("CENTER1 (1)"))
        assertEquals(2L, cms.parse("2"))
        assertEquals(3L, cms.parse("0b11"))
        assertNull(cms.parse("4"))
        assertNull(cms.parse("-1"))
        assertNull(cms.parse("nope"))
    }

    fun testRegisterParse() {
        val sr = map.peripherals[0].registers[0]
        val key = map.peripherals[1].registers[0]
        assertEquals(0xFFFFFFFFL, parseRegisterValue(sr, "0xFFFF_FFFF"))
        assertNull(parseRegisterValue(key, "0x10000"))
        assertEquals(0x5FA0L, parseRegisterValue(key, "0x5fa0"))
        assertNull(parseNumber("0xZZ"))
        assertEquals(10L, parseNumber(" 10 "))
    }

    fun testComposeFieldWrite() {
        val sr = map.peripherals[0].registers[0]
        val (uif, cc1if, cms, clr, trig, dir) = sr.fields.let { listOf(it[0], it[1], it[2], it[3], it[4], it[5]) }
        // Current: UIF=0 (pending clear), CC1IF=1, CMS=0, CLR=1, TRIG=1, DIR=1, and reserved bit 12 set.
        val current = 0x2L or (1L shl 8) or (1L shl 9) or (1L shl 31) or (1L shl 12)
        val out = composeFieldWrite(sr, current, cms, 1)
        assertEquals("CMS set", 1L, cms.extract(out))
        assertEquals("RW0C fields write 1: no effect", 1L, uif.extract(out))
        assertEquals(1L, cc1if.extract(out))
        assertEquals("W1C fields write 0", 0L, clr.extract(out))
        assertEquals("write-only fields write 0", 0L, trig.extract(out))
        assertEquals("read-only fields keep their bits", 1L, dir.extract(out))
        assertEquals("reserved bits are kept", 1L, (out ushr 12) and 1)

        // Clearing UIF (RW0C) itself writes 0 there.
        assertEquals(0L, uif.extract(composeFieldWrite(sr, current or 1, uif, 0)))
        // Writing 1 to the W1C field writes its 1.
        assertEquals(1L, clr.extract(composeFieldWrite(sr, current, clr, 1)))
    }

    private operator fun <T> List<T>.component6() = this[5]
}
