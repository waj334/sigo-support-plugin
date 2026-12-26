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
import dev.sigo.plugin.target.SigoSdkWidget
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
