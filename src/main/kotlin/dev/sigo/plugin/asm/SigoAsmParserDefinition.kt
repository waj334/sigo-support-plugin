package dev.sigo.plugin.asm

import com.goide.psi.GoFunctionDeclaration
import com.goide.psi.GoVarDefinition
import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.extapi.psi.PsiFileBase
import com.intellij.lang.ASTNode
import com.intellij.lang.ParserDefinition
import com.intellij.lang.PsiBuilder
import com.intellij.lang.PsiParser
import com.intellij.lexer.Lexer
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.FileViewProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementResolveResult
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiPolyVariantReferenceBase
import com.intellij.psi.PsiReference
import com.intellij.psi.ResolveResult
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet

class SigoAsmFile(viewProvider: FileViewProvider) : PsiFileBase(viewProvider, SigoAsmLanguage) {
    override fun getFileType(): FileType = SigoAsmFileType
    override fun toString(): String = "SiGo Assembly File"
}

/**
 * Composite PSI node wrapping an assembly identifier, numeric local branch
 * target (`1f`/`2b`), or `asm.Inline` template placeholder (`{{alias}}`/`$0`)
 * so IntelliJ natively provides Ctrl+Hover hyperlink underlining, hover/Quick
 * Documentation, and reference resolution.
 */
class SigoAsmRefElement(node: ASTNode) : ASTWrapperPsiElement(node) {
    override fun getReference(): PsiReference? {
        val leaf = firstChild ?: return null
        if (leaf.node?.elementType == SigoAsmTokenTypes.IDENTIFIER && isAsmConstantDefinition(leaf)) {
            return null
        }
        return SigoAsmElementReference(this)
    }
}

private class SigoAsmElementReference(
    element: SigoAsmRefElement,
) : PsiPolyVariantReferenceBase<SigoAsmRefElement>(element, TextRange(0, element.textLength), false) {
    override fun multiResolve(incompleteCode: Boolean): Array<ResolveResult> {
        val asmFile = myElement.containingFile as? SigoAsmFile ?: return ResolveResult.EMPTY_ARRAY
        val leaf = myElement.firstChild ?: return ResolveResult.EMPTY_ARRAY
        val targets = SigoAsmGotoDeclarationHandler.resolveAsmLeaf(leaf, asmFile)
        if (targets.isEmpty()) return ResolveResult.EMPTY_ARRAY
        return Array(targets.size) { i -> PsiElementResolveResult(targets[i]) }
    }

    override fun isReferenceTo(element: PsiElement): Boolean {
        // Fast reject for Go declarations whose exported symbols do not match this token's text.
        if (element is GoFunctionDeclaration || element is GoVarDefinition) {
            if (myElement.text !in assemblySymbolsForGoDecl(element)) return false
        }
        return super.isReferenceTo(element)
    }

    override fun handleElementRename(newElementName: String): PsiElement = myElement
}

class SigoAsmParser : PsiParser {
    override fun parse(root: IElementType, builder: PsiBuilder): ASTNode {
        val rootMarker = builder.mark()
        while (!builder.eof()) {
            when (builder.tokenType) {
                SigoAsmTokenTypes.LABEL_DEF -> {
                    val labelMarker = builder.mark()
                    builder.advanceLexer()
                    labelMarker.done(SigoAsmTokenTypes.LABEL_ELEMENT)
                }
                SigoAsmTokenTypes.IDENTIFIER,
                SigoAsmTokenTypes.TEMPLATE_PLACEHOLDER -> {
                    val refMarker = builder.mark()
                    builder.advanceLexer()
                    refMarker.done(SigoAsmTokenTypes.REF_ELEMENT)
                }
                SigoAsmTokenTypes.NUMBER -> {
                    val text = builder.tokenText
                    if (text != null && SigoAsmGotoDeclarationHandler.isNumericBranch(text)) {
                        val refMarker = builder.mark()
                        builder.advanceLexer()
                        refMarker.done(SigoAsmTokenTypes.REF_ELEMENT)
                    } else {
                        builder.advanceLexer()
                    }
                }
                else -> builder.advanceLexer()
            }
        }
        rootMarker.done(root)
        return builder.treeBuilt
    }
}

class SigoAsmParserDefinition : ParserDefinition {
    override fun createLexer(project: Project?): Lexer = SigoAsmLexer()
    override fun createParser(project: Project?): PsiParser = SigoAsmParser()
    override fun getFileNodeType(): IFileElementType = SigoAsmTokenTypes.FILE
    override fun getCommentTokens(): TokenSet = SigoAsmTokenTypes.COMMENTS
    override fun getStringLiteralElements(): TokenSet = SigoAsmTokenTypes.STRINGS
    override fun getWhitespaceTokens(): TokenSet = SigoAsmTokenTypes.WHITESPACES
    override fun createElement(node: ASTNode): PsiElement = when (node.elementType) {
        SigoAsmTokenTypes.REF_ELEMENT -> SigoAsmRefElement(node)
        else -> ASTWrapperPsiElement(node)
    }
    override fun createFile(viewProvider: FileViewProvider): PsiFile = SigoAsmFile(viewProvider)
}
