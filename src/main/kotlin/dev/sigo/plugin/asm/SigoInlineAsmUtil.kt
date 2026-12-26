package dev.sigo.plugin.asm

import com.goide.psi.GoAddExpr
import com.goide.psi.GoCallExpr
import com.goide.psi.GoExpression
import com.goide.psi.GoFile
import com.goide.psi.GoIndexOrSliceExpr
import com.goide.psi.GoParenthesesExpr
import com.goide.psi.GoReferenceExpression
import com.goide.psi.GoStringLiteral
import com.goide.psi.GoUnaryExpr
import com.intellij.psi.PsiElement

internal enum class ConstraintDirection(val label: String) {
    IN("asm.In"),
    OUT("asm.Out"),
    IN_OUT("asm.InOut"),
}

internal data class DeclaredConstraint(
    val alias: String,
    val direction: ConstraintDirection,
    val element: PsiElement,
)

internal data class InlineAsmConstraints(
    val declared: List<DeclaredConstraint>,
    /** Total number of constraint arguments after the template string (for `$0`, `$1`, ...). */
    val totalCount: Int,
    /** True if any `asm.Alias(...)` used a non-literal expression (e.g. a named constant). */
    val hasDynamicAlias: Boolean,
)

/** Shared PSI helpers for SiGo's `asm.Inline(...)` and `asm.InlineWithResult[T](...)` calls. */
internal object SigoInlineAsmUtil {
    private val INLINE_NAMES = setOf("Inline", "InlineWithResult")
    private val DIRECTION_MAP = mapOf(
        "In" to ConstraintDirection.IN,
        "Out" to ConstraintDirection.OUT,
        "InOut" to ConstraintDirection.IN_OUT,
    )

    val ALIAS_PLACEHOLDER_REGEX = Regex("""\{\{([a-zA-Z][a-zA-Z0-9_]*)\}\}""")
    val NUMERIC_PLACEHOLDER_REGEX = Regex("""\$([0-9]+)""")

    /** Returns true if [call] invokes `asm.Inline` or `asm.InlineWithResult` from SiGo's `"asm"` package. */
    fun isInlineAsmCall(call: GoCallExpr): Boolean {
        val file = call.containingFile as? GoFile ?: return false
        val ref = unwrapCalleeRef(call.expression) ?: return false
        val fnName = ref.identifier.text
        if (fnName !in INLINE_NAMES) return false
        val qualifier = (ref.qualifier as? GoReferenceExpression)?.identifier?.text ?: return false
        return qualifierMatchesImport(file, qualifier, "asm")
    }

    /**
     * If [literal] is (or is part of a `+` concatenation in) the template argument
     * (arg 0) of an `asm.Inline` / `asm.InlineWithResult` call, returns that call.
     */
    fun findEnclosingInlineAsmCall(literal: GoStringLiteral): GoCallExpr? {
        var current: PsiElement = literal
        while (current.parent is GoAddExpr || current.parent is GoParenthesesExpr) {
            current = current.parent
        }
        val argList = current.parent ?: return null
        val call = argList.parent as? GoCallExpr ?: return null
        if (call.argumentList.expressionList.firstOrNull() !== current) return null
        return if (isInlineAsmCall(call)) call else null
    }

    /**
     * Extracts all [GoStringLiteral] pieces of a pure literal / `+`-concatenated
     * template expression, or returns null if any part is a non-literal expression
     * (such as a named string constant).
     */
    fun extractTemplateLiterals(expr: GoExpression): List<GoStringLiteral>? {
        val out = mutableListOf<GoStringLiteral>()
        fun collect(e: GoExpression?): Boolean = when (e) {
            is GoStringLiteral -> {
                out += e
                true
            }
            is GoParenthesesExpr -> collect(e.expression)
            is GoAddExpr -> collect(e.left) && collect(e.right)
            else -> false
        }
        return if (collect(expr)) out else null
    }

    /** Extracts declared constraint aliases from arguments `1..N` of an `asm.Inline` call. */
    fun extractConstraints(call: GoCallExpr): InlineAsmConstraints {
        val file = call.containingFile as? GoFile
        val args = call.argumentList.expressionList.drop(1)
        val declared = mutableListOf<DeclaredConstraint>()
        var hasDynamicAlias = false

        for (rawArg in args) {
            val arg = unwrapParens(rawArg) as? GoCallExpr ?: continue
            val callee = unwrapCalleeRef(arg.expression) ?: continue
            val qual = (callee.qualifier as? GoReferenceExpression)?.identifier?.text ?: continue
            if (file != null && !qualifierMatchesImport(file, qual, "asm")) continue
            val direction = DIRECTION_MAP[callee.identifier.text] ?: continue

            var explicitAlias: String? = null
            var explicitAliasElement: PsiElement? = null
            var implicitAlias: String? = null
            var implicitAliasElement: PsiElement? = null

            for (rawSub in arg.argumentList.expressionList) {
                val sub = unwrapParens(rawSub)
                when (sub) {
                    is GoCallExpr -> {
                        val subRef = unwrapCalleeRef(sub.expression)
                        val subQual = (subRef?.qualifier as? GoReferenceExpression)?.identifier?.text
                        val subName = subRef?.identifier?.text
                        if (subName == "Alias" && subQual != null &&
                            (file == null || qualifierMatchesImport(file, subQual, "asm"))
                        ) {
                            val aliasArg = sub.argumentList.expressionList.firstOrNull()?.let(::unwrapParens)
                            if (aliasArg is GoStringLiteral) {
                                explicitAlias = aliasArg.decodedText.trim()
                                explicitAliasElement = aliasArg
                            } else {
                                hasDynamicAlias = true
                            }
                        }
                    }
                    is GoUnaryExpr -> {
                        val inner = sub.expression?.let(::unwrapParens)
                        if (inner is GoReferenceExpression && inner.qualifier == null && implicitAlias == null) {
                            implicitAlias = inner.identifier.text
                            implicitAliasElement = sub
                        }
                    }
                    is GoReferenceExpression -> {
                        // Skip qualified constants like `register.R` or `asm.Reserve`.
                        if (sub.qualifier == null && implicitAlias == null) {
                            implicitAlias = sub.identifier.text
                            implicitAliasElement = sub
                        }
                    }
                }
            }

            val finalAlias = explicitAlias?.takeIf { it.isNotEmpty() } ?: implicitAlias
            val finalElement = if (!explicitAlias.isNullOrEmpty()) explicitAliasElement ?: arg else implicitAliasElement ?: arg
            if (finalAlias != null) {
                declared += DeclaredConstraint(finalAlias, direction, finalElement)
            }
        }

        return InlineAsmConstraints(
            declared = declared,
            totalCount = args.size,
            hasDynamicAlias = hasDynamicAlias,
        )
    }

    private fun unwrapCalleeRef(expr: GoExpression?): GoReferenceExpression? {
        val unwrapped = unwrapParens(expr)
        return when (unwrapped) {
            is GoReferenceExpression -> unwrapped
            is GoIndexOrSliceExpr -> unwrapParens(unwrapped.expression) as? GoReferenceExpression
            else -> null
        }
    }

    private fun unwrapParens(expr: GoExpression?): GoExpression? {
        var cur = expr
        while (cur is GoParenthesesExpr) cur = cur.expression
        return cur
    }

    private fun qualifierMatchesImport(file: GoFile, qualifier: String, importPath: String): Boolean {
        for (spec in file.imports) {
            if (spec.path != importPath) continue
            val effectiveName = spec.alias?.takeIf { it.isNotEmpty() }
                ?: importPath.substringAfterLast('/')
            if (effectiveName == qualifier) return true
        }
        return false
    }
}
