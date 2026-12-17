package dev.sigo.plugin.run

import com.goide.psi.GoFile
import com.goide.psi.GoFunctionDeclaration
import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.ConfigurationFromContext
import com.intellij.execution.actions.LazyRunConfigurationProducer
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.openapi.util.Ref
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import dev.sigo.plugin.project.SigoProjectDetector
import dev.sigo.plugin.project.SigoProjectService

private val TARGET_FILES = setOf("target.yaml", "target.yml")

private fun isSigo(context: ConfigurationContext): Boolean {
    val project = context.project
    return SigoProjectService.getInstance(project).isConfigured || SigoProjectDetector.isSigoProject(project)
}

/** The nearest target.yaml from [dir] up to the content root. */
private fun nearestTargetFile(context: ConfigurationContext, dir: VirtualFile): VirtualFile? {
    val root = com.intellij.openapi.roots.ProjectFileIndex.getInstance(context.project).getContentRootForFile(dir)
    var current: VirtualFile? = dir
    while (current != null) {
        TARGET_FILES.firstNotNullOfOrNull { current!!.findChild(it) }?.let { return it }
        if (current == root) break
        current = current.parent
    }
    return null
}

/** A Go program's directory: a `package main` file with `func main`. */
private fun mainPackageDir(element: PsiElement): VirtualFile? {
    val file = element.containingFile as? GoFile ?: return null
    if (file.packageName != "main" || file.name.endsWith("_test.go")) return null
    if (file.getFunctions("main").isEmpty()) return null
    return file.virtualFile?.parent
}

/**
 * SiGo Flash from a Go program (`func main`) or a target.yaml. Preferred
 * over the Go plugin's configurations in SiGo projects, which build for the
 * host.
 */
class SigoFlashConfigurationProducer : LazyRunConfigurationProducer<SigoRunConfiguration>() {
    override fun getConfigurationFactory(): ConfigurationFactory = SigoRunConfigurationType.getInstance().flash

    override fun setupConfigurationFromContext(
        configuration: SigoRunConfiguration,
        context: ConfigurationContext,
        sourceElement: Ref<PsiElement>,
    ): Boolean {
        if (!isSigo(context)) return false
        val (dir, targetFile) = locate(context) ?: return false
        val o = configuration.options
        o.kind = SigoRunKind.FLASH.id
        o.workDir = dir.path
        if (targetFile != null) {
            o.useActiveTarget = false
            o.configFile = targetFile.path
        }
        configuration.setGeneratedName()
        return true
    }

    override fun isConfigurationFromContext(configuration: SigoRunConfiguration, context: ConfigurationContext): Boolean {
        if (configuration.kind != SigoRunKind.FLASH) return false
        val (dir, targetFile) = locate(context) ?: return false
        val o = configuration.options
        return FileUtil.pathsEqual(o.workDir, dir.path) &&
            (targetFile == null || o.useActiveTarget || FileUtil.pathsEqual(o.configFile, targetFile.path))
    }

    /** The package directory and its target.yaml, if any. */
    private fun locate(context: ConfigurationContext): Pair<VirtualFile, VirtualFile?>? {
        val location = context.location ?: return null
        val file = location.virtualFile
        if (file != null && file.name in TARGET_FILES) return file.parent to file
        val dir = mainPackageDir(location.psiElement) ?: return null
        return dir to nearestTargetFile(context, dir)
    }

    override fun shouldReplace(self: ConfigurationFromContext, other: ConfigurationFromContext): Boolean =
        other.configuration.type.id.startsWith("Go")

    override fun isPreferredConfiguration(self: ConfigurationFromContext, other: ConfigurationFromContext): Boolean =
        other.configuration.type.id.startsWith("Go")
}

/** SiGo Test from a _test.go file, or one of its test functions. */
class SigoTestConfigurationProducer : LazyRunConfigurationProducer<SigoRunConfiguration>() {
    override fun getConfigurationFactory(): ConfigurationFactory = SigoRunConfigurationType.getInstance().test

    override fun setupConfigurationFromContext(
        configuration: SigoRunConfiguration,
        context: ConfigurationContext,
        sourceElement: Ref<PsiElement>,
    ): Boolean {
        if (!isSigo(context)) return false
        val (dir, test) = locate(context) ?: return false
        val o = configuration.options
        o.kind = SigoRunKind.TEST.id
        o.workDir = dir.path
        o.useActiveTarget = false
        o.runPattern = test?.let { "^$it$" }.orEmpty()
        configuration.setGeneratedName()
        return true
    }

    override fun isConfigurationFromContext(configuration: SigoRunConfiguration, context: ConfigurationContext): Boolean {
        if (configuration.kind != SigoRunKind.TEST) return false
        val (dir, test) = locate(context) ?: return false
        val o = configuration.options
        return FileUtil.pathsEqual(o.workDir, dir.path) && o.runPattern.orEmpty() == (test?.let { "^$it$" } ?: "")
    }

    /** The package directory and the test function, if the context is in one. */
    private fun locate(context: ConfigurationContext): Pair<VirtualFile, String?>? {
        val element = context.location?.psiElement ?: return null
        val file = element.containingFile as? GoFile ?: return null
        if (!file.name.endsWith("_test.go")) return null
        val dir = file.virtualFile?.parent ?: return null
        val function = PsiTreeUtil.getNonStrictParentOfType(element, GoFunctionDeclaration::class.java)
        val test = function?.name?.takeIf { isTestName(it) }
        return dir to test
    }

    override fun shouldReplace(self: ConfigurationFromContext, other: ConfigurationFromContext): Boolean =
        other.configuration.type.id.startsWith("Go")

    override fun isPreferredConfiguration(self: ConfigurationFromContext, other: ConfigurationFromContext): Boolean =
        other.configuration.type.id.startsWith("Go")

    companion object {
        fun isTestName(name: String): Boolean =
            name.startsWith("Test") && (name.length == 4 || !name[4].isLowerCase())
    }
}
