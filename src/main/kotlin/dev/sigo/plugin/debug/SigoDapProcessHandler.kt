package dev.sigo.plugin.debug

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.util.Key
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * The `sigoc dap` process of a debug session. Its stdin and stdout carry the
 * protocol (see [DapClient]), so this handler doesn't read stdout: it shows
 * stderr, the adapter's `output` events (through [print]), and ends when the
 * process does. Stopping asks [beforeStop] to end the session cleanly
 * (a DAP disconnect) before the process is killed.
 */
class SigoDapProcessHandler(val commandLine: GeneralCommandLine) : ProcessHandler() {
    val process: Process = commandLine.createProcess()
    var beforeStop: (() -> Unit)? = null

    override fun startNotify() {
        super.startNotify()
        Thread({
            InputStreamReader(process.errorStream, StandardCharsets.UTF_8).use { r ->
                val buf = CharArray(4096)
                while (true) {
                    val n = r.read(buf)
                    if (n < 0) break
                    notifyTextAvailable(String(buf, 0, n), ProcessOutputTypes.STDERR)
                }
            }
        }, "SiGo DAP stderr").apply { isDaemon = true }.start()
        Thread({
            val code = process.waitFor()
            notifyProcessTerminated(code)
        }, "SiGo DAP waiter").apply { isDaemon = true }.start()
    }

    fun print(text: String, type: Key<*>) = notifyTextAvailable(text, type)

    override fun destroyProcessImpl() = shutDown()

    override fun detachProcessImpl() = shutDown()

    private fun shutDown() {
        Thread({
            runCatching { beforeStop?.invoke() }
            runCatching { process.outputStream.close() }
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroy()
                if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly()
            }
        }, "SiGo DAP stop").apply { isDaemon = true }.start()
    }

    override fun detachIsDefault(): Boolean = false

    override fun getProcessInput(): OutputStream? = null
}
