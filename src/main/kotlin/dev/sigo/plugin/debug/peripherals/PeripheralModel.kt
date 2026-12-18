package dev.sigo.plugin.debug.peripherals

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dev.sigo.plugin.sigoc.bool
import dev.sigo.plugin.sigoc.int
import dev.sigo.plugin.sigoc.str

/**
 * A chip's peripheral register map, as `sigoc dap` serves it for the
 * sigo/peripherals request (the same JSON as `sigoc ide peripherals`).
 */
class PeripheralMap(val cpu: String, val series: String, val peripherals: List<Peripheral>) {
    companion object {
        fun parse(json: JsonObject) = PeripheralMap(
            json.str("cpu"),
            json.str("series"),
            json.array("peripherals").map { Peripheral.parse(it) },
        )
    }
}

class Peripheral(
    val name: String,
    val description: String,
    val type: String,
    val base: Long,
    /** One of the processor's own peripherals (SCB, NVIC, SysTick, ...). */
    val core: Boolean,
    val registers: List<Register>,
) {
    companion object {
        fun parse(json: JsonObject) = Peripheral(
            json.str("name"), json.str("description"), json.str("type"), json.long("base"), json.bool("core"),
            json.array("registers").map { Register.parse(it) },
        )
    }
}

class Register(
    val name: String,
    val description: String,
    val address: Long,
    /** Width in bits. */
    val size: Int,
    /** R, W or RW. */
    val access: String,
    val fields: List<Field>,
) {
    val readable: Boolean get() = access != "W"
    val writable: Boolean get() = access != "R"

    /** The value as hex, padded to the register's width. */
    fun format(value: Long): String = "0x" + java.lang.Long.toHexString(value).uppercase().padStart(maxOf(1, size / 4), '0')

    companion object {
        fun parse(json: JsonObject) = Register(
            json.str("name"), json.str("description"), json.long("address"), json.int("size"), json.str("access"),
            json.array("fields").map { Field.parse(it) },
        )
    }
}

class Field(
    val name: String,
    val description: String,
    val offset: Int,
    val width: Int,
    /** R, W, RW, RW1C, W1C, RW1S, W1S, RW1T, W1T, RW0C or RC. */
    val access: String,
    val enums: List<EnumValue>,
) {
    /** The field's bits in place, unshifted. */
    val mask: Long get() = lowMask(width) shl offset

    val readable: Boolean get() = access.startsWith("R")
    val writable: Boolean get() = access != "R" && access != "RC"

    /** The bits the field names, as in "[5:4]" or "[3]". */
    val bits: String get() = if (width == 1) "[$offset]" else "[${offset + width - 1}:$offset]"

    fun extract(registerValue: Long): Long = (registerValue ushr offset) and lowMask(width)

    /** The field's value: its enum's name and the number, or the number alone. */
    fun format(value: Long): String {
        val number = if (width <= 4) value.toString() else "0x" + java.lang.Long.toHexString(value).uppercase()
        val named = enums.firstOrNull { it.value == value }?.name
        return if (named != null) "$named ($number)" else number
    }

    /**
     * Parses what the user typed for the field: a number (decimal, 0x hex
     * or 0b binary) or one of its enum names. Null if it's neither or
     * doesn't fit the field.
     */
    fun parse(text: String): Long? {
        val t = text.trim()
        enums.firstOrNull { it.name.equals(t, ignoreCase = true) }?.let { return it.value }
        // A displayed value, "NAME (n)", parses as its name.
        val name = t.substringBefore(" (").trim()
        enums.firstOrNull { it.name.equals(name, ignoreCase = true) }?.let { return it.value }
        val value = parseNumber(t) ?: return null
        return value.takeIf { width >= 64 || (value in 0..lowMask(width)) }
    }

    companion object {
        fun parse(json: JsonObject) = Field(
            json.str("name"), json.str("description"), json.int("offset"), json.int("width"), json.str("access"),
            json.array("enums").map { EnumValue(it.str("name"), it.str("description"), it.long("value")) },
        )
    }
}

class EnumValue(val name: String, val description: String, val value: Long)

/**
 * The register value to write to set [field] to [value], given the
 * register's [current] value, without side effects on its other fields:
 * fields that a 1 acts on (write-one-to-clear, -set or -toggle) get 0, a
 * write-zero-to-clear field gets 1, a write-only field gets 0, and the
 * rest keep their current bits.
 */
fun composeFieldWrite(register: Register, current: Long, field: Field, value: Long): Long {
    var out = current
    for (f in register.fields) {
        if (f === field) continue
        when (f.access) {
            "RW1C", "W1C", "RW1S", "W1S", "RW1T", "W1T", "W" -> out = out and f.mask.inv()
            "RW0C" -> out = out or f.mask
        }
    }
    return (out and field.mask.inv()) or ((value shl field.offset) and field.mask)
}

/** Parses a decimal, 0x hex or 0b binary number, or null. */
fun parseNumber(text: String): Long? {
    val t = text.trim().replace("_", "")
    return runCatching {
        when {
            t.startsWith("0x", ignoreCase = true) -> java.lang.Long.parseUnsignedLong(t.substring(2), 16)
            t.startsWith("0b", ignoreCase = true) -> java.lang.Long.parseUnsignedLong(t.substring(2), 2)
            else -> t.toLong()
        }
    }.getOrNull()
}

/** Parses a register value the user typed, or null if it doesn't fit [register]. */
fun parseRegisterValue(register: Register, text: String): Long? {
    val value = parseNumber(text) ?: return null
    return value.takeIf { register.size >= 64 || (value >= 0 && value <= lowMask(register.size)) }
}

private fun lowMask(width: Int): Long = if (width >= 64) -1L else (1L shl width) - 1

private fun JsonObject.long(key: String): Long =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asNumber?.toLong() ?: 0L

private fun JsonObject.array(key: String): List<JsonObject> =
    (get(key)?.takeIf { it.isJsonArray } as? JsonArray)?.mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject }.orEmpty()
