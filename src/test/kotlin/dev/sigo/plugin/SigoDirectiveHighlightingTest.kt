package dev.sigo.plugin

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.sigo.plugin.lang.SigoDirectiveInspection

class SigoDirectiveHighlightingTest : BasePlatformTestCase() {
    override fun setUp() {
        super.setUp()
        myFixture.enableInspections(SigoDirectiveInspection())
    }

    fun testDirectiveChecks() {
        myFixture.configureByText(
            "main.go",
            """
            package main

            //sigo:define LED_PIN 25

            //sigo:interrupt TIM2_IRQHandler
            func timer() {}

            //sigo:<warning descr="An interrupt handler must be a plain func(): no receiver, parameters or results">interrupt</warning> EXTI0_IRQHandler
            func button(x int) {}

            //sigo:<warning descr="Unknown SiGo directive 'interupt'">interupt</warning> X
            func typo() {}

            <warning descr="Wrong number of arguments: //sigo:section <SectionName>">//sigo:section</warning>
            var buf [16]byte

            //sigo:<warning descr="//sigo:align applies to: var">align</warning> 8
            func notAVar() {}

            //sigo:<warning descr="//sigo:section must directly precede the declaration it applies to">section</warning> .ramfunc

            func detached() {}

            //go:<weak_warning descr="sigoc ignores //go:noinline">noinline</weak_warning>
            func hot() {}

            //go:generate stringer -type=X
            //go:nosplit
            func fine() {}

            //sigo:section .ramfunc
            //sigo:align 4
            var stacked [4]byte
            """.trimIndent(),
        )
        myFixture.checkHighlighting(true, false, true)
    }

    fun testExternFunctionsNeedNoBody() {
        myFixture.configureByText(
            "extern.go",
            """
            package main

            //sigo:extern initGoroutine runtime.initGoroutine
            //go:export schedule runtime.schedule

            var (
                //go:export gcSTWRequested runtime.gcSTWRequested
                gcSTWRequested uint32
            )

            //sigo:extern memcpy
            func memcpy(dst, src uintptr, n uint32)

            //sigo:linkage weak
            func hook()

            func initGoroutine()

            func schedule() {}

            func <error descr="Missing function body">missing</error>()
            """.trimIndent(),
        )
        myFixture.checkHighlighting(true, false, true)
    }

    fun testForwardDeclarationsAllowedInSigoPackagesAndWithAsmSiblings() {
        myFixture.addFileToProject("rt/aliases.S", ".text\n")
        val sched = myFixture.addFileToProject(
            "rt/scheduler.go",
            """
            package runtime

            func initGoroutine()
            func gosched()
            """.trimIndent(),
        )
        myFixture.configureFromExistingVirtualFile(sched.virtualFile)
        myFixture.checkHighlighting(false, false, false)

        myFixture.addFileToProject("fw/go.mod", "module example.com/fw\nrequire pkg.si-go.dev/chip v0.1.0\n")
        val fwd = myFixture.addFileToProject(
            "fw/forward.go",
            """
            package fw

            func forwardDecl()
            """.trimIndent(),
        )
        myFixture.configureFromExistingVirtualFile(fwd.virtualFile)
        myFixture.checkHighlighting(false, false, false)
    }

    fun testCompletesDirectiveNames() {
        myFixture.configureByText("c.go", "package main\n\n//sigo:inter<caret>\nfunc f() {}\n")
        myFixture.completeBasic()
        assertTrue(myFixture.editor.document.text.contains("//sigo:interrupt "))
    }

    fun testCompletesAfterPrefix() {
        myFixture.configureByText("c.go", "package main\n\n//sigo:<caret>\nfunc f() {}\n")
        val items = myFixture.completeBasic()?.map { it.lookupString }.orEmpty()
        assertTrue(items.toString(), "sigo:interrupt" in items && "sigo:define" in items && "sigo:lifetime" in items && "sigo:affine" in items)
        assertFalse(items.toString(), "go:embed" in items)
    }

    fun testOwnershipDirectivesAccepted() {
        myFixture.configureByText(
            "safe_ops.go",
            """
            //sigo:safe
            package main

            //sigo:affine
            type Guard struct{}

            //sigo:drop
            func (g *Guard) Unlock() {}

            //sigo:ro
            func (g *Guard) Peek() int { return 0 }

            //sigo:mut
            func (g *Guard) Reset() {}

            //sigo:lifetime a|b
            func pick(a, b int) int { return a }

            //sigo:trusted
            func rawBridge() {}

            type Reader interface {
                //sigo:ro
                Len() int
                //sigo:move
                Close()
            }
            """.trimIndent(),
        )
        myFixture.checkHighlighting(true, false, true)
    }
}
