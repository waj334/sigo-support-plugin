package dev.sigo.plugin.lang

import com.goide.psi.GoFile
import com.goide.psi.GoFunctionOrMethodDeclaration
import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.codeInsight.daemon.impl.HighlightInfoFilter
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.psi.PsiFile
import com.intellij.psi.util.PsiTreeUtil

/**
 * Hides the Go plugin's "Missing function body" error on functions a SiGo
 * directive binds to an external symbol (`//sigo:extern`, `//sigo:linkage`,
 * `//sigo:linkname`). The Go plugin already accepts `//go:linkname` and
 * packages with assembly files; it can only be suppressed for whole checkers,
 * which would also hide its missing-return errors.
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
        return DirectivePlacement.directivesOf(function).none { it.name in BINDING_DIRECTIVES }
    }

    companion object {
        /** GoBundle go.error.annotator.missing.function.body: "Missing {0} body". */
        private val MISSING_BODY = Regex("""Missing \S+ body""")
        private val BINDING_DIRECTIVES = setOf("extern", "linkage", "linkname")
    }
}
