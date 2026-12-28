package dev.sigo.plugin.lang

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.util.Alarm
import dev.sigo.plugin.project.SigoProjectService
import dev.sigo.plugin.sigoc.FuncOwnership
import dev.sigo.plugin.sigoc.LifetimeOwnership
import dev.sigo.plugin.sigoc.OwnershipReport
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocException
import dev.sigo.plugin.sigoc.TypeOwnership
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap

/**
 * Caches compiler-inferred ownership, lifetime, and receiver-mutability
 * metadata from `sigoc ide ownership --json` per package directory so inlay
 * hints, quick documentation, and pin-directive intentions never duplicate
 * GoIR's borrow-checker analysis in Kotlin.
 */
@Service(Service.Level.PROJECT)
class SigoOwnershipService(private val project: Project) : Disposable {
    private val funcsByFile = ConcurrentHashMap<String, List<FuncOwnership>>()
    private val typesByFile = ConcurrentHashMap<String, List<TypeOwnership>>()
    private val funcsBySymbol = ConcurrentHashMap<String, FuncOwnership>()
    private val typesBySymbol = ConcurrentHashMap<String, TypeOwnership>()
    private val analyzedDirs = ConcurrentHashMap.newKeySet<String>()
    private val inFlightDirs = ConcurrentHashMap.newKeySet<String>()
    private val refreshAlarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)

    /** Returns cached function ownership entries for [filePath]. */
    fun functionsIn(filePath: String): List<FuncOwnership> = funcsByFile[normalize(filePath)].orEmpty()

    /** Returns cached type ownership entries for [filePath]. */
    fun typesIn(filePath: String): List<TypeOwnership> = typesByFile[normalize(filePath)].orEmpty()

    /** Finds a function or method entry in [filePath] by line (1-based) or name. */
    fun findFunction(filePath: String, oneBasedLine: Int, name: String): FuncOwnership? {
        val list = functionsIn(filePath)
        if (list.isEmpty()) return null
        // Prefer exact line + name, then nearby line + name (for unsaved edits), then unique name match.
        return list.firstOrNull { it.name == name && it.line == oneBasedLine }
            ?: list.filter { it.name == name }.minByOrNull { kotlin.math.abs(it.line - oneBasedLine) }
                ?.takeIf { kotlin.math.abs(it.line - oneBasedLine) <= 10 || list.count { f -> f.name == name } == 1 }
    }

    /** Finds a named type entry in [filePath] by line (1-based) or name. */
    fun findType(filePath: String, oneBasedLine: Int, name: String): TypeOwnership? {
        val list = typesIn(filePath)
        if (list.isEmpty()) return null
        return list.firstOrNull { it.name == name && it.line == oneBasedLine }
            ?: list.firstOrNull { it.name == name }
    }

    /** Triggers a background refresh the first time a package directory is inspected. */
    fun ensureLoaded(filePath: String) {
        if (ApplicationManager.getApplication().isUnitTestMode) return
        val dir = parentDir(filePath) ?: return
        if (dir in analyzedDirs || !inFlightDirs.add(dir)) return
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                refreshDirNow(dir)
            } finally {
                inFlightDirs.remove(dir)
            }
        }
    }

    /** Schedules a debounced refresh for [packageDirs] (e.g. after saving `.go` files). */
    fun scheduleRefresh(packageDirs: Set<String>, delayMs: Long = 400) {
        if (packageDirs.isEmpty() || ApplicationManager.getApplication().isUnitTestMode) return
        refreshAlarm.cancelAllRequests()
        refreshAlarm.addRequest({
            for (dir in packageDirs) {
                if (project.isDisposed) return@addRequest
                if (inFlightDirs.add(dir)) {
                    try {
                        refreshDirNow(dir)
                    } finally {
                        inFlightDirs.remove(dir)
                    }
                }
            }
        }, delayMs)
    }

    /** Publishes [report] directly into the cache (used by both live refreshes and tests). */
    fun publish(report: OwnershipReport) {
        val groupedFuncs = report.functions.groupBy { normalize(it.file) }.filterKeys { it.isNotEmpty() }
        val groupedTypes = report.types.groupBy { normalize(it.file) }.filterKeys { it.isNotEmpty() }
        val touched = mutableSetOf<String>()
        touched += groupedFuncs.keys
        touched += groupedTypes.keys

        for ((file, list) in groupedFuncs) {
            funcsByFile[file] = list
            for (f in list) funcsBySymbol[f.symbol] = f
        }
        for ((file, list) in groupedTypes) {
            typesByFile[file] = list
            for (t in list) typesBySymbol[t.symbol] = t
        }
        if (touched.isNotEmpty() && !project.isDisposed) {
            ApplicationManager.getApplication().invokeLater({ rehighlight(touched) }, project.disposed)
        }
    }

    private fun refreshDirNow(dir: String) {
        val projectService = SigoProjectService.getInstance(project)
        val target = projectService.activeTarget
        val projectDir = projectService.projectDir ?: Paths.get(dir)
        val workDir: Path = target?.workDir(projectDir) ?: Paths.get(dir)
        try {
            val report = Sigoc.ownership(
                workDir = workDir,
                configFile = target?.configFile,
                core = target?.core,
                cpu = target?.cpu,
                float = target?.float,
                packageDir = dir,
            )
            analyzedDirs += dir
            publish(report)
        } catch (e: SigocException) {
            // Older sigoc without `ide ownership` or transient syntax errors while editing.
            LOG.debug("sigoc ide ownership ($dir): ${e.message}")
        } catch (e: Exception) {
            LOG.debug("sigoc ide ownership failed for $dir", e)
        }
    }

    private fun rehighlight(paths: Set<String>) {
        if (project.isDisposed) return
        val analyzer = DaemonCodeAnalyzer.getInstance(project)
        val psiManager = PsiManager.getInstance(project)
        for (path in paths) {
            val vFile = LocalFileSystem.getInstance().findFileByPath(path) ?: continue
            val psi = psiManager.findFile(vFile) ?: continue
            restartAnalyzer(analyzer, psi)
        }
    }

    private fun restartAnalyzer(analyzer: DaemonCodeAnalyzer, psi: PsiFile) {
        val withReason = DaemonCodeAnalyzer::class.java.methods.firstOrNull {
            it.name == "restart" && it.parameterCount == 2 && it.parameterTypes[0].isAssignableFrom(psi.javaClass)
        }
        if (withReason != null) {
            withReason.invoke(analyzer, psi, "SiGo ownership metadata updated")
        } else {
            DaemonCodeAnalyzer::class.java.getMethod("restart", PsiFile::class.java).invoke(analyzer, psi)
        }
    }

    override fun dispose() {
        funcsByFile.clear()
        typesByFile.clear()
        funcsBySymbol.clear()
        typesBySymbol.clear()
    }

    companion object {
        private val LOG = logger<SigoOwnershipService>()

        fun getInstance(project: Project): SigoOwnershipService = project.service()

        internal fun normalize(path: String): String = FileUtil.toSystemIndependentName(path)

        private fun parentDir(filePath: String): String? =
            runCatching { Paths.get(filePath).parent?.toString() }.getOrNull()

        /**
         * Formats [lifetime] into the directive argument syntax used by
         * `//sigo:lifetime`, e.g. `primary`, `a|b, b`, or `s, s disjoint`.
         * [totalResults] pads non-borrow result slots with `_`.
         */
        fun formatLifetimeMapping(lifetime: LifetimeOwnership, totalResults: Int = 0): String {
            if (lifetime.returns.isEmpty()) return ""
            val maxIdx = maxOf(
                lifetime.returns.maxOf { it.index },
                (totalResults - 1).coerceAtLeast(0),
            )
            val byIndex = lifetime.returns.associateBy { it.index }
            val parts = (0..maxIdx).map { i ->
                val ret = byIndex[i]
                if (ret == null || ret.params.isEmpty()) "_" else ret.params.joinToString("|")
            }
            val mapping = parts.joinToString(", ")
            return if (lifetime.disjoint) "$mapping disjoint" else mapping
        }
    }
}
