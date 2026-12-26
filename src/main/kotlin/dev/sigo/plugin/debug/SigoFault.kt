package dev.sigo.plugin.debug

import com.google.gson.JsonObject
import dev.sigo.plugin.sigoc.int
import dev.sigo.plugin.sigoc.str

/**
 * A decoded exception stop, from the adapter's `sigo/fault` request: what
 * the panic or hard fault was, where it happened and the registers that
 * say so.
 */
data class SigoFault(
    /** panic, or the fault: hardfault, busfault, usagefault, memmanage, or the architecture's cause. */
    val kind: String,
    /** One line: "precise data bus error at 0xf0000000". */
    val summary: String,
    /** Every cause the status registers report, the summary's included. */
    val causes: List<String>,
    /** The faulting data or instruction address, if the hardware recorded one. */
    val address: String,
    /** Where the fault happened. */
    val pc: String,
    val location: Location?,
    /** Where the faulting function was called from. */
    val caller: Location?,
    /** A panic's value. */
    val value: String,
    /** Fault status registers and the exception frame, by name, in hex. */
    val registers: Map<String, String>,
    /** What couldn't be read. */
    val note: String,
) {
    data class Location(val function: String, val file: String, val line: Int) {
        override fun toString(): String = when {
            file.isNotEmpty() && function.isNotEmpty() -> "$function (${file.substringAfterLast('/')}:$line)"
            file.isNotEmpty() -> "${file.substringAfterLast('/')}:$line"
            else -> function
        }

        companion object {
            fun parse(json: JsonObject?): Location? {
                json ?: return null
                val l = Location(json.str("function"), json.str("file"), json.int("line"))
                return l.takeIf { it.function.isNotEmpty() || it.file.isNotEmpty() }
            }
        }
    }

    val isPanic: Boolean get() = kind == "panic"

    /** The title of the stop: the panic's value or the fault's summary. */
    val title: String get() = if (isPanic && value.isNotEmpty()) "panic: $value" else summary

    /** The report printed to the debug console. */
    fun report(): String = buildString {
        appendLine(if (isPanic) "Stopped on a Go panic: ${value.ifEmpty { summary }}" else "Stopped on a fault ($kind): $summary")
        causes.filter { it != summary }.forEach { appendLine("  also: $it") }
        if (address.isNotEmpty()) appendLine("  address: $address")
        if (location != null) appendLine("  at ${location}${if (pc.isNotEmpty()) "  [pc $pc]" else ""}")
        else if (pc.isNotEmpty()) appendLine("  pc: $pc")
        if (caller != null) appendLine("  called from $caller")
        if (registers.isNotEmpty()) {
            appendLine("  registers:")
            registers.entries.sortedWith(compareBy({ registerOrder(it.key) }, { it.key })).chunked(4).forEach { row ->
                appendLine("    " + row.joinToString("  ") { "${it.key}=${it.value}" })
            }
        }
        if (note.isNotEmpty()) appendLine("  note: $note")
    }

    companion object {
        fun parse(json: JsonObject): SigoFault = SigoFault(
            kind = json.str("kind"),
            summary = json.str("summary"),
            causes = json.getAsJsonArray("causes")?.map { it.asString }.orEmpty(),
            address = json.str("address"),
            pc = json.str("pc"),
            location = Location.parse(json.getAsJsonObject("location")),
            caller = Location.parse(json.getAsJsonObject("caller")),
            value = json.str("value"),
            registers = json.getAsJsonObject("registers")?.entrySet()?.associate { it.key to it.value.asString }.orEmpty(),
            note = json.str("note"),
        )

        /** Status registers first, then the frame in its stacking order, then the rest. */
        private val ORDER = listOf(
            "CFSR", "HFSR", "MMFAR", "BFAR", "mcause", "mtval", "mepc", "EXCCAUSE", "EXCVADDR",
            "r0", "r1", "r2", "r3", "r12", "lr", "pc", "xpsr", "ra", "a0",
        )

        private fun registerOrder(name: String): Int = ORDER.indexOf(name).let { if (it < 0) ORDER.size else it }
    }
}
