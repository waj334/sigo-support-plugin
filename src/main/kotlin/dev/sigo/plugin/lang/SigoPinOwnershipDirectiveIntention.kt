package dev.sigo.plugin.lang

import com.goide.psi.GoFunctionOrMethodDeclaration
import com.goide.psi.GoMethodDeclaration
import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.sigoc.FuncOwnership

/**
 * Intention action (`Alt+Enter`) that pins a compiler-inferred lifetime
 * contract as an explicit `//sigo:lifetime ...` directive directly above the
 * function declaration.
 */
class SigoPinLifetimeDirectiveIntention : PsiElementBaseIntentionAction() {
    override fun getFamilyName(): String = SigoBundle.message("intention.pin.lifetime.family")

    override fun isAvailable(project: Project, editor: Editor?, element: PsiElement): Boolean {
        val (decl, info) = findDeclAndInfo(project, element) ?: return false
        val lt = info.lifetime ?: return false
        if (lt.explicit || lt.returns.isEmpty()) return false
        val mapping = SigoOwnershipService.formatLifetimeMapping(lt, SigoOwnershipInlayHintsProvider.countResults(decl.signature))
        if (mapping.isEmpty()) return false
        text = SigoBundle.message("intention.pin.lifetime.text", mapping)
        return true
    }

    override fun invoke(project: Project, editor: Editor?, element: PsiElement) {
        val (decl, info) = findDeclAndInfo(project, element) ?: return
        val lt = info.lifetime ?: return
        val mapping = SigoOwnershipService.formatLifetimeMapping(lt, SigoOwnershipInlayHintsProvider.countResults(decl.signature))
        if (mapping.isEmpty()) return
        insertDirectiveAbove(project, decl, "//sigo:lifetime $mapping")
    }
}

/**
 * Intention action (`Alt+Enter`) that pins a compiler-inferred pointer-receiver
 * mutability mode (`ro` or `mut`) as an explicit `//sigo:ro` or `//sigo:mut`
 * directive directly above the method declaration.
 */
class SigoPinReceiverDirectiveIntention : PsiElementBaseIntentionAction() {
    override fun getFamilyName(): String = SigoBundle.message("intention.pin.lifetime.family")

    override fun isAvailable(project: Project, editor: Editor?, element: PsiElement): Boolean {
        val (decl, info) = findDeclAndInfo(project, element) ?: return false
        if (decl !is GoMethodDeclaration) return false
        val recv = info.receiver ?: return false
        if (recv.explicit || (recv.mode != "ro" && recv.mode != "mut")) return false
        text = SigoBundle.message("intention.pin.receiver.text", recv.mode)
        return true
    }

    override fun invoke(project: Project, editor: Editor?, element: PsiElement) {
        val (decl, info) = findDeclAndInfo(project, element) ?: return
        val recv = info.receiver ?: return
        if (recv.mode != "ro" && recv.mode != "mut") return
        insertDirectiveAbove(project, decl, "//sigo:${recv.mode}")
    }
}

private fun findDeclAndInfo(project: Project, element: PsiElement): Pair<GoFunctionOrMethodDeclaration, FuncOwnership>? {
    val decl = PsiTreeUtil.getParentOfType(element, GoFunctionOrMethodDeclaration::class.java, false) ?: return null
    val name = decl.name ?: return null
    val file = decl.containingFile ?: return null
    val path = file.virtualFile?.path ?: return null
    val doc = file.viewProvider.document ?: return null
    val line = doc.getLineNumber(decl.identifier?.textOffset ?: decl.textOffset) + 1
    val info = SigoOwnershipService.getInstance(project).findFunction(path, line, name) ?: return null
    return decl to info
}

private fun insertDirectiveAbove(project: Project, decl: GoFunctionOrMethodDeclaration, directiveLine: String) {
    val file = decl.containingFile ?: return
    val doc = PsiDocumentManager.getInstance(project).getDocument(file) ?: return
    val lineNum = doc.getLineNumber(decl.textRange.startOffset)
    val lineStart = doc.getLineStartOffset(lineNum)
    val lineText = doc.charsSequence.subSequence(lineStart, decl.textRange.startOffset).toString()
    val indent = lineText.takeWhile { it == ' ' || it == '\t' }
    doc.insertString(lineStart, "$indent$directiveLine\n")
    PsiDocumentManager.getInstance(project).commitDocument(doc)
}
