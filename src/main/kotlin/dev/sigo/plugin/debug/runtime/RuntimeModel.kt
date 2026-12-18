package dev.sigo.plugin.debug.runtime

import com.google.gson.JsonElement
import com.google.gson.JsonObject

/** One goroutine of sigo/goroutines. */
data class Goroutine(
    /** The middleware's id, GDB's "Thread N". */
    val id: Int,
    /** Its DAP thread id, if GDB knows the thread. */
    val threadId: Int?,
    val address: Long,
    val function: String,
    val state: String,
    val idle: Boolean,
    val current: Boolean,
    /** The core running it, if it is running. */
    val core: Int?,
    val pinned: Int?,
    val stackBase: Long,
    val stackSize: Long,
    /** In use at this stop; null when its stack pointer isn't known. */
    val stackUsed: Long?,
    /** Its stack's high-water mark (the deepest it has been written), or its use now if more; null when its stack couldn't be read. */
    val stackPeak: Long?,
    /** Where it is suspended (function+offset), if it isn't running. */
    val location: String,
) {
    /** The peak as a fraction of the stack, 0 to 1, or null. */
    val peakFraction: Double? get() = stackPeak?.takeIf { stackSize > 0 }?.let { it.toDouble() / stackSize }

    val stateText: String get() = if (idle) "$state, idle" else state

    val whereText: String get() = core?.let { "core $it" } ?: location

    companion object {
        fun parse(o: JsonObject) = Goroutine(
            id = o.int("id") ?: 0,
            threadId = o.int("threadId"),
            address = o.long("address") ?: 0,
            function = o.str("function"),
            state = o.str("state"),
            idle = o.bool("idle"),
            current = o.bool("current"),
            core = o.int("core"),
            pinned = o.int("pinned"),
            stackBase = o.long("stackBase") ?: 0,
            stackSize = o.long("stackSize") ?: 0,
            stackUsed = o.long("stackUsed"),
            stackPeak = o.long("stackPeak"),
            location = o.str("location"),
        )
    }
}

/** sigo/goroutines' response. */
data class GoroutineReport(val goroutines: List<Goroutine>, val peaks: Boolean, val message: String) {
    companion object {
        fun parse(body: JsonObject?) = GoroutineReport(
            body?.getAsJsonArray("goroutines")?.map { Goroutine.parse(it.asJsonObject) }.orEmpty(),
            body?.bool("peaks") ?: false,
            body?.str("message").orEmpty(),
        )
    }
}

/** sigo/heap's response. */
data class HeapStats(
    val regionStart: Long,
    val regionEnd: Long,
    /** The heap region's size; 0 when the image doesn't say. */
    val total: Long,
    val used: Long,
    val arena: Long,
    val free: Long,
    val freeBlocks: Int,
    val message: String,
) {
    companion object {
        fun parse(o: JsonObject?) = HeapStats(
            regionStart = o?.long("regionStart") ?: 0,
            regionEnd = o?.long("regionEnd") ?: 0,
            total = o?.long("total") ?: 0,
            used = o?.long("used") ?: 0,
            arena = o?.long("arena") ?: 0,
            free = o?.long("free") ?: 0,
            freeBlocks = o?.int("freeBlocks") ?: 0,
            message = o?.str("message").orEmpty(),
        )
    }
}

/** A byte count for people: 512 B, 1.5 KB, 16 MB. */
fun formatBytes(n: Long): String = when {
    n < 1024 -> "$n B"
    n < 1024 * 1024 -> trim(n / 1024.0) + " KB"
    else -> trim(n / (1024.0 * 1024.0)) + " MB"
}

private fun trim(v: Double): String = String.format(java.util.Locale.ROOT, "%.1f", v).removeSuffix(".0")

private fun JsonObject.field(name: String): JsonElement? = get(name)?.takeUnless { it.isJsonNull }

private fun JsonObject.str(name: String): String = field(name)?.asString.orEmpty()

private fun JsonObject.int(name: String): Int? = field(name)?.asInt

private fun JsonObject.long(name: String): Long? = field(name)?.asLong

private fun JsonObject.bool(name: String): Boolean = field(name)?.asBoolean ?: false
