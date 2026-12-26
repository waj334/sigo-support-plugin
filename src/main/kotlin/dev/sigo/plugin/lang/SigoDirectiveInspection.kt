package dev.sigo.plugin.lang

import com.goide.psi.GoFile
import com.goide.psi.GoFunctionDeclaration
import com.goide.psi.GoFunctionOrMethodDeclaration
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElementVisitor
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.project.SdkContext
import dev.sigo.plugin.project.SigoFileClassifier
import dev.sigo.plugin.project.SigoProjectService

/**
 * Checks SiGo directive comments: unknown `//sigo:` names, argument counts,
 * the declaration a directive precedes, interrupt handler signatures, and the
 * `//go:inline` / `//go:noinline` pragmas sigoc ignores.
 */
class SigoDirectiveInspection : LocalInspectionTool() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor {
        if (holder.file !is GoFile) return PsiElementVisitor.EMPTY_VISITOR
        return object : PsiElementVisitor() {
            override fun visitComment(comment: PsiComment) {
                check(comment, holder)
            }
        }
    }

    private fun check(comment: PsiComment, holder: ProblemsHolder) {
        val directive = DirectiveComment.parse(comment) ?: return
        val nameRange = TextRange(directive.nameStart, directive.nameEnd)
        val wholeRange = TextRange(0, comment.textLength)

        if (directive.prefix == "go" && (directive.name == "inline" || directive.name == "noinline")) {
            val vFile = comment.containingFile?.virtualFile
            if (vFile != null) {
                val svc = SigoProjectService.getInstance(comment.project)
                if (SigoFileClassifier.classify(vFile, svc.state.sdkRoot, svc.resolveHostGoRoot()) == SdkContext.HOST) {
                    return
                }
            }
            holder.registerProblem(
                comment, SigoBundle.message("inspection.directive.inline.ignored", directive.name),
                ProblemHighlightType.WEAK_WARNING, nameRange,
            )
            return
        }

        val info = SigoDirectives.getInstance().find(directive.prefix, directive.name)
        if (info == null) {
            // Standard //go: directives (build, generate, noescape, ...) are not ours to judge.
            if (directive.prefix == "sigo") {
                holder.registerProblem(
                    comment, SigoBundle.message("inspection.directive.unknown", directive.name),
                    ProblemHighlightType.GENERIC_ERROR_OR_WARNING, nameRange,
                )
            }
            return
        }

        val count = directive.args.size
        val supportsTwoArgForm = info.name in TWO_ARG_SYMBOL_DIRECTIVES
        val effectiveMaxArgs = if (supportsTwoArgForm && info.maxArgs in 0..1) 2 else info.maxArgs
        if (count < info.minArgs || (effectiveMaxArgs >= 0 && count > effectiveMaxArgs)) {
            holder.registerProblem(
                comment,
                SigoBundle.message("inspection.directive.args", "${directive.prefix}:${info.name}", info.syntax.ifEmpty { "-" }),
                ProblemHighlightType.GENERIC_ERROR_OR_WARNING, wholeRange,
            )
        }

        // 2-arg `<LocalName> <LinkName>` forms (e.g. `//sigo:extern initGoroutine runtime.initGoroutine`,
        // `//go:export schedule runtime.schedule`) bind by name and may appear detached at file scope.
        if ("file" in info.appliesTo || (supportsTwoArgForm && count == 2)) return
        val target = DirectivePlacement.target(comment)
        val kinds = DirectivePlacement.kinds(target)
        if (target == null) {
            holder.registerProblem(
                comment, SigoBundle.message("inspection.directive.detached", "${directive.prefix}:${info.name}"),
                ProblemHighlightType.GENERIC_ERROR_OR_WARNING, nameRange,
            )
            return
        }
        if (info.appliesTo.none { it in kinds }) {
            holder.registerProblem(
                comment,
                SigoBundle.message("inspection.directive.wrong.target", "${directive.prefix}:${info.name}", info.appliesTo.joinToString(", ")),
                ProblemHighlightType.GENERIC_ERROR_OR_WARNING, nameRange,
            )
            return
        }

        if (info.name == "interrupt" && target is GoFunctionOrMethodDeclaration) {
            val signature = target.signature
            val plainFunc = target is GoFunctionDeclaration
            val noParams = signature?.parameters?.parameterDeclarationList.isNullOrEmpty()
            val noResult = signature?.result == null
            if (!plainFunc || !noParams || !noResult) {
                holder.registerProblem(
                    comment, SigoBundle.message("inspection.directive.interrupt.signature"),
                    ProblemHighlightType.GENERIC_ERROR_OR_WARNING, nameRange,
                )
            }
        }
    }

    companion object {
        private val TWO_ARG_SYMBOL_DIRECTIVES = setOf("export", "extern", "linkname")
    }
}
