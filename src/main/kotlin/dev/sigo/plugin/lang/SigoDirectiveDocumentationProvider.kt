package dev.sigo.plugin.lang

import com.intellij.lang.documentation.AbstractDocumentationProvider
import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.asm.SigoAsmFile

/** Quick documentation for SiGo directive comments. */
class SigoDirectiveDocumentationProvider : AbstractDocumentationProvider() {
    override fun getCustomDocumentationElement(
        editor: Editor,
        file: PsiFile,
        contextElement: PsiElement?,
        targetOffset: Int,
    ): PsiElement? = (contextElement as? PsiComment)?.takeIf { directiveOf(it) != null }

    override fun generateDoc(element: PsiElement?, originalElement: PsiElement?): String? {
        val comment = element as? PsiComment ?: return null
        val directive = DirectiveComment.parse(comment) ?: return null
        // When hovered from a `.S`/`.s` file reference, let SigoAsmDocumentationProvider show
        // the concrete `#define NAME VALUE` doc instead of generic `//sigo:define` directive help.
        if (directive.name == "define" && originalElement?.containingFile is SigoAsmFile) return null
        val info = SigoDirectives.getInstance().find(directive.prefix, directive.name) ?: return null
        val esc = StringUtil::escapeXmlEntities
        return buildString {
            append(DocumentationMarkup.DEFINITION_START)
            append(esc("//${directive.prefix}:${info.name}"))
            if (info.syntax.isNotEmpty()) append(" ").append(esc(info.syntax))
            append(DocumentationMarkup.DEFINITION_END)
            append(DocumentationMarkup.CONTENT_START).append(esc(info.doc)).append(DocumentationMarkup.CONTENT_END)
            append(DocumentationMarkup.SECTIONS_START)
            section(SigoBundle.message("doc.applies.to"), info.appliesTo.joinToString(", "))
            section(SigoBundle.message("doc.prefixes"), info.prefixes.joinToString(", ") { "//$it:" })
            append(DocumentationMarkup.SECTIONS_END)
        }
    }

    private fun StringBuilder.section(title: String, value: String) {
        append(DocumentationMarkup.SECTION_HEADER_START).append(StringUtil.escapeXmlEntities(title)).append(":")
        append(DocumentationMarkup.SECTION_SEPARATOR).append(StringUtil.escapeXmlEntities(value))
        append(DocumentationMarkup.SECTION_END)
    }

    private fun directiveOf(comment: PsiComment) =
        DirectiveComment.parse(comment)?.let { SigoDirectives.getInstance().find(it.prefix, it.name) }
}
