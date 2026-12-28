package dev.sigo.plugin.lang

import com.goide.psi.GoFunctionOrMethodDeclaration
import com.goide.psi.GoMethodDeclaration
import com.goide.psi.GoSignature
import com.intellij.codeInsight.hints.declarative.HintFormat
import com.intellij.codeInsight.hints.declarative.InlayHintsCollector
import com.intellij.codeInsight.hints.declarative.InlayHintsProvider
import com.intellij.codeInsight.hints.declarative.InlayTreeSink
import com.intellij.codeInsight.hints.declarative.InlineInlayPosition
import com.intellij.codeInsight.hints.declarative.SharedBypassCollector
import com.intellij.openapi.editor.Editor
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import dev.sigo.plugin.sigoc.FuncOwnership

/**
 * Renders ghost inlay hints for compiler-inferred SiGo ownership contracts:
 * - `&self` / `&mut self` beside pointer receivers without explicit `//sigo:ro` or `//sigo:mut`
 * - `lifetime: <mapping>` after return types on functions without explicit `//sigo:lifetime`
 */
class SigoOwnershipInlayHintsProvider : InlayHintsProvider {
    override fun createCollector(file: PsiFile, editor: Editor): InlayHintsCollector? {
        val path = file.virtualFile?.path ?: return null
        val svc = SigoOwnershipService.getInstance(file.project)
        svc.ensureLoaded(path)
        return Collector(path, svc)
    }

    private class Collector(
        private val filePath: String,
        private val svc: SigoOwnershipService,
    ) : SharedBypassCollector {
        override fun collectFromElement(element: PsiElement, sink: InlayTreeSink) {
            val decl = element as? GoFunctionOrMethodDeclaration ?: return
            val name = decl.name ?: return
            val doc = decl.containingFile?.viewProvider?.document ?: return
            val nameOffset = decl.identifier?.textOffset ?: decl.textOffset
            val oneBasedLine = doc.getLineNumber(nameOffset) + 1
            val info = svc.findFunction(filePath, oneBasedLine, name) ?: return

            if (decl is GoMethodDeclaration) {
                val recvHint = receiverHintText(info)
                val receiver = decl.receiver
                if (recvHint != null && receiver != null) {
                    sink.addPresentation(
                        position = InlineInlayPosition(receiver.textRange.endOffset, relatedToPrevious = true),
                        hintFormat = HintFormat.default,
                    ) {
                        text(recvHint)
                    }
                }
            }

            val lifetimeHint = lifetimeHintText(info, countResults(decl.signature))
            if (lifetimeHint != null) {
                val anchor = decl.signature?.result ?: decl.signature ?: return
                sink.addPresentation(
                    position = InlineInlayPosition(anchor.textRange.endOffset, relatedToPrevious = true),
                    hintFormat = HintFormat.default,
                ) {
                    text(lifetimeHint)
                }
            }
        }
    }

    companion object {
        internal fun receiverHintText(info: FuncOwnership): String? {
            val recv = info.receiver ?: return null
            if (recv.explicit) return null
            return when (recv.mode) {
                "ro" -> "&self"
                "mut" -> "&mut self"
                else -> null
            }
        }

        internal fun lifetimeHintText(info: FuncOwnership, totalResults: Int = 0): String? {
            val lt = info.lifetime ?: return null
            if (lt.explicit || lt.returns.isEmpty()) return null
            val mapping = SigoOwnershipService.formatLifetimeMapping(lt, totalResults)
            if (mapping.isEmpty()) return null
            return "lifetime: $mapping"
        }

        internal fun countResults(signature: GoSignature?): Int {
            val result = signature?.result ?: return 0
            val params = result.parameters?.parameterDeclarationList
            if (params != null) {
                var count = 0
                for (decl in params) {
                    val names = decl.paramDefinitionList
                    count += if (names.isEmpty()) 1 else names.size
                }
                return count
            }
            return if (result.type != null) 1 else 0
        }
    }
}
