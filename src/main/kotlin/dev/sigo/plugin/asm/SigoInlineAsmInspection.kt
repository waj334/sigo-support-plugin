package dev.sigo.plugin.asm

import com.goide.psi.GoCallExpr
import com.goide.psi.GoFile
import com.goide.psi.GoStringLiteral
import com.goide.psi.GoVisitor
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElementVisitor
import dev.sigo.plugin.SigoBundle

/**
 * Validates SiGo `asm.Inline(...)` / `asm.InlineWithResult[T](...)` calls:
 * - empty assembly template
 * - undefined `{{alias}}` placeholder
 * - out-of-range `$N` numeric constraint index
 * - duplicate constraint alias
 * - unused constraint alias
 */
class SigoInlineAsmInspection : LocalInspectionTool() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor {
        if (holder.file !is GoFile) return PsiElementVisitor.EMPTY_VISITOR
        return object : GoVisitor() {
            override fun visitCallExpr(call: GoCallExpr) {
                if (!SigoInlineAsmUtil.isInlineAsmCall(call)) return
                checkCall(call, holder)
            }
        }
    }

    private fun checkCall(call: GoCallExpr, holder: ProblemsHolder) {
        val args = call.argumentList.expressionList
        if (args.isEmpty()) return
        val templateExpr = args[0]
        val literals = SigoInlineAsmUtil.extractTemplateLiterals(templateExpr) ?: return
        val combinedText = literals.joinToString("") { it.decodedText }
        if (combinedText.isBlank()) {
            holder.registerProblem(
                templateExpr,
                SigoBundle.message("inspection.asm.empty"),
                ProblemHighlightType.ERROR,
            )
            return
        }

        val constraints = SigoInlineAsmUtil.extractConstraints(call)
        val declaredNames = LinkedHashSet<String>()
        for (c in constraints.declared) {
            if (!declaredNames.add(c.alias)) {
                holder.registerProblem(
                    c.element,
                    SigoBundle.message("inspection.asm.duplicate.alias", c.alias),
                    ProblemHighlightType.WARNING,
                )
            }
        }

        val usedAliases = HashSet<String>()
        var hasNumericPlaceholders = false

        for (lit in literals) {
            val decoded = lit.decodedText
            for (match in SigoInlineAsmUtil.ALIAS_PLACEHOLDER_REGEX.findAll(decoded)) {
                val alias = match.groupValues[1]
                usedAliases += alias
                if (!constraints.hasDynamicAlias && alias !in declaredNames) {
                    val range = hostRangeForDecodedMatch(lit, match.range)
                    holder.registerProblem(
                        lit,
                        SigoBundle.message("inspection.asm.undefined.alias", alias),
                        ProblemHighlightType.ERROR,
                        range,
                    )
                }
            }
            for (match in SigoInlineAsmUtil.NUMERIC_PLACEHOLDER_REGEX.findAll(decoded)) {
                hasNumericPlaceholders = true
                val idx = match.groupValues[1].toIntOrNull() ?: continue
                if (idx >= constraints.totalCount) {
                    val range = hostRangeForDecodedMatch(lit, match.range)
                    holder.registerProblem(
                        lit,
                        SigoBundle.message("inspection.asm.index.out.of.range", match.value, constraints.totalCount),
                        ProblemHighlightType.ERROR,
                        range,
                    )
                }
            }
        }

        if (!hasNumericPlaceholders && !constraints.hasDynamicAlias) {
            for (c in constraints.declared) {
                if (c.alias !in usedAliases) {
                    holder.registerProblem(
                        c.element,
                        SigoBundle.message("inspection.asm.unused.alias", c.alias),
                        ProblemHighlightType.LIKE_UNUSED_SYMBOL,
                    )
                }
            }
        }
    }

    /** Maps a match range in [lit]'s decoded text back to a [TextRange] inside [lit]. */
    private fun hostRangeForDecodedMatch(lit: GoStringLiteral, decodedRange: IntRange): TextRange {
        val inner = TextRange(1, (lit.textLength - 1).coerceAtLeast(1))
        val escaper = lit.createLiteralTextEscaper()
        if (!escaper.decode(inner, StringBuilder())) return inner
        val start = escaper.getOffsetInHost(decodedRange.first, inner)
        val end = escaper.getOffsetInHost(decodedRange.last + 1, inner)
        return if (start in 0 until end && end <= lit.textLength) {
            TextRange(start, end)
        } else {
            inner
        }
    }
}
