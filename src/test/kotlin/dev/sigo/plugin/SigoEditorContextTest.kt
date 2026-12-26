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
import dev.sigo.plugin.sigoc.CoreInfo
import dev.sigo.plugin.sigoc.IdeInfo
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

        // SiGo bare-metal files
        assertEquals(SdkContext.SIGO, classify(runtimeGo, sdkRoot, hostRoot))
        assertEquals(SdkContext.SIGO, classify(blinkyGo, sdkRoot, hostRoot))
        assertEquals(SdkContext.SIGO, classify(blinkyTarget, sdkRoot, hostRoot))
        assertEquals(SdkContext.SIGO, classify(exampleHelperGo, sdkRoot, hostRoot))
        assertEquals(SdkContext.SIGO, classify(sigoRepo.resolve("examples/go.mod"), sdkRoot, hostRoot))
        assertEquals(SdkContext.SIGO, classify(chipGo, sdkRoot, hostRoot))
        assertEquals(SdkContext.SIGO, classify(boardGo, sdkRoot, hostRoot))
        assertEquals(SdkContext.SIGO, classify(driverGo, sdkRoot, hostRoot))
        assertEquals(SdkContext.SIGO, classify(sdkFile, sdkRoot, hostRoot))

        // Non-Go files must return null so they don't trigger SDK flips.
        assertNull(classify(tsFile, sdkRoot, hostRoot))
        assertNull(classify(readme, sdkRoot, hostRoot))

        // Nearest target.yaml detection
        assertEquals(blinkyTarget.toAbsolutePath().normalize(), classifyWithTarget(blinkyGo, sdkRoot, hostRoot)?.targetFile)
        assertEquals(blinkyTarget.toAbsolutePath().normalize(), classifyWithTarget(blinkyTarget, sdkRoot, hostRoot)?.targetFile)
        assertNull(classifyWithTarget(chipGo, sdkRoot, hostRoot)?.targetFile)
        assertNull(classifyWithTarget(runtimeGo, sdkRoot, hostRoot)?.targetFile)
        assertNull(classifyWithTarget(builderGo, sdkRoot, hostRoot)?.targetFile)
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
