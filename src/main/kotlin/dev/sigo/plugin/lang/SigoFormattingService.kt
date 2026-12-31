package dev.sigo.plugin.lang

import com.goide.psi.GoFile
import com.intellij.formatting.service.AsyncDocumentFormattingService
import com.intellij.formatting.service.AsyncFormattingRequest
import com.intellij.formatting.service.FormattingService
import com.intellij.psi.PsiFile
import dev.sigo.plugin.SigoBundle
import dev.sigo.plugin.project.SdkContext
import dev.sigo.plugin.project.SigoFileClassifier
import dev.sigo.plugin.project.SigoProjectService
import dev.sigo.plugin.settings.SigoSettings
import dev.sigo.plugin.sigoc.Sigoc
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Routes Reformat Code and Format on Save for SiGo Go files through `sigoc fmt`
 * so SiGo extensions such as keyword C accessors (`pkt.type`, `S{type: 1}`)
 * format cleanly instead of failing GoLand's built-in `gofmt`.
 */
class SigoFormattingService : AsyncDocumentFormattingService() {
    override fun getFeatures(): Set<FormattingService.Feature> = emptySet()

    override fun canFormat(file: PsiFile): Boolean {
        if (file !is GoFile) return false
        if (!SigoSettings.getInstance().useSigocFmt) return false
        if (Sigoc.locate() == null) return false

        if (SigoCInteropHighlightFilter.hasNativeCImport(file.viewProvider.contents)) {
            return true
        }
        val vFile = file.virtualFile ?: return false
        if (!vFile.isValid) return false
        val svc = SigoProjectService.getInstance(file.project)
        val context = SigoFileClassifier.classify(vFile, svc.state.sdkRoot, svc.resolveHostGoRoot())
        return context == SdkContext.SIGO
    }

    override fun getNotificationGroupId(): String = "SiGo"

    override fun getName(): String = "sigoc fmt"

    override fun createFormattingTask(formattingRequest: AsyncFormattingRequest): FormattingTask? {
        val project = formattingRequest.context.project
        val workDir = SigoProjectService.getInstance(project).projectDir
        val cmd = try {
            Sigoc.commandLine(workDir, "fmt")
        } catch (e: Exception) {
            formattingRequest.onError(SigoBundle.message("plugin.name"), e.message ?: e.toString())
            return null
        }

        return object : FormattingTask {
            @Volatile
            private var process: Process? = null

            override fun run() {
                try {
                    val proc = cmd.createProcess()
                    process = proc
                    val inputBytes = formattingRequest.documentText.toByteArray(StandardCharsets.UTF_8)
                    val writer = Thread {
                        runCatching {
                            proc.outputStream.use { out ->
                                out.write(inputBytes)
                                out.flush()
                            }
                        }
                    }.apply {
                        isDaemon = true
                        start()
                    }
                    val stdout = proc.inputStream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
                    val stderr = proc.errorStream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
                    writer.join(5_000)
                    val finished = proc.waitFor(30, TimeUnit.SECONDS)
                    if (!finished) {
                        proc.destroyForcibly()
                        formattingRequest.onError(SigoBundle.message("plugin.name"), "sigoc fmt timed out")
                        return
                    }
                    if (proc.exitValue() == 0) {
                        formattingRequest.onTextReady(stdout)
                    } else {
                        val msg = stderr.trim().ifEmpty { "sigoc fmt exited with status ${proc.exitValue()}" }
                        formattingRequest.onError(SigoBundle.message("plugin.name"), msg)
                    }
                } catch (e: IOException) {
                    formattingRequest.onError(SigoBundle.message("plugin.name"), e.message ?: e.toString())
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    process?.destroyForcibly()
                }
            }

            override fun cancel(): Boolean {
                process?.destroyForcibly()
                return true
            }

            override fun isRunUnderProgress(): Boolean = true
        }
    }
}
