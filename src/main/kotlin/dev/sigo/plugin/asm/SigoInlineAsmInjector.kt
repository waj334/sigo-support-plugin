package dev.sigo.plugin.asm

import com.goide.psi.GoStringLiteral
import com.intellij.lang.injection.MultiHostInjector
import com.intellij.lang.injection.MultiHostRegistrar
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement

/**
 * Injects [SigoAsmLanguage] into the template string literal(s) of
 * `asm.Inline(...)` and `asm.InlineWithResult[T](...)` calls so inline assembly
 * gets full instruction, register, immediate, comment, and `{{alias}}`
 * highlighting directly inside Go editors.
 */
class SigoInlineAsmInjector : MultiHostInjector {
    override fun elementsToInjectIn(): List<Class<out PsiElement>> =
        listOf(GoStringLiteral::class.java)

    override fun getLanguagesToInject(registrar: MultiHostRegistrar, context: PsiElement) {
        val literal = context as? GoStringLiteral ?: return
        if (!literal.isValidHost) return
        if (literal.textLength < 2) return
        if (SigoInlineAsmUtil.findEnclosingInlineAsmCall(literal) == null) return

        val innerRange = TextRange(1, literal.textLength - 1)
        if (innerRange.isEmpty) return
        registrar.startInjecting(SigoAsmLanguage)
        registrar.addPlace(null, null, literal, innerRange)
        registrar.doneInjecting()
    }
}
