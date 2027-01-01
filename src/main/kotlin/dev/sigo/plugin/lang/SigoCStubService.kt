package dev.sigo.plugin.lang

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.AdditionalLibraryRootsListener
import com.intellij.openapi.roots.AdditionalLibraryRootsProvider
import com.intellij.openapi.roots.SyntheticLibrary
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import dev.sigo.plugin.project.GoIntegration
import dev.sigo.plugin.project.SigoProjectService
import dev.sigo.plugin.sigoc.CStubEntry
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolves and caches generated Go stub packages (`cstub_generated.go`) for
 * native SiGo `"c/..."` imports via `sigoc ide cstubs` without ever blocking
 * read actions or the EDT.
 */
@Service(Service.Level.PROJECT)
class SigoCStubService(private val project: Project) : Disposable {
    private data class StubKey(val targetKey: String, val importerDir: String, val importPath: String)
    private data class DirKey(val targetKey: String, val importerDir: String)

    private val cache = ConcurrentHashMap<StubKey, CStubEntry>()
    private val failed = ConcurrentHashMap<DirKey, Long>()
    private val inFlight = ConcurrentHashMap.newKeySet<DirKey>()
    private val testStubs = ConcurrentHashMap<Pair<String, String>, CStubEntry>()

    @Volatile
    private var stubsRoot: Path? = null

    @Volatile
    private var lastRegisteredLibraryRoot: VirtualFile? = null

    init {
        val bus = project.messageBus.connect(this)
        bus.subscribe(
            SigoProjectService.TOPIC,
            SigoProjectService.Listener {
                failed.clear()
            },
        )
    }

    override fun dispose() {
        cache.clear()
        failed.clear()
        inFlight.clear()
        testStubs.clear()
    }

    fun stubsRootPath(): Path? = stubsRoot

    fun stubsRootVirtualFile(): VirtualFile? {
        val root = stubsRoot ?: return null
        return LocalFileSystem.getInstance().findFileByNioFile(root)?.takeIf { it.isValid && it.isDirectory }
    }

    /** Returns true when [file] is a generated SiGo C-interop Go stub file. */
    fun isCStubFile(file: VirtualFile?): Boolean {
        if (file == null || !file.isValid) return false
        if (file.name == CSTUB_FILE_NAME) return true
        val root = stubsRoot ?: return false
        val path = runCatching { file.toNioPath().toAbsolutePath().normalize() }.getOrNull() ?: return false
        return path.startsWith(root)
    }

    /** Returns true when [element] resides inside a generated SiGo C stub file. */
    fun isCStubElement(element: PsiElement?): Boolean {
        val vFile = element?.containingFile?.originalFile?.virtualFile ?: element?.containingFile?.virtualFile
        return isCStubFile(vFile)
    }

    /**
     * Returns the cached [CStubEntry] for [importPath] in [importerFile]'s
     * directory if ready, otherwise schedules an asynchronous background
     * `sigoc ide cstubs` call (deduplicated per `(target, dir)`).
     */
    fun getOrScheduleStub(importerFile: VirtualFile?, importPath: String): CStubEntry? {
        if (!importPath.startsWith("c/") || project.isDisposed) return null
        val dirStr = canonicalDir(importerFile) ?: return null

        // Check test registrations first (independent of targetKey / sigoc binary).
        testStubs[dirStr to importPath]?.let { return it }
        testStubs["*" to importPath]?.let { return it }

        val targetKey = activeTargetKey()
        val key = StubKey(targetKey, dirStr, importPath)
        cache[key]?.let { existing ->
            if (isStubDirPresent(existing.stubDir)) {
                return existing
            }
            cache.remove(key, existing)
        }

        val dirKey = DirKey(targetKey, dirStr)
        val lastFail = failed[dirKey]
        if (lastFail != null && System.currentTimeMillis() - lastFail < FAILURE_COOLDOWN_MS) {
            return null
        }

        if (ApplicationManager.getApplication().isUnitTestMode) {
            return null
        }
        if (Sigoc.locate() == null) return null

        if (!inFlight.add(dirKey)) return null

        val svc = SigoProjectService.getInstance(project)
        val stateSnapshot = TargetSnapshot(
            configFile = svc.state.configFile,
            core = svc.state.core,
            cpu = svc.state.cpu ?: svc.state.appliedCpu,
            floatMode = svc.state.float,
            workDir = svc.state.configFile
                ?.takeIf { it.isNotBlank() }
                ?.let { runCatching { Paths.get(it).toAbsolutePath().normalize().parent }.getOrNull() }
                ?: svc.projectDir
                ?: Paths.get(dirStr),
        )

        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                if (project.isDisposed) return@executeOnPooledThread
                val result = Sigoc.cstubs(
                    workDir = stateSnapshot.workDir,
                    configFile = stateSnapshot.configFile,
                    core = stateSnapshot.core,
                    cpu = stateSnapshot.cpu,
                    float = stateSnapshot.floatMode,
                    packageDir = dirStr,
                )
                if (result.stubsRoot.isNotBlank()) {
                    stubsRoot = Paths.get(result.stubsRoot).toAbsolutePath().normalize()
                }
                var updatedAny = false
                val dirsToRefresh = mutableListOf<Path>()
                for (entry in result.stubs) {
                    if (entry.importPath.isBlank() || entry.stubDir.isBlank()) continue
                    val prev = cache.put(StubKey(targetKey, dirStr, entry.importPath), entry)
                    if (prev != entry) updatedAny = true
                    dirsToRefresh.add(Paths.get(entry.stubDir))
                }
                failed.remove(dirKey)

                if (dirsToRefresh.isNotEmpty()) {
                    val lfs = LocalFileSystem.getInstance()
                    stubsRoot?.let { lfs.refreshAndFindFileByNioFile(it) }
                    for (d in dirsToRefresh) {
                        val vDir = lfs.refreshAndFindFileByNioFile(d)
                        if (vDir != null) {
                            VfsUtil.markDirtyAndRefresh(false, true, true, vDir)
                        }
                    }
                    if (updatedAny && !project.isDisposed) {
                        ApplicationManager.getApplication().invokeLater({
                            if (project.isDisposed) return@invokeLater
                            notifyLibraryRootIfChanged()
                            GoIntegration.cleanResolveCache(project)
                            DaemonCodeAnalyzer.getInstance(project).restart()
                        }, project.disposed)
                    }
                }
            } catch (e: SigocException) {
                LOG.debug("sigoc ide cstubs failed for $dirStr: ${e.message}")
                failed[dirKey] = System.currentTimeMillis()
            } catch (e: Exception) {
                LOG.debug("Unexpected error running sigoc ide cstubs for $dirStr", e)
                failed[dirKey] = System.currentTimeMillis()
            } finally {
                inFlight.remove(dirKey)
            }
        }
        return null
    }

    /** Clears cached stubs and failure cooldowns when `.h` files change on disk. */
    fun invalidateHeaders() {
        cache.clear()
        failed.clear()
        if (!project.isDisposed) {
            ApplicationManager.getApplication().invokeLater({
                if (project.isDisposed) return@invokeLater
                GoIntegration.cleanResolveCache(project)
                DaemonCodeAnalyzer.getInstance(project).restart()
            }, project.disposed)
        }
    }

    /**
     * Registers a pre-built stub directory synchronously for headless unit tests.
     * Pass `importerDir = null` to match any importer directory.
     */
    internal fun registerStubForTests(importerDir: Path?, entry: CStubEntry) {
        val dirKey = importerDir?.let { canonicalPath(it) } ?: "*"
        testStubs[dirKey to entry.importPath] = entry
        val stubPath = runCatching { Paths.get(entry.stubDir).toAbsolutePath().normalize() }.getOrNull()
        if (stubPath != null && stubsRoot == null) {
            stubsRoot = stubPath.parent
        }
    }

    internal fun clearTestStubs() {
        testStubs.clear()
    }

    private fun notifyLibraryRootIfChanged() {
        val newRoot = stubsRootVirtualFile() ?: return
        val oldRoot = lastRegisteredLibraryRoot
        if (oldRoot == newRoot && oldRoot.isValid) return
        lastRegisteredLibraryRoot = newRoot
        val oldList = if (oldRoot != null && oldRoot.isValid) listOf(oldRoot) else emptyList()
        WriteAction.run<Throwable> {
            AdditionalLibraryRootsListener.fireAdditionalLibraryChanged(
                project,
                LIBRARY_NAME,
                oldList,
                listOf(newRoot),
                LIBRARY_NAME,
            )
        }
    }

    private fun activeTargetKey(): String {
        val s = SigoProjectService.getInstance(project).state
        return listOf(s.configFile.orEmpty(), s.core.orEmpty(), s.cpu.orEmpty(), s.float.orEmpty(), s.appliedCpu.orEmpty())
            .joinToString("|")
    }

    private fun canonicalDir(file: VirtualFile?): String? {
        if (file == null || !file.isValid) return null
        val dir = if (file.isDirectory) file else file.parent
        if (dir == null || !dir.isValid) return null
        val nio = runCatching { dir.toNioPath() }.getOrNull()
        return if (nio != null) canonicalPath(nio) else dir.path
    }

    private fun canonicalPath(p: Path): String =
        runCatching { p.toRealPath().toString() }.getOrElse { p.toAbsolutePath().normalize().toString() }

    private fun isStubDirPresent(stubDir: String): Boolean {
        if (stubDir.isBlank()) return false
        val lfs = LocalFileSystem.getInstance().findFileByPath(stubDir)
        if (lfs != null && lfs.isValid && lfs.isDirectory) return true
        return runCatching { Files.isDirectory(Paths.get(stubDir)) }.getOrDefault(false)
    }

    private data class TargetSnapshot(
        val configFile: String?,
        val core: String?,
        val cpu: String?,
        val floatMode: String?,
        val workDir: Path,
    )

    companion object {
        const val CSTUB_FILE_NAME = "cstub_generated.go"
        const val LIBRARY_NAME = "SiGo C Headers"
        private const val FAILURE_COOLDOWN_MS = 15_000L
        private val LOG = logger<SigoCStubService>()

        fun getInstance(project: Project): SigoCStubService = project.service()
    }
}

/**
 * Exposes the generated SiGo C-header stub cache directory as an immutable
 * synthetic library root so GoLand indexes `cstub_generated.go` files without
 * running project-file unused inspections on them.
 */
class SigoCStubRootsProvider : AdditionalLibraryRootsProvider() {
    override fun getAdditionalProjectLibraries(project: Project): Collection<SyntheticLibrary> {
        val root = SigoCStubService.getInstance(project).stubsRootVirtualFile() ?: return emptyList()
        return listOf(
            SyntheticLibrary.newImmutableLibrary(
                SigoCStubService.LIBRARY_NAME,
                listOf(root),
                emptyList(),
                emptySet(),
                null,
            ),
        )
    }

    override fun getRootsToWatch(project: Project): Collection<VirtualFile> {
        val root = SigoCStubService.getInstance(project).stubsRootVirtualFile() ?: return emptyList()
        return listOf(root)
    }
}
