package dev.sigo.plugin

import com.goide.project.GoBuildTargetSettings
import com.goide.project.GoModuleSettings
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.sigo.plugin.project.GoIntegration
import dev.sigo.plugin.project.SdkContext
import dev.sigo.plugin.project.SdkMode
import dev.sigo.plugin.project.SigoFileClassifier
import dev.sigo.plugin.project.SigoProjectService
import dev.sigo.plugin.project.SigoTargetInference
import dev.sigo.plugin.sigoc.BoardSummary
import dev.sigo.plugin.sigoc.CoreInfo
import dev.sigo.plugin.sigoc.IdeInfo
import dev.sigo.plugin.sigoc.TargetSummary
import dev.sigo.plugin.target.SigoSdkWidget
import dev.sigo.plugin.target.SigoTarget
import java.nio.file.Files
import java.nio.file.Path

class SigoEditorContextTest : BasePlatformTestCase() {
    private lateinit var tempDir: Path

    override fun setUp() {
        super.setUp()
        tempDir = FileUtil.createTempDirectory("sigo-context-test", null).toPath()
    }

    override fun tearDown() {
        try {
            val svc = SigoProjectService.getInstance(project)
            svc.resetDoctorCheck()
            svc.loadState(SigoProjectService.State())
            val defaults = GoBuildTargetSettings()
            GoIntegration.setBuildTarget(project, emptyList(), defaults.os, defaults.arch)
            FileUtil.delete(tempDir)
        } finally {
            super.tearDown()
        }
    }

    fun testClassifiesMixedWorkspaceFiles() {
        // Replicate a real multi-repo workspace like sigo + chip + board + drivers + go-mlir + sigo-site.
        val sigoRepo = tempDir.resolve("sigo")
        write(sigoRepo.resolve("go.mod"), "module pkg.si-go.dev/sigo\n\ngo 1.26.0\n\nrequire pkg.si-go.dev/go-mlir v0.0.0\n")
        val builderGo = write(sigoRepo.resolve("builder/build.go"), "package builder\n")
        val cmdGo = write(sigoRepo.resolve("cmd/sigoc/main.go"), "package main\n")
        write(sigoRepo.resolve("src/index.yaml"), "packages: []\n")
        val runtimeGo = write(sigoRepo.resolve("src/runtime/chan.go"), "package runtime\n")
        write(sigoRepo.resolve("examples/go.mod"), "module examples\n\nrequire pkg.si-go.dev/chip v0.1.0\n")
        val exampleHelperGo = write(sigoRepo.resolve("examples/internal/helper/helper.go"), "package helper\n")
        write(sigoRepo.resolve("examples/blinky/target.yaml"), "cpu: rp2350\n")
        val blinkyGo = write(sigoRepo.resolve("examples/blinky/main.go"), "package main\n")
        val blinkyTarget = sigoRepo.resolve("examples/blinky/target.yaml")

        val chipRepo = tempDir.resolve("chip")
        write(chipRepo.resolve("go.mod"), "module pkg.si-go.dev/chip\n\ngo 1.22.0\n")
        val chipGo = write(chipRepo.resolve("arm/cortexm/reg.go"), "package cortexm\n")
        val chipAsm = write(chipRepo.resolve("arm/cortexm/goroutine.S"), ".syntax unified\n")
        val hostAsm = write(sigoRepo.resolve("builder/stub_amd64.s"), "TEXT ·foo(SB),$0\n")

        val boardRepo = tempDir.resolve("board")
        write(boardRepo.resolve("go.mod"), "module pkg.si-go.dev/board\n\nrequire pkg.si-go.dev/chip v0.1.0\n")
        val boardGo = write(boardRepo.resolve("arduino/giga/board.go"), "package giga\n")

        val driversRepo = tempDir.resolve("drivers")
        write(driversRepo.resolve("go.mod"), "module pkg.si-go.dev/drivers\n\nrequire pkg.si-go.dev/chip v0.1.0\n")
        val driverGo = write(driversRepo.resolve("display/st7789.go"), "package display\n")

        val goMlirRepo = tempDir.resolve("go-mlir")
        write(goMlirRepo.resolve("go.mod"), "module pkg.si-go.dev/go-mlir\n\ngo 1.24.0\n")
        val mlirGo = write(goMlirRepo.resolve("mlir/context.go"), "package mlir\n")

        val siteRepo = tempDir.resolve("sigo-site")
        val tsFile = write(siteRepo.resolve("src/app/app.ts"), "export class App {}\n")
        val readme = write(sigoRepo.resolve("README.md"), "# SiGo\n")

        val sdkRoot = tempDir.resolve("sigo-sdk-root")
        val sdkFile = write(sdkRoot.resolve("src/runtime/slice.go"), "package runtime\n")
        val hostRoot = tempDir.resolve("host-go-root")
        val hostFile = write(hostRoot.resolve("src/path/filepath/path.go"), "package filepath\n")

        // Host Go files
        assertEquals(SdkContext.HOST, classify(builderGo, sdkRoot, hostRoot))
        assertEquals(SdkContext.HOST, classify(cmdGo, sdkRoot, hostRoot))
        assertEquals(SdkContext.HOST, classify(mlirGo, sdkRoot, hostRoot))
        assertEquals(SdkContext.HOST, classify(sigoRepo.resolve("go.mod"), sdkRoot, hostRoot))
        assertEquals(SdkContext.HOST, classify(hostFile, sdkRoot, hostRoot))
        assertEquals(SdkContext.HOST, classify(hostAsm, sdkRoot, hostRoot))

        // SiGo bare-metal files
        assertEquals(SdkContext.SIGO, classify(runtimeGo, sdkRoot, hostRoot))
        assertEquals(SdkContext.SIGO, classify(blinkyGo, sdkRoot, hostRoot))
        assertEquals(SdkContext.SIGO, classify(blinkyTarget, sdkRoot, hostRoot))
        assertEquals(SdkContext.SIGO, classify(exampleHelperGo, sdkRoot, hostRoot))
        assertEquals(SdkContext.SIGO, classify(sigoRepo.resolve("examples/go.mod"), sdkRoot, hostRoot))
        assertEquals(SdkContext.SIGO, classify(chipGo, sdkRoot, hostRoot))
        assertEquals(SdkContext.SIGO, classify(chipAsm, sdkRoot, hostRoot))
        assertEquals(SdkContext.SIGO, classify(boardGo, sdkRoot, hostRoot))
        assertEquals(SdkContext.SIGO, classify(driverGo, sdkRoot, hostRoot))
        assertEquals(SdkContext.SIGO, classify(sdkFile, sdkRoot, hostRoot))

        // Non-Go files must return null so they don't trigger SDK flips.
        assertNull(classify(tsFile, sdkRoot, hostRoot))
        assertNull(classify(readme, sdkRoot, hostRoot))

        // Nearest target.yaml detection and inferred package paths
        assertEquals(blinkyTarget.toAbsolutePath().normalize(), classifyWithTarget(blinkyGo, sdkRoot, hostRoot)?.targetFile)
        assertEquals(blinkyTarget.toAbsolutePath().normalize(), classifyWithTarget(blinkyTarget, sdkRoot, hostRoot)?.targetFile)
        assertNull(classifyWithTarget(chipGo, sdkRoot, hostRoot)?.targetFile)
        assertEquals("pkg.si-go.dev/chip/arm/cortexm", classifyWithTarget(chipGo, sdkRoot, hostRoot)?.packagePath)
        assertEquals("pkg.si-go.dev/chip/arm/cortexm", classifyWithTarget(chipAsm, sdkRoot, hostRoot)?.packagePath)
        assertEquals("pkg.si-go.dev/board/arduino/giga", classifyWithTarget(boardGo, sdkRoot, hostRoot)?.packagePath)
        assertEquals("runtime", classifyWithTarget(runtimeGo, sdkRoot, hostRoot)?.packagePath)
        assertEquals("runtime", classifyWithTarget(sdkFile, sdkRoot, hostRoot)?.packagePath)
        assertNull(classifyWithTarget(runtimeGo, sdkRoot, hostRoot)?.targetFile)
        assertNull(classifyWithTarget(builderGo, sdkRoot, hostRoot)?.targetFile)
    }

    fun testInfersTargetFromPackagePathAndActivatesFromCache() {
        val targets = listOf(
            TargetSummary(
                cpu = "atsamd21g18a",
                series = "ATSAMD21",
                arch = "thumb",
                core = "cortex-m0plus",
                fpu = "none",
                flashBytes = 256 * 1024,
                platformPackage = "pkg.si-go.dev/chip/arm/cortexm/platform/microchip/atsamd21",
            ),
            TargetSummary(
                cpu = "stm32h750vb",
                series = "STM32H7x3",
                arch = "thumb2",
                core = "cortex-m7",
                fpu = "fpv5-d16",
                flashBytes = 128 * 1024,
                platformPackage = "pkg.si-go.dev/chip/arm/cortexm/platform/st/stm32h7x3",
            ),
            TargetSummary(
                cpu = "stm32h747xi-cm4",
                series = "STM32H7x7",
                arch = "thumb2",
                core = "cortex-m4",
                fpu = "fpv4-sp-d16",
                flashBytes = 2048 * 1024,
                platformPackage = "pkg.si-go.dev/chip/arm/cortexm/platform/st/stm32h7x7/cm4",
            ),
            TargetSummary(
                cpu = "stm32h747xi",
                series = "STM32H7x7",
                arch = "thumb2",
                core = "cortex-m7",
                fpu = "fpv5-d16",
                flashBytes = 2048 * 1024,
                platformPackage = "pkg.si-go.dev/chip/arm/cortexm/platform/st/stm32h7x7/cm7",
            ),
            TargetSummary(
                cpu = "rp2350",
                series = "RP2350",
                arch = "thumb2",
                core = "cortex-m33",
                fpu = "fpv5-sp-d16",
                flashBytes = 4096 * 1024,
                platformPackage = "pkg.si-go.dev/chip/platform/raspberrypi/rp2350",
            ),
            TargetSummary(
                cpu = "rp2350-riscv",
                series = "RP2350",
                arch = "riscv32",
                core = "hazard3",
                fpu = "none",
                flashBytes = 4096 * 1024,
                platformPackage = "pkg.si-go.dev/chip/platform/raspberrypi/rp2350",
            ),
            TargetSummary(
                cpu = "esp32c3",
                series = "ESP32C3",
                arch = "riscv32",
                core = "generic-rv32",
                fpu = "none",
                flashBytes = 4096 * 1024,
                platformPackage = "pkg.si-go.dev/chip/riscv/platform/espressif/esp32c3",
            ),
            TargetSummary(
                cpu = "esp32s2",
                series = "ESP32S2",
                arch = "xtensa",
                core = "esp32s2",
                fpu = "none",
                flashBytes = 4096 * 1024,
                platformPackage = "pkg.si-go.dev/chip/xtensa/platform/espressif/esp32s2",
            ),
            TargetSummary(
                cpu = "esp32s3",
                series = "ESP32S3",
                arch = "xtensa",
                core = "esp32s3",
                fpu = "fpu",
                flashBytes = 8192 * 1024,
                platformPackage = "pkg.si-go.dev/chip/xtensa/platform/espressif/esp32s3",
            ),
        )
        val boards = listOf(
            BoardSummary(
                boardPackage = "pkg.si-go.dev/board/adafruit/featherm0",
                cpus = listOf("atsamd21g18a"),
            ),
            BoardSummary(
                boardPackage = "pkg.si-go.dev/board/wemos/s2mini",
                cpus = listOf("esp32s2"),
            ),
            BoardSummary(
                boardPackage = "pkg.si-go.dev/board/adafruit/featherrp2350",
                cpus = listOf("rp2350", "rp2350-riscv"),
            ),
        )

        // Architecture runtime packages under chip/
        val armFromXtensa = SigoTargetInference.inferTarget("pkg.si-go.dev/chip/arm/cortexm", "goroutine.S", "esp32s2", targets, boards)
        assertEquals("stm32h747xi", armFromXtensa?.cpu)
        assertEquals("hardfp", armFromXtensa?.float)
        // Already-compatible ARM CPU is kept with no switch
        assertNull(SigoTargetInference.inferTarget("pkg.si-go.dev/chip/arm/cortexm", "goroutine.S", "stm32h750vb", targets, boards))

        // ARMv6-M specific file inside cortexm narrows to cortex-m0plus
        val armv6m = SigoTargetInference.inferTarget("pkg.si-go.dev/chip/arm/cortexm", "constants_armv6m.go", "stm32h750vb", targets, boards)
        assertEquals("atsamd21g18a", armv6m?.cpu)
        assertEquals("softfp", armv6m?.float)

        // RISC-V and Xtensa runtime packages
        assertEquals("esp32c3", SigoTargetInference.inferTarget("pkg.si-go.dev/chip/riscv/rv32", "goroutine.go", "stm32h750vb", targets, boards)?.cpu)
        assertEquals("esp32s3", SigoTargetInference.inferTarget("pkg.si-go.dev/chip/xtensa/lx", "goroutine.go", "stm32h750vb", targets, boards)?.cpu)

        // Shared family package (stm32h7 -> stm32h7x3 / stm32h7x7) and exact cm4 subpackage
        assertNull(SigoTargetInference.inferTarget("pkg.si-go.dev/chip/arm/cortexm/platform/st/stm32h7/hal/adc", "adc.go", "stm32h750vb", targets, boards))
        assertEquals("stm32h747xi", SigoTargetInference.inferTarget("pkg.si-go.dev/chip/arm/cortexm/platform/st/stm32h7/hal/adc", "adc.go", "esp32s2", targets, boards)?.cpu)
        assertEquals("stm32h747xi-cm4", SigoTargetInference.inferTarget("pkg.si-go.dev/chip/arm/cortexm/platform/st/stm32h7x7/cm4/hal/uart", "uart.go", "stm32h750vb", targets, boards)?.cpu)

        // Board packages
        assertEquals("atsamd21g18a", SigoTargetInference.inferTarget("pkg.si-go.dev/board/adafruit/featherm0", "board.go", "stm32h750vb", targets, boards)?.cpu)
        assertEquals("esp32s2", SigoTargetInference.inferTarget("pkg.si-go.dev/board/wemos/s2mini", "board.go", "stm32h750vb", targets, boards)?.cpu)
        assertNull(SigoTargetInference.inferTarget("pkg.si-go.dev/board/adafruit/featherrp2350", "board.go", "rp2350-riscv", targets, boards))

        // Runtime / stdlib: arch-suffixed files infer matching arch; generic files keep current CPU or fall back to default when none is set
        assertEquals("esp32c3", SigoTargetInference.inferTarget("runtime", "extern_riscv.go", "stm32h750vb", targets, boards)?.cpu)
        assertEquals("esp32c3", SigoTargetInference.inferTarget("runtime", "jmpbuf_riscv_fpu.go", "stm32h750vb", targets, boards)?.cpu)
        assertEquals("esp32s3", SigoTargetInference.inferTarget("runtime", "jmpbuf_xtensa.go", "stm32h750vb", targets, boards)?.cpu)
        assertNull(SigoTargetInference.inferTarget("runtime", "scheduler.go", "stm32h750vb", targets, boards))
        assertEquals("rp2350", SigoTargetInference.inferTarget("runtime", "scheduler.go", null, targets, boards)?.cpu)

        // End-to-end cached CPU switch via SigoProjectService.activateInferredTargetForFile
        val hostRoot = createFakeGoSdk(tempDir.resolve("host-go-infer"), "go1.26.0")
        val sigoRoot = createFakeGoSdk(tempDir.resolve("sigo-root-infer"), "go1.26.0")
        Files.writeString(sigoRoot.resolve(".sigo-version"), "nightly\n")

        val svc = SigoProjectService.getInstance(project)
        svc.state.configured = true
        svc.state.sdkRoot = sigoRoot.toString()
        svc.state.hostGoRoot = hostRoot.toString()
        svc.state.userGoRoot = hostRoot.toString()
        svc.setCatalogForTests(targets, boards)
        svc.cacheIdeInfo(
            SigoTarget(cpu = "esp32c3", float = "softfp"),
            IdeInfo(
                sigoc = "nightly",
                sdkRoot = sigoRoot.toString(),
                hostGoRoot = hostRoot.toString(),
                sdkStatus = "ok",
                activeTags = listOf("baremetal", "esp32c3", "riscv32", "riscv"),
                goos = "linux",
                goarch = "riscv",
                cores = listOf(CoreInfo(cpu = "esp32c3")),
            ),
        )
        svc.activateInferredTargetForFile("pkg.si-go.dev/chip/riscv/rv32", "goroutine.S")
        assertEquals(SdkContext.SIGO, svc.activeContext)
        assertEquals("esp32c3", svc.activeCpu)
        assertEquals(listOf("baremetal", "esp32c3", "riscv32", "riscv"), GoIntegration.customTags(module))
    }

    fun testSwitchesActiveTargetBetweenCachedExamplesAndMatchesMultiCore() {
        val hostRoot = createFakeGoSdk(tempDir.resolve("host-go"), "go1.26.0")
        val sigoRoot = createFakeGoSdk(tempDir.resolve("sigo-root"), "go1.26.0")
        Files.writeString(sigoRoot.resolve(".sigo-version"), "nightly\n")

        val stmTarget = write(tempDir.resolve("examples/stm32/target.yaml"), "cpu: stm32h747xi\n")
        val featherTarget = write(tempDir.resolve("examples/feather/target.yaml"), "cpu: atsamd21g18a\n")
        val featherMain = write(tempDir.resolve("examples/feather/main.go"), "package main\n")

        val stmInfo = IdeInfo(
            sigoc = "nightly",
            sdkRoot = sigoRoot.toString(),
            hostGoRoot = hostRoot.toString(),
            sdkStatus = "ok",
            targetConfig = stmTarget.toString(),
            activeTags = listOf("baremetal", "stm32h747xi", "arm"),
            goos = "linux",
            goarch = "arm",
        )
        val featherInfo = IdeInfo(
            sigoc = "nightly",
            sdkRoot = sigoRoot.toString(),
            hostGoRoot = hostRoot.toString(),
            sdkStatus = "ok",
            targetConfig = featherTarget.toString(),
            activeTags = listOf("baremetal", "atsamd21", "cortexm0plus", "arm"),
            goos = "linux",
            goarch = "arm",
            cores = listOf(CoreInfo(name = "", cpu = "atsamd21g18a")),
        )

        val svc = SigoProjectService.getInstance(project)
        svc.state.configured = true
        svc.state.sdkRoot = sigoRoot.toString()
        svc.state.hostGoRoot = hostRoot.toString()
        svc.state.userGoRoot = hostRoot.toString()
        svc.state.configFile = stmTarget.toString()
        svc.state.appliedTags = stmInfo.activeTags.joinToString(" ")
        svc.state.appliedGoos = stmInfo.goos
        svc.state.appliedGoarch = stmInfo.goarch
        svc.cacheIdeInfo(SigoTarget(configFile = stmTarget.toString()), stmInfo)
        svc.cacheIdeInfo(SigoTarget(configFile = featherTarget.toString()), featherInfo)

        // Focusing a file under examples/feather switches activeTarget, CPU, and build tags immediately from cache.
        svc.activateTargetForFile(featherTarget, featherMain)
        assertEquals(featherTarget.toAbsolutePath().normalize().toString(), svc.activeTarget?.configFile)
        assertEquals("atsamd21g18a", svc.activeCpu)
        assertEquals(listOf("baremetal", "atsamd21", "cortexm0plus", "arm"), GoIntegration.customTags(module))
        val sdkWidget = SigoSdkWidget(project)
        assertEquals("SDK: Auto (SiGo · atsamd21g18a)", sdkWidget.getText())

        // Switching to Host Go hides the CPU indicator.
        svc.applyContext(SdkContext.HOST)
        assertEquals("SDK: Auto (Go)", sdkWidget.getText())
        svc.sdkMode = SdkMode.GO
        assertEquals("SDK: Go", sdkWidget.getText())
        svc.sdkMode = SdkMode.SIGO
        assertEquals("SDK: SiGo (atsamd21g18a)", sdkWidget.getText())
        svc.sdkMode = SdkMode.AUTO

        // Multi-core AMP core matching selects cm4 vs cm7 by focused file path.
        val ampDir = tempDir.resolve("examples/dual")
        val ampTarget = ampDir.resolve("target.yaml")
        val ampInfo = IdeInfo(
            targetConfig = ampTarget.toString(),
            core = "cm7",
            cores = listOf(
                CoreInfo(name = "cm7", packageDir = "./cm7"),
                CoreInfo(name = "cm4", packageDir = "./cm4"),
            ),
        )
        assertEquals("cm4", SigoProjectService.matchingCore(ampInfo, ampDir.resolve("cm4/main.go")))
        assertEquals("cm7", SigoProjectService.matchingCore(ampInfo, ampDir.resolve("cm7/sub/util.go")))
        assertNull(SigoProjectService.matchingCore(ampInfo, ampDir.resolve("shared/common.go")))

        // Sibling module target outside projectDir shows parent/target.yaml instead of bare target.yaml.
        val siblingTarget = SigoTarget(configFile = "/work/sigo-arduino-giga-r1-example/target.yaml")
        assertEquals("sigo-arduino-giga-r1-example/target.yaml", siblingTarget.label(Path.of("/work/sigo")))
    }

    fun testGoModCommentDoesNotFalselyClassifyAsSigo() {
        assertFalse(SigoFileClassifier.isSigoGoModText("module example.com/tool\n// pkg.si-go.dev/chip\n"))
        assertFalse(SigoFileClassifier.isSigoGoModText("module pkg.si-go.dev/sigo\n"))
        assertTrue(SigoFileClassifier.isSigoGoModText("module example.com/fw\nrequire pkg.si-go.dev/chip v0.1.0\n"))
        assertTrue(SigoFileClassifier.isSigoGoModText("module pkg.si-go.dev/drivers\n"))
    }

    fun testApplyContextSwitchesSdkAndBuildTargetBetweenSigoAndHost() {
        val hostRoot = createFakeGoSdk(tempDir.resolve("host-go"), "go1.26.0")
        val sigoRoot = createFakeGoSdk(tempDir.resolve("sigo-root"), "go1.26.0")
        Files.writeString(sigoRoot.resolve(".sigo-version"), "nightly\n")

        val svc = SigoProjectService.getInstance(project)
        val defaults = GoBuildTargetSettings()
        svc.state.configured = true
        svc.state.sdkRoot = sigoRoot.toString()
        svc.state.hostGoRoot = hostRoot.toString()
        svc.state.userGoRoot = hostRoot.toString()
        svc.state.appliedTags = "baremetal arm stm32h7"
        svc.state.appliedGoos = "linux"
        svc.state.appliedGoarch = "arm"
        svc.state.userTags = ""
        svc.state.userGoos = defaults.os
        svc.state.userGoarch = defaults.arch

        // Switch to SiGo context
        svc.applyContext(SdkContext.SIGO)
        assertEquals(SdkContext.SIGO, svc.activeContext)
        assertEquals(sigoRoot.toRealPath(), Path.of(GoIntegration.sdkHome(project)!!).toRealPath())
        assertEquals(listOf("baremetal", "arm", "stm32h7"), GoIntegration.customTags(module))
        assertEquals("linux" to "arm", GoIntegration.osArch(module))

        // Switch to Host context
        svc.applyContext(SdkContext.HOST)
        assertEquals(SdkContext.HOST, svc.activeContext)
        assertEquals(hostRoot.toRealPath(), Path.of(GoIntegration.sdkHome(project)!!).toRealPath())
        assertEquals(emptyList<String>(), GoIntegration.customTags(module))
        assertEquals(defaults.os to defaults.arch, GoIntegration.osArch(module))

        // Switch back to SiGo context
        svc.applyContext(SdkContext.SIGO)
        assertEquals(SdkContext.SIGO, svc.activeContext)
        assertEquals(sigoRoot.toRealPath(), Path.of(GoIntegration.sdkHome(project)!!).toRealPath())
        assertEquals(listOf("baremetal", "arm", "stm32h7"), GoIntegration.customTags(module))
        assertEquals("linux" to "arm", GoIntegration.osArch(module))
        assertEquals(defaults.cgo, GoModuleSettings.getInstance(module).buildTargetSettings.cgo)

        // Status bar SDK mode overrides: Auto | Go | SiGo
        val widget = SigoSdkWidget(project)
        assertEquals("SDK: Auto (SiGo)", widget.getText())

        svc.sdkMode = SdkMode.GO
        assertEquals(SdkContext.HOST, svc.activeContext)
        assertEquals(hostRoot.toRealPath(), Path.of(GoIntegration.sdkHome(project)!!).toRealPath())
        assertEquals("SDK: Go", widget.getText())

        svc.sdkMode = SdkMode.SIGO
        assertEquals(SdkContext.SIGO, svc.activeContext)
        assertEquals(sigoRoot.toRealPath(), Path.of(GoIntegration.sdkHome(project)!!).toRealPath())
        assertEquals("SDK: SiGo", widget.getText())

        svc.sdkMode = SdkMode.AUTO
        assertEquals("SDK: Auto (SiGo)", widget.getText())
    }

    private fun classify(path: Path, sdkRoot: Path, hostRoot: Path): SdkContext? {
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
            ?: error("VirtualFile not found for $path")
        return SigoFileClassifier.classify(vf, sdkRoot.toString(), hostRoot.toString())
    }

    private fun classifyWithTarget(path: Path, sdkRoot: Path, hostRoot: Path) =
        SigoFileClassifier.classifyWithTarget(
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
                ?: error("VirtualFile not found for $path"),
            sdkRoot.toString(),
            hostRoot.toString(),
        )

    private fun write(path: Path, content: String): Path {
        Files.createDirectories(path.parent)
        Files.writeString(path, content)
        return path
    }

    private fun createFakeGoSdk(root: Path, version: String): Path {
        write(root.resolve("VERSION"), "$version\n")
        write(root.resolve("src/builtin/builtin.go"), "package builtin\n")
        write(root.resolve("src/internal/buildcfg/zbootstrap.go"), "package buildcfg\nconst version = `$version`\n")
        val goBin = write(root.resolve("bin/go"), "#!/bin/sh\necho $version\n")
        goBin.toFile().setExecutable(true)
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root)?.let {
            VfsUtil.markDirtyAndRefresh(false, true, true, it)
        }
        return root
    }
}
