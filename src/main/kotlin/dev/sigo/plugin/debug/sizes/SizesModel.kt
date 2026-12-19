package dev.sigo.plugin.debug.sizes

import com.google.gson.JsonElement
import com.google.gson.JsonObject

/** A memory region's use: one image's, or the firmware's together. */
data class RegionUse(
    val name: String,
    val origin: Long,
    val used: Long,
    /** 0 when the region's size isn't known. */
    val size: Long,
    val nonVolatile: Boolean,
    /** Each image's share, when several images use the region. */
    val images: List<Pair<String, Long>>,
) {
    val fraction: Double? get() = size.takeIf { it > 0 }?.let { used.toDouble() / it }

    companion object {
        fun parse(o: JsonObject) = RegionUse(
            name = o.str("name"),
            origin = o.long("origin") ?: 0,
            used = o.long("used") ?: 0,
            size = o.long("size") ?: 0,
            nonVolatile = o.bool("nonVolatile"),
            images = o.array("images").map { it.asJsonObject.let { i -> i.str("name") to (i.long("used") ?: 0) } },
        )
    }
}

/** An allocated section of an image. */
data class SectionUse(
    val name: String,
    val address: Long,
    /** Where its contents are stored, if not at address (.data's initial values). */
    val loadAddress: Long,
    val size: Long,
    val noBits: Boolean,
    val write: Boolean,
    val exec: Boolean,
) {
    val kindText: String get() = when {
        exec -> "code"
        noBits -> "zeroed data"
        write -> "data"
        else -> "read-only data"
    }

    companion object {
        fun parse(o: JsonObject) = SectionUse(
            name = o.str("name"),
            address = o.long("vma") ?: 0,
            loadAddress = o.long("lma") ?: 0,
            size = o.long("size") ?: 0,
            noBits = o.bool("noBits"),
            write = o.bool("write"),
            exec = o.bool("exec"),
        )
    }
}

/** A function or data object of an image, with where it is declared. */
data class SizedSymbol(
    val name: String,
    val address: Long,
    val size: Long,
    /** "func" or "object". */
    val kind: String,
    val section: String,
    val path: String,
    val line: Int,
    /** What data with no source is, such as "type information". */
    val note: String = "",
) {
    val isFunction: Boolean get() = kind == "func"

    val locationText: String get() = if (path.isEmpty()) "" else "${path.substringAfterLast('/')}:$line"

    companion object {
        fun parse(o: JsonObject) = SizedSymbol(
            name = o.str("name"),
            address = o.long("address") ?: 0,
            size = o.long("size") ?: 0,
            kind = o.str("kind"),
            section = o.str("section"),
            path = o.str("path"),
            line = o.int("line") ?: 0,
            note = o.str("note"),
        )
    }
}

/** One image's totals: code (text), initialized data and zeroed data (bss). */
data class SizeTotals(val text: Long, val data: Long, val bss: Long, val total: Long) {
    companion object {
        fun parse(o: JsonObject?) = o?.let {
            SizeTotals(it.long("text") ?: 0, it.long("data") ?: 0, it.long("bss") ?: 0, it.long("total") ?: 0)
        }
    }
}

/** One image of the firmware. */
data class SizeImage(
    /** The core's name, for a multi-core target. */
    val name: String,
    val path: String,
    val cpu: String,
    /** The image being debugged. */
    val primary: Boolean,
    /** Built (or given) for this session, rather than an earlier build's output. */
    val built: Boolean,
    val error: String,
    val totals: SizeTotals?,
    val regions: List<RegionUse>,
    val sections: List<SectionUse>,
    /** By size, largest first. */
    val symbols: List<SizedSymbol>,
) {
    val displayName: String get() = name.ifEmpty { path.substringAfterLast('/') }

    companion object {
        fun parse(o: JsonObject): SizeImage {
            val report = o.obj("report")
            return SizeImage(
                name = o.str("name"),
                path = o.str("path"),
                cpu = o.str("cpu"),
                primary = o.bool("primary"),
                built = o.bool("built"),
                error = o.str("error"),
                totals = SizeTotals.parse(report),
                regions = report?.array("regions")?.map { RegionUse.parse(it.asJsonObject) }.orEmpty(),
                sections = report?.array("sections")?.map { SectionUse.parse(it.asJsonObject) }.orEmpty(),
                symbols = o.array("symbols").map { SizedSymbol.parse(it.asJsonObject) },
            )
        }
    }
}

/** sigo/sizes' response. */
data class SizesReport(
    val images: List<SizeImage>,
    /** Every image's use of each region together; null with one image or none known. */
    val combinedRegions: List<RegionUse>?,
) {
    companion object {
        fun parse(body: JsonObject?): SizesReport {
            val images = body?.array("images")?.map { SizeImage.parse(it.asJsonObject) }.orEmpty()
            val combined = body?.obj("combined")?.array("regions")?.map { RegionUse.parse(it.asJsonObject) }
            return SizesReport(images, combined?.takeIf { images.count { it.error.isEmpty() } > 1 })
        }
    }
}

private fun JsonObject.field(name: String): JsonElement? = get(name)?.takeUnless { it.isJsonNull }

private fun JsonObject.str(name: String): String = field(name)?.asString.orEmpty()

private fun JsonObject.int(name: String): Int? = field(name)?.asInt

private fun JsonObject.long(name: String): Long? = field(name)?.asLong

private fun JsonObject.bool(name: String): Boolean = field(name)?.asBoolean ?: false

private fun JsonObject.obj(name: String): JsonObject? = field(name)?.takeIf { it.isJsonObject }?.asJsonObject

private fun JsonObject.array(name: String): List<JsonElement> = field(name)?.takeIf { it.isJsonArray }?.asJsonArray?.toList().orEmpty()
