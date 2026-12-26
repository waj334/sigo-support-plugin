package dev.sigo.plugin

import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.ide.util.projectWizard.ModuleBuilder
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.util.io.FileUtil
import com.intellij.platform.DirectoryProjectGenerator
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.sigo.plugin.project.wizard.CoreMode
import dev.sigo.plugin.project.wizard.SigoModuleBuilder
import dev.sigo.plugin.project.wizard.SigoNewProjectPanel
import dev.sigo.plugin.project.wizard.SigoProjectCreator
import dev.sigo.plugin.project.wizard.SigoProjectGenerator
import dev.sigo.plugin.project.wizard.SigoProjectTemplate
import dev.sigo.plugin.settings.SigoSettings
import dev.sigo.plugin.sigoc.Sigoc
import java.nio.file.Files
import java.nio.file.Paths

/**
 * The New Project wizard. The parts that run sigoc need SIGOC (the
 * executable); creating a project also needs the network, for go get.
 */
class SigoNewProjectWizardTest : BasePlatformTestCase() {
    private val sigoc = System.getenv("SIGOC")?.takeIf { Files.isRegularFile(Paths.get(it)) }

    override fun setUp() {
        super.setUp()
        sigoc?.let { SigoSettings.getInstance().sigocPath = it }
    }

    override fun tearDown() {
        try {
            SigoSettings.getInstance().sigocPath = ""
        } finally {
            super.tearDown()
        }
    }

    fun testRegistered() {
        val generators = ExtensionPointName<DirectoryProjectGenerator<*>>("com.intellij.directoryProjectGenerator")
        assertTrue(generators.extensionList.any { it is SigoProjectGenerator })
        assertTrue(ModuleBuilder.getAllBuilders().any { it is SigoModuleBuilder })
        assertEquals("SiGo", SigoProjectGenerator().name)
        // The SVG resource exists and declares 16×16 dimensions; when a display is
        // available (non-headless), also verify IconLoader paints it at 16×16.
        // In headless CI runs IntelliJ's DummyIconManager returns 1×1 stubs.
        val svgText = SigoIcons::class.java.getResourceAsStream("/icons/sigo.svg")?.use { stream ->
            val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(stream)
            assertEquals("svg", doc.documentElement.tagName)
            assertEquals("16", doc.documentElement.getAttribute("width"))
            assertEquals("16", doc.documentElement.getAttribute("height"))
            assertTrue("empty SVG", doc.documentElement.childNodes.length > 0)
            true
        }
        assertNotNull("missing /icons/sigo.svg resource", svgText)

        val icon = SigoIcons.SIGO
        if (!java.awt.GraphicsEnvironment.isHeadless()) {
            assertEquals(16, icon.iconWidth)
            assertEquals(16, icon.iconHeight)
            val image = java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_ARGB)
            image.createGraphics().also { icon.paintIcon(null, it, 0, 0) }.dispose()
            assertTrue("the icon painted nothing", (0 until 16).any { x -> (0 until 16).any { y -> image.getRGB(x, y) ushr 24 != 0 } })
        }
    }

    fun testAddsADebugConfiguration() {
        val dir = FileUtil.createTempDirectory("sigo-wizard", null).toPath().resolve("my-blinky")
        val settings = SigoProjectCreator.addDebugConfiguration(project, dir)
        val config = settings.configuration as dev.sigo.plugin.run.SigoRunConfiguration
        assertEquals(dev.sigo.plugin.run.SigoRunKind.DEBUG, config.kind)
        assertEquals(dir.toString(), config.options.workDir)
        assertTrue(config.options.useActiveTarget)
        assertTrue(config.options.programmer.isNullOrEmpty())
        assertEquals("Debug my-blinky", config.name)
        val runManager = com.intellij.execution.RunManager.getInstance(project)
        assertSame(settings, runManager.selectedConfiguration)
        runManager.removeConfiguration(settings)
    }

    fun testCreatesABuildableProject() {
        sigoc ?: return
        val panel = SigoNewProjectPanel(testRootDisposable)
        PlatformTestUtil.waitWithEventsDispatching("sigoc targets", { !panel.loading }, 120)
        assertEquals("Choose the target CPU", panel.validate()?.message)
        assertTrue(panel.selectCpu("rp2350"))
        assertNull(panel.validate()?.message, panel.validate())
        val settings = panel.settings
        assertEquals("pkg.si-go.dev/chip/platform/raspberrypi/rp2350", settings.platformPackage)
        assertTrue(settings.hardFloat)

        val dir = FileUtil.createTempDirectory("sigo-wizard", null).toPath().resolve("my-blinky")
        SigoProjectCreator.writeFiles(dir, settings)
        SigoProjectCreator.initModule(dir, settings, EmptyProgressIndicator())
        val goMod = Files.readString(dir.resolve("go.mod"))
        assertTrue(goMod, goMod.startsWith("module my-blinky\n"))
        assertTrue(goMod, Regex("""(?m)^require pkg\.si-go\.dev/chip v\S+$""").containsMatchIn(goMod))

        val build = CapturingProcessHandler(Sigoc.commandLine(dir, "build", "target.yaml").withEnvironment("GOWORK", "off"))
            .runProcess(10 * 60_000)
        assertEquals(build.stdout + build.stderr, 0, build.exitCode)
        assertTrue(Files.isRegularFile(dir.resolve("build/my-blinky.elf")))
    }

    fun testCreatesBuildableBoardProjects() {
        sigoc ?: return
        val panel = SigoNewProjectPanel(testRootDisposable)
        PlatformTestUtil.waitWithEventsDispatching("sigoc boards", { !panel.loading }, 120)
        assertTrue(panel.boards.size.toString(), panel.boards.size >= 2)

        // A board with an LED: main.go blinks it.
        assertTrue(panel.selectBoard("pkg.si-go.dev/board/raspberrypi/pico2"))
        assertNull(panel.validate()?.message, panel.validate())
        val pico2 = panel.settings
        assertEquals("rp2350", pico2.cpu)
        assertEquals("LED", pico2.led)
        assertEquals("pkg.si-go.dev/chip/platform/raspberrypi/rp2350/hal/pin", pico2.pinPackage)
        assertEquals("", pico2.programmer)
        buildProject(pico2, "pico2-blinky")

        // The GIGA: several CPUs, the first chosen; its usual programmer; and
        // a board package that doesn't import the platform package itself.
        assertTrue(panel.selectBoard("pkg.si-go.dev/board/arduino/gigar1wifi"))
        val giga = panel.settings
        assertEquals("stm32h747xi-cm7", giga.cpu)
        assertEquals("dfu", giga.programmer)
        assertTrue(panel.selectCpu("stm32h747xi-cm4"))
        assertFalse(panel.selectCpu("rp2350"))
        assertEquals("stm32h747xi-cm4", panel.settings.cpu)
        assertTrue(panel.selectCpu("stm32h747xi-cm7"))
        buildProject(panel.settings, "giga-blinky")
    }

    fun testOffersAndBuildsCoreModes() {
        sigoc ?: return
        val panel = SigoNewProjectPanel(testRootDisposable)
        PlatformTestUtil.waitWithEventsDispatching("sigoc targets", { !panel.loading }, 120)
        fun modes(cpu: String): List<CoreMode> {
            assertTrue(cpu, panel.selectCpu(cpu))
            return panel.coreModes
        }
        assertEquals(emptyList<CoreMode>(), modes("atsamd21e15a"))
        assertEquals(listOf(CoreMode.SMP, CoreMode.SINGLE), modes("esp32s3"))
        assertEquals(listOf(CoreMode.SMP, CoreMode.SINGLE), modes("rp2040"))
        assertEquals(listOf(CoreMode.SMP, CoreMode.SINGLE, CoreMode.AMP), modes("rp2350"))
        assertEquals(listOf(CoreMode.SINGLE, CoreMode.AMP), modes("stm32h747xi-cm7"))
        assertEquals(listOf(CoreMode.SINGLE, CoreMode.AMP), modes("stm32h747xi-cm4"))

        // One core: nosmp. And a single-core CPU's one core is its default build.
        assertTrue(panel.selectCpu("rp2040"))
        assertEquals(CoreMode.SMP, panel.settings.coreMode)
        assertTrue(panel.selectCoreMode(CoreMode.SINGLE))
        val single = panel.settings
        assertTrue(SigoProjectTemplate.targetYaml(single, "x").contains("tags: [nosmp]"))
        assertTrue(panel.selectCpu("stm32h747xi-cm7"))
        assertTrue(panel.selectCoreMode(CoreMode.SINGLE))
        assertEquals(CoreMode.SMP, panel.settings.coreMode)
        buildProject(single, "one-core", board = false)

        // AMP: a program per core, merged into one image.
        assertTrue(panel.selectCpu("stm32h747xi-cm4"))
        assertTrue(panel.selectCoreMode(CoreMode.AMP))
        assertFalse("the cores' architectures are the RP2350's alone", panel.selectCoreArch(1, "rp2350"))
        val h7 = panel.settings
        assertEquals(listOf("cm7", "cm4"), h7.amp?.cores?.map { it.name })
        assertEquals("cm7/main.go", SigoProjectTemplate.mainFile(h7))
        buildProject(h7, "amp-h747", board = false).let { dir ->
            for (core in listOf("cm7", "cm4")) assertTrue(core, Files.isRegularFile(dir.resolve("build/$core.elf")))
        }

        // The RP2350: each core Arm or RISC-V, defaulting to the target CPU's.
        assertTrue(panel.selectCpu("rp2350-riscv"))
        assertTrue(panel.selectCoreMode(CoreMode.AMP))
        assertEquals(listOf("rp2350-riscv", "rp2350-riscv"), panel.settings.amp?.cores?.map { it.cpu })
        for (cpu0 in listOf("rp2350", "rp2350-riscv")) for (cpu1 in listOf("rp2350", "rp2350-riscv")) {
            // Core 0's architecture is its own choice, whatever the target CPU.
            assertTrue(panel.selectCpu(if (cpu0 == "rp2350") "rp2350-riscv" else "rp2350"))
            assertTrue(panel.selectCoreMode(CoreMode.AMP))
            assertTrue(panel.selectCoreArch(0, cpu0))
            assertTrue(panel.selectCoreArch(1, cpu1))
            val settings = panel.settings
            assertEquals(listOf(cpu0, cpu1), settings.amp?.cores?.map { it.cpu })
            val files = SigoProjectTemplate.files(settings, "x")
            val launch = if (cpu1 == "rp2350") "LaunchCore1ARMImage(0x10080000)" else "LaunchCore1RISCVImage(0x10080000)"
            assertTrue(files.getValue("core0/main.go"), files.getValue("core0/main.go").contains(launch))
            val yaml = files.getValue("target.yaml")
            assertTrue(yaml, yaml.contains("cpu: $cpu0\n") && yaml.contains("cpu: $cpu1\n"))
            val dir = buildProject(settings, "amp-${cpu0.replace('-', '_')}-${cpu1.replace('-', '_')}", board = false)
            for (core in listOf("core0", "core1")) assertTrue(core, Files.isRegularFile(dir.resolve("build/$core.elf")))
        }

        // AMP on a board: core 0 blinks its LED.
        assertTrue(panel.selectBoard("pkg.si-go.dev/board/arduino/gigar1wifi"))
        assertTrue(panel.selectCoreMode(CoreMode.AMP))
        val giga = panel.settings
        assertTrue(SigoProjectTemplate.files(giga, "x").getValue("cm7/main.go").contains("BootCM4()"))
        buildProject(giga, "amp-giga", board = true)
    }

    fun testUSBSerial() {
        sigoc ?: return
        val panel = SigoNewProjectPanel(testRootDisposable)
        PlatformTestUtil.waitWithEventsDispatching("sigoc boards", { !panel.loading }, 120)
        // No board: nothing to start USB with.
        assertTrue(panel.selectCpu("rp2350"))
        assertFalse(panel.usbSerialOffered)
        assertFalse(panel.settings.usbSerial)

        // On by default where the board has it.
        assertTrue(panel.selectBoard("pkg.si-go.dev/board/raspberrypi/pico2"))
        assertTrue(panel.usbSerialOffered)
        val pico = panel.settings
        assertTrue(pico.usbSerial)
        val main = SigoProjectTemplate.mainGo(pico)
        assertTrue(main, main.contains("board.ConfigureUSBSerial(usbRx[:], usbTx[:])") && main.contains("os.Stderr = &board.USBSerial"))
        val dir = buildProject(pico, "pico-usb")
        // The GDB stub joins the program's USB device.
        val stub = CapturingProcessHandler(
            Sigoc.commandLine(dir, "build", "--tags", "gdbstub", "target.yaml").withEnvironment("GOWORK", "off")
        ).runProcess(10 * 60_000)
        assertEquals(stub.stdout + stub.stderr, 0, stub.exitCode)
        // RISC-V core 0 on the same board.
        assertTrue(panel.selectCpu("rp2350-riscv"))
        assertTrue(panel.settings.usbSerial)
        buildProject(panel.settings, "pico-usb-riscv")

        // Unchecked: the plain blinky.
        panel.setUSBSerial(false)
        assertFalse(panel.settings.usbSerial)
        assertFalse(SigoProjectTemplate.mainGo(panel.settings).contains("USBSerial"))
        panel.setUSBSerial(true)

        // The GIGA: only the Cortex-M7 drives its USB port.
        assertTrue(panel.selectBoard("pkg.si-go.dev/board/arduino/gigar1wifi"))
        assertTrue(panel.usbSerialOffered)
        assertTrue(panel.selectCpu("stm32h747xi-cm4"))
        assertFalse(panel.usbSerialOffered)
        assertTrue(panel.selectCoreMode(CoreMode.AMP))
        assertTrue("AMP: core 0 is the CM7", panel.usbSerialOffered)
        val giga = panel.settings
        val files = SigoProjectTemplate.files(giga, "x")
        assertTrue(files.getValue("cm7/main.go").contains("board.ConfigureUSBSerial"))
        assertFalse(files.getValue("cm4/main.go").contains("USBSerial"))
        buildProject(giga, "giga-amp-usb")
    }

    private fun buildProject(settings: dev.sigo.plugin.project.wizard.SigoNewProjectSettings, name: String, board: Boolean = true): java.nio.file.Path {
        val dir = FileUtil.createTempDirectory("sigo-wizard", null).toPath().resolve(name)
        SigoProjectCreator.writeFiles(dir, settings)
        SigoProjectCreator.initModule(dir, settings, EmptyProgressIndicator())
        val goMod = Files.readString(dir.resolve("go.mod"))
        if (board) assertTrue(goMod, Regex("""(?m)^\s*pkg\.si-go\.dev/board v\S+$""").containsMatchIn(goMod))
        val build = CapturingProcessHandler(Sigoc.commandLine(dir, "build", "target.yaml").withEnvironment("GOWORK", "off"))
            .runProcess(10 * 60_000)
        assertEquals(build.stdout + build.stderr, 0, build.exitCode)
        assertTrue(Files.isRegularFile(dir.resolve("build/$name.elf")))
        return dir
    }
}
