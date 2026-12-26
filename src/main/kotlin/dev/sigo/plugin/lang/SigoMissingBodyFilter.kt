package dev.sigo.plugin.lang

import com.goide.psi.GoFile
import com.goide.psi.GoFunctionOrMethodDeclaration
import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.codeInsight.daemon.impl.HighlightInfoFilter
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil
import dev.sigo.plugin.project.SdkContext
import dev.sigo.plugin.project.SigoFileClassifier
import dev.sigo.plugin.project.SigoProjectService

/**
 * Hides the Go plugin's "Missing function body" error on valid SiGo forward
 * declarations:
 * - Functions directly annotated with `//sigo:extern`, `//sigo:linkage`, or
 *   `//sigo:linkname`.
 * - Functions named by a file-scoped 2-arg `//sigo:extern <name> <sym>` or
 *   `//go:linkname <name> <sym>` directive in the same file.
 * - Functions in a package containing uppercase `.S` assembly sources (GoLand
 *   only checks lowercase `.s`).
 * - Body-less forward declarations in SiGo bare-metal packages (where bodies
 *   may be provided by assembly, linker symbols, or compiler intrinsics).
 */
class SigoMissingBodyFilter : HighlightInfoFilter {
    override fun accept(info: HighlightInfo, file: PsiFile?): Boolean {
        if (file !is GoFile || info.severity != HighlightSeverity.ERROR) return true
        val description = info.description ?: return true
        if (!MISSING_BODY.matches(description)) return true
        val element = file.findElementAt(info.startOffset) ?: return true
        val function = PsiTreeUtil.getParentOfType(element, GoFunctionOrMethodDeclaration::class.java, false)
            ?: return true
        if (function.block != null) return true

        // 1. Direct directive attached above the function.
        if (DirectivePlacement.directivesOf(function).any { it.name in BINDING_DIRECTIVES }) {
            return false
        }

        // 2. File-scoped 2-arg directive (`//sigo:extern initGoroutine runtime.initGoroutine`, etc.).
        val fnName = function.name
        if (!fnName.isNullOrEmpty() && hasFileScopedBinding(file, fnName)) {
            return false
        }

        // 3. Same directory contains uppercase `.S` assembly files or file belongs to a SiGo package.
        val vFile = file.virtualFile
        if (vFile != null && vFile.isValid) {
            val dir = vFile.parent
            if (dir != null && dir.isValid && dir.children.any { !it.isDirectory && it.name.endsWith(".S") }) {
                return false
            }
            val svc = SigoProjectService.getInstance(file.project)
            if (SigoFileClassifier.classify(vFile, svc.state.sdkRoot, svc.resolveHostGoRoot()) == SdkContext.SIGO) {
                return false
            }
        }

        return true
    }

    private fun hasFileScopedBinding(file: GoFile, fnName: String): Boolean {
        val contents = file.viewProvider.contents
        if (!contents.contains(fnName)) return false
        if (!contents.contains(":extern") && !contents.contains(":linkname") && !contents.contains(":linkage")) {
            return false
        }
        for (comment in PsiTreeUtil.findChildrenOfType(file, PsiComment::class.java)) {
            val dir = DirectiveComment.parse(comment) ?: continue
            if (dir.name in BINDING_DIRECTIVES && dir.args.size >= 2 && dir.args[0] == fnName) {
                return true
            }
        }
        return false
    }

    companion object {
        /** GoBundle go.error.annotator.missing.function.body: "Missing {0} body". */
        private val MISSING_BODY = Regex("""Missing \S+ body""")
        private val BINDING_DIRECTIVES = setOf("extern", "linkage", "linkname")
    }
}
