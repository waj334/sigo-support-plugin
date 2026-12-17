package dev.sigo.plugin.debug

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.logger
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** A failed DAP request: the adapter's message. */
class DapException(message: String) : Exception(message)

/**
 * A Debug Adapter Protocol client over a stream pair, such as the stdin and
 * stdout of `sigoc dap`. Requests return futures completed with the
 * response's body; events go to [onEvent], on the reader thread.
 */
class DapClient(
    input: InputStream,
    private val output: OutputStream,
    private val onEvent: (event: String, body: JsonObject) -> Unit,
    private val onClosed: () -> Unit = {},
) {
    private val input = BufferedInputStream(input)
    private val seq = AtomicInteger()
    private val pending = ConcurrentHashMap<Int, CompletableFuture<JsonObject>>()
    private val gson = Gson()
    private val reader = Thread(::readLoop, "SiGo DAP reader").apply { isDaemon = true }

    fun start() = reader.start()

    /** Sends [command]; the future fails with [DapException] when the adapter refuses it. */
    fun request(command: String, arguments: Any? = null): CompletableFuture<JsonObject> {
        val id = seq.incrementAndGet()
        val future = CompletableFuture<JsonObject>()
        pending[id] = future
        val message = JsonObject().apply {
            addProperty("seq", id)
            addProperty("type", "request")
            addProperty("command", command)
            if (arguments != null) add("arguments", gson.toJsonTree(arguments))
        }
        try {
            write(message)
        } catch (e: IOException) {
            pending.remove(id)
            future.completeExceptionally(e)
        }
        return future
    }

    @Synchronized
    private fun write(message: JsonElement) {
        val body = gson.toJson(message).toByteArray(StandardCharsets.UTF_8)
        output.write("Content-Length: ${body.size}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun readLoop() {
        try {
            while (true) {
                val message = readMessage() ?: break
                dispatch(message)
            }
        } catch (e: IOException) {
            LOG.debug("DAP stream closed", e)
        } finally {
            val closed = IOException("the debug adapter exited")
            pending.values.forEach { it.completeExceptionally(closed) }
            pending.clear()
            onClosed()
        }
    }

    private fun dispatch(message: JsonObject) {
        when (message.get("type")?.asString) {
            "response" -> {
                val future = pending.remove(message.get("request_seq")?.asInt ?: return) ?: return
                if (message.get("success")?.asBoolean == true) {
                    future.complete(message.getAsJsonObject("body") ?: JsonObject())
                } else {
                    val text = message.get("message")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: message.getAsJsonObject("body")?.getAsJsonObject("error")?.get("format")?.asString
                        ?: "${message.get("command")?.asString} failed"
                    future.completeExceptionally(DapException(text))
                }
            }
            "event" -> {
                val event = message.get("event")?.asString ?: return
                try {
                    onEvent(event, message.getAsJsonObject("body") ?: JsonObject())
                } catch (e: Exception) {
                    LOG.warn("handling DAP event $event", e)
                }
            }
        }
    }

    /** Reads one Content-Length framed message, or null at the end of the stream. */
    private fun readMessage(): JsonObject? {
        var length = -1
        while (true) {
            val line = readHeaderLine() ?: return null
            if (line.isEmpty()) break
            val (name, value) = line.split(':', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            if (name.trim().equals("Content-Length", ignoreCase = true)) length = value.trim().toInt()
        }
        if (length < 0) throw IOException("DAP message without Content-Length")
        val body = input.readNBytes(length)
        if (body.size < length) return null
        return JsonParser.parseString(String(body, StandardCharsets.UTF_8)).asJsonObject
    }

    private fun readHeaderLine(): String? {
        val line = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (line.isEmpty()) null else line.toString()
            if (c == '\n'.code) return line.toString().trimEnd('\r')
            line.append(c.toChar())
        }
    }

    companion object {
        private val LOG = logger<DapClient>()
    }
}
