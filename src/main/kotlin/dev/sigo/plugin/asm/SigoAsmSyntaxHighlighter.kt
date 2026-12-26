package dev.sigo.plugin.asm

import com.intellij.lexer.Lexer
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.HighlighterColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.colors.TextAttributesKey.createTextAttributesKey
import com.intellij.openapi.fileTypes.SyntaxHighlighter
import com.intellij.openapi.fileTypes.SyntaxHighlighterBase
import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
import com.intellij.openapi.options.colors.AttributesDescriptor
import com.intellij.openapi.options.colors.ColorDescriptor
import com.intellij.openapi.options.colors.ColorSettingsPage
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.tree.IElementType
import dev.sigo.plugin.SigoIcons
import javax.swing.Icon

class SigoAsmSyntaxHighlighter : SyntaxHighlighterBase() {
    override fun getHighlightingLexer(): Lexer = SigoAsmLexer()

    override fun getTokenHighlights(tokenType: IElementType): Array<TextAttributesKey> = when (tokenType) {
        SigoAsmTokenTypes.LINE_COMMENT -> LINE_COMMENT_KEYS
        SigoAsmTokenTypes.BLOCK_COMMENT -> BLOCK_COMMENT_KEYS
        SigoAsmTokenTypes.PREPROCESSOR -> PREPROCESSOR_KEYS
        SigoAsmTokenTypes.DIRECTIVE -> DIRECTIVE_KEYS
        SigoAsmTokenTypes.SECTION_FLAG -> SECTION_FLAG_KEYS
        SigoAsmTokenTypes.TEMPLATE_PLACEHOLDER -> PLACEHOLDER_KEYS
        SigoAsmTokenTypes.LABEL_DEF -> LABEL_KEYS
        SigoAsmTokenTypes.INSTRUCTION -> INSTRUCTION_KEYS
        SigoAsmTokenTypes.REGISTER -> REGISTER_KEYS
        SigoAsmTokenTypes.NUMBER -> NUMBER_KEYS
        SigoAsmTokenTypes.STRING -> STRING_KEYS
        SigoAsmTokenTypes.IDENTIFIER -> IDENTIFIER_KEYS
        SigoAsmTokenTypes.OPERATOR -> OPERATOR_KEYS
        SigoAsmTokenTypes.COMMA -> COMMA_KEYS
        SigoAsmTokenTypes.SEMICOLON -> SEMICOLON_KEYS
        SigoAsmTokenTypes.LBRACE, SigoAsmTokenTypes.RBRACE -> BRACES_KEYS
        SigoAsmTokenTypes.LBRACKET, SigoAsmTokenTypes.RBRACKET -> BRACKETS_KEYS
        SigoAsmTokenTypes.LPAREN, SigoAsmTokenTypes.RPAREN -> PARENS_KEYS
        SigoAsmTokenTypes.BAD_CHARACTER -> BAD_CHAR_KEYS
        else -> EMPTY_KEYS
    }

    companion object {
        val LINE_COMMENT: TextAttributesKey =
            createTextAttributesKey("SIGO_ASM_LINE_COMMENT", DefaultLanguageHighlighterColors.LINE_COMMENT)
        val BLOCK_COMMENT: TextAttributesKey =
            createTextAttributesKey("SIGO_ASM_BLOCK_COMMENT", DefaultLanguageHighlighterColors.BLOCK_COMMENT)
        val PREPROCESSOR: TextAttributesKey =
            createTextAttributesKey("SIGO_ASM_PREPROCESSOR", DefaultLanguageHighlighterColors.METADATA)
        val DIRECTIVE: TextAttributesKey =
            createTextAttributesKey("SIGO_ASM_DIRECTIVE", DefaultLanguageHighlighterColors.METADATA)
        val SECTION_FLAG: TextAttributesKey =
            createTextAttributesKey("SIGO_ASM_SECTION_FLAG", DefaultLanguageHighlighterColors.STATIC_FIELD)
        val PLACEHOLDER: TextAttributesKey =
            createTextAttributesKey("SIGO_ASM_PLACEHOLDER", DefaultLanguageHighlighterColors.PARAMETER)
        val LABEL: TextAttributesKey =
            createTextAttributesKey("SIGO_ASM_LABEL", DefaultLanguageHighlighterColors.FUNCTION_DECLARATION)
        val INSTRUCTION: TextAttributesKey =
            createTextAttributesKey("SIGO_ASM_INSTRUCTION", DefaultLanguageHighlighterColors.KEYWORD)
        val REGISTER: TextAttributesKey =
            createTextAttributesKey("SIGO_ASM_REGISTER", DefaultLanguageHighlighterColors.PREDEFINED_SYMBOL)
        val NUMBER: TextAttributesKey =
            createTextAttributesKey("SIGO_ASM_NUMBER", DefaultLanguageHighlighterColors.NUMBER)
        val STRING: TextAttributesKey =
            createTextAttributesKey("SIGO_ASM_STRING", DefaultLanguageHighlighterColors.STRING)
        val IDENTIFIER: TextAttributesKey =
            createTextAttributesKey("SIGO_ASM_IDENTIFIER", DefaultLanguageHighlighterColors.IDENTIFIER)
        val OPERATOR: TextAttributesKey =
            createTextAttributesKey("SIGO_ASM_OPERATOR", DefaultLanguageHighlighterColors.OPERATION_SIGN)
        val COMMA: TextAttributesKey =
            createTextAttributesKey("SIGO_ASM_COMMA", DefaultLanguageHighlighterColors.COMMA)
        val SEMICOLON: TextAttributesKey =
            createTextAttributesKey("SIGO_ASM_SEMICOLON", DefaultLanguageHighlighterColors.SEMICOLON)
        val BRACES: TextAttributesKey =
            createTextAttributesKey("SIGO_ASM_BRACES", DefaultLanguageHighlighterColors.BRACES)
        val BRACKETS: TextAttributesKey =
            createTextAttributesKey("SIGO_ASM_BRACKETS", DefaultLanguageHighlighterColors.BRACKETS)
        val PARENS: TextAttributesKey =
            createTextAttributesKey("SIGO_ASM_PARENS", DefaultLanguageHighlighterColors.PARENTHESES)
        val BAD_CHARACTER: TextAttributesKey =
            createTextAttributesKey("SIGO_ASM_BAD_CHARACTER", HighlighterColors.BAD_CHARACTER)

        private val LINE_COMMENT_KEYS = arrayOf(LINE_COMMENT)
        private val BLOCK_COMMENT_KEYS = arrayOf(BLOCK_COMMENT)
        private val PREPROCESSOR_KEYS = arrayOf(PREPROCESSOR)
        private val DIRECTIVE_KEYS = arrayOf(DIRECTIVE)
        private val SECTION_FLAG_KEYS = arrayOf(SECTION_FLAG)
        private val PLACEHOLDER_KEYS = arrayOf(PLACEHOLDER)
        private val LABEL_KEYS = arrayOf(LABEL)
        private val INSTRUCTION_KEYS = arrayOf(INSTRUCTION)
        private val REGISTER_KEYS = arrayOf(REGISTER)
        private val NUMBER_KEYS = arrayOf(NUMBER)
        private val STRING_KEYS = arrayOf(STRING)
        private val IDENTIFIER_KEYS = arrayOf(IDENTIFIER)
        private val OPERATOR_KEYS = arrayOf(OPERATOR)
        private val COMMA_KEYS = arrayOf(COMMA)
        private val SEMICOLON_KEYS = arrayOf(SEMICOLON)
        private val BRACES_KEYS = arrayOf(BRACES)
        private val BRACKETS_KEYS = arrayOf(BRACKETS)
        private val PARENS_KEYS = arrayOf(PARENS)
        private val BAD_CHAR_KEYS = arrayOf(BAD_CHARACTER)
        private val EMPTY_KEYS = emptyArray<TextAttributesKey>()
    }
}

class SigoAsmSyntaxHighlighterFactory : SyntaxHighlighterFactory() {
    override fun getSyntaxHighlighter(project: Project?, virtualFile: VirtualFile?): SyntaxHighlighter =
        SigoAsmSyntaxHighlighter()
}

class SigoAsmColorSettingsPage : ColorSettingsPage {
    override fun getIcon(): Icon = SigoIcons.SIGO
    override fun getHighlighter(): SyntaxHighlighter = SigoAsmSyntaxHighlighter()
    override fun getAdditionalHighlightingTagToDescriptorMap(): Map<String, TextAttributesKey>? = null
    override fun getAttributeDescriptors(): Array<AttributesDescriptor> = DESCRIPTORS
    override fun getColorDescriptors(): Array<ColorDescriptor> = ColorDescriptor.EMPTY_ARRAY
    override fun getDisplayName(): String = "SiGo Assembly"

    override fun getDemoText(): String = """
        .syntax unified
        .thumb

        // Cortex-M handler & inline assembly template preview
        .section .text.handler, "ax", %progbits
        .global HardfaultHandler
        .type HardfaultHandler, %function
        .thumb_func
        #ifdef __thumb2__
        HardfaultHandler:
            tst   lr, #4
            ite   eq
            mrseq r0, msp
            mrsne r0, psp
            push  {r4, lr}
            bl    runtime.hardfault
            pop   {r4, pc}
        #endif

        /* Inline assembly template */
        mrs {{dst}}, primask; cpsid i
        adds {{sum}}, {{x}}, #0x10
    """.trimIndent()

    companion object {
        private val DESCRIPTORS = arrayOf(
            AttributesDescriptor("Instruction", SigoAsmSyntaxHighlighter.INSTRUCTION),
            AttributesDescriptor("Register", SigoAsmSyntaxHighlighter.REGISTER),
            AttributesDescriptor("Directive", SigoAsmSyntaxHighlighter.DIRECTIVE),
            AttributesDescriptor("Preprocessor directive", SigoAsmSyntaxHighlighter.PREPROCESSOR),
            AttributesDescriptor("Section/symbol attribute", SigoAsmSyntaxHighlighter.SECTION_FLAG),
            AttributesDescriptor("Label", SigoAsmSyntaxHighlighter.LABEL),
            AttributesDescriptor("Inline template placeholder ({{alias}} / $0)", SigoAsmSyntaxHighlighter.PLACEHOLDER),
            AttributesDescriptor("Number / immediate", SigoAsmSyntaxHighlighter.NUMBER),
            AttributesDescriptor("String", SigoAsmSyntaxHighlighter.STRING),
            AttributesDescriptor("Symbol / identifier", SigoAsmSyntaxHighlighter.IDENTIFIER),
            AttributesDescriptor("Line comment", SigoAsmSyntaxHighlighter.LINE_COMMENT),
            AttributesDescriptor("Block comment", SigoAsmSyntaxHighlighter.BLOCK_COMMENT),
            AttributesDescriptor("Operator", SigoAsmSyntaxHighlighter.OPERATOR),
        )
    }
}
