package dev.sigo.plugin.sigoc

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Helpers for the JSON-lines event streams of `sigoc build|flash|test
 * --json`: one object per line, each with an "event" field.
 */
object SigocEvents {
    /** The event on [line], or null when the line isn't a JSON object. */
    fun parse(line: String): JsonObject? {
        val text = line.trim()
        if (!text.startsWith("{")) return null
        return runCatching { JsonParser.parseString(text).takeIf { it.isJsonObject }?.asJsonObject }.getOrNull()
    }
}

fun JsonObject.str(key: String): String =
    get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

fun JsonObject.int(key: String): Int =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asNumber?.toInt() ?: 0

fun JsonObject.double(key: String): Double =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble ?: 0.0

fun JsonObject.bool(key: String): Boolean =
    get(key)?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false

fun JsonObject.obj(key: String): JsonObject? =
    get(key)?.takeIf { it.isJsonObject }?.asJsonObject

/**
 * Splits text that arrives in chunks into lines, which [onLine] receives
 * without their line ending.
 */
class LineSplitter(private val onLine: (String) -> Unit) {
    private val buffer = StringBuilder()

    @Synchronized
    fun append(text: String) {
        buffer.append(text)
        while (true) {
            val i = buffer.indexOf('\n')
            if (i < 0) return
            val line = buffer.substring(0, i).removeSuffix("\r")
            buffer.delete(0, i + 1)
            onLine(line)
        }
    }

    @Synchronized
    fun flush() {
        if (buffer.isNotEmpty()) {
            val line = buffer.toString()
            buffer.setLength(0)
            onLine(line)
        }
    }
}
