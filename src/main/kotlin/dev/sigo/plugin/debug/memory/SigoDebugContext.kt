package dev.sigo.plugin.debug.memory

import com.google.gson.JsonObject
import com.intellij.xdebugger.XDebugSession
import dev.sigo.plugin.debug.SigoDebugProcess
import dev.sigo.plugin.sigoc.str
import java.util.concurrent.CompletableFuture

/**
 * What the memory and disassembly views share of a SiGo debug session:
 * adapter requests, the selected frame, the image's symbols, and resolving
 * what the user types as an address.
 */
class SigoDebugContext(private val process: SigoDebugProcess) {
    val session: XDebugSession get() = process.session

    fun request(command: String, arguments: Any? = null): CompletableFuture<JsonObject> = process.request(command, arguments)

    /** The frame selected in the debugger, while the target is suspended. */
    val currentFrame: SigoDebugProcess.Frame?
        get() = (session.currentStackFrame as? SigoDebugProcess.StackFrame)?.frame

    @Volatile private var symbolTable: CompletableFuture<SymbolTable>? = null

    /** The image's symbols (sigo/symbols), fetched once. */
    fun symbols(): CompletableFuture<SymbolTable> {
        symbolTable?.let { return it }
        synchronized(this) {
            symbolTable?.let { return it }
            val future = request("sigo/symbols").thenApply { body ->
                SymbolTable(body.getAsJsonArray("symbols")?.map { it.asJsonObject }?.map { s ->
                    Symbol(s.str("name"), s.get("address").asLong, s.get("size")?.asLong ?: 0, s.str("kind"))
                }.orEmpty())
            }
            // Try again next time if it failed.
            future.whenComplete { _, error -> if (error != null) symbolTable = null }
            symbolTable = future
            return future
        }
    }

    /**
     * Resolves what the user typed as an address: a number (0x hex or
     * decimal), a symbol's name (its address), or a GDB expression (its
     * value, as in &buf or a pointer variable), evaluated in the selected
     * frame.
     */
    fun resolve(text: String): CompletableFuture<Long> {
        val t = text.trim()
        parseAddress(t)?.let { return CompletableFuture.completedFuture(it) }
        return symbols().handle { table, _ -> table?.find(t) }.thenCompose { symbol ->
            if (symbol != null) return@thenCompose CompletableFuture.completedFuture(symbol.address)
            val args = buildMap<String, Any> {
                put("expression", "(unsigned long long)($t)")
                put("context", "watch")
                currentFrame?.let { put("frameId", it.id) }
            }
            request("evaluate", args).thenApply { body ->
                val result = body.str("result").trim()
                parseAddress(result.substringBefore(' ')) ?: throw IllegalArgumentException(result)
            }
        }
    }
}

class Symbol(val name: String, val address: Long, val size: Long, val kind: String)

/** The image's symbols, by address. */
class SymbolTable(symbols: List<Symbol>) {
    private val byAddress = symbols.sortedBy { it.address }
    private val byName = symbols.associateBy { it.name }

    fun find(name: String): Symbol? = byName[name]

    /** The symbol that holds [address], as name or name+0xoffset; null outside any symbol's bytes. */
    fun describe(address: Long): String? {
        var lo = 0
        var hi = byAddress.size - 1
        var at = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (java.lang.Long.compareUnsigned(byAddress[mid].address, address) <= 0) {
                at = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        // Several symbols may start before address: the nearest that holds it.
        var i = at
        while (i >= 0 && i > at - 8) {
            val s = byAddress[i]
            val offset = address - s.address
            if (offset == 0L || offset < s.size) {
                return if (offset == 0L) s.name else "${s.name}+0x${java.lang.Long.toHexString(offset)}"
            }
            i--
        }
        return null
    }
}

/** Parses an address: 0x hex, or decimal. */
fun parseAddress(text: String): Long? {
    val t = text.trim().replace("_", "")
    return runCatching {
        if (t.startsWith("0x", ignoreCase = true)) java.lang.Long.parseUnsignedLong(t.substring(2), 16)
        else java.lang.Long.parseUnsignedLong(t)
    }.getOrNull()
}

fun hexAddress(address: Long): String = "0x" + java.lang.Long.toHexString(address).padStart(8, '0')

internal fun messageOf(error: Throwable): String {
    var e: Throwable = error
    while ((e is java.util.concurrent.CompletionException || e is java.util.concurrent.ExecutionException) && e.cause != null) e = e.cause!!
    return e.message ?: e.toString()
}
