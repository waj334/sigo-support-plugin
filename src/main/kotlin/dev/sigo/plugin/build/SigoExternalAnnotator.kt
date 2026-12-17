package dev.sigo.plugin.build

import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.ExternalAnnotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiFile

/** Shows the last `sigoc build --json` diagnostics in the editor. */
class SigoExternalAnnotator : ExternalAnnotator<PsiFile, List<SigoDiagnostic>>() {
    override fun collectInformation(file: PsiFile): PsiFile = file

    override fun doAnnotate(file: PsiFile): List<SigoDiagnostic> {
        val path = file.virtualFile?.path ?: return emptyList()
        return SigoBuildService.getInstance(file.project).diagnosticsFor(path)
    }

    override fun apply(file: PsiFile, diagnostics: List<SigoDiagnostic>, holder: AnnotationHolder) {
        val document = file.viewProvider.document ?: return
        for (d in diagnostics) {
            val line = d.line - 1
            if (line < 0 || line >= document.lineCount) continue
            val lineStart = document.getLineStartOffset(line)
            val lineEnd = document.getLineEndOffset(line)
            val range = if (d.column > 0) {
                val start = (lineStart + d.column - 1).coerceAtMost(lineEnd)
                val element = file.findElementAt(start)
                element?.textRange?.takeIf { it.startOffset >= lineStart && it.endOffset <= lineEnd && !it.isEmpty }
                    ?: TextRange(start, (start + 1).coerceAtMost(lineEnd))
            } else {
                TextRange(lineStart, lineEnd)
            }
            val severity = if (d.severity == "warning") HighlightSeverity.WARNING else HighlightSeverity.ERROR
            holder.newAnnotation(severity, "sigoc: ${d.message}").range(range).create()
        }
    }
}
