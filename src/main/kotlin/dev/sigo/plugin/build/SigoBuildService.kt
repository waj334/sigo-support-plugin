package dev.sigo.plugin.build

import com.google.gson.JsonObject
import com.intellij.build.BuildViewManager
import com.intellij.build.DefaultBuildDescriptor
import com.intellij.build.events.MessageEvent
import com.intellij.build.events.impl.FailureResultImpl
import com.intellij.build.events.impl.SuccessResultImpl
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiManager
import com.intellij.util.Alarm
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.SigoNotifications
import dev.sigo.plugin.project.SigoProjectService
import dev.sigo.plugin.sigoc.Sigoc
import dev.sigo.plugin.sigoc.SigocEvents
import dev.sigo.plugin.sigoc.SigocException
import dev.sigo.plugin.sigoc.int
import dev.sigo.plugin.sigoc.str
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap

/** An auxiliary note attached to a [SigoDiagnostic] (e.g. borrow origin or last use). */
data class SigoDiagnosticNote(
    val file: String,
    /** 1-based. */
    val line: Int,
    /** 1-based; 0 when unknown. */
    val column: Int,
    val message: String,
)

/** A compiler diagnostic from `sigoc build --json`. */
data class SigoDiagnostic(
    val file: String,
    /** 1-based. */
    val line: Int,
    /** 1-based; 0 when unknown. */
    val column: Int,
    /** error or warning. */
    val severity: String,
    val message: String,
    val notes: List<SigoDiagnosticNote> = emptyList(),
)

/**
 * Builds the active target with `sigoc build --json`. Diagnostics go to the
 * editor (through [SigoExternalAnnotator]) and, for builds the user asked for,
 * the Build tool window. One build runs at a time: a new one stops the last.
 */
@Service(Service.Level.PROJECT)
class SigoBuildService(private val project: Project) : Disposable {
    private val diagnostics = ConcurrentHashMap<String, List<SigoDiagnostic>>()
    private val diagnosticNotes = ConcurrentHashMap<String, List<SigoDiagnosticNote>>()
    private val saveAlarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)

    @Volatile
    private var running: Process? = null

    /** The diagnostics of the last build for [path]. */
    fun diagnosticsFor(path: String): List<SigoDiagnostic> = diagnostics[normalize(path)].orEmpty()

    /** Auxiliary diagnostic notes (e.g. borrow start / last use) targeting [path]. */
    fun notesFor(path: String): List<SigoDiagnosticNote> = diagnosticNotes[normalize(path)].orEmpty()

    /** Builds after [delayMs] of quiet, for diagnostics on save. */
    fun scheduleBuild(delayMs: Long = 1000) {
        saveAlarm.cancelAllRequests()
        saveAlarm.addRequest({ build(showInBuildView = false) }, delayMs)
    }

    /**
     * Builds the active target. A build shown in the Build view writes the
     * target's own outputs; a background one writes to the IDE's system
     * directory, so it doesn't replace the user's images.
     */
    fun build(showInBuildView: Boolean) {
        val projectService = SigoProjectService.getInstance(project)
        val target = projectService.activeTarget
        val projectDir = projectService.projectDir
        if (target == null || projectDir == null) {
            if (showInBuildView) SigoNotifications.warning(project, SigoBundle.message("build.no.target"))
            return
        }
        val args = mutableListOf("build", "--json")
        args += target.buildArgs()
        if (!showInBuildView) {
            args += listOf("-o", scratchOutput().toString())
        }
        val workDir = target.workDir(projectDir)
        val title = SigoBundle.message("build.title", target.label(projectDir))
        ApplicationManager.getApplication().executeOnPooledThread {
            run(workDir, args, title, showInBuildView)
        }
    }

    private fun scratchOutput(): Path {
        val dir = Paths.get(PathManager.getSystemPath(), "sigo", "builds", project.locationHash)
        Files.createDirectories(dir)
        return dir.resolve("firmware.elf")
    }

    private fun run(workDir: Path, args: List<String>, title: String, showInBuildView: Boolean) {
        running?.destroy()
        val view = if (showInBuildView) BuildView(project, title, workDir) else null
        val found = mutableMapOf<String, MutableList<SigoDiagnostic>>()
        var ok = false
        var error = ""
        try {
            val process = Sigoc.commandLine(workDir, *args.toTypedArray()).createProcess()
            running = process
            val stderr = Thread {
                process.errorStream.bufferedReader().forEachLine { view?.output(it) }
            }.apply { isDaemon = true; start() }
            process.inputStream.bufferedReader().forEachLine { line ->
                val event = parse(line) ?: run { view?.output(line); return@forEachLine }
                when (event.str("event")) {
                    "log" -> view?.output(event.str("line"))
                    "progress" -> view?.progress(event.str("core"), event.str("phase"), event.str("status"))
                    "diagnostic" -> {
                        val d = diagnosticOf(event)!!
                        found.getOrPut(d.file) { mutableListOf() } += d
                        view?.diagnostic(d)
                    }
                    "size" -> view?.size(event.str("core"), event.getAsJsonObject("report"))
                    "artifact" -> view?.output(SigoBundle.message("build.artifact", event.str("path")))
                    "done" -> {
                        ok = event.get("ok")?.asBoolean == true
                        error = event.str("error")
                    }
                }
            }
            process.waitFor()
            stderr.join(1000)
            if (running !== process) return // superseded by a newer build
        } catch (e: SigocException) {
            error = e.message.orEmpty()
        } catch (e: Exception) {
            LOG.warn("sigoc build failed", e)
            error = e.message.orEmpty()
        } finally {
            view?.finish(ok, error)
        }

        publishDiagnostics(found)
    }

    /**
     * Replaces the diagnostics the editor shows with [found], the
     * diagnostics of a finished build, from this service or a run
     * configuration.
     */
    fun publishDiagnostics(found: Map<String, List<SigoDiagnostic>>) {
        val notesByFile = mutableMapOf<String, MutableList<SigoDiagnosticNote>>()
        for (list in found.values) {
            for (d in list) {
                for (n in d.notes) {
                    if (n.file.isNotEmpty() && n.line > 0) {
                        notesByFile.getOrPut(normalize(n.file)) { mutableListOf() } += n
                    }
                }
            }
        }
        val touched = diagnostics.keys + diagnosticNotes.keys + found.keys + notesByFile.keys
        diagnostics.clear()
        diagnostics.putAll(found)
        diagnosticNotes.clear()
        diagnosticNotes.putAll(notesByFile)
        ApplicationManager.getApplication().invokeLater({ rehighlight(touched) }, project.disposed)
    }

    /** Re-runs highlighting, and with it the annotator, in the open [paths]. */
    private fun rehighlight(paths: Set<String>) {
        val analyzer = DaemonCodeAnalyzer.getInstance(project)
        val psiManager = PsiManager.getInstance(project)
        for (path in paths) {
            val file = LocalFileSystem.getInstance().findFileByPath(path) ?: continue
            val psi = psiManager.findFile(file) ?: continue
            restartAnalyzer(analyzer, psi)
        }
    }

    private fun restartAnalyzer(analyzer: DaemonCodeAnalyzer, psi: com.intellij.psi.PsiFile) {
        val withReason = DaemonCodeAnalyzer::class.java.methods.firstOrNull {
            it.name == "restart" && it.parameterCount == 2 && it.parameterTypes[0].isAssignableFrom(psi.javaClass)
        }
        if (withReason != null) {
            withReason.invoke(analyzer, psi, "SiGo build diagnostics updated")
        } else {
            DaemonCodeAnalyzer::class.java.getMethod("restart", com.intellij.psi.PsiFile::class.java)
                .invoke(analyzer, psi)
        }
    }

    override fun dispose() {
        running?.destroy()
    }

    /** Renders build events in the Build tool window. */
    private class BuildView(project: Project, title: String, workDir: Path) {
        private val id = Any()
        private val manager = project.service<BuildViewManager>()
        private val running = mutableSetOf<String>()

        init {
            val descriptor = DefaultBuildDescriptor(id, title, workDir.toString(), System.currentTimeMillis())
            manager.onEvent(id, createStartBuildEvent(descriptor, title))
        }

        fun output(text: String) {
            manager.onEvent(id, createOutputBuildEvent(id, text + "\n", true))
        }

        fun progress(core: String, phase: String, status: String) {
            val name = if (core.isEmpty()) phase else "[$core] $phase"
            when (status) {
                "started" -> {
                    running += name
                    manager.onEvent(id, SigoStartEvent(name, id, name))
                }
                "done", "failed" -> {
                    if (running.remove(name)) {
                        val result = if (status == "done") SuccessResultImpl() else FailureResultImpl()
                        manager.onEvent(id, SigoFinishEvent(name, id, name, result))
                    }
                }
            }
        }

        fun diagnostic(d: SigoDiagnostic) {
            val kind = if (d.severity == "warning") MessageEvent.Kind.WARNING else MessageEvent.Kind.ERROR
            val path = Path.of(d.file)
            val position = createFilePosition(path, (d.line - 1).coerceAtLeast(0), (d.column - 1).coerceAtLeast(0))
            manager.onEvent(id, SigoFileMessageEvent(id, kind, GROUP, d.message, path, position))
            for (note in d.notes) {
                val notePath = if (note.file.isNotEmpty()) Path.of(note.file) else path
                val notePos = createFilePosition(notePath, (note.line - 1).coerceAtLeast(0), (note.column - 1).coerceAtLeast(0))
                manager.onEvent(id, SigoFileMessageEvent(id, MessageEvent.Kind.INFO, GROUP, "note: ${note.message}", notePath, notePos))
            }
        }

        fun size(core: String, report: JsonObject?) {
            report ?: return
            val text = SigoBundle.message(
                "build.size",
                if (core.isEmpty()) "" else "[$core] ",
                report.int("text"), report.int("data"), report.int("bss"),
            )
            output(text)
        }

        fun finish(ok: Boolean, error: String) {
            for (name in running) {
                manager.onEvent(id, SigoFinishEvent(name, id, name, FailureResultImpl()))
            }
            if (!ok && error.isNotEmpty()) {
                manager.onEvent(id, SigoMessageEvent(id, MessageEvent.Kind.ERROR, GROUP, error.lineSequence().first(), error))
            }
            val result = if (ok) SuccessResultImpl() else FailureResultImpl()
            val message = SigoBundle.message(if (ok) "build.finished" else "build.failed")
            manager.onEvent(id, SigoFinishBuildEvent(id, message, result))
        }
    }

    companion object {
        private val LOG = logger<SigoBuildService>()
        private const val GROUP = "SiGo"

        fun getInstance(project: Project): SigoBuildService = project.service()

        private fun parse(line: String): JsonObject? = SigocEvents.parse(line)

        internal fun normalize(path: String): String = FileUtil.toSystemIndependentName(path)

        /** A diagnostic event, or null when [event] isn't one. */
        internal fun diagnosticOf(event: JsonObject): SigoDiagnostic? {
            if (event.str("event") != "diagnostic") return null
            val notes = buildList {
                val arr = event.get("notes")?.takeIf { it.isJsonArray }?.asJsonArray ?: return@buildList
                for (el in arr) {
                    val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val msg = obj.str("message")
                    if (msg.isNotEmpty()) {
                        add(
                            SigoDiagnosticNote(
                                file = obj.str("file").takeIf { it.isNotEmpty() }?.let(::normalize).orEmpty(),
                                line = obj.int("line"),
                                column = obj.int("column"),
                                message = msg,
                            ),
                        )
                    }
                }
            }
            return SigoDiagnostic(
                file = normalize(event.str("file")),
                line = event.int("line"),
                column = event.int("column"),
                severity = event.str("severity").ifEmpty { "error" },
                message = event.str("message"),
                notes = notes,
            )
        }
    }
}
