package dev.sigo.plugin

import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.tree.IElementType
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.sigo.plugin.asm.SigoAsmFileType
import dev.sigo.plugin.asm.SigoAsmFileTypeOverrider
import dev.sigo.plugin.asm.SigoAsmLanguage
import dev.sigo.plugin.asm.SigoAsmLexer
import dev.sigo.plugin.asm.SigoAsmTokenTypes
import dev.sigo.plugin.asm.SigoInlineAsmInspection
import java.nio.file.Files

class SigoAsmTest : BasePlatformTestCase() {
    fun testLexerHighlightsArmRiscvXtensaAndInlineTemplates() {
        val armTokens = tokenize(
            """
            .syntax unified
            #ifdef __thumb2__
            .type HardfaultHandler, %function
            HardfaultHandler:
                tst   lr, #4
                mrseq r0, msp
                b     1f
            1:  bl    runtime.hardfault // jump
            #endif
            """.trimIndent()
        )
        assertTrue(armTokens.any { it == (SigoAsmTokenTypes.DIRECTIVE to ".syntax") })
        assertTrue(armTokens.any { it == (SigoAsmTokenTypes.PREPROCESSOR to "#ifdef") })
        assertTrue(armTokens.any { it == (SigoAsmTokenTypes.SECTION_FLAG to "%function") })
        assertTrue(armTokens.any { it == (SigoAsmTokenTypes.LABEL_DEF to "HardfaultHandler:") })
        assertTrue(armTokens.any { it == (SigoAsmTokenTypes.INSTRUCTION to "tst") })
        assertTrue(armTokens.any { it == (SigoAsmTokenTypes.REGISTER to "lr") })
        assertTrue(armTokens.any { it == (SigoAsmTokenTypes.NUMBER to "#4") })
        assertTrue(armTokens.any { it == (SigoAsmTokenTypes.INSTRUCTION to "mrseq") })
        assertTrue(armTokens.any { it == (SigoAsmTokenTypes.REGISTER to "r0") })
        assertTrue(armTokens.any { it == (SigoAsmTokenTypes.REGISTER to "msp") })
        assertTrue(armTokens.any { it == (SigoAsmTokenTypes.NUMBER to "1f") })
        assertTrue(armTokens.any { it == (SigoAsmTokenTypes.LABEL_DEF to "1:") })
        assertTrue(armTokens.any { it == (SigoAsmTokenTypes.INSTRUCTION to "bl") })
        assertTrue(armTokens.any { it == (SigoAsmTokenTypes.LINE_COMMENT to "// jump") })

        val riscvTokens = tokenize(
            """
            .section .text.trap, "ax", @progbits
            __trap_vector:
                addi sp, sp, -128
                csrr t0, mepc
            """.trimIndent()
        )
        assertTrue(riscvTokens.any { it == (SigoAsmTokenTypes.SECTION_FLAG to "@progbits") })
        assertTrue(riscvTokens.any { it == (SigoAsmTokenTypes.INSTRUCTION to "addi") })
        assertTrue(riscvTokens.any { it == (SigoAsmTokenTypes.REGISTER to "sp") })
        assertTrue(riscvTokens.any { it == (SigoAsmTokenTypes.INSTRUCTION to "csrr") })
        assertTrue(riscvTokens.any { it == (SigoAsmTokenTypes.REGISTER to "t0") })
        assertTrue(riscvTokens.any { it == (SigoAsmTokenTypes.REGISTER to "mepc") })

        val xtensaTokens = tokenize(
            """
            runtime.coroswitch_inner:
                entry a1, 48
                rsr   a9, windowbase
                retw
            """.trimIndent()
        )
        assertTrue(xtensaTokens.any { it == (SigoAsmTokenTypes.LABEL_DEF to "runtime.coroswitch_inner:") })
        assertTrue(xtensaTokens.any { it == (SigoAsmTokenTypes.INSTRUCTION to "entry") })
        assertTrue(xtensaTokens.any { it == (SigoAsmTokenTypes.REGISTER to "a1") })
        assertTrue(xtensaTokens.any { it == (SigoAsmTokenTypes.REGISTER to "windowbase") })
        assertTrue(xtensaTokens.any { it == (SigoAsmTokenTypes.INSTRUCTION to "retw") })

        val inlineTokens = tokenize("mrs {{pm}}, primask; cpsid i\nadds {{sum}}, $0, #1")
        assertTrue(inlineTokens.any { it == (SigoAsmTokenTypes.INSTRUCTION to "mrs") })
        assertTrue(inlineTokens.any { it == (SigoAsmTokenTypes.TEMPLATE_PLACEHOLDER to "{{pm}}") })
        assertTrue(inlineTokens.any { it == (SigoAsmTokenTypes.REGISTER to "primask") })
        assertTrue(inlineTokens.any { it == (SigoAsmTokenTypes.SEMICOLON to ";") })
        assertTrue(inlineTokens.any { it == (SigoAsmTokenTypes.INSTRUCTION to "cpsid") })
        assertTrue(inlineTokens.any { it == (SigoAsmTokenTypes.TEMPLATE_PLACEHOLDER to "{{sum}}") })
        assertTrue(inlineTokens.any { it == (SigoAsmTokenTypes.TEMPLATE_PLACEHOLDER to "$0") })
    }

    fun testFileTypeOverriderSeparatesGnuFromPlan9() {
        val tempDir = FileUtil.createTempDirectory("sigo-asm-ft", null).toPath()
        try {
            val sigoDir = tempDir.resolve("fw")
            Files.createDirectories(sigoDir)
            Files.writeString(sigoDir.resolve("target.yaml"), "cpu: rp2040\n")
            val gnuUpper = sigoDir.resolve("boot.S").also { Files.writeString(it, ".syntax unified\nnop\n") }
            val gnuLower = sigoDir.resolve("helper.s").also { Files.writeString(it, ".global helper\nhelper:\n  bx lr\n") }
            val plan9 = sigoDir.resolve("equal_riscv64.s").also {
                Files.writeString(it, "TEXT ·Equal(SB),NOSPLIT,$0-25\n\tRET\n")
            }
            val hostDir = tempDir.resolve("host")
            Files.createDirectories(hostDir)
            Files.writeString(hostDir.resolve("go.mod"), "module example.com/host\n")
            val hostLower = hostDir.resolve("foo.s").also { Files.writeString(it, "nop\n") }

            val overrider = SigoAsmFileTypeOverrider()
            val lfs = LocalFileSystem.getInstance()
            assertEquals(SigoAsmFileType, overrider.getOverriddenFileType(lfs.refreshAndFindFileByNioFile(gnuUpper)!!))
            assertEquals(SigoAsmFileType, overrider.getOverriddenFileType(lfs.refreshAndFindFileByNioFile(gnuLower)!!))
            assertNull(overrider.getOverriddenFileType(lfs.refreshAndFindFileByNioFile(plan9)!!))
            assertNull(overrider.getOverriddenFileType(lfs.refreshAndFindFileByNioFile(hostLower)!!))
        } finally {
            FileUtil.delete(tempDir)
        }
    }

    fun testInjectsSigoAsmIntoAsmInlineStrings() {
        myFixture.configureByText(
            "main.go",
            """
            package main

            import "asm"

            func readMask() uint32 {
                var mask uint32
                asm.Inline(`mrs {{dst}}, primask`, asm.Out(asm.Alias("dst"), &mask))
                _ = "plain string"
                return mask
            }
            """.trimIndent(),
        )
        val literals = com.intellij.psi.util.PsiTreeUtil.findChildrenOfType(
            myFixture.file,
            com.goide.psi.GoStringLiteral::class.java,
        )
        val mgr = InjectedLanguageManager.getInstance(project)
        val asmLiteral = literals.first { "mrs" in it.text }
        val plainLiteral = literals.first { "plain string" in it.text }
        val injectedFiles = mgr.getInjectedPsiFiles(asmLiteral)
        assertNotNull("Expected SigoAsm injection inside asm.Inline template", injectedFiles)
        assertTrue(injectedFiles!!.any { it.first.language == SigoAsmLanguage })
        assertNull("Plain Go string should not get SigoAsm injection", mgr.getInjectedPsiFiles(plainLiteral))
    }

    fun testInlineAsmInspectionChecksAliasesAndRanges() {
        myFixture.enableInspections(SigoInlineAsmInspection())
        myFixture.configureByText(
            "asm_check.go",
            """
            package main

            import (
                "asm"
                "asm/register"
            )

            func test(x uint32) uint32 {
                var out uint32
                asm.Inline("mrs {{out}}, primask", asm.Out(&out))
                asm.Inline("rev {{dst}}, {{x}}", asm.Out(asm.Alias("dst"), &out), asm.In(x), asm.Clobber(register.Memory))
                asm.Inline("mov $0, $1", asm.Out(&out), asm.In(x))

                asm.Inline(<error descr="Inline assembly template cannot be empty">""</error>)
                asm.Inline("mov <error descr="Undefined inline assembly alias 'typo'">{{typo}}</error>, {{x}}", asm.In(x))
                asm.Inline("mov <error descr="Constraint $2 is out of range (1 constraint declared)">$2</error>, $0", asm.In(x))
                asm.Inline("nop", asm.In(<warning descr="Inline assembly constraint 'x' is not referenced in the template">x</warning>))
                asm.Inline("add {{v}}, {{v}}", asm.In(asm.Alias("v"), x), asm.In(asm.Alias(<warning descr="Duplicate inline assembly alias 'v'">"v"</warning>), x))
                return out
            }
            """.trimIndent(),
        )
        myFixture.checkHighlighting(true, false, true)
    }

    fun testInlineAsmCompletionSuggestsDeclaredAliases() {
        myFixture.configureByText(
            "complete.go",
            """
            package main

            import "asm"

            func f(src uint32) uint32 {
                var dst uint32
                asm.Inline(`mov {{<caret>`, asm.Out(asm.Alias("result"), &dst), asm.In(src))
                return dst
            }
            """.trimIndent(),
        )
        val items = myFixture.completeBasic()
        assertNotNull(items)
        val strings = items!!.map { it.lookupString }
        assertTrue("Expected 'result}}' in $strings", "result}}" in strings)
        assertTrue("Expected 'src}}' in $strings", "src}}" in strings)
    }

    fun testStandaloneAssemblyCompletionSuggestsLabelsAndDirectives() {
        myFixture.configureByText(
            "handler.S",
            """
            .syntax unified
            .global my_handler
            my_handler:
                b my_<caret>
            """.trimIndent(),
        )
        val items = myFixture.completeBasic()
        val lookup = items?.map { it.lookupString }.orEmpty()
        assertTrue("Expected label 'my_handler' in $lookup", "my_handler" in lookup || myFixture.file.text.contains("b my_handler"))
    }

    private fun tokenize(text: String): List<Pair<IElementType, String>> {
        val lexer = SigoAsmLexer()
        lexer.start(text)
        val out = mutableListOf<Pair<IElementType, String>>()
        while (lexer.tokenType != null) {
            out += lexer.tokenType!! to text.substring(lexer.tokenStart, lexer.tokenEnd)
            lexer.advance()
        }
        return out
    }
}
