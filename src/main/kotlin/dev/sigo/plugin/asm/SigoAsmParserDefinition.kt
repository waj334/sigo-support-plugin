package dev.sigo.plugin.asm

import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.extapi.psi.PsiFileBase
import com.intellij.lang.ASTNode
import com.intellij.lang.ParserDefinition
import com.intellij.lang.PsiBuilder
import com.intellij.lang.PsiParser
import com.intellij.lexer.Lexer
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.Project
import com.intellij.psi.FileViewProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet

class SigoAsmFile(viewProvider: FileViewProvider) : PsiFileBase(viewProvider, SigoAsmLanguage) {
    override fun getFileType(): FileType = SigoAsmFileType
    override fun toString(): String = "SiGo Assembly File"
}

class SigoAsmParser : PsiParser {
    override fun parse(root: IElementType, builder: PsiBuilder): ASTNode {
        val rootMarker = builder.mark()
        while (!builder.eof()) {
            if (builder.tokenType == SigoAsmTokenTypes.LABEL_DEF) {
                val labelMarker = builder.mark()
                builder.advanceLexer()
                labelMarker.done(SigoAsmTokenTypes.LABEL_ELEMENT)
            } else {
                builder.advanceLexer()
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
    override fun createElement(node: ASTNode): PsiElement = ASTWrapperPsiElement(node)
    override fun createFile(viewProvider: FileViewProvider): PsiFile = SigoAsmFile(viewProvider)
}
