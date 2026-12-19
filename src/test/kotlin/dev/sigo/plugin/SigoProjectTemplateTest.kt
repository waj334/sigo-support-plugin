package dev.sigo.plugin

import dev.sigo.plugin.project.wizard.SigoNewProjectSettings
import dev.sigo.plugin.project.wizard.SigoProjectCreator
import dev.sigo.plugin.project.wizard.SigoProjectTemplate
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.TargetSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class SigoProjectTemplateTest {
    private val rp2350 = SigoNewProjectSettings(
        cpu = "rp2350",
        platformPackage = "pkg.si-go.dev/chip/platform/raspberrypi/rp2350",
        hardFloat = true,
        programmer = "probe-rs",
    )

    @Test
    fun writesTargetYaml() {
        assertEquals(
            """
            # The SiGo build target: 'sigoc schema target' describes every setting.
            cpu: rp2350
            float: hardfp
            # Optimization level: 0, 1, 2, 3, s or z.
            opt: z
            debug: true
            output: build/my-blinky.elf
            flash:
              programmer: probe-rs

            """.trimIndent(),
            SigoProjectTemplate.targetYaml(rp2350, "My Blinky"),
        )
        val plain = SigoProjectTemplate.targetYaml(SigoNewProjectSettings(cpu = "rp2040", debug = false), "fw")
        assertFalse(plain.contains("float:"))
        assertFalse(plain.contains("flash:"))
        assertTrue(plain.contains("debug: false\n"))
    }

    @Test
    fun importsThePlatformPackage() {
        val main = SigoProjectTemplate.mainGo(rp2350)
        assertTrue(main, main.contains("\t_ \"pkg.si-go.dev/chip/platform/raspberrypi/rp2350\"\n"))
        assertTrue(main.startsWith("package main\n"))
        assertFalse(SigoProjectTemplate.mainGo(SigoNewProjectSettings(cpu = "x")).contains("_ \""))
    }

    @Test
    fun modulePaths() {
        assertEquals("my-blinky", SigoProjectTemplate.moduleNameOf("My Blinky"))
        assertEquals("firmware", SigoProjectTemplate.moduleNameOf("..."))
        assertEquals("fw", SigoProjectTemplate.modulePath(SigoNewProjectSettings(), "fw"))
        assertEquals("example.com/x", SigoProjectTemplate.modulePath(SigoNewProjectSettings(modulePath = " example.com/x "), "fw"))
        assertNull(SigoProjectTemplate.validateModulePath(""))
        assertNull(SigoProjectTemplate.validateModulePath("github.com/you/firmware"))
        assertNotNull(SigoProjectTemplate.validateModulePath("has space"))
        assertNotNull(SigoProjectTemplate.validateModulePath("a//b"))
        assertNotNull(SigoProjectTemplate.validateModulePath("a/.b"))
        assertEquals("module fw\n\ngo 1.25\n", SigoProjectTemplate.fallbackGoMod("fw"))
    }

    @Test
    fun keepsExistingFiles() {
        val dir = Files.createTempDirectory("sigo-new")
        try {
            Files.writeString(dir.resolve("main.go"), "package main // mine\n")
            SigoProjectCreator.writeFiles(dir, rp2350)
            assertEquals("package main // mine\n", Files.readString(dir.resolve("main.go")))
            assertTrue(Files.readString(dir.resolve("target.yaml")).contains("cpu: rp2350"))
            assertEquals("# sigoc's build output\n/build/\n", Files.readString(dir.resolve(".gitignore")))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun decodesTargetSummaries() {
        val json = """[{"cpu":"rp2350","core":"cortex-m33","fpu":"fpv5-sp-d16","flashBytes":4194304,
            "package":"pkg.si-go.dev/chip/platform/raspberrypi/rp2350","programmer":"jlink, probe-rs,uf2"}]"""
        val t = Sigoc.gson.fromJson(json, Array<TargetSummary>::class.java).single()
        assertEquals("pkg.si-go.dev/chip/platform/raspberrypi/rp2350", t.platformPackage)
        assertEquals(listOf("jlink", "probe-rs", "uf2"), t.programmers)
        assertEquals(4194304L, t.flashBytes)
    }

    @Test
    fun boardMainGoBlinksTheLed() {
        val pico2 = rp2350.copy(
            boardPackage = "pkg.si-go.dev/board/raspberrypi/pico2",
            boardName = "Raspberry Pi Pico 2",
            led = "LED",
            pinPackage = "pkg.si-go.dev/chip/platform/raspberrypi/rp2350/hal/pin",
        )
        assertEquals(
            listOf(SigoProjectTemplate.CHIP_MODULE, SigoProjectTemplate.BOARD_MODULE),
            SigoProjectTemplate.modules(pico2),
        )
        assertEquals(
            """
            package main

            import (
            	"time"

            	// The board package names the pins of Raspberry Pi Pico 2.
            	board "pkg.si-go.dev/board/raspberrypi/pico2"
            	"pkg.si-go.dev/chip/platform/raspberrypi/rp2350/hal/pin"

            	// The platform package sets up rp2350: its clocks, memory and runtime.
            	_ "pkg.si-go.dev/chip/platform/raspberrypi/rp2350"
            )

            func main() {
            	board.LED.SetMode(pin.Output)
            	for i := 0; ; i++ {
            		board.LED.Toggle()
            		println("Hello from SiGo!", i)
            		time.Sleep(500 * time.Millisecond)
            	}
            }

            """.trimIndent(),
            SigoProjectTemplate.mainGo(pico2),
        )
    }

    @Test
    fun boardWithoutAnLedIsImportedForItsSetUp() {
        val pico2w = rp2350.copy(boardPackage = "pkg.si-go.dev/board/raspberrypi/pico2w", boardName = "Raspberry Pi Pico 2 W")
        val main = SigoProjectTemplate.mainGo(pico2w)
        assertTrue(main, main.contains("\t_ \"pkg.si-go.dev/board/raspberrypi/pico2w\"\n"))
        assertFalse(main, main.contains("board."))
        assertTrue(main, main.contains("time.Sleep(time.Second)"))
        assertEquals(listOf(SigoProjectTemplate.CHIP_MODULE), SigoProjectTemplate.modules(rp2350))
    }
}
