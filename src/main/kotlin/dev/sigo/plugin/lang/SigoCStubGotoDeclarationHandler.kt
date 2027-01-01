package dev.sigo.plugin.lang

import com.goide.psi.GoFile
import com.goide.psi.GoReferenceExpression
import com.goide.psi.GoTypeReferenceExpression
import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.impl.FakePsiElement
import com.intellij.psi.util.PsiTreeUtil

/**
 * Redirects Go-to-Declaration (`Ctrl+Click` / `Ctrl+B`) on C symbols resolved
 * to a generated `cstub_generated.go` file directly to the originating C `.h`
 * header file and line encoded in `//sigo:cheader <path>:<line>`.
 * Also handles keyword C accessors (`.type`, `.select`, etc.) using the stub's
 * `//sigo:ckeyword` index comments.
 */
class SigoCStubGotoDeclarationHandler : GotoDeclarationHandler {
    override fun getGotoDeclarationTargets(
        sourceElement: PsiElement?,
        offset: Int,
        editor: Editor?,
    ): Array<PsiElement>? {
        if (sourceElement == null) return null
        val file = sourceElement.containingFile as? GoFile ?: return null
        val stubService = SigoCStubService.getInstance(file.project)

        // 1. Standard resolved reference pointing into a generated C stub file.
        val refExpr = PsiTreeUtil.getParentOfType(sourceElement, GoReferenceExpression::class.java, false)
        val typeRefExpr = if (refExpr == null) {
            PsiTreeUtil.getParentOfType(sourceElement, GoTypeReferenceExpression::class.java, false)
        } else {
            null
        }
        val resolved = refExpr?.resolve() ?: typeRefExpr?.resolve()
        if (resolved != null && stubService.isCStubElement(resolved)) {
            val loc = findHeaderLocationForStubElement(resolved)
            if (loc != null) {
                val target = resolveHeaderTarget(file.project, loc.first, loc.second)
                if (target != null) return arrayOf(target)
            }
            return null
        }

        // 2. Go reserved keyword used as a C selector (`pkt.type`, `C.select(...)`).
        val text = sourceElement.text
        if (text.isNotEmpty() && SigoCInteropHighlightFilter.isKeywordCAccessorAt(file.viewProvider.contents, offset)) {
            val loc = findKeywordHeaderLocation(file, text)
            if (loc != null) {
                val target = resolveHeaderTarget(file.project, loc.first, loc.second)
                if (target != null) return arrayOf(target)
            }
        }
        return null
    }

    private fun findHeaderLocationForStubElement(element: PsiElement): Pair<String, Int>? {
        val stubFile = element.containingFile ?: return null
        val contents = stubFile.viewProvider.contents
        val startOffset = element.textRange?.startOffset ?: return null
        val declLineStart = lineStartOf(contents, startOffset)

        // Scan immediately preceding comment lines above this declaration or field.
        var cursor = declLineStart
        var checkedLines = 0
        while (cursor > 0 && checkedLines < 8) {
            val prevEnd = cursor - 1
            val prevStart = lineStartOf(contents, prevEnd)
            val line = contents.subSequence(prevStart, prevEnd).toString().trim()
            if (line.startsWith(CHEADER_PREFIX)) {
                return parseHeaderSpec(line.removePrefix(CHEADER_PREFIX).trim())
            }
            if (!line.startsWith("//")) break
            cursor = prevStart
            checkedLines++
        }
        return null
    }

    private fun findKeywordHeaderLocation(file: GoFile, keyword: String): Pair<String, Int>? {
        val stubService = SigoCStubService.getInstance(file.project)
        val vFile = file.virtualFile ?: return null
        for (spec in file.imports) {
            val path = spec.path
            if (!path.startsWith("c/")) continue
            val entry = stubService.getOrScheduleStub(vFile, path) ?: continue
            val stubVFile = findVFile(entry.stubFile) ?: continue
            val stubPsi = PsiManager.getInstance(file.project).findFile(stubVFile) ?: continue
            for (kw in parseKeywordEntries(stubPsi.viewProvider.contents)) {
                if (kw.name == keyword && kw.headerSpec.isNotEmpty()) {
                    parseHeaderSpec(kw.headerSpec)?.let { return it }
                }
            }
        }
        return null
    }

    private fun resolveHeaderTarget(project: com.intellij.openapi.project.Project, headerPath: String, line1Based: Int): PsiElement? {
        val vFile = findVFile(headerPath)?.takeIf { it.isValid && !it.isDirectory } ?: return null
        val psiFile = PsiManager.getInstance(project).findFile(vFile) ?: return null
        val offset = lineStartOffset(psiFile.viewProvider.contents, line1Based)
        return HeaderLineTarget(psiFile, vFile, line1Based.coerceAtLeast(1), offset)
    }

    private fun lineStartOffset(text: CharSequence, line1Based: Int): Int {
        if (line1Based <= 1 || text.isEmpty()) return 0
        var curLine = 1
        var offset = 0
        while (offset < text.length && curLine < line1Based) {
            if (text[offset] == '\n') curLine++
            offset++
        }
        while (offset < text.length && (text[offset] == ' ' || text[offset] == '\t')) {
            offset++
        }
        return offset.coerceIn(0, text.length)
    }

    private class HeaderLineTarget(
        private val file: PsiFile,
        private val vFile: VirtualFile,
        private val line1Based: Int,
        private val offset: Int,
    ) : FakePsiElement() {
        override fun getParent(): PsiElement = file
        override fun getContainingFile(): PsiFile = file
        override fun getTextOffset(): Int = offset
        override fun getName(): String = "${vFile.name}:$line1Based"
        override fun canNavigate(): Boolean = vFile.isValid
        override fun canNavigateToSource(): Boolean = vFile.isValid
        override fun navigate(requestFocus: Boolean) {
            OpenFileDescriptor(file.project, vFile, (line1Based - 1).coerceAtLeast(0), 0).navigate(requestFocus)
        }
    }

    private fun findVFile(path: String) =
        LocalFileSystem.getInstance().findFileByPath(path)
            ?: VirtualFileManager.getInstance().findFileByUrl(path)

    companion object {
        private const val CHEADER_PREFIX = "//sigo:cheader "
        internal const val CKEYWORD_PREFIX = "//sigo:ckeyword "

        internal data class CKeywordEntry(
            val isField: Boolean,
            val ownerStruct: String?,
            val name: String,
            val kind: String,
            val detail: String,
            val headerSpec: String,
        )

        internal fun parseHeaderSpec(spec: String): Pair<String, Int>? {
            if (spec.isBlank()) return null
            val lastColon = spec.lastIndexOf(':')
            if (lastColon > 1) {
                val line = spec.substring(lastColon + 1).trim().toIntOrNull()
                if (line != null) {
                    return spec.substring(0, lastColon).trim() to line
                }
            }
            return spec.trim() to 1
        }

        internal fun parseKeywordEntries(stubContents: CharSequence): List<CKeywordEntry> {
            val out = mutableListOf<CKeywordEntry>()
            val text = stubContents.toString()
            for (rawLine in text.lineSequence()) {
                val line = rawLine.trim()
                if (line.startsWith("package ")) break
                if (!line.startsWith(CKEYWORD_PREFIX)) continue
                val rest = line.removePrefix(CKEYWORD_PREFIX)
                val pipeIdx = rest.lastIndexOf('|')
                val mainPart = if (pipeIdx >= 0) rest.substring(0, pipeIdx).trim() else rest.trim()
                val headerSpec = if (pipeIdx >= 0) rest.substring(pipeIdx + 1).trim() else ""
                val tokens = mainPart.split(Regex("\\s+"), limit = 4)
                if (tokens.size < 3) continue
                if (tokens[0] == "field") {
                    val dot = tokens[1].indexOf('.')
                    val owner = if (dot > 0) tokens[1].substring(0, dot) else null
                    val fieldName = if (dot > 0) tokens[1].substring(dot + 1) else tokens[1]
                    val typeStr = if (tokens.size >= 3) mainPart.substringAfter(tokens[1]).trim() else ""
                    out += CKeywordEntry(
                        isField = true,
                        ownerStruct = owner,
                        name = fieldName,
                        kind = "field",
                        detail = typeStr,
                        headerSpec = headerSpec,
                    )
                } else if (tokens[0] == "symbol") {
                    val symName = tokens[1]
                    val symKind = tokens[2]
                    val detail = tokens.getOrElse(3) { "" }
                    out += CKeywordEntry(
                        isField = false,
                        ownerStruct = null,
                        name = symName,
                        kind = symKind,
                        detail = detail,
                        headerSpec = headerSpec,
                    )
                }
            }
            return out
        }

        private fun lineStartOf(text: CharSequence, offset: Int): Int {
            var i = offset.coerceIn(0, text.length)
            while (i > 0 && text[i - 1] != '\n') i--
            return i
        }
    }
}
