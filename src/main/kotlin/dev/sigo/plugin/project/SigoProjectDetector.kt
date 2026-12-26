package dev.sigo.plugin.project

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Computable
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile

/** Recognizes SiGo projects: a target.yaml, or a go.mod requiring pkg.si-go.dev/chip. */
internal object SigoProjectDetector {
    val TARGET_FILE_NAMES = listOf("target.yaml", "target.yml")
    private const val CHIP_MODULE = "pkg.si-go.dev/chip"

    fun isSigoProject(project: Project): Boolean = ApplicationManager.getApplication().runReadAction(Computable<Boolean> {
        roots(project).any { root -> isSigoRoot(root) }
    })

    /** The project directory and every content root. */
    fun roots(project: Project): List<VirtualFile> {
        if (project.isDisposed) return emptyList()
        val roots = LinkedHashSet<VirtualFile>()
        project.guessProjectDir()?.let { roots += it }
        roots += ProjectRootManager.getInstance(project).contentRoots
        return roots.toList()
    }

    /** The target.yaml at the top of the project, if there is one. */
    fun defaultTargetFile(project: Project): VirtualFile? = ApplicationManager.getApplication().runReadAction(Computable<VirtualFile?> {
        roots(project).firstNotNullOfOrNull { root -> TARGET_FILE_NAMES.firstNotNullOfOrNull { root.findChild(it) } }
    })

    private fun isSigoRoot(dir: VirtualFile): Boolean {
        if (TARGET_FILE_NAMES.any { dir.findChild(it) != null }) return true
        if (dir.findChild("src")?.findChild("index.yaml") != null) return true
        val goMod = dir.findChild("go.mod") ?: return false
        return SigoFileClassifier.isSigoGoMod(goMod)
    }
}
