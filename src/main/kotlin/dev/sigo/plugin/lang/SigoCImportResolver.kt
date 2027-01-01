package dev.sigo.plugin.lang

import com.goide.psi.GoImportSpec
import com.goide.psi.impl.GoPackage
import com.goide.psi.impl.GoPsiImplUtil
import com.goide.psi.impl.GoReferenceBase
import com.goide.psi.impl.imports.GoImportReference
import com.goide.psi.impl.imports.GoImportResolver
import com.intellij.openapi.module.Module
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementResolveResult
import com.intellij.psi.PsiManager
import com.intellij.psi.ResolveResult
import com.intellij.psi.ResolveState
import com.intellij.psi.util.PsiTreeUtil

/**
 * Resolves SiGo native C header imports (`import "c/stdio"`,
 * `import lwipc "c/./lwip_headers.h"`, `import "c/sigo_tls"`, etc.) directly
 * inside GoLand's Go plugin:
 * - Import path segments resolve cleanly to the C `.h` header file (or stub
 *   directory) so Ctrl+Click opens the header and `"Cannot resolve symbol"`
 *   never fires.
 * - `resolve(importPath, ...)` returns the generated [GoPackage] from
 *   [SigoCStubService] so GoLand resolves C structs, typedefs, fields,
 *   functions, and constants natively across all files in the package.
 */
class SigoCImportResolver : GoImportResolver {
    override fun resolve(reference: GoImportReference): Array<ResolveResult>? {
        val element = reference.element
        val spec = PsiTreeUtil.getParentOfType(element, GoImportSpec::class.java, false) ?: return null
        val importPath = spec.path
        if (!importPath.startsWith("c/") || importPath.length <= 2) return null

        val project = element.project
        val containingFile = spec.containingFile?.originalFile ?: spec.containingFile
        val containingVFile = containingFile?.virtualFile
        val stubService = SigoCStubService.getInstance(project)
        val entry = stubService.getOrScheduleStub(containingVFile, importPath)

        val psiManager = PsiManager.getInstance(project)
        val stubDirPsi = entry?.stubDir
            ?.takeIf { it.isNotBlank() }
            ?.let { findVFile(it) }
            ?.let { psiManager.findDirectory(it) }

        val allRefs = reference.fileReferenceSet.allReferences
        val isLastSegment = allRefs.isEmpty() || allRefs.last() == reference

        val target: PsiElement? = if (isLastSegment) {
            resolveHeaderPsi(project, containingVFile, importPath, entry?.headerFile)
                ?: stubDirPsi
                ?: containingFile?.containingDirectory
                ?: containingFile
        } else {
            stubDirPsi
                ?: containingFile?.containingDirectory
                ?: containingFile
        }

        return if (target != null) {
            arrayOf(PsiElementResolveResult(target))
        } else {
            ResolveResult.EMPTY_ARRAY
        }
    }

    override fun resolve(
        importPath: String,
        project: Project,
        module: Module?,
        state: ResolveState?,
    ): Collection<GoPackage>? {
        if (!importPath.startsWith("c/") || importPath.length <= 2) return null

        val contextElement = state?.get(GoReferenceBase.SUBSTITUTION_CONTEXT)
            ?: state?.let { GoPsiImplUtil.getContextElement(it) }
        val contextFile = contextElement?.containingFile?.originalFile ?: contextElement?.containingFile
        val entry = SigoCStubService.getInstance(project)
            .getOrScheduleStub(contextFile?.virtualFile, importPath)
            ?: return emptyList()

        val vDir = findVFile(entry.stubDir)?.takeIf { it.isValid && it.isDirectory } ?: return emptyList()
        val psiDir = PsiManager.getInstance(project).findDirectory(vDir) ?: return emptyList()
        val pkgs = GoPackage.`in`(psiDir, module)
        if (pkgs.isNotEmpty()) return pkgs

        val pkgName = entry.packageName.ifBlank { "cpkg" }
        return listOf(GoPackage.`in`(psiDir, pkgName))
    }

    private fun resolveHeaderPsi(
        project: Project,
        containingVFile: VirtualFile?,
        importPath: String,
        stubHeaderFile: String?,
    ): PsiElement? {
        val psiManager = PsiManager.getInstance(project)
        val rel = importPath.removePrefix("c/")
        if ((rel.startsWith("./") || rel.startsWith("../")) && containingVFile != null && containingVFile.isValid) {
            val baseDir = if (containingVFile.isDirectory) containingVFile else containingVFile.parent
            if (baseDir != null && baseDir.isValid) {
                val relPath = if (rel.endsWith(".h") || rel.endsWith(".hh") || rel.endsWith(".hpp")) rel else "$rel.h"
                val headerVFile = baseDir.findFileByRelativePath(relPath)
                if (headerVFile != null && headerVFile.isValid && !headerVFile.isDirectory) {
                    psiManager.findFile(headerVFile)?.let { return it }
                }
            }
        }
        if (!stubHeaderFile.isNullOrBlank()) {
            val vFile = findVFile(stubHeaderFile)
            if (vFile != null && vFile.isValid && !vFile.isDirectory) {
                psiManager.findFile(vFile)?.let { return it }
            }
        }
        return null
    }

    private fun findVFile(path: String): VirtualFile? {
        if (path.isBlank()) return null
        val lfs = LocalFileSystem.getInstance()
        return lfs.findFileByPath(path) ?: com.intellij.openapi.vfs.VirtualFileManager.getInstance().findFileByUrl(path)
    }
}
