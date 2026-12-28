package dev.sigo.plugin.lang

import com.goide.psi.GoFunctionOrMethodDeclaration
import com.goide.psi.GoTypeSpec
import com.intellij.lang.documentation.AbstractDocumentationProvider
import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiElement
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.sigoc.FuncOwnership
import dev.sigo.plugin.sigoc.TypeOwnership

/**
 * Quick documentation (`Ctrl+Q` / hover) showing compiler-inferred and explicit
 * SiGo ownership, lifetime, receiver mutability, and drop contracts for Go
 * functions, methods, and types.
 */
class SigoOwnershipDocumentationProvider : AbstractDocumentationProvider() {
    override fun generateDoc(element: PsiElement?, originalElement: PsiElement?): String? {
        if (element == null) return null
        val file = element.containingFile ?: return null
        val path = file.virtualFile?.path ?: return null
        val doc = file.viewProvider.document ?: return null
        val svc = SigoOwnershipService.getInstance(element.project)
        svc.ensureLoaded(path)

        return when (element) {
            is GoFunctionOrMethodDeclaration -> {
                val name = element.name ?: return null
                val line = doc.getLineNumber(element.identifier?.textOffset ?: element.textOffset) + 1
                val info = svc.findFunction(path, line, name) ?: return null
                if (!hasInterestingFuncMetadata(info)) return null
                renderFuncDoc(declHeader(element), info)
            }
            is GoTypeSpec -> {
                val name = element.name ?: return null
                val line = doc.getLineNumber(element.identifier.textOffset) + 1
                val info = svc.findType(path, line, name) ?: return null
                if (!hasInterestingTypeMetadata(info)) return null
                renderTypeDoc("type ${element.name}", info)
            }
            else -> null
        }
    }

    private fun declHeader(decl: GoFunctionOrMethodDeclaration): String {
        val text = decl.text
        val brace = text.indexOf('{')
        return (if (brace > 0) text.substring(0, brace) else text).trim()
    }

    companion object {
        internal fun hasInterestingFuncMetadata(info: FuncOwnership): Boolean =
            info.lifetime != null || info.receiver != null || info.dropType.isNotEmpty() || info.safe || info.trusted

        internal fun hasInterestingTypeMetadata(info: TypeOwnership): Boolean =
            info.kind == "affine" || info.dropMethod.isNotEmpty()

        internal fun renderFuncDoc(signature: String, info: FuncOwnership): String {
            val esc = StringUtil::escapeXmlEntities
            return buildString {
                append(DocumentationMarkup.DEFINITION_START)
                append(esc(signature))
                append(DocumentationMarkup.DEFINITION_END)
                append(DocumentationMarkup.CONTENT_START)
                append("<b>").append(esc(SigoBundle.message("doc.ownership.title"))).append("</b>")
                append(DocumentationMarkup.CONTENT_END)
                append(DocumentationMarkup.SECTIONS_START)

                info.lifetime?.takeIf { it.returns.isNotEmpty() }?.let { lt ->
                    val label = SigoBundle.message(
                        if (lt.explicit) "doc.ownership.lifetime.explicit" else "doc.ownership.lifetime.inferred",
                    )
                    val value = buildString {
                        append(lt.returns.joinToString(", ") { r ->
                            "return ${r.index} \u2190 ${r.params.joinToString(" | ")}"
                        })
                        if (lt.disjoint) append(" (disjoint)")
                    }
                    section(label, value)
                }

                info.receiver?.let { recv ->
                    val desc = when (recv.mode) {
                        "ro" -> if (recv.explicit) "shared (//sigo:ro)" else "shared (&self, inferred)"
                        "mut" -> if (recv.explicit) "exclusive (//sigo:mut)" else "exclusive (&mut self, inferred)"
                        "move" -> "consumes receiver (//sigo:move)"
                        else -> recv.mode
                    }
                    section(SigoBundle.message("doc.ownership.receiver"), desc)
                }

                if (info.dropType.isNotEmpty()) {
                    section(SigoBundle.message("doc.ownership.drop"), "destructor for ${info.dropType} (//sigo:drop)")
                }

                val safetyFlags = buildList {
                    if (info.safe) add("//sigo:safe")
                    if (info.trusted) add("//sigo:trusted")
                }
                if (safetyFlags.isNotEmpty()) {
                    section(SigoBundle.message("doc.ownership.safety"), safetyFlags.joinToString(", "))
                }

                append(DocumentationMarkup.SECTIONS_END)
            }
        }

        internal fun renderTypeDoc(header: String, info: TypeOwnership): String {
            val esc = StringUtil::escapeXmlEntities
            return buildString {
                append(DocumentationMarkup.DEFINITION_START)
                append(esc(header))
                append(DocumentationMarkup.DEFINITION_END)
                append(DocumentationMarkup.CONTENT_START)
                append("<b>").append(esc(SigoBundle.message("doc.ownership.title"))).append("</b>")
                append(DocumentationMarkup.CONTENT_END)
                append(DocumentationMarkup.SECTIONS_START)

                val kindDesc = if (info.kind == "affine") {
                    if (info.affineReason.isNotEmpty()) "Affine (move-only — ${info.affineReason})"
                    else "Affine (move-only)"
                } else {
                    "Copy"
                }
                section(SigoBundle.message("doc.ownership.kind"), kindDesc)

                if (info.dropMethod.isNotEmpty()) {
                    section(SigoBundle.message("doc.ownership.drop"), "${info.dropMethod} (//sigo:drop)")
                }

                append(DocumentationMarkup.SECTIONS_END)
            }
        }

        private fun StringBuilder.section(title: String, value: String) {
            append(DocumentationMarkup.SECTION_HEADER_START).append(StringUtil.escapeXmlEntities(title)).append(":")
            append(DocumentationMarkup.SECTION_SEPARATOR).append(StringUtil.escapeXmlEntities(value))
            append(DocumentationMarkup.SECTION_END)
        }
    }
}
