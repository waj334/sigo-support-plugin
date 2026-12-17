package dev.sigo.plugin.lang

import com.goide.GoLanguage
import com.intellij.codeInsight.AutoPopupController
import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionProvider
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.CompletionType
import com.intellij.codeInsight.editorActions.TypedHandlerDelegate
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.icons.AllIcons
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.patterns.PlatformPatterns
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiFile
import com.intellij.util.ProcessingContext

/** Completes directive names after `//sigo:` and `//go:` in Go comments. */
class SigoDirectiveCompletionContributor : CompletionContributor() {
    init {
        extend(
            CompletionType.BASIC,
            PlatformPatterns.psiComment().withLanguage(GoLanguage.INSTANCE),
            object : CompletionProvider<CompletionParameters>() {
                override fun addCompletions(
                    parameters: CompletionParameters,
                    context: ProcessingContext,
                    result: CompletionResultSet,
                ) {
                    val comment = parameters.position as? PsiComment ?: return
                    val upToCaret = comment.text.substring(0, parameters.offset - comment.textRange.startOffset)
                    val typed = TYPED.matchEntire(upToCaret)?.groupValues?.get(1) ?: return
                    val matcher = result.withPrefixMatcher(typed)
                    for (d in SigoDirectives.getInstance().directives) {
                        for (prefix in d.prefixes) {
                            val text = "$prefix:${d.name}"
                            val element = LookupElementBuilder.create(text)
                                .withIcon(AllIcons.Nodes.Annotationtype)
                                .withTailText(if (d.syntax.isEmpty()) "" else " ${d.syntax}", true)
                                .withTypeText("SiGo")
                                .withInsertHandler { ctx, _ ->
                                    if (d.maxArgs != 0) {
                                        ctx.document.insertString(ctx.tailOffset, " ")
                                        ctx.editor.caretModel.moveToOffset(ctx.tailOffset)
                                    }
                                }
                            matcher.addElement(element)
                        }
                    }
                    matcher.stopHere()
                }
            },
        )
    }

    companion object {
        /** `//` then what was typed of `sigo:name` or `go:name`. */
        private val TYPED = Regex("""^//((?:s(?:i(?:g(?:o)?)?)?|g(?:o)?)?(?::[A-Za-z0-9_]*)?)$""")
    }
}

/** Opens completion after typing `//sigo:` or `//go:`. */
class SigoDirectiveTypedHandler : TypedHandlerDelegate() {
    override fun checkAutoPopup(charTyped: Char, project: Project, editor: Editor, file: PsiFile): Result {
        if (charTyped != ':' || file.language != GoLanguage.INSTANCE) return Result.CONTINUE
        val offset = editor.caretModel.offset
        val lineStart = editor.document.getLineStartOffset(editor.document.getLineNumber(offset))
        val before = editor.document.charsSequence.subSequence(lineStart, offset).toString().trimStart()
        if (before == "//sigo" || before == "//go") {
            AutoPopupController.getInstance(project).scheduleAutoPopup(editor)
            return Result.STOP
        }
        return Result.CONTINUE
    }
}
