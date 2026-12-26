package dev.sigo.plugin.asm

import com.intellij.lang.Language
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.fileTypes.impl.FileTypeOverrider
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import dev.sigo.plugin.SigoIcons
import dev.sigo.plugin.project.SdkContext
import dev.sigo.plugin.project.SigoFileClassifier
import javax.swing.Icon

/** GNU/LLVM assembly language used by SiGo `.S`/`.s` sources and `asm.Inline(...)` templates. */
object SigoAsmLanguage : Language("SigoAsm") {
    private fun readResolve(): Any = SigoAsmLanguage
    override fun getDisplayName(): String = "SiGo Assembly"
}

/** File type for SiGo GNU/LLVM assembly files (`.S`, and GNU-syntax `.s` inside SiGo packages). */
object SigoAsmFileType : LanguageFileType(SigoAsmLanguage) {
    override fun getName(): String = "SiGo Assembly"
    override fun getDescription(): String = "SiGo GNU/LLVM assembly file"
    override fun getDefaultExtension(): String = "S"
    override fun getIcon(): Icon = SigoIcons.SIGO
}

/**
 * Claims `.S` files (even on case-insensitive macOS/Windows where Go's `*.s`
 * matcher could otherwise claim them) and GNU-syntax `.s` files inside SiGo
 * modules, while leaving Plan 9 Go assembly `.s` files to GoLand's built-in
 * Go Assembly support.
 */
class SigoAsmFileTypeOverrider : FileTypeOverrider {
    override fun getOverriddenFileType(file: VirtualFile): FileType? {
        if (file.isDirectory) return null
        val name = file.name
        if (name.endsWith(".S")) {
            return SigoAsmFileType
        }
        if (name.endsWith(".s") && file.isValid && isSigoAssemblyDirectory(file) && !looksLikePlan9Assembly(file)) {
            return SigoAsmFileType
        }
        return null
    }

    private fun isSigoAssemblyDirectory(file: VirtualFile): Boolean {
        var dir: VirtualFile? = file.parent
        while (dir != null && dir.isValid) {
            if (dir.findChild("target.yaml") != null || dir.findChild("target.yml") != null) return true
            if (dir.name == "src" && dir.findChild("index.yaml") != null) return true
            val goMod = dir.findChild("go.mod")
            if (goMod != null && goMod.isValid && !goMod.isDirectory) {
                return isCachedSigoGoMod(goMod)
            }
            dir = dir.parent
        }
        return false
    }

    private fun isCachedSigoGoMod(goMod: VirtualFile): Boolean {
        val stamp = goMod.modificationStamp
        val cached = goMod.getUserData(SIGO_GOMOD_CACHE_KEY)
        if (cached != null && cached.first == stamp) return cached.second
        val result = SigoFileClassifier.isSigoGoMod(goMod)
        goMod.putUserData(SIGO_GOMOD_CACHE_KEY, stamp to result)
        return result
    }

    companion object {
        private val SIGO_GOMOD_CACHE_KEY = Key.create<Pair<Long, Boolean>>("sigo.asm.isSigoGoMod")
        private val PLAN9_PATTERN = Regex("""(?m)^\s*(TEXT|DATA|GLOBL)\s+\S*\(SB\)""")

        internal fun looksLikePlan9Assembly(file: VirtualFile): Boolean {
            if (file.length <= 0 || file.length > 512 * 1024) return false
            val text = runCatching { VfsUtilCore.loadText(file) }.getOrNull() ?: return false
            return looksLikePlan9Text(text)
        }

        internal fun looksLikePlan9Text(text: String): Boolean = PLAN9_PATTERN.containsMatchIn(text)
    }
}
