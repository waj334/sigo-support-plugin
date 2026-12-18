package dev.sigo.plugin

import com.google.gson.JsonParser
import dev.sigo.plugin.debug.sizes.SizesReport
import junit.framework.TestCase

class SigoSizesModelTest : TestCase() {
    fun testMultiImage() {
        val report = SizesReport.parse(JsonParser.parseString("""
            {"combined": {"regions": [
               {"name": "IPC_SRAM", "origin": 2163212288, "used": 1152, "size": 65536,
                "images": [{"name": "cpu0", "used": 576}, {"name": "cpu1", "used": 576}]}]},
             "images": [
              {"name": "cpu0", "path": "/b/cpu0.elf", "cpu": "mps2an521-cpu0", "primary": true, "built": true,
               "report": {"text": 100, "data": 8, "bss": 40, "total": 148,
                 "regions": [{"name": "IPC_SRAM", "origin": 2163212288, "used": 576, "size": 65536}],
                 "sections": [{"name": ".data", "vma": 536870912, "lma": 4096, "size": 8, "write": true},
                              {"name": ".bss", "vma": 536870920, "lma": 536870920, "size": 40, "noBits": true, "write": true}]},
               "symbols": [{"name": "main.main", "address": 4096, "size": 64, "kind": "func", "section": ".text", "path": "/src/main.go", "line": 9},
                           {"name": "errno", "address": 536870920, "size": 4, "kind": "object", "section": ".bss"}]},
              {"name": "cpu1", "path": "/b/cpu1.elf", "report": {"total": 50}},
              {"name": "gone", "path": "/b/gone.elf", "error": "no such file"}
             ]}
        """).asJsonObject)
        assertEquals(listOf("cpu0", "cpu1", "gone"), report.images.map { it.displayName })
        val combined = report.combinedRegions!!.single()
        assertEquals(listOf("cpu0" to 576L, "cpu1" to 576L), combined.images)
        assertEquals(1152.0 / 65536, combined.fraction!!, 1e-9)

        val cpu0 = report.images[0]
        assertTrue(cpu0.primary && cpu0.built)
        assertEquals(148L, cpu0.totals!!.total)
        assertEquals(listOf("data", "zeroed data"), cpu0.sections.map { it.kindText })
        assertEquals(4096L, cpu0.sections[0].loadAddress)
        val (main, errno) = cpu0.symbols
        assertEquals("main.go:9", main.locationText)
        assertTrue(main.isFunction)
        assertEquals("", errno.locationText)
        assertFalse(report.images[1].built)
        assertEquals("no such file", report.images[2].error)
    }

    fun testSingleImage() {
        val report = SizesReport.parse(JsonParser.parseString("""
            {"combined": {"regions": [{"name": "FLASH", "origin": 0, "used": 10, "size": 100}]},
             "images": [{"path": "/b/firmware.elf", "primary": true, "built": true, "report": {"regions": []}}]}
        """).asJsonObject)
        // One image: its own regions, not the combination.
        assertNull(report.combinedRegions)
        assertEquals("firmware.elf", report.images.single().displayName)
        assertTrue(SizesReport.parse(null).images.isEmpty())
    }
}
