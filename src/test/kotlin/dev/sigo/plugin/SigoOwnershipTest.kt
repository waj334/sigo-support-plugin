package dev.sigo.plugin

import com.goide.psi.GoFunctionOrMethodDeclaration
import com.goide.psi.GoTypeSpec
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.sigo.plugin.build.SigoBuildService
import dev.sigo.plugin.lang.SigoOwnershipDocumentationProvider
import dev.sigo.plugin.lang.SigoOwnershipInlayHintsProvider
import dev.sigo.plugin.lang.SigoOwnershipService
import dev.sigo.plugin.lang.SigoPinLifetimeDirectiveIntention
import dev.sigo.plugin.lang.SigoPinReceiverDirectiveIntention
import dev.sigo.plugin.sigoc.FuncOwnership
import dev.sigo.plugin.sigoc.LifetimeOwnership
import dev.sigo.plugin.sigoc.OwnershipReport
import dev.sigo.plugin.sigoc.ReceiverOwnership
import dev.sigo.plugin.sigoc.ReturnLifetime
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocEvents
import dev.sigo.plugin.sigoc.TypeOwnership

class SigoOwnershipTest : BasePlatformTestCase() {
    fun testParsesDiagnosticEventWithNotes() {
        val json = """
            {"column":12,"event":"diagnostic","file":"/tmp/main.go","line":13,"message":"cannot mutate `buf` while it has an active shared borrow","notes":[{"column":16,"file":"/tmp/main.go","line":12,"message":"shared borrow starts here"},{"column":12,"file":"/tmp/main.go","line":14,"message":"shared borrow is later used here"}],"severity":"error"}
        """.trimIndent()
        val obj = SigocEvents.parse(json)!!
        val diag = SigoBuildService.diagnosticOf(obj)!!
        assertEquals("/tmp/main.go", diag.file)
        assertEquals(13, diag.line)
        assertEquals(12, diag.column)
        assertEquals("error", diag.severity)
        assertEquals(2, diag.notes.size)
        assertEquals(12, diag.notes[0].line)
        assertEquals("shared borrow starts here", diag.notes[0].message)
        assertEquals(14, diag.notes[1].line)
        assertEquals("shared borrow is later used here", diag.notes[1].message)
    }

    fun testDecodesOwnershipReportAndFormatsLifetimes() {
        val json = """
            {
              "ideInterface": 1,
              "safety": "check",
              "package": "example.com/app",
              "functions": [
                {
                  "symbol": "example.com/app.selectHeader",
                  "name": "selectHeader",
                  "package": "example.com/app",
                  "file": "/app/frame.go",
                  "line": 10,
                  "safe": true,
                  "lifetime": {
                    "explicit": false,
                    "disjoint": false,
                    "returns": [
                      {"index": 0, "params": ["primary", "fallback"]},
                      {"index": 2, "params": ["fallback"]}
                    ]
                  }
                }
              ],
              "types": [
                {
                  "symbol": "example.com/app.Writer",
                  "name": "Writer",
                  "package": "example.com/app",
                  "file": "/app/frame.go",
                  "line": 5,
                  "kind": "affine",
                  "affineReason": "field dst (mem.MutSlice)",
                  "dropMethod": "(*Writer).Free"
                }
              ]
            }
        """.trimIndent()
        val report = Sigoc.gson.fromJson(json, OwnershipReport::class.java)
        assertEquals("check", report.safety)
        assertEquals(1, report.functions.size)
        val lt = report.functions[0].lifetime!!
        assertFalse(lt.explicit)
        assertEquals("primary|fallback, _, fallback", SigoOwnershipService.formatLifetimeMapping(lt, 3))

        val disjoint = LifetimeOwnership(
            explicit = false,
            disjoint = true,
            returns = listOf(ReturnLifetime(0, listOf("s")), ReturnLifetime(1, listOf("s"))),
        )
        assertEquals("s, s disjoint", SigoOwnershipService.formatLifetimeMapping(disjoint, 2))
    }

    fun testInlayHintTextsRespectExplicitFlag() {
        val inferredRo = FuncOwnership(
            name = "Len",
            receiver = ReceiverOwnership(mode = "ro", explicit = false),
        )
        assertEquals("&self", SigoOwnershipInlayHintsProvider.receiverHintText(inferredRo))

        val explicitRo = FuncOwnership(
            name = "Len",
            receiver = ReceiverOwnership(mode = "ro", explicit = true),
        )
        assertNull(SigoOwnershipInlayHintsProvider.receiverHintText(explicitRo))

        val inferredMut = FuncOwnership(
            name = "Reset",
            receiver = ReceiverOwnership(mode = "mut", explicit = false),
        )
        assertEquals("&mut self", SigoOwnershipInlayHintsProvider.receiverHintText(inferredMut))

        val inferredLt = FuncOwnership(
            name = "pick",
            lifetime = LifetimeOwnership(explicit = false, returns = listOf(ReturnLifetime(0, listOf("primary")))),
        )
        assertEquals("lifetime: primary", SigoOwnershipInlayHintsProvider.lifetimeHintText(inferredLt, 1))
    }

    fun testQuickDocumentationAndPinIntentions() {
        val file = myFixture.configureByText(
            "frame.go",
            """
            package app

            type Writer struct{}

            func (w *Writer) Peek() int { return 0 }

            func selectHeader(primary, fallback int) int { return primary }
            """.trimIndent(),
        )
        val path = file.virtualFile.path
        val svc = SigoOwnershipService.getInstance(project)
        svc.publish(
            OwnershipReport(
                safety = "check",
                packagePath = "app",
                functions = listOf(
                    FuncOwnership(
                        symbol = "app.Writer.Peek",
                        name = "Peek",
                        packagePath = "app",
                        file = path,
                        line = 5,
                        safe = true,
                        receiver = ReceiverOwnership(mode = "ro", explicit = false),
                    ),
                    FuncOwnership(
                        symbol = "app.selectHeader",
                        name = "selectHeader",
                        packagePath = "app",
                        file = path,
                        line = 7,
                        safe = true,
                        lifetime = LifetimeOwnership(
                            explicit = false,
                            disjoint = false,
                            returns = listOf(ReturnLifetime(0, listOf("primary"))),
                        ),
                    ),
                ),
                types = listOf(
                    TypeOwnership(
                        symbol = "app.Writer",
                        name = "Writer",
                        packagePath = "app",
                        file = path,
                        line = 3,
                        kind = "affine",
                        affineReason = "field dst (mem.MutSlice)",
                        dropMethod = "(*Writer).Close",
                    ),
                ),
            ),
        )

        val docProvider = SigoOwnershipDocumentationProvider()
        val decls = PsiTreeUtil.findChildrenOfType(file, GoFunctionOrMethodDeclaration::class.java).toList()
        val peekDecl = decls.first { it.name == "Peek" }
        val selectDecl = decls.first { it.name == "selectHeader" }
        val writerType = PsiTreeUtil.findChildOfType(file, GoTypeSpec::class.java)!!

        val peekDoc = docProvider.generateDoc(peekDecl, peekDecl)!!
        assertTrue(peekDoc, "shared (&amp;self, inferred)" in peekDoc)
        assertTrue(peekDoc, "//sigo:safe" in peekDoc)

        val selectDoc = docProvider.generateDoc(selectDecl, selectDecl)!!
        assertTrue(selectDoc, "Lifetime (inferred)" in selectDoc)
        assertTrue(selectDoc, "return 0 \u2190 primary" in selectDoc)

        val typeDoc = docProvider.generateDoc(writerType, writerType)!!
        assertTrue(typeDoc, "Affine (move-only" in typeDoc)
        assertTrue(typeDoc, "field dst (mem.MutSlice)" in typeDoc)
        assertTrue(typeDoc, "(*Writer).Close" in typeDoc)

        // Pin receiver directive via intention.
        val pinRecv = SigoPinReceiverDirectiveIntention()
        assertTrue(pinRecv.isAvailable(project, myFixture.editor, peekDecl.identifier!!))
        WriteCommandAction.runWriteCommandAction(project) {
            pinRecv.invoke(project, myFixture.editor, peekDecl.identifier!!)
        }
        assertTrue(myFixture.editor.document.text, "//sigo:ro\nfunc (w *Writer) Peek()" in myFixture.editor.document.text)

        // Re-locate selectHeader after line shift and pin lifetime directive.
        val updatedSelect = PsiTreeUtil.findChildrenOfType(file, GoFunctionOrMethodDeclaration::class.java)
            .first { it.name == "selectHeader" }
        val pinLt = SigoPinLifetimeDirectiveIntention()
        assertTrue(pinLt.isAvailable(project, myFixture.editor, updatedSelect.identifier!!))
        WriteCommandAction.runWriteCommandAction(project) {
            pinLt.invoke(project, myFixture.editor, updatedSelect.identifier!!)
        }
        assertTrue(
            myFixture.editor.document.text,
            "//sigo:lifetime primary\nfunc selectHeader(" in myFixture.editor.document.text,
        )
    }
}
