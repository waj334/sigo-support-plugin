package dev.sigo.plugin.asm

import com.goide.psi.GoStringLiteral
import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionProvider
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.CompletionType
import com.intellij.codeInsight.completion.PrioritizedLookupElement
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.patterns.PlatformPatterns
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.ProcessingContext

/**
 * Code completion for [SigoAsmLanguage]:
 * - Inside `asm.Inline(...)`: offers declared `{{alias}}` placeholders (from
 *   `asm.In` / `asm.Out` / `asm.InOut` constraints) and registers.
 * - Inside `.S` / `.s` files: offers labels defined in the file, GAS directives,
 *   and registers.
 */
class SigoAsmCompletionContributor : CompletionContributor() {
    init {
        extend(
            CompletionType.BASIC,
            PlatformPatterns.psiElement().withLanguage(SigoAsmLanguage),
            Provider(),
        )
    }

    private class Provider : CompletionProvider<CompletionParameters>() {
        override fun addCompletions(
            parameters: CompletionParameters,
            context: ProcessingContext,
            result: CompletionResultSet,
        ) {
            val file = parameters.originalFile
            val project = file.project
            val host = InjectedLanguageManager.getInstance(project).getInjectionHost(file)

            val docText = parameters.editor.document.charsSequence
            val offset = parameters.offset
            val insideBraces = offset >= 2 && docText.subSequence(offset - 2, offset).toString() == "{{"

            if (host is GoStringLiteral) {
                val call = SigoInlineAsmUtil.findEnclosingInlineAsmCall(host)
                if (call != null) {
                    val constraints = SigoInlineAsmUtil.extractConstraints(call)
                    val seen = HashSet<String>()
                    for (c in constraints.declared) {
                        if (!seen.add(c.alias)) continue
                        val insert = if (insideBraces) "${c.alias}}}" else "{{${c.alias}}}"
                        val item = LookupElementBuilder.create(insert)
                            .withPresentableText("{{${c.alias}}}")
                            .withLookupString(c.alias)
                            .withTypeText(c.direction.label, true)
                            .bold()
                        result.addElement(PrioritizedLookupElement.withPriority(item, 100.0))
                    }
                    if (insideBraces) return
                }
            } else {
                // Standalone assembly file: offer labels defined in this file and GAS directives.
                val seenLabels = HashSet<String>()
                for (el in PsiTreeUtil.findChildrenOfType(file, com.intellij.psi.PsiElement::class.java)) {
                    if (el.node.elementType == SigoAsmTokenTypes.LABEL_DEF) {
                        val name = el.text.removeSuffix(":")
                        if (name.isNotEmpty() && !name[0].isDigit() && seenLabels.add(name)) {
                            result.addElement(
                                PrioritizedLookupElement.withPriority(
                                    LookupElementBuilder.create(name).withTypeText("label", true),
                                    60.0,
                                )
                            )
                        }
                    }
                }
                for (dir in COMMON_DIRECTIVES) {
                    result.addElement(
                        PrioritizedLookupElement.withPriority(
                            LookupElementBuilder.create(dir).withTypeText("directive", true),
                            40.0,
                        )
                    )
                }
            }

            for (reg in COMMON_REGISTERS) {
                result.addElement(
                    PrioritizedLookupElement.withPriority(
                        LookupElementBuilder.create(reg).withTypeText("register", true),
                        20.0,
                    )
                )
            }
        }
    }

    companion object {
        private val COMMON_DIRECTIVES = listOf(
            ".syntax unified", ".thumb", ".thumb_func", ".global", ".weak", ".local",
            ".type", ".size", ".section", ".text", ".data", ".rodata", ".bss",
            ".align", ".balign", ".p2align", ".equ", ".set",
            ".word", ".long", ".short", ".hword", ".byte", ".quad", ".asciz", ".string",
            ".space", ".zero", ".rept", ".endr", ".macro", ".endm",
            ".option", ".literal", ".literal_position", ".ltorg", ".cpu", ".fpu", ".arch",
        )

        private val COMMON_REGISTERS = listOf(
            // ARM / Cortex-M
            "r0", "r1", "r2", "r3", "r4", "r5", "r6", "r7",
            "r8", "r9", "r10", "r11", "r12", "sp", "lr", "pc",
            "msp", "psp", "primask", "basepri", "faultmask", "control", "ipsr", "xpsr", "fpscr",
            // RISC-V
            "zero", "ra", "gp", "tp",
            "t0", "t1", "t2", "t3", "t4", "t5", "t6",
            "s0", "s1", "s2", "s3", "s4", "s5", "s6", "s7", "s8", "s9", "s10", "s11",
            "a0", "a1", "a2", "a3", "a4", "a5", "a6", "a7",
            "mstatus", "mtvec", "mepc", "mcause", "mscratch", "mhartid", "mie", "mip",
            // Xtensa
            "a8", "a9", "a10", "a11", "a12", "a13", "a14", "a15",
            "sar", "ps", "windowbase", "windowstart", "vecbase", "ccount",
        )
    }
}
