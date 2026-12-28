package dev.sigo.plugin

import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.testframework.sm.runner.GeneralIdBasedToSMTRunnerEventsConvertor
import com.intellij.execution.testframework.sm.runner.SMTestProxy
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.sigo.plugin.run.SigoCommand
import dev.sigo.plugin.run.SigoRunConfiguration
import dev.sigo.plugin.run.SigoRunConfigurationType
import dev.sigo.plugin.run.SigoRunKind
import dev.sigo.plugin.run.SigoRunOptions
import dev.sigo.plugin.run.SigoTestConsoleProperties
import dev.sigo.plugin.run.SigoTestEventsConverter
import dev.sigo.plugin.target.SigoTarget

class SigoRunTest : BasePlatformTestCase() {
    private fun options(kind: SigoRunKind, setup: SigoRunOptions.() -> Unit = {}) =
        SigoRunOptions().apply { this.kind = kind.id; setup() }

    fun testFlashUsesTheActiveTargetAndTheToolbarDevice() {
        val active = SigoTarget(configFile = "/p/target.yaml", core = "cm7")
        assertEquals(
            listOf("flash", "--json", "--no-tui", "/p/target.yaml", "--core", "cm7", "--device-id", "602001721"),
            SigoCommand.args(SigoRunKind.FLASH, options(SigoRunKind.FLASH), active, "602001721"),
        )
    }

    fun testFlashOptions() {
        val o = options(SigoRunKind.FLASH) {
            useActiveTarget = false
            cpu = "rp2040"
            float = "softfp"
            opt = "s"
            debugInfo = true
            programmer = "uf2"
            deviceId = "/media/RPI-RP2"
            erase = "chip"
            verify = false
            extraArgs = "--size -D FOO=\"a b\""
            packages = "./cmd/blink"
        }
        assertEquals(
            listOf(
                "flash", "--json", "--no-tui", "--cpu", "rp2040", "--float", "softfp", "-O", "s", "-g",
                "-p", "uf2", "--device-id", "/media/RPI-RP2", "--erase", "chip", "--verify=false",
                "--size", "-D", "FOO=a b", "./cmd/blink",
            ),
            SigoCommand.args(SigoRunKind.FLASH, o, null, "ignored"),
        )
    }

    fun testDebugArgs() {
        val o = options(SigoRunKind.DEBUG) {
            programmer = "usb-stub"
            remote = " 127.0.0.1:2331 "
            goroutines = false
            extraArgs = "--speed 1000"
            packages = "./cmd/blink"
        }
        assertEquals(
            listOf(
                "/p/target.yaml", "--core", "cm7", "-p", "usb-stub", "--device-id", "602001721",
                "--remote", "127.0.0.1:2331", "--no-goroutines", "--speed", "1000", "./cmd/blink",
            ),
            SigoCommand.debugArgs(SigoRunKind.DEBUG, o, SigoTarget(configFile = "/p/target.yaml", core = "cm7"), "602001721"),
        )
    }

    fun testFlashDebugsWithItsTargetAndDevice() {
        // A flash-only programmer and flash flags don't reach the debugger.
        val o = options(SigoRunKind.FLASH) { programmer = "uf2"; extraArgs = "--size"; erase = "chip" }
        assertEquals(
            listOf("/p/target.yaml", "--device-id", "E6614103"),
            SigoCommand.debugArgs(SigoRunKind.FLASH, o, SigoTarget(configFile = "/p/target.yaml"), "E6614103"),
        )
        o.programmer = "jlink"
        assertEquals(
            listOf("/p/target.yaml", "-p", "jlink", "--device-id", "E6614103"),
            SigoCommand.debugArgs(SigoRunKind.FLASH, o, SigoTarget(configFile = "/p/target.yaml"), "E6614103"),
        )
    }

    fun testPackageFromTheTargetYaml() {
        val dir = java.nio.file.Files.createTempDirectory("sigo-pkg")
        val yaml = dir.resolve("target.yaml")
        java.nio.file.Files.writeString(yaml, "cpu: stm32h750vb\n")
        val target = SigoTarget(configFile = yaml.toString())
        val o = options(SigoRunKind.DEBUG)

        // No Go files beside it (configs/dev.yaml): left to sigoc.
        assertEquals(emptyList<String>(), SigoCommand.packageArgs(o, target))

        // Beside the program: its directory.
        java.nio.file.Files.writeString(dir.resolve("main.go"), "package main\n")
        assertEquals(listOf(dir.toString()), SigoCommand.packageArgs(o, target))
        assertEquals(dir.toString(), SigoCommand.debugArgs(SigoRunKind.DEBUG, o, target, null).last())

        // The status bar's debugger is used over the configuration's backend.
        o.programmer = "openocd"
        val args = SigoCommand.debugArgs(SigoRunKind.DEBUG, o, target, null, debugger = "probe-rs")
        assertEquals("probe-rs", args[args.indexOf("-p") + 1])
        assertEquals(1, args.count { it == "-p" })
        assertEquals(dir.toString(), SigoCommand.args(SigoRunKind.FLASH, options(SigoRunKind.FLASH), target, null).last())

        // A package key: sigoc resolves it.
        java.nio.file.Files.writeString(yaml, "cpu: stm32h750vb\npackage: ./cmd/app\n")
        assertEquals(emptyList<String>(), SigoCommand.packageArgs(o, target))

        // A multi-core target: each core names its package.
        java.nio.file.Files.writeString(yaml, "float: hardfp\ncores:\n  - name: cm7\n    package: .\n  - name: cm4\n    package: ./cm4\n")
        assertEquals(emptyList<String>(), SigoCommand.packageArgs(o, target))

        // The configuration's package wins.
        o.packages = "./other"
        assertEquals(listOf("./other"), SigoCommand.packageArgs(o, target))
    }

    fun testBuildHasNoFlashFlags() {
        val o = options(SigoRunKind.BUILD) { programmer = "jlink"; verify = false }
        assertEquals(
            listOf("build", "--json", "--no-tui", "/p/target.yaml"),
            SigoCommand.args(SigoRunKind.BUILD, o, SigoTarget(configFile = "/p/target.yaml"), "602001721"),
        )
    }

    fun testGcFlagAcrossRunKinds() {
        val active = SigoTarget(configFile = "/p/target.yaml")

        val buildOpts = options(SigoRunKind.BUILD) { gc = "none" }
        assertEquals(
            listOf("build", "--json", "--no-tui", "/p/target.yaml", "--gc", "none"),
            SigoCommand.args(SigoRunKind.BUILD, buildOpts, active, null),
        )

        val flashOpts = options(SigoRunKind.FLASH) { gc = "none" }
        assertEquals(
            listOf("flash", "--json", "--no-tui", "/p/target.yaml", "--gc", "none"),
            SigoCommand.args(SigoRunKind.FLASH, flashOpts, active, null),
        )
        assertEquals(
            listOf("/p/target.yaml", "--gc", "none"),
            SigoCommand.debugArgs(SigoRunKind.FLASH, flashOpts, active, null),
        )

        val debugOpts = options(SigoRunKind.DEBUG) { gc = "default" }
        assertEquals(
            listOf("/p/target.yaml", "--gc", "default"),
            SigoCommand.debugArgs(SigoRunKind.DEBUG, debugOpts, active, null),
        )

        val testOpts = options(SigoRunKind.TEST) { useActiveTarget = false; gc = "none" }
        assertEquals(
            listOf("test", "--json", "--no-tui", "--gc", "none"),
            SigoCommand.args(SigoRunKind.TEST, testOpts, active, null),
        )
    }

    fun testSafetyFlagAcrossRunKinds() {
        val active = SigoTarget(configFile = "/p/target.yaml")

        val buildOpts = options(SigoRunKind.BUILD) { safety = "strict" }
        assertEquals(
            listOf("build", "--json", "--no-tui", "/p/target.yaml", "--safety", "strict"),
            SigoCommand.args(SigoRunKind.BUILD, buildOpts, active, null),
        )

        val flashOpts = options(SigoRunKind.FLASH) { safety = "check" }
        assertEquals(
            listOf("flash", "--json", "--no-tui", "/p/target.yaml", "--safety", "check"),
            SigoCommand.args(SigoRunKind.FLASH, flashOpts, active, null),
        )
        assertEquals(
            listOf("/p/target.yaml", "--safety", "check"),
            SigoCommand.debugArgs(SigoRunKind.FLASH, flashOpts, active, null),
        )

        val testOpts = options(SigoRunKind.TEST) { useActiveTarget = false; safety = "strict" }
        assertEquals(
            listOf("test", "--json", "--no-tui", "--safety", "strict"),
            SigoCommand.args(SigoRunKind.TEST, testOpts, active, null),
        )
    }

    /** Tests run in QEMU by default, so no target, programmer or device. */
    fun testTestsDefaultToQemu() {
        val o = options(SigoRunKind.TEST) { useActiveTarget = false; runPattern = "^TestAdd$"; short = true }
        assertEquals(
            listOf("test", "--json", "--no-tui", "--run", "^TestAdd$", "--short"),
            SigoCommand.args(SigoRunKind.TEST, o, SigoTarget(configFile = "/p/target.yaml"), "602001721"),
        )
    }

    fun testTestsOnHardware() {
        val o = options(SigoRunKind.TEST) { useActiveTarget = true; timeout = "5m" }
        assertEquals(
            listOf("test", "--json", "--no-tui", "--config", "/p/target.yaml", "--probe", "602001721", "--timeout", "5m"),
            SigoCommand.args(SigoRunKind.TEST, o, SigoTarget(configFile = "/p/target.yaml", core = "cm7"), "602001721"),
        )
    }

    /** Real `sigoc test --json` output becomes a package suite with tests and subtests. */
    fun testTestEventsBuildTheTree() {
        val type = SigoRunConfigurationType.getInstance()
        val config = type.test.createTemplateConfiguration(project) as SigoRunConfiguration
        val properties = SigoTestConsoleProperties(config, DefaultRunExecutor.getRunExecutorInstance())
        val root = SMTestProxy.SMRootTestProxy()
        val processor = GeneralIdBasedToSMTRunnerEventsConvertor(project, root, "SiGo")
        val converter = SigoTestEventsConverter("SiGo", properties)
        converter.setProcessor(processor)
        processor.onStartTesting()
        converter.onStartTesting()
        val lines = javaClass.getResourceAsStream("/sigoc-test.jsonl")!!.bufferedReader().readLines()
        for (line in lines) converter.process(line + "\n", ProcessOutputTypes.STDOUT)
        converter.flushBufferOnProcessTermination(1)
        processor.onFinishTesting()

        fun describe(p: SMTestProxy, depth: Int = 0): List<String> {
            val state = when {
                p.isIgnored -> "skip"
                p.isDefect -> "fail"
                p.isPassed -> "pass"
                else -> "?"
            }
            val self = if (depth == 0) emptyList() else listOf("  ".repeat(depth - 1) + "${p.name} $state")
            return self + p.children.flatMap { describe(it, depth + 1) }
        }
        assertEquals(
            listOf(
                "example.com/tmod/calc fail",
                "  TestAdd pass",
                "  TestFails fail",
                "  TestSkip skip",
                "  TestSub fail",
                "    one pass",
                "    two fail",
            ).joinToString("\n"),
            describe(root).joinToString("\n"),
        )
        val fails = root.children.single().children.first { it.name == "TestFails" }
        assertTrue(fails.locationUrl, fails.locationUrl!!.endsWith("/work/tmod/calc#TestFails"))
        val two = root.children.single().children.first { it.name == "TestSub" }.children.first { it.name == "two" }
        assertEquals("sigo_qn:///work/tmod/calc#TestSub/two", two.locationUrl)
    }
}
