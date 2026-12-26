package dev.sigo.plugin.asm

import com.intellij.codeInsight.AutoPopupController
import com.intellij.codeInsight.editorActions.TypedHandlerDelegate
import com.intellij.lang.BracePair
import com.intellij.lang.Commenter
import com.intellij.lang.PairedBraceMatcher
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import com.intellij.psi.tree.IElementType

class SigoAsmCommenter : Commenter {
    override fun getLineCommentPrefix(): String = "// "
    override fun getBlockCommentPrefix(): String = "/*"
    override fun getBlockCommentSuffix(): String = "*/"
    override fun getCommentedBlockCommentPrefix(): String? = null
    override fun getCommentedBlockCommentSuffix(): String? = null
}

class SigoAsmPairedBraceMatcher : PairedBraceMatcher {
    override fun getPairs(): Array<BracePair> = PAIRS
    override fun isPairedBracesAllowedBeforeType(lbraceType: IElementType, contextType: IElementType?): Boolean = true
    override fun getCodeConstructStart(file: PsiFile?, openingBraceOffset: Int): Int = openingBraceOffset

    companion object {
        private val PAIRS = arrayOf(
            BracePair(SigoAsmTokenTypes.LBRACE, SigoAsmTokenTypes.RBRACE, false),
            BracePair(SigoAsmTokenTypes.LBRACKET, SigoAsmTokenTypes.RBRACKET, false),
            BracePair(SigoAsmTokenTypes.LPAREN, SigoAsmTokenTypes.RPAREN, false),
        )
    }
}

/**
 * Triggers automatic code-completion popups inside [SigoAsmFile] when typing:
 * - `.` after a Go package name (`bl runtime.`) or for directives / `.L` local labels
 * - `#` for ARM immediate constants (`ldr r3, [r1, #`) or line-start preprocessor directives
 * - ` ` after `#ifdef` / `#ifndef` / `#if` / `#elif` / `#undef` or `(` after `defined`
 * - `{{` inside `asm.Inline(...)` templates
 */
class SigoAsmTypedHandler : TypedHandlerDelegate() {
    override fun checkAutoPopup(charTyped: Char, project: Project, editor: Editor, file: PsiFile): Result {
        if (file !is SigoAsmFile) return Result.CONTINUE
        if (charTyped == '.' || charTyped == '#') {
            AutoPopupController.getInstance(project).scheduleAutoPopup(editor)
            return Result.STOP
        }
        val offset = editor.caretModel.offset
        val text = editor.document.charsSequence
        if (charTyped == '{' && offset >= 1 && text[offset - 1] == '{') {
            AutoPopupController.getInstance(project).scheduleAutoPopup(editor)
            return Result.STOP
        }
        if (charTyped == ' ' || charTyped == '(') {
            var lineStart = offset - 1
            while (lineStart >= 0 && text[lineStart] != '\n') lineStart--
            val linePrefix = text.subSequence(lineStart + 1, offset)
            val trigger = (charTyped == ' ' && PREPROC_SPACE_REGEX.matches(linePrefix)) ||
                (charTyped == '(' && PREPROC_DEFINED_PAREN_REGEX.containsMatchIn(linePrefix))
            if (trigger) {
                AutoPopupController.getInstance(project).scheduleAutoPopup(editor)
                return Result.STOP
            }
        }
        return Result.CONTINUE
    }

    companion object {
        private val PREPROC_SPACE_REGEX = Regex("""^\s*#\s*(ifdef|ifndef|if|elif|undef)$""")
        private val PREPROC_DEFINED_PAREN_REGEX = Regex("""^\s*#\s*(if|elif)\b.*\bdefined$""")
    }
}
