package dev.sigo.plugin.asm

import com.intellij.lexer.LexerBase
import com.intellij.psi.tree.IElementType

/**
 * Lexer for GNU/LLVM assembly (ARM / Thumb / Cortex-M, RISC-V, Xtensa),
 * C preprocessor directives (`#ifdef`, `#define`, `#include`), and SiGo
 * `asm.Inline` template placeholders (`{{alias}}`, `$0`).
 */
class SigoAsmLexer : LexerBase() {
    private var buffer: CharSequence = ""
    private var startOffset = 0
    private var endOffset = 0
    private var tokenStart = 0
    private var tokenEnd = 0
    private var tokenType: IElementType? = null

    /** State bits: bit 0 = atLineStart, bit 1 = atStmtStart. */
    private var atLineStart = true
    private var atStmtStart = true

    override fun start(buffer: CharSequence, startOffset: Int, endOffset: Int, initialState: Int) {
        this.buffer = buffer
        this.startOffset = startOffset
        this.endOffset = endOffset
        this.tokenStart = startOffset
        this.tokenEnd = startOffset
        this.tokenType = null
        if (initialState == 0) {
            atLineStart = true
            atStmtStart = true
        } else {
            atLineStart = (initialState and STATE_LINE_START) != 0
            atStmtStart = (initialState and STATE_STMT_START) != 0
        }
        advance()
    }

    override fun getState(): Int =
        (if (atLineStart) STATE_LINE_START else 0) or (if (atStmtStart) STATE_STMT_START else 0)

    override fun getTokenType(): IElementType? = tokenType
    override fun getTokenStart(): Int = tokenStart
    override fun getTokenEnd(): Int = tokenEnd
    override fun getBufferSequence(): CharSequence = buffer
    override fun getBufferEnd(): Int = endOffset

    override fun advance() {
        tokenStart = tokenEnd
        if (tokenStart >= endOffset) {
            tokenType = null
            return
        }

        val c = buffer[tokenStart]

        // Whitespace
        if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
            var pos = tokenStart
            var sawNewline = false
            while (pos < endOffset) {
                val ch = buffer[pos]
                if (ch == '\n' || ch == '\r') {
                    sawNewline = true
                    pos++
                } else if (ch == ' ' || ch == '\t') {
                    pos++
                } else {
                    break
                }
            }
            if (sawNewline) {
                atLineStart = true
                atStmtStart = true
            }
            tokenEnd = pos
            tokenType = SigoAsmTokenTypes.WHITE_SPACE
            return
        }

        // Line comment: // ...
        if (c == '/' && tokenStart + 1 < endOffset && buffer[tokenStart + 1] == '/') {
            tokenEnd = scanToEndOfLine(tokenStart + 2)
            tokenType = SigoAsmTokenTypes.LINE_COMMENT
            atLineStart = false
            return
        }

        // Block comment: /* ... */
        if (c == '/' && tokenStart + 1 < endOffset && buffer[tokenStart + 1] == '*') {
            var pos = tokenStart + 2
            while (pos + 1 < endOffset && !(buffer[pos] == '*' && buffer[pos + 1] == '/')) {
                pos++
            }
            tokenEnd = if (pos + 1 < endOffset) pos + 2 else endOffset
            tokenType = SigoAsmTokenTypes.BLOCK_COMMENT
            atLineStart = false
            return
        }

        // C preprocessor directive at start of line: #ifdef, #define, #include, ...
        if (c == '#' && atLineStart) {
            var pos = tokenStart + 1
            while (pos < endOffset && (buffer[pos] == ' ' || buffer[pos] == '\t')) pos++
            val kwStart = pos
            while (pos < endOffset && isIdentPart(buffer[pos])) pos++
            val kw = buffer.subSequence(kwStart, pos).toString()
            if (kw in PREPROCESSOR_KEYWORDS) {
                tokenEnd = pos
                tokenType = SigoAsmTokenTypes.PREPROCESSOR
                atLineStart = false
                atStmtStart = false
                return
            }
            // Otherwise treat leading `#` (e.g. RISC-V / generic GAS comment) as line comment.
            tokenEnd = scanToEndOfLine(tokenStart + 1)
            tokenType = SigoAsmTokenTypes.LINE_COMMENT
            atLineStart = false
            return
        }

        // ARM immediate `#...` mid-line: #4, #-8, #0x10, #0b1010
        if (c == '#' && !atLineStart) {
            val next = if (tokenStart + 1 < endOffset) buffer[tokenStart + 1] else '\u0000'
            if (next.isDigit() || ((next == '-' || next == '+') && tokenStart + 2 < endOffset && buffer[tokenStart + 2].isDigit())) {
                tokenEnd = scanNumber(tokenStart + 1)
                tokenType = SigoAsmTokenTypes.NUMBER
                atStmtStart = false
                return
            }
            tokenEnd = tokenStart + 1
            tokenType = SigoAsmTokenTypes.OPERATOR
            atStmtStart = false
            return
        }

        // `@` — either GAS section/symbol attribute (`@function`, `@progbits`, `@nobits`, `@object`) or ARM line comment
        if (c == '@') {
            val attrEnd = scanSectionFlag(tokenStart)
            if (attrEnd > tokenStart) {
                tokenEnd = attrEnd
                tokenType = SigoAsmTokenTypes.SECTION_FLAG
                atLineStart = false
                atStmtStart = false
                return
            }
            tokenEnd = scanToEndOfLine(tokenStart + 1)
            tokenType = SigoAsmTokenTypes.LINE_COMMENT
            atLineStart = false
            return
        }

        // `%` — GAS section/symbol attribute (`%function`, `%progbits`, `%nobits`, `%object`) or operator
        if (c == '%') {
            val attrEnd = scanSectionFlag(tokenStart)
            if (attrEnd > tokenStart) {
                tokenEnd = attrEnd
                tokenType = SigoAsmTokenTypes.SECTION_FLAG
                atLineStart = false
                atStmtStart = false
                return
            }
            tokenEnd = tokenStart + 1
            tokenType = SigoAsmTokenTypes.OPERATOR
            atLineStart = false
            atStmtStart = false
            return
        }

        // SiGo asm.Inline template placeholder: {{alias}}
        if (c == '{' && tokenStart + 1 < endOffset && buffer[tokenStart + 1] == '{') {
            var pos = tokenStart + 2
            while (pos < endOffset && (isIdentPart(buffer[pos]) || buffer[pos] == ' ')) pos++
            if (pos + 1 < endOffset && buffer[pos] == '}' && buffer[pos + 1] == '}') {
                tokenEnd = pos + 2
                tokenType = SigoAsmTokenTypes.TEMPLATE_PLACEHOLDER
                atLineStart = false
                atStmtStart = false
                return
            }
        }

        // Numeric inline asm constraint placeholder: $0, $1
        if (c == '$' && tokenStart + 1 < endOffset && buffer[tokenStart + 1].isDigit()) {
            var pos = tokenStart + 1
            while (pos < endOffset && buffer[pos].isDigit()) pos++
            tokenEnd = pos
            tokenType = SigoAsmTokenTypes.TEMPLATE_PLACEHOLDER
            atLineStart = false
            atStmtStart = false
            return
        }

        // Strings: "..." or '...'
        if (c == '"' || c == '\'') {
            tokenEnd = scanString(tokenStart, c)
            tokenType = SigoAsmTokenTypes.STRING
            atLineStart = false
            atStmtStart = false
            return
        }

        // Punctuation & delimiters
        when (c) {
            ';' -> {
                tokenEnd = tokenStart + 1
                tokenType = SigoAsmTokenTypes.SEMICOLON
                atLineStart = false
                atStmtStart = true
                return
            }
            ',' -> {
                tokenEnd = tokenStart + 1
                tokenType = SigoAsmTokenTypes.COMMA
                atLineStart = false
                atStmtStart = false
                return
            }
            ':' -> {
                tokenEnd = tokenStart + 1
                tokenType = SigoAsmTokenTypes.COLON
                atLineStart = false
                atStmtStart = true
                return
            }
            '{' -> {
                tokenEnd = tokenStart + 1
                tokenType = SigoAsmTokenTypes.LBRACE
                atLineStart = false
                atStmtStart = false
                return
            }
            '}' -> {
                tokenEnd = tokenStart + 1
                tokenType = SigoAsmTokenTypes.RBRACE
                atLineStart = false
                atStmtStart = false
                return
            }
            '[' -> {
                tokenEnd = tokenStart + 1
                tokenType = SigoAsmTokenTypes.LBRACKET
                atLineStart = false
                atStmtStart = false
                return
            }
            ']' -> {
                tokenEnd = tokenStart + 1
                tokenType = SigoAsmTokenTypes.RBRACKET
                atLineStart = false
                atStmtStart = false
                return
            }
            '(' -> {
                tokenEnd = tokenStart + 1
                tokenType = SigoAsmTokenTypes.LPAREN
                atLineStart = false
                atStmtStart = false
                return
            }
            ')' -> {
                tokenEnd = tokenStart + 1
                tokenType = SigoAsmTokenTypes.RPAREN
                atLineStart = false
                atStmtStart = false
                return
            }
        }

        // Numbers and local numeric labels (`1:`, `2:`) or branch targets (`1f`, `2b`)
        if (c.isDigit()) {
            var pos = scanNumber(tokenStart)
            // Check for local numeric label definition `1:`
            if (atStmtStart && pos < endOffset && buffer[pos] == ':') {
                tokenEnd = pos + 1
                tokenType = SigoAsmTokenTypes.LABEL_DEF
                atLineStart = false
                atStmtStart = true
                return
            }
            // Local numeric branch reference `1f` / `2b`
            if (!atStmtStart && pos < endOffset && (buffer[pos] == 'f' || buffer[pos] == 'b' || buffer[pos] == 'F' || buffer[pos] == 'B')) {
                if (pos + 1 >= endOffset || !isIdentPart(buffer[pos + 1])) {
                    pos++
                }
            }
            tokenEnd = pos
            tokenType = SigoAsmTokenTypes.NUMBER
            atLineStart = false
            atStmtStart = false
            return
        }

        // Directives & dot-prefixed labels (`.global`, `.section`, `.Lspill:`, `.text.trap`)
        if (c == '.') {
            if (tokenStart + 1 < endOffset && isIdentStart(buffer[tokenStart + 1])) {
                var pos = tokenStart + 1
                while (pos < endOffset && (isIdentPart(buffer[pos]) || buffer[pos] == '.')) pos++
                // Dot-prefixed label definition (e.g. `.Lloop:`)
                if (atStmtStart && pos < endOffset && buffer[pos] == ':') {
                    tokenEnd = pos + 1
                    tokenType = SigoAsmTokenTypes.LABEL_DEF
                    atLineStart = false
                    atStmtStart = true
                    return
                }
                val text = buffer.subSequence(tokenStart, pos).toString()
                tokenEnd = pos
                tokenType = if (atStmtStart && !text.startsWith(".L")) {
                    SigoAsmTokenTypes.DIRECTIVE
                } else {
                    SigoAsmTokenTypes.IDENTIFIER
                }
                atLineStart = false
                atStmtStart = false
                return
            }
            tokenEnd = tokenStart + 1
            tokenType = SigoAsmTokenTypes.OPERATOR
            atLineStart = false
            atStmtStart = false
            return
        }

        // Identifiers, label definitions, instructions, and registers
        if (isIdentStart(c)) {
            var pos = tokenStart + 1
            while (pos < endOffset && (isIdentPart(buffer[pos]) || buffer[pos] == '.')) pos++
            // Label definition (e.g. `HardfaultHandler:`, `runtime.coroswitch_inner:`)
            if (atStmtStart && pos < endOffset && buffer[pos] == ':') {
                tokenEnd = pos + 1
                tokenType = SigoAsmTokenTypes.LABEL_DEF
                atLineStart = false
                atStmtStart = true
                return
            }
            val text = buffer.subSequence(tokenStart, pos).toString()
            tokenEnd = pos
            tokenType = when {
                atStmtStart -> SigoAsmTokenTypes.INSTRUCTION
                isRegister(text) -> SigoAsmTokenTypes.REGISTER
                else -> SigoAsmTokenTypes.IDENTIFIER
            }
            atLineStart = false
            atStmtStart = false
            return
        }

        // Operators (+, -, *, /, |, &, ^, ~, !, =, <, >)
        if (c in OPERATORS) {
            var pos = tokenStart + 1
            if (pos < endOffset && ((c == '<' && buffer[pos] == '<') || (c == '>' && buffer[pos] == '>'))) {
                pos++
            }
            tokenEnd = pos
            tokenType = SigoAsmTokenTypes.OPERATOR
            atLineStart = false
            atStmtStart = false
            return
        }

        tokenEnd = tokenStart + 1
        tokenType = SigoAsmTokenTypes.BAD_CHARACTER
        atLineStart = false
        atStmtStart = false
    }

    private fun scanToEndOfLine(from: Int): Int {
        var pos = from
        while (pos < endOffset && buffer[pos] != '\n' && buffer[pos] != '\r') pos++
        return pos
    }

    private fun scanSectionFlag(start: Int): Int {
        var pos = start + 1
        while (pos < endOffset && isIdentPart(buffer[pos])) pos++
        if (pos <= start + 1) return start
        val word = buffer.subSequence(start + 1, pos).toString().lowercase()
        return if (word in SECTION_FLAGS) pos else start
    }

    private fun scanString(start: Int, quote: Char): Int {
        var pos = start + 1
        while (pos < endOffset) {
            val ch = buffer[pos]
            if (ch == '\\' && pos + 1 < endOffset) {
                pos += 2
            } else if (ch == quote) {
                return pos + 1
            } else if (ch == '\n' || ch == '\r') {
                return pos
            } else {
                pos++
            }
        }
        return endOffset
    }

    private fun scanNumber(start: Int): Int {
        var pos = start
        if (pos < endOffset && (buffer[pos] == '-' || buffer[pos] == '+')) pos++
        if (pos + 1 < endOffset && buffer[pos] == '0' && (buffer[pos + 1] == 'x' || buffer[pos + 1] == 'X')) {
            pos += 2
            while (pos < endOffset && isHexDigit(buffer[pos])) pos++
            return pos
        }
        if (pos + 1 < endOffset && buffer[pos] == '0' && (buffer[pos + 1] == 'b' || buffer[pos + 1] == 'B')) {
            pos += 2
            while (pos < endOffset && (buffer[pos] == '0' || buffer[pos] == '1')) pos++
            return pos
        }
        while (pos < endOffset && buffer[pos].isDigit()) pos++
        return pos
    }

    private fun isIdentStart(c: Char): Boolean = c.isLetter() || c == '_' || c == '$'
    private fun isIdentPart(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '$'
    private fun isHexDigit(c: Char): Boolean = c.isDigit() || c in 'a'..'f' || c in 'A'..'F'

    companion object {
        private const val STATE_LINE_START = 1
        private const val STATE_STMT_START = 2

        private val OPERATORS = setOf('+', '-', '*', '/', '|', '&', '^', '~', '!', '=', '<', '>', '?')

        private val PREPROCESSOR_KEYWORDS = setOf(
            "if", "ifdef", "ifndef", "elif", "else", "endif",
            "define", "undef", "include", "pragma", "error", "warning", "line",
        )

        private val SECTION_FLAGS = setOf(
            "function", "object", "progbits", "nobits", "notype",
            "tls_object", "init_array", "fini_array", "preinit_array", "note",
        )

        /** Registers across ARM/Thumb/VFP, RISC-V (RV32/RV64 + CSRs), and Xtensa (LX6/LX7). */
        internal val REGISTERS: Set<String> = buildSet {
            // ARM / Thumb / Cortex-M core + VFP/NEON/MVE
            for (i in 0..15) add("r$i")
            for (i in 0..31) add("s$i")
            for (i in 0..31) add("d$i")
            for (i in 0..15) add("q$i")
            for (i in 1..4) add("a$i")
            for (i in 1..8) add("v$i")
            addAll(listOf(
                "sp", "lr", "pc", "ip", "fp", "sl", "sb",
                "cpsr", "spsr", "apsr", "ipsr", "epsr", "xpsr",
                "primask", "faultmask", "basepri", "basepri_max", "control",
                "msp", "psp", "msplim", "psplim", "fpscr",
            ))

            // RISC-V integer, FP, ABI names, and common CSRs
            for (i in 0..31) add("x$i")
            for (i in 0..31) add("f$i")
            for (i in 0..6) add("t$i")
            for (i in 0..11) add("ft$i")
            for (i in 0..11) add("fs$i")
            for (i in 0..7) add("fa$i")
            for (i in 0..15) add("a$i") // covers RISC-V a0..a7 and Xtensa a0..a15
            addAll(listOf(
                "zero", "ra", "gp", "tp",
                "mstatus", "misa", "medeleg", "mideleg", "mie", "mtvec",
                "mscratch", "mepc", "mcause", "mtval", "mip", "mhartid",
                "mcycle", "minstret", "mcycleh", "minstreth", "mcounteren",
                "sstatus", "sie", "stvec", "sscratch", "sepc", "scause", "stval", "sip", "satp",
                "fcsr", "fflags", "frm",
            ))

            // Xtensa special registers (LX6 / LX7)
            for (i in 1..7) add("epc$i")
            for (i in 2..7) add("eps$i")
            for (i in 1..7) add("excsave$i")
            for (i in 0..2) add("ccompare$i")
            for (i in 0..3) add("misc$i")
            addAll(listOf(
                "sar", "litbase", "ps", "exccause", "excvaddr", "depc",
                "windowbase", "windowstart", "lbeg", "lend", "lcount",
                "vecbase", "intenable", "interrupt", "intset", "intclear",
                "ccount", "scompare1", "acclo", "acchi", "br", "memctl", "atomctl",
            ))
        }

        internal fun isRegister(token: String): Boolean = token.lowercase() in REGISTERS
    }
}
