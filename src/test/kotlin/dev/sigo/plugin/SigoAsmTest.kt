package dev.sigo.plugin

import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.tree.IElementType
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.sigo.plugin.asm.SigoAsmDocumentationProvider
import dev.sigo.plugin.asm.SigoAsmFileType
import dev.sigo.plugin.asm.SigoAsmFileTypeOverrider
import dev.sigo.plugin.asm.SigoAsmGotoDeclarationHandler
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

    fun testGotoDeclarationResolvesAsmLabelsConstantsGoExportsAndInlineAliases() {
        val handler = SigoAsmGotoDeclarationHandler()

        // 1. Go runtime file exporting `runtime.currentCPUSlot`, `runtime.cpus`, `runtime.gcSTWRequested`, and declaring `runtime.schedule`
        myFixture.addFileToProject(
            "runtime/multicore.go",
            """
            package runtime

            //sigo:export cpus runtime.cpus
            var cpus [4]uintptr

            var (
                //go:export gcSTWRequested runtime.gcSTWRequested
                gcSTWRequested uint32
            )

            //go:export currentCPUSlot runtime.currentCPUSlot
            //go:nosplit
            func currentCPUSlot() uintptr { return 0 }

            func schedule() {}
            """.trimIndent(),
        )

        // 2. Another assembly file defining `runtime.exec:`
        myFixture.addFileToProject(
            "exec.S",
            """
            .global runtime.exec
            runtime.exec:
                bx lr
            """.trimIndent(),
        )

        // 3. Assembly file referencing same-file label, .equ constant, 1f/2b numeric labels, cross-file asm, and Go symbols
        val asmFile = myFixture.configureByText(
            "goroutine.S",
            """
            .equ FRAME_SIZE, 128
            #define MAGIC_VAL 42
            .global PendSV_Handler
            PendSV_Handler:
                addi sp, sp, -FRAME_SIZE
                mov  r0, #MAGIC_VAL
                beq  .Lrestore
                b    1f
            .Lrestore:
                bl   runtime.currentCPUSlot
                ldr  r3, =runtime.cpus
                ldr  r2, =runtime.gcSTWRequested
                bl   runtime.schedule
                bl   runtime.exec
            1:
                b    1b
            """.trimIndent(),
        )

        fun resolveAt(needle: String): List<com.intellij.psi.PsiElement> {
            val idx = asmFile.text.lastIndexOf(needle)
            assertTrue("Needle not found: $needle", idx >= 0)
            val leaf = asmFile.findElementAt(idx + 1)!!
            return handler.getGotoDeclarationTargets(leaf, idx + 1, myFixture.editor)?.toList().orEmpty()
        }

        // Same-file .equ constant
        val frameTargets = resolveAt("-FRAME_SIZE")
        assertTrue("Expected FRAME_SIZE def", frameTargets.any { it.text == "FRAME_SIZE" && it.textOffset < asmFile.text.indexOf("PendSV_Handler:") })

        // Same-file #define macro
        val magicTargets = resolveAt("MAGIC_VAL\n")
        assertTrue("Expected MAGIC_VAL def", magicTargets.any { it.text == "MAGIC_VAL" && it.textOffset < asmFile.text.indexOf("PendSV_Handler:") })

        // Same-file .Lrestore label
        val localLabelTargets = resolveAt(".Lrestore\n")
        assertTrue("Expected .Lrestore: def", localLabelTargets.any { it.text == ".Lrestore:" })

        // Numeric forward `1f` and backward `1b`
        val fwdIdx = asmFile.text.indexOf("1f")
        val fwdTargets = handler.getGotoDeclarationTargets(asmFile.findElementAt(fwdIdx)!!, fwdIdx, myFixture.editor)?.toList().orEmpty()
        assertTrue("Expected 1: forward label", fwdTargets.any { it.text == "1:" && it.textOffset > fwdIdx })
        val bwdIdx = asmFile.text.indexOf("1b")
        val bwdTargets = handler.getGotoDeclarationTargets(asmFile.findElementAt(bwdIdx)!!, bwdIdx, myFixture.editor)?.toList().orEmpty()
        assertTrue("Expected 1: backward label", bwdTargets.any { it.text == "1:" && it.textOffset < bwdIdx })

        // Assembly -> Go //go:export currentCPUSlot runtime.currentCPUSlot (with stacked //go:nosplit)
        val cpuSlotIdx = asmFile.text.indexOf("runtime.currentCPUSlot")
        val cpuSlotTargets = handler.getGotoDeclarationTargets(asmFile.findElementAt(cpuSlotIdx)!!, cpuSlotIdx, myFixture.editor)?.toList().orEmpty()
        assertTrue(
            "Expected func currentCPUSlot(), got: ${cpuSlotTargets.map { it.text }}",
            cpuSlotTargets.any { it is com.goide.psi.GoFunctionDeclaration && it.name == "currentCPUSlot" },
        )

        // Assembly -> Go //sigo:export cpus runtime.cpus and var (...) //go:export gcSTWRequested
        val cpusIdx = asmFile.text.indexOf("runtime.cpus")
        val cpusTargets = handler.getGotoDeclarationTargets(asmFile.findElementAt(cpusIdx)!!, cpusIdx, myFixture.editor)?.toList().orEmpty()
        assertTrue(
            "Expected var cpus, got: ${cpusTargets.map { it.text }}",
            cpusTargets.any { it is com.goide.psi.GoVarDefinition && it.name == "cpus" },
        )
        val stwIdx = asmFile.text.indexOf("runtime.gcSTWRequested")
        val stwTargets = handler.getGotoDeclarationTargets(asmFile.findElementAt(stwIdx)!!, stwIdx, myFixture.editor)?.toList().orEmpty()
        assertTrue(
            "Expected var gcSTWRequested, got: ${stwTargets.map { it.text }}",
            stwTargets.any { it is com.goide.psi.GoVarDefinition && it.name == "gcSTWRequested" },
        )

        // Assembly -> Go package runtime func schedule()
        val schedIdx = asmFile.text.indexOf("runtime.schedule")
        val schedTargets = handler.getGotoDeclarationTargets(asmFile.findElementAt(schedIdx)!!, schedIdx, myFixture.editor)?.toList().orEmpty()
        assertTrue(
            "Expected func schedule(), got: ${schedTargets.map { it.text }}",
            schedTargets.any { it is com.goide.psi.GoFunctionDeclaration && it.name == "schedule" },
        )

        // Assembly -> cross-file assembly label `runtime.exec:`
        val execIdx = asmFile.text.indexOf("runtime.exec")
        val execTargets = handler.getGotoDeclarationTargets(asmFile.findElementAt(execIdx)!!, execIdx, myFixture.editor)?.toList().orEmpty()
        assertTrue(
            "Expected runtime.exec: in exec.S, got: ${execTargets.map { it.text }}",
            execTargets.any { it.text == "runtime.exec:" && it.containingFile.name == "exec.S" },
        )

        // 4. Go //sigo:extern comment -> assembly label `runtime.exec:` AND inline asm {{dst}} -> asm.Alias("dst")
        val goFile = myFixture.configureByText(
            "nav.go",
            """
            package main

            import "asm"

            //sigo:extern exec runtime.exec
            func exec()

            func readMask() uint32 {
                var mask uint32
                asm.Inline(`mrs {{dst}}, primask`, asm.Out(asm.Alias("dst"), &mask))
                return mask
            }
            """.trimIndent(),
        )
        val externIdx = goFile.text.indexOf("runtime.exec")
        val externComment = goFile.findElementAt(externIdx)!!
        val externTargets = handler.getGotoDeclarationTargets(externComment, externIdx + 2, myFixture.editor)?.toList().orEmpty()
        assertTrue(
            "Expected runtime.exec: from //sigo:extern comment, got: ${externTargets.map { it.text }}",
            externTargets.any { it.text == "runtime.exec:" && it.containingFile.name == "exec.S" },
        )
        val externFuncIdx = goFile.text.indexOf("func exec()") + "func ".length
        val externFuncIdent = goFile.findElementAt(externFuncIdx)!!
        val externFuncTargets = handler.getGotoDeclarationTargets(externFuncIdent, externFuncIdx, myFixture.editor)?.toList().orEmpty()
        assertTrue(
            "Expected runtime.exec: from bodyless func exec(), got: ${externFuncTargets.map { it.text }}",
            externFuncTargets.any { it.text == "runtime.exec:" && it.containingFile.name == "exec.S" },
        )

        val lit = com.intellij.psi.util.PsiTreeUtil.findChildrenOfType(goFile, com.goide.psi.GoStringLiteral::class.java)
            .first { "mrs" in it.text }
        val injectedFile = InjectedLanguageManager.getInstance(project).getInjectedPsiFiles(lit)!!.first().first
        val placeholderOffset = injectedFile.text.indexOf("{{dst}}")
        val placeholderLeaf = injectedFile.findElementAt(placeholderOffset + 2)!!
        val aliasTargets = handler.getGotoDeclarationTargets(placeholderLeaf, placeholderOffset + 2, null)?.toList().orEmpty()
        assertTrue(
            "Expected asm.Alias(\"dst\") target, got: ${aliasTargets.map { it.text }}",
            aliasTargets.any { it.text == "\"dst\"" },
        )
    }

    fun testFindUsagesFindsAssemblyUsagesOfGoDeclsAndAsmLabels() {
        val runtimeFile = myFixture.addFileToProject(
            "runtime/multicore.go",
            """
            package runtime

            //go:export currentCPUSlot runtime.currentCPUSlot
            //go:nosplit
            func currentCPUSlot() uintptr { return 0 }

            func schedule() bool { return false }

            var (
                //go:export gcSTWRequested runtime.gcSTWRequested
                gcSTWRequested uint32
            )

            //sigo:export exit _exit
            func exit(code int) {}

            //sigo:extern exec runtime.exec
            func exec()
            """.trimIndent(),
        ) as com.goide.psi.GoFile

        myFixture.addFileToProject("chip/go.mod", "module pkg.si-go.dev/chip\n\ngo 1.24.0\n")
        val execAsm = myFixture.addFileToProject(
            "chip/arm/cortexm/exec.S",
            """
            .global runtime.exec
            runtime.exec:
                bx lr
            """.trimIndent(),
        )
        val goroutineAsm = myFixture.addFileToProject(
            "chip/arm/cortexm/goroutine.S",
            """
            .equ FRAME_SIZE, 128
            .global runtime.currentCPUSlot
            PendSvHandler:
                addi sp, sp, -FRAME_SIZE
                bl   runtime.currentCPUSlot
                bl   runtime.schedule
                ldr  r2, =runtime.gcSTWRequested
                bl   _exit
                bl   runtime.exec
                beq  .Lrestore
                b    1f
            .Lrestore:
                bx   lr
            1:
                b    1b
            """.trimIndent(),
        )
        // Also verify GNU-syntax lowercase `.s` file overridden to SigoAsmFileType
        myFixture.addFileToProject(
            "chip/riscv/trap.s",
            """
            .text
            trap_entry:
                call runtime.currentCPUSlot
                ret
            """.trimIndent(),
        )

        fun usagesOf(el: com.intellij.psi.PsiElement) =
            com.intellij.psi.search.searches.ReferencesSearch.search(el).findAll()

        // 1. Unexported Go func currentCPUSlot() -> usages across .S and GNU .s in another package directory
        val currentCPUSlot = runtimeFile.functions.first { it.name == "currentCPUSlot" }
        val cpuSlotRefs = usagesOf(currentCPUSlot)
        val cpuSlotAsmFiles = cpuSlotRefs.map { it.element.containingFile.name to it.element.text }
        assertTrue(
            "Expected goroutine.S usages of currentCPUSlot, got: $cpuSlotAsmFiles",
            cpuSlotRefs.count { it.element.containingFile.name == "goroutine.S" && it.element.text == "runtime.currentCPUSlot" } == 2,
        )
        assertTrue(
            "Expected trap.s usage of currentCPUSlot, got: $cpuSlotAsmFiles",
            cpuSlotRefs.any { it.element.containingFile.name == "trap.s" && it.element.text == "runtime.currentCPUSlot" },
        )

        // 2. Unexported Go func schedule() without //go:export -> bl runtime.schedule in goroutine.S
        val schedule = runtimeFile.functions.first { it.name == "schedule" }
        val scheduleRefs = usagesOf(schedule)
        assertTrue(
            "Expected goroutine.S usage of schedule, got: ${scheduleRefs.map { it.element.containingFile.name to it.element.text }}",
            scheduleRefs.any { it.element.containingFile.name == "goroutine.S" && it.element.text == "runtime.schedule" },
        )

        // 3. Exported Go var inside var (...) block -> ldr r2, =runtime.gcSTWRequested
        val stwVar = runtimeFile.vars.first { it.name == "gcSTWRequested" }
        val stwRefs = usagesOf(stwVar)
        assertTrue(
            "Expected goroutine.S usage of gcSTWRequested, got: ${stwRefs.map { it.element.text }}",
            stwRefs.any { it.element.containingFile.name == "goroutine.S" && it.element.text == "runtime.gcSTWRequested" },
        )

        // 4. Custom export linkname //sigo:export exit _exit -> bl _exit
        val exitFunc = runtimeFile.functions.first { it.name == "exit" }
        val exitRefs = usagesOf(exitFunc)
        assertTrue(
            "Expected goroutine.S usage of _exit, got: ${exitRefs.map { it.element.text }}",
            exitRefs.any { it.element.containingFile.name == "goroutine.S" && it.element.text == "_exit" },
        )

        // 5. Same-file assembly .Lrestore: label, numeric 1: label, and .equ FRAME_SIZE constant
        val localLabelDef = goroutineAsm.findElementAt(goroutineAsm.text.indexOf(".Lrestore:"))!!
        val localLabelRefs = usagesOf(localLabelDef)
        assertEquals(listOf(".Lrestore"), localLabelRefs.map { it.element.text })

        val numericLabelDef = goroutineAsm.findElementAt(goroutineAsm.text.indexOf("1:"))!!
        val numericLabelRefs = usagesOf(numericLabelDef)
        assertEquals(setOf("1f", "1b"), numericLabelRefs.map { it.element.text }.toSet())

        val frameSizeDef = goroutineAsm.findElementAt(goroutineAsm.text.indexOf("FRAME_SIZE"))!!
        val frameSizeRefs = usagesOf(frameSizeDef)
        assertEquals(1, frameSizeRefs.size)
        assertEquals("FRAME_SIZE", frameSizeRefs.first().element.text)
        assertTrue(frameSizeRefs.first().element.textOffset > frameSizeDef.textOffset)

        // 6. Cross-file assembly label `runtime.exec:` -> .global, bl runtime.exec, and Go //sigo:extern comment
        val execLabelDef = execAsm.findElementAt(execAsm.text.indexOf("runtime.exec:"))!!
        val execRefs = usagesOf(execLabelDef)
        assertTrue(
            "Expected goroutine.S usage of runtime.exec, got: ${execRefs.map { it.element.containingFile.name to it.element.text }}",
            execRefs.any { it.element.containingFile.name == "goroutine.S" && it.element.text == "runtime.exec" },
        )
        assertTrue(
            "Expected multicore.go //sigo:extern usage of runtime.exec, got: ${execRefs.map { it.element.containingFile.name to it.element.text }}",
            execRefs.any { it.element.containingFile.name == "multicore.go" && it.canonicalText == "runtime.exec" },
        )
    }

    fun testHoverDocumentationAndCtrlHoverReferencesInAsmAndInlineAsm() {
        myFixture.addFileToProject(
            "runtime/multicore.go",
            """
            package runtime

            // currentCPUSlot returns a pointer to the calling CPU core's cpuSlot.
            //
            //go:export currentCPUSlot runtime.currentCPUSlot
            func currentCPUSlot() uintptr { return 0 }

            // schedule selects the context PendSV should restore on the calling core.
            //
            //go:export schedule runtime.schedule
            func schedule() bool { return false }
            """.trimIndent(),
        )

        val asmFile = myFixture.configureByText(
            "goroutine.S",
            """
            // Offsets in runtime.cpuSlot
            .equ CPU_CURRENT_OFFSET, 0
            .equ CPU_LAST_OFFSET, 4

            // PendSvHandler switches goroutines on Cortex-M.
            .global PendSvHandler
            .thumb_func
            PendSvHandler:
                ldr  r3, [r1, #CPU_LAST_OFFSET]
                beq  .Lrun_scheduler
                bl   runtime.currentCPUSlot

            .Lrun_scheduler:
                //------------------------------------------------------------------
                // The outgoing context is now durable.
                //------------------------------------------------------------------
                bl   runtime.schedule
                bx   lr
            """.trimIndent(),
        )

        fun <T> computeInBgtRead(action: () -> T): T =
            com.intellij.openapi.application.ReadAction.nonBlocking<T> { action() }
                .submit(com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService())
                .get()

        // 1. Real IntelliJ Ctrl+Hover and Hover Doc on `bl runtime.schedule` and `bl runtime.currentCPUSlot`
        val schedOffset = asmFile.text.indexOf("runtime.schedule") + 4
        val schedCtrlData = computeInBgtRead {
            com.intellij.codeInsight.navigation.actions.GotoDeclarationOrUsageHandler2
                .getCtrlMouseData(myFixture.editor, asmFile, schedOffset)
        }
        assertNotNull("Expected Ctrl+Hover data on runtime.schedule", schedCtrlData)
        assertTrue("Expected runtime.schedule Ctrl+Hover to be navigatable", schedCtrlData!!.isNavigatable)
        assertTrue("Expected underline range on runtime.schedule", schedCtrlData.ranges.isNotEmpty())
        assertTrue("Expected Go signature in Ctrl+Hover hint, got: ${schedCtrlData.hintText}", schedCtrlData.hintText?.contains("schedule") == true)
        assertEquals(
            com.intellij.codeInsight.navigation.actions.GotoDeclarationOrUsageHandler2.GTDUOutcome.GTD,
            com.intellij.codeInsight.navigation.actions.GotoDeclarationOrUsageHandler2
                .testGTDUOutcomeInNonBlockingReadAction(myFixture.editor, asmFile, schedOffset),
        )
        val schedDocTargets = computeInBgtRead {
            com.intellij.lang.documentation.ide.IdeDocumentationTargetProvider
                .getInstance(project).documentationTargets(myFixture.editor, asmFile, schedOffset)
        }
        assertTrue("Expected Hover DocumentationTarget for runtime.schedule", schedDocTargets.isNotEmpty())

        val goCallOffset = asmFile.text.indexOf("runtime.currentCPUSlot")
        val goRef = asmFile.findReferenceAt(goCallOffset)
        assertNotNull("Expected PsiReference for Ctrl+Hover underline on runtime.currentCPUSlot", goRef)
        val goTarget = goRef!!.resolve()
        assertTrue("Expected GoFunctionDeclaration, got: $goTarget", goTarget is com.goide.psi.GoFunctionDeclaration)
        val goProviders = com.intellij.lang.LanguageDocumentation.INSTANCE.allForLanguage(goTarget!!.language)
        val goQuickNav = goProviders.firstNotNullOfOrNull { it.getQuickNavigateInfo(goTarget, asmFile.findElementAt(goCallOffset)) }
        assertTrue("Expected Go signature in Ctrl+Hover tooltip, got: $goQuickNav", goQuickNav?.contains("currentCPUSlot") == true)
        val goDocHtml = goProviders.firstNotNullOfOrNull { it.generateDoc(goTarget, asmFile.findElementAt(goCallOffset)) }
        assertTrue("Expected Go doc comment on hover, got: $goDocHtml", goDocHtml?.contains("calling CPU core") == true)

        // 2. Real IntelliJ Ctrl+Hover, Show Usages (SU), and Hover Doc on `.Lrun_scheduler:` declaration
        val runSchedDefOffset = asmFile.text.indexOf(".Lrun_scheduler:") + 3
        val labelCtrlData = computeInBgtRead {
            com.intellij.codeInsight.navigation.actions.GotoDeclarationOrUsageHandler2
                .getCtrlMouseData(myFixture.editor, asmFile, runSchedDefOffset)
        }
        assertNotNull("Expected Ctrl+Hover data on .Lrun_scheduler: declaration", labelCtrlData)
        assertTrue("Expected underline range on .Lrun_scheduler:", labelCtrlData!!.ranges.isNotEmpty())
        assertTrue("Expected label info in Ctrl+Hover hint, got: ${labelCtrlData.hintText}", labelCtrlData.hintText?.contains(".Lrun_scheduler") == true)
        assertEquals(
            com.intellij.codeInsight.navigation.actions.GotoDeclarationOrUsageHandler2.GTDUOutcome.SU,
            com.intellij.codeInsight.navigation.actions.GotoDeclarationOrUsageHandler2
                .testGTDUOutcomeInNonBlockingReadAction(myFixture.editor, asmFile, runSchedDefOffset),
        )
        val labelDecl = asmFile.findElementAt(runSchedDefOffset)!!.parent
        val labelUsages = com.intellij.psi.search.searches.ReferencesSearch.search(labelDecl).findAll()
        assertEquals(listOf(".Lrun_scheduler"), labelUsages.map { it.element.text })
        val asmDoc = SigoAsmDocumentationProvider()
        val runSchedHtml = asmDoc.generateDoc(labelDecl, asmFile.findElementAt(runSchedDefOffset))
        assertTrue("Expected following comment block in .Lrun_scheduler doc, got: $runSchedHtml", runSchedHtml?.contains("outgoing context is now durable") == true)

        // 3. Ctrl+Hover PsiReference on .equ constant usage AND Show Usages on .equ constant declaration
        val constDefOffset = asmFile.text.indexOf("CPU_LAST_OFFSET") + 2
        assertNull("Constant definition itself must not carry a self-referencing PsiReference", asmFile.findReferenceAt(constDefOffset))
        assertEquals(
            com.intellij.codeInsight.navigation.actions.GotoDeclarationOrUsageHandler2.GTDUOutcome.SU,
            com.intellij.codeInsight.navigation.actions.GotoDeclarationOrUsageHandler2
                .testGTDUOutcomeInNonBlockingReadAction(myFixture.editor, asmFile, constDefOffset),
        )
        val constUsageOffset = asmFile.text.lastIndexOf("CPU_LAST_OFFSET")
        val constRef = asmFile.findReferenceAt(constUsageOffset)
        assertNotNull("Expected PsiReference on CPU_LAST_OFFSET usage", constRef)
        val constTarget = constRef!!.resolve()
        assertNotNull("Expected CPU_LAST_OFFSET target", constTarget)
        val constQuickNav = asmDoc.getQuickNavigateInfo(constTarget, asmFile.findElementAt(constUsageOffset))
        assertTrue("Expected .equ line in quick nav, got: $constQuickNav", constQuickNav?.contains(".equ CPU_LAST_OFFSET, 4") == true)
        val constHtml = asmDoc.generateDoc(constTarget, asmFile.findElementAt(constUsageOffset))
        assertTrue("Expected leading group comment in constant doc, got: $constHtml", constHtml?.contains("Offsets in runtime.cpuSlot") == true)

        // 4. Label doc includes preceding .global/.thumb_func attributes and leading comment
        val labelOffset = asmFile.text.indexOf("PendSvHandler:")
        val labelLeaf = asmFile.findElementAt(labelOffset)!!
        val labelHtml = asmDoc.generateDoc(labelLeaf, labelLeaf)
        assertTrue("Expected leading comment in label doc, got: $labelHtml", labelHtml?.contains("switches goroutines on Cortex-M") == true)
        assertTrue("Expected .thumb_func in label doc, got: $labelHtml", labelHtml?.contains(".thumb_func") == true)

        // 5. Directive hover doc
        val dirLeaf = asmFile.findElementAt(asmFile.text.indexOf(".thumb_func"))!!
        val dirHtml = asmDoc.generateDoc(dirLeaf, dirLeaf)
        assertTrue("Expected Thumb documentation for .thumb_func, got: $dirHtml", dirHtml?.contains("Thumb") == true)

        // 6. Inline assembly {{dst}} placeholder has PsiReference + hover doc showing constraint expression
        val goFile = myFixture.configureByText(
            "inline_doc.go",
            """
            package main

            import "asm"

            func readPrimask() uint32 {
                var mask uint32
                asm.Inline(`mrs {{dst}}, primask`, asm.Out(asm.Alias("dst"), &mask))
                return mask
            }
            """.trimIndent(),
        )
        val lit = com.intellij.psi.util.PsiTreeUtil.findChildrenOfType(goFile, com.goide.psi.GoStringLiteral::class.java)
            .first { "mrs" in it.text }
        val injectedFile = InjectedLanguageManager.getInstance(project).getInjectedPsiFiles(lit)!!.first().first
        val phOffset = injectedFile.text.indexOf("{{dst}}") + 2
        val phRef = injectedFile.findReferenceAt(phOffset)
        assertNotNull("Expected PsiReference on {{dst}}", phRef)
        val phTarget = phRef!!.resolve()
        assertNotNull("Expected resolved alias target", phTarget)
        val phLeaf = injectedFile.findElementAt(phOffset)
        val phQuickNav = asmDoc.getQuickNavigateInfo(phTarget, phLeaf)
        assertTrue("Expected constraint expression in tooltip, got: $phQuickNav", phQuickNav?.contains("asm.Out") == true)
        val phDocHtml = asmDoc.generateDoc(phTarget, phLeaf)
        assertTrue("Expected constraint expression in hover doc, got: $phDocHtml", phDocHtml?.contains("asm.Out") == true)
    }

    fun testAssemblyCodeCompletionSuggestsGoPackageMembersConstantsLocalLabelsAndDirectives() {
        myFixture.addFileToProject(
            "runtime/multicore.go",
            """
            package runtime

            //go:export currentCPUSlot runtime.currentCPUSlot
            func currentCPUSlot() uintptr { return 0 }

            //go:export schedule runtime.schedule
            func schedule() bool { return false }

            //sigo:export cpus runtime.cpus
            var cpus [4]uintptr
            """.trimIndent(),
        )
        myFixture.addFileToProject(
            "exec.S",
            """
            .global runtime.exec
            runtime.exec:
                bx lr
            """.trimIndent(),
        )

        // 1. Dotted Go package member completion: `bl runtime.<caret>`
        myFixture.configureByText(
            "complete_pkg.S",
            """
            .syntax unified
            .thumb
            PendSvHandler:
                bl runtime.<caret>
            """.trimIndent(),
        )
        val pkgItems = myFixture.completeBasic()?.map { it.lookupString }.orEmpty()
        assertTrue("Expected currentCPUSlot in $pkgItems", "currentCPUSlot" in pkgItems)
        assertTrue("Expected schedule in $pkgItems", "schedule" in pkgItems)
        assertTrue("Expected cpus in $pkgItems", "cpus" in pkgItems)
        assertTrue("Expected cross-file asm label exec in $pkgItems", "exec" in pkgItems)
        assertFalse("Did not expect registers in runtime.<caret> completion: $pkgItems", "r0" in pkgItems)

        // 2. Local label `.L<caret>` completes without doubling the leading dot
        myFixture.configureByText(
            "complete_local.S",
            """
            .syntax unified
            PendSvHandler:
                beq .Lrun_<caret>
            .Lrun_scheduler:
                bx lr
            """.trimIndent(),
        )
        myFixture.completeBasic()
        assertTrue(
            "Expected 'beq .Lrun_scheduler' without double dot, got:\n${myFixture.file.text}",
            myFixture.file.text.contains("beq .Lrun_scheduler") && !myFixture.file.text.contains("..Lrun_scheduler"),
        )

        // 3. ARM immediate `#CPU_<caret>` completes `.equ` constant
        myFixture.configureByText(
            "complete_const.S",
            """
            .syntax unified
            .equ CPU_LAST_OFFSET, 4
            PendSvHandler:
                ldr r3, [r1, #CPU_L<caret>]
            """.trimIndent(),
        )
        myFixture.completeBasic()
        assertTrue(
            "Expected '#CPU_LAST_OFFSET', got:\n${myFixture.file.text}",
            myFixture.file.text.contains("#CPU_LAST_OFFSET"),
        )

        // 4. Directive `.thumb_f<caret>` completes without doubling the leading dot
        myFixture.configureByText(
            "complete_dir.S",
            """
            .syntax unified
            .thumb_f<caret>
            """.trimIndent(),
        )
        myFixture.completeBasic()
        assertTrue(
            "Expected '.thumb_func' without double dot, got:\n${myFixture.file.text}",
            myFixture.file.text.contains(".thumb_func") && !myFixture.file.text.contains("..thumb_func"),
        )

        // 5. Architecture-aware instruction completion at statement start
        myFixture.configureByText(
            "complete_insn.S",
            """
            .syntax unified
            .thumb
            PendSvHandler:
                cps<caret>
            """.trimIndent(),
        )
        val insnItems = myFixture.completeBasic()?.map { it.lookupString }.orEmpty()
        assertTrue("Expected cpsid in ARM instruction completion: $insnItems", "cpsid" in insnItems)
        assertFalse("Did not expect RISC-V mret in ARM file: $insnItems", "mret" in insnItems)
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
