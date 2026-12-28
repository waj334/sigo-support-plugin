package dev.sigo.plugin.build

import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.ExternalAnnotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.editor.Document
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiFile

data class SigoFileAnnotations(
    val diagnostics: List<SigoDiagnostic>,
    val notes: List<SigoDiagnosticNote>,
)

/** Shows the last `sigoc build --json` diagnostics and attached notes in the editor. */
class SigoExternalAnnotator : ExternalAnnotator<PsiFile, SigoFileAnnotations>() {
    override fun collectInformation(file: PsiFile): PsiFile = file

    override fun doAnnotate(file: PsiFile): SigoFileAnnotations {
        val path = file.virtualFile?.path ?: return SigoFileAnnotations(emptyList(), emptyList())
        val svc = SigoBuildService.getInstance(file.project)
        return SigoFileAnnotations(svc.diagnosticsFor(path), svc.notesFor(path))
    }

    override fun apply(file: PsiFile, result: SigoFileAnnotations, holder: AnnotationHolder) {
        val document = file.viewProvider.document ?: return
        for (d in result.diagnostics) {
            val range = rangeAt(file, document, d.line, d.column) ?: continue
            val severity = if (d.severity == "warning") HighlightSeverity.WARNING else HighlightSeverity.ERROR
            val message = buildString {
                append("sigoc: ").append(d.message)
                for (n in d.notes) {
                    append("\nnote: ").append(n.message)
                    if (n.line > 0) append(" (line ").append(n.line).append(')')
                }
            }
            holder.newAnnotation(severity, message).range(range).create()
        }
        for (n in result.notes) {
            val range = rangeAt(file, document, n.line, n.column) ?: continue
            holder.newAnnotation(HighlightSeverity.WEAK_WARNING, "sigoc note: ${n.message}").range(range).create()
        }
    }

    private fun rangeAt(file: PsiFile, document: Document, oneBasedLine: Int, oneBasedCol: Int): TextRange? {
        val line = oneBasedLine - 1
        if (line < 0 || line >= document.lineCount) return null
        val lineStart = document.getLineStartOffset(line)
        val lineEnd = document.getLineEndOffset(line)
        return if (oneBasedCol > 0) {
            val start = (lineStart + oneBasedCol - 1).coerceAtMost(lineEnd)
            val element = file.findElementAt(start)
            element?.textRange?.takeIf { it.startOffset >= lineStart && it.endOffset <= lineEnd && !it.isEmpty }
                ?: TextRange(start, (start + 1).coerceAtMost(lineEnd))
        } else {
            TextRange(lineStart, lineEnd)
        }
    }
}
