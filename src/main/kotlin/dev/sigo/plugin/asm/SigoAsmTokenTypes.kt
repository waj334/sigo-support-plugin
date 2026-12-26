package dev.sigo.plugin.asm

import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet

class SigoAsmTokenType(debugName: String) : IElementType(debugName, SigoAsmLanguage) {
    override fun toString(): String = "SigoAsmTokenType.${super.toString()}"
}

class SigoAsmElementType(debugName: String) : IElementType(debugName, SigoAsmLanguage)

object SigoAsmTokenTypes {
    val FILE = IFileElementType(SigoAsmLanguage)

    val WHITE_SPACE: IElementType = TokenType.WHITE_SPACE
    val BAD_CHARACTER: IElementType = TokenType.BAD_CHARACTER

    val LINE_COMMENT = SigoAsmTokenType("LINE_COMMENT")
    val BLOCK_COMMENT = SigoAsmTokenType("BLOCK_COMMENT")
    val PREPROCESSOR = SigoAsmTokenType("PREPROCESSOR")
    val DIRECTIVE = SigoAsmTokenType("DIRECTIVE")
    val SECTION_FLAG = SigoAsmTokenType("SECTION_FLAG")
    val TEMPLATE_PLACEHOLDER = SigoAsmTokenType("TEMPLATE_PLACEHOLDER")
    val LABEL_DEF = SigoAsmTokenType("LABEL_DEF")
    val INSTRUCTION = SigoAsmTokenType("INSTRUCTION")
    val REGISTER = SigoAsmTokenType("REGISTER")
    val NUMBER = SigoAsmTokenType("NUMBER")
    val STRING = SigoAsmTokenType("STRING")
    val IDENTIFIER = SigoAsmTokenType("IDENTIFIER")

    val LBRACE = SigoAsmTokenType("LBRACE")
    val RBRACE = SigoAsmTokenType("RBRACE")
    val LBRACKET = SigoAsmTokenType("LBRACKET")
    val RBRACKET = SigoAsmTokenType("RBRACKET")
    val LPAREN = SigoAsmTokenType("LPAREN")
    val RPAREN = SigoAsmTokenType("RPAREN")
    val COMMA = SigoAsmTokenType("COMMA")
    val SEMICOLON = SigoAsmTokenType("SEMICOLON")
    val COLON = SigoAsmTokenType("COLON")
    val OPERATOR = SigoAsmTokenType("OPERATOR")

    val LABEL_ELEMENT = SigoAsmElementType("LABEL_ELEMENT")
    val CONST_DEF_ELEMENT = SigoAsmElementType("CONST_DEF_ELEMENT")
    val REF_ELEMENT = SigoAsmElementType("REF_ELEMENT")

    val COMMENTS: TokenSet = TokenSet.create(LINE_COMMENT, BLOCK_COMMENT)
    val STRINGS: TokenSet = TokenSet.create(STRING)
    val WHITESPACES: TokenSet = TokenSet.create(WHITE_SPACE)
}
