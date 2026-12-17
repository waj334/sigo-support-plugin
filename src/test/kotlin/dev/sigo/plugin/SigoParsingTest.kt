package dev.sigo.plugin

import dev.sigo.plugin.lang.DirectiveComment
import dev.sigo.plugin.target.SigoTarget
import dev.sigo.plugin.target.SigoTargetDiscovery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Paths

class SigoParsingTest {
    @Test
    fun parsesDirectiveComments() {
        val d = DirectiveComment.parse("//sigo:interrupt TIM2_IRQHandler")!!
        assertEquals("sigo", d.prefix)
        assertEquals("interrupt", d.name)
        assertEquals(listOf("TIM2_IRQHandler"), d.args)
        assertEquals("//sigo:".length, d.nameStart)

        val define = DirectiveComment.parse("//sigo:define FLASH_ORIGIN 0x08000000 ")!!
        assertEquals(listOf("FLASH_ORIGIN", "0x08000000"), define.args)

        assertEquals("linkname", DirectiveComment.parse("//go:linkname foo bar")!!.name)
        assertNull(DirectiveComment.parse("// sigo:interrupt X"))
        assertNull(DirectiveComment.parse("/* sigo:interrupt */"))
    }

    @Test
    fun findsCoreNames() {
        val yaml = """
            float: hardfp
            cores:
              - name: cm7
                package: .
                flash:
                  loaders:
                    - name: not-a-core
                      path: x.FLM
              - package: ./cm4
                name: "cm4"   # second core
            flash:
              programmer: jlink
        """.trimIndent()
        assertEquals(listOf("cm7", "cm4"), SigoTargetDiscovery.coreNames(yaml))
        assertEquals(listOf("a"), SigoTargetDiscovery.coreNames("cores:\n- name: a\n"))
        assertEquals(emptyList<String>(), SigoTargetDiscovery.coreNames("cpu: rp2040\n"))
    }

    @Test
    fun describesTargets() {
        val project = Paths.get("/work/app")
        val core = SigoTarget(configFile = "/work/app/target.yaml", core = "cm4")
        assertEquals("target.yaml [cm4]", core.label(project))
        assertEquals(listOf("/work/app/target.yaml", "--core", "cm4"), core.buildArgs())
        assertEquals(Paths.get("/work/app"), core.workDir(Paths.get("/elsewhere")))

        val cpu = SigoTarget(cpu = "rp2040", float = "softfp")
        assertEquals("rp2040 (softfp)", cpu.label(project))
        assertEquals(listOf("--cpu", "rp2040", "--float", "softfp"), cpu.buildArgs())
        assertEquals(project, cpu.workDir(project))
    }
}

class SigoTerminalTextTest {
    @org.junit.Test
    fun appliesBackspacesAndCarriageReturns() {
        val jlink = "Verifying flash   [000%]\b\b\b\b\b010%]\b\b\b\b\b100%] Done."
        org.junit.Assert.assertEquals("Verifying flash   [100%] Done.", dev.sigo.plugin.run.SigoRunState.terminalText(jlink))
        org.junit.Assert.assertEquals("50%", dev.sigo.plugin.run.SigoRunState.terminalText("10%\r50%"))
    }
}
