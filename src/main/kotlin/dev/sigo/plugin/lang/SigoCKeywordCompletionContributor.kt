package dev.sigo.plugin.lang

import com.goide.psi.GoFile
import com.goide.psi.GoReferenceExpression
import com.goide.psi.GoType
import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionProvider
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.CompletionType
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.icons.AllIcons
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.patterns.PlatformPatterns
import com.intellij.psi.PsiManager
import com.intellij.psi.ResolveState
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.ProcessingContext

/**
 * Contributes completion items for Go reserved keywords that are valid C
 * package symbols or C struct fields (e.g. `pkt.type`, `C.select`, `cfg.default`)
 * recorded as `//sigo:ckeyword` comments in the generated `cstub_generated.go`.
 */
class SigoCKeywordCompletionContributor : CompletionContributor() {
    init {
        extend(
            CompletionType.BASIC,
            PlatformPatterns.psiElement(),
            object : CompletionProvider<CompletionParameters>() {
                override fun addCompletions(
                    parameters: CompletionParameters,
                    context: ProcessingContext,
                    result: CompletionResultSet,
                ) {
                    val file = parameters.originalFile as? GoFile ?: return
                    val vFile = file.virtualFile ?: return
                    val cImports = file.imports.filter { it.path.startsWith("c/") }
                    if (cImports.isEmpty()) return

                    val pos = parameters.position
                    val refExpr = PsiTreeUtil.getParentOfType(pos, GoReferenceExpression::class.java, false) ?: return
                    val qualifier = refExpr.qualifier as? GoReferenceExpression ?: return

                    val stubService = SigoCStubService.getInstance(file.project)
                    val psiManager = PsiManager.getInstance(file.project)

                    // Case 1: qualifier is a C package import alias (`C.<caret>`).
                    val qualText = qualifier.text
                    val matchingImport = cImports.firstOrNull { spec ->
                        val alias = spec.alias
                        if (!alias.isNullOrEmpty()) {
                            alias == qualText
                        } else {
                            val entry = stubService.getOrScheduleStub(vFile, spec.path)
                            entry?.packageName == qualText
                        }
                    }
                    if (matchingImport != null) {
                        val entry = stubService.getOrScheduleStub(vFile, matchingImport.path) ?: return
                        val stubPsi = findStubPsi(psiManager, entry.stubFile) ?: return
                        for (kw in SigoCStubGotoDeclarationHandler.parseKeywordEntries(stubPsi.viewProvider.contents)) {
                            if (!kw.isField) {
                                result.addElement(
                                    LookupElementBuilder.create(kw.name)
                                        .withIcon(iconForKind(kw.kind))
                                        .withTypeText(kw.detail, true),
                                )
                            }
                        }
                        return
                    }

                    // Case 2: qualifier is an expression whose Go type originates from a C stub struct (`pkt.<caret>`).
                    val qualType: GoType = qualifier.getGoType(ResolveState.initial()) ?: return
                    val typeName = extractStructTypeName(qualType)
                    for (spec in cImports) {
                        val entry = stubService.getOrScheduleStub(vFile, spec.path) ?: continue
                        val stubPsi = findStubPsi(psiManager, entry.stubFile) ?: continue
                        for (kw in SigoCStubGotoDeclarationHandler.parseKeywordEntries(stubPsi.viewProvider.contents)) {
                            if (kw.isField && (typeName == null || kw.ownerStruct == typeName)) {
                                result.addElement(
                                    LookupElementBuilder.create(kw.name)
                                        .withIcon(AllIcons.Nodes.Field)
                                        .withTypeText(kw.detail, true),
                                )
                            }
                        }
                    }
                }
            },
        )
    }

    private fun extractStructTypeName(type: GoType?): String? {
        if (type == null) return null
        val text = type.text.trim().removePrefix("*")
        val base = text.substringAfterLast('.')
        return base.takeIf { it.isNotEmpty() && it.all { ch -> ch.isLetterOrDigit() || ch == '_' } }
    }

    private fun findStubPsi(psiManager: PsiManager, stubFile: String) =
        (LocalFileSystem.getInstance().findFileByPath(stubFile)
            ?: VirtualFileManager.getInstance().findFileByUrl(stubFile))
            ?.let { psiManager.findFile(it) }

    private fun iconForKind(kind: String) = when (kind) {
        "func" -> AllIcons.Nodes.Function
        "type" -> AllIcons.Nodes.Type
        "const" -> AllIcons.Nodes.Constant
        "var" -> AllIcons.Nodes.Variable
        else -> AllIcons.Nodes.Field
    }
}
