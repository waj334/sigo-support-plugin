package dev.sigo.plugin.project

import dev.sigo.plugin.sigoc.BoardSummary
import dev.sigo.plugin.sigoc.TargetSummary
import dev.sigo.plugin.target.SigoTarget

/**
 * Infers a compatible SiGo CPU target from a focused file's Go package path
 * (and filename arch/ISA suffix) when no `target.yaml` governs that file—such
 * as `pkg.si-go.dev/chip/...`, `pkg.si-go.dev/board/...`, `pkg.si-go.dev/drivers/...`,
 * or SiGo's own `src/runtime` / stdlib packages.
 */
internal object SigoTargetInference {
    private const val CHIP_MODULE = "pkg.si-go.dev/chip"
    private val NON_PLATFORM_CHIP_ROOTS = setOf(
        CHIP_MODULE,
        "$CHIP_MODULE/core",
        "$CHIP_MODULE/platform",
    )

    /**
     * Returns a [SigoTarget] to switch to, or `null` when [currentCpu] is
     * already compatible with the file (or [targets] is empty).
     */
    fun inferTarget(
        packagePath: String?,
        fileName: String?,
        currentCpu: String?,
        targets: List<TargetSummary>,
        boards: List<BoardSummary>,
    ): SigoTarget? {
        if (targets.isEmpty()) return null
        val byCpu = targets.associateBy { it.cpu }
        val fileHint = fileHintFor(fileName)

        // 1. Board package: pkg.si-go.dev/board/<vendor>/<board>[/...]
        if (!packagePath.isNullOrBlank() && boards.isNotEmpty()) {
            val board = boards
                .filter { b -> b.boardPackage.isNotEmpty() && matchesPackagePrefix(packagePath, b.boardPackage) }
                .maxByOrNull { it.boardPackage.length }
            if (board != null) {
                val boardTargets = board.cpus.mapNotNull { byCpu[it] }
                if (boardTargets.isNotEmpty()) {
                    return selectOrKeep(applyHint(boardTargets, fileHint), currentCpu, preserveOrder = true)
                }
            }
        }

        // 2. Exact platform package or subpackage: pkg.si-go.dev/chip/.../platform/...
        if (!packagePath.isNullOrBlank()) {
            val longestPlatform = targets
                .asSequence()
                .map { it.platformPackage }
                .filter { it.isNotEmpty() && matchesPackagePrefix(packagePath, it) }
                .maxByOrNull { it.length }
            if (longestPlatform != null) {
                val platformTargets = targets.filter { it.platformPackage == longestPlatform }
                return selectOrKeep(applyHint(platformTargets, fileHint), currentCpu)
            }

            // 3. Shared family or architecture runtime package under pkg.si-go.dev/chip/...
            //    e.g. pkg.si-go.dev/chip/arm/cortexm, .../arm/cortexm/reg/nvic,
            //         .../platform/st/stm32h7, .../riscv/rv32, .../xtensa/lx
            val ancestorTargets = matchChipAncestor(packagePath, targets)
            if (ancestorTargets.isNotEmpty()) {
                return selectOrKeep(applyHint(ancestorTargets, fileHint), currentCpu)
            }
        }

        // 4. File-level arch/ISA hint in arch-neutral packages (e.g. runtime/extern_riscv.go)
        if (fileHint != null) {
            val hinted = applyHint(targets, fileHint, fallbackToAll = false)
            if (hinted.isNotEmpty()) {
                return selectOrKeep(hinted, currentCpu)
            }
        }

        // 5. Arch-neutral package (runtime, stdlib, chip/core, drivers):
        //    keep any already-active CPU, or pick a default target when none is set.
        if (!currentCpu.isNullOrBlank() && currentCpu in byCpu) {
            return null
        }
        return pickDefaultTarget(targets)
    }

    /** Picks a representative default SiGo target when a project has no `target.yaml`. */
    fun pickDefaultTarget(targets: List<TargetSummary>): SigoTarget? =
        pickRepresentative(targets)?.let(::toSigoTarget)

    /** True if [fileName] carries a recognized arch/ISA suffix (e.g. `_riscv.go`, `_arm_fpu.go`). */
    fun hasFileHint(fileName: String?): Boolean = fileHintFor(fileName) != null

    fun toSigoTarget(target: TargetSummary): SigoTarget {
        val floatMode = if (hasFpu(target)) "hardfp" else "softfp"
        return SigoTarget(cpu = target.cpu, float = floatMode)
    }

    private fun selectOrKeep(
        candidates: List<TargetSummary>,
        currentCpu: String?,
        preserveOrder: Boolean = false,
    ): SigoTarget? {
        if (candidates.isEmpty()) return null
        if (!currentCpu.isNullOrBlank() && candidates.any { it.cpu == currentCpu }) {
            return null
        }
        val chosen = if (preserveOrder) candidates.first() else pickRepresentative(candidates) ?: return null
        return toSigoTarget(chosen)
    }

    private fun matchChipAncestor(packagePath: String, targets: List<TargetSummary>): List<TargetSummary> {
        if (!packagePath.startsWith("$CHIP_MODULE/")) return emptyList()
        var prefix = packagePath
        while (prefix.startsWith("$CHIP_MODULE/") && prefix !in NON_PLATFORM_CHIP_ROOTS) {
            // Direct ancestor of platformPackage (e.g. pkg.si-go.dev/chip/arm/cortexm -> .../arm/cortexm/platform/...)
            val direct = targets.filter { t ->
                t.platformPackage == prefix || t.platformPackage.startsWith("$prefix/")
            }
            if (direct.isNotEmpty()) return direct

            // Shared vendor family package (e.g. .../platform/st/stm32h7 -> .../platform/st/stm32h7x3 & stm32h7x7/*)
            if ("/platform/" in prefix) {
                val parentSlash = prefix.lastIndexOf('/')
                val parentPrefix = prefix.substring(0, parentSlash + 1)
                val familyPrefix = prefix.substring(parentSlash + 1)
                if (familyPrefix.length >= 3) {
                    val familyMatches = targets.filter { t ->
                        if (!t.platformPackage.startsWith(parentPrefix)) return@filter false
                        val nextSeg = t.platformPackage.substring(parentPrefix.length).substringBefore('/')
                        nextSeg.startsWith(familyPrefix)
                    }
                    if (familyMatches.isNotEmpty()) return familyMatches
                }
            }

            val slash = prefix.lastIndexOf('/')
            if (slash < 0) break
            prefix = prefix.substring(0, slash)
        }
        return emptyList()
    }

    private data class FileHint(
        val archPredicate: (TargetSummary) -> Boolean,
        val preferFpu: Boolean = false,
    )

    private fun applyHint(
        candidates: List<TargetSummary>,
        hint: FileHint?,
        fallbackToAll: Boolean = true,
    ): List<TargetSummary> {
        if (hint == null) return candidates
        val archMatched = candidates.filter(hint.archPredicate)
        if (archMatched.isEmpty()) return if (fallbackToAll) candidates else emptyList()
        if (!hint.preferFpu) return archMatched
        val fpuMatched = archMatched.filter(::hasFpu)
        return fpuMatched.ifEmpty { archMatched }
    }

    private fun fileHintFor(fileName: String?): FileHint? {
        if (fileName.isNullOrBlank()) return null
        val dot = fileName.lastIndexOf('.')
        val stem = (if (dot > 0) fileName.substring(0, dot) else fileName)
            .removeSuffix("_test")
            .lowercase()
        val parts = stem.split('_').drop(1) // Drop base name so e.g. `arm.go` isn't misread unless suffixed
        if (parts.isEmpty()) return null

        val wantFpu = "fpu" in parts
        return when {
            "armv6m" in parts || "cm0" in parts || "cortexm0" in parts -> FileHint(
                archPredicate = { t ->
                    isArm(t) && (t.core.equals("cortex-m0", true) || t.core.equals("cortex-m0plus", true) || t.arch == "thumb")
                },
            )
            "armv7m" in parts || "armv7em" in parts -> FileHint(
                archPredicate = { t -> isArm(t) && t.arch == "thumb2" },
                preferFpu = wantFpu,
            )
            "cm4" in parts || "cortexm4" in parts -> FileHint(
                archPredicate = { t -> isArm(t) && t.core.equals("cortex-m4", true) },
                preferFpu = wantFpu,
            )
            "cm7" in parts || "cortexm7" in parts -> FileHint(
                archPredicate = { t -> isArm(t) && t.core.equals("cortex-m7", true) },
                preferFpu = wantFpu,
            )
            "riscv" in parts || "riscv32" in parts || "rv32" in parts -> FileHint(
                archPredicate = ::isRiscv,
                preferFpu = wantFpu,
            )
            "xtensa" in parts -> FileHint(
                archPredicate = ::isXtensa,
                preferFpu = wantFpu,
            )
            "arm" in parts || "thumb" in parts || "thumb2" in parts -> FileHint(
                archPredicate = ::isArm,
                preferFpu = wantFpu,
            )
            else -> null
        }
    }

    private fun pickRepresentative(candidates: List<TargetSummary>): TargetSummary? =
        candidates.minWithOrNull(
            compareBy<TargetSummary>(
                { it.cpu.contains('-') },                 // Prefer base/non-AMP variant first
                { !isArm(it) },                           // Prefer ARM Cortex-M when arch-neutral
                { !hasFpu(it) },                          // Prefer FPU-capable target so FPU code is active
                { it.arch != "thumb2" },                  // Prefer Thumb-2 over Thumb-1 for generic Cortex-M
                { -it.flashBytes },                       // Prefer larger device as representative
                { it.cpu },                               // Deterministic tie-breaker
            )
        )

    private fun matchesPackagePrefix(packagePath: String, prefix: String): Boolean =
        packagePath == prefix || packagePath.startsWith("$prefix/")

    private fun isArm(t: TargetSummary): Boolean =
        t.arch == "thumb" || t.arch == "thumb2" || t.arch == "arm"

    private fun isRiscv(t: TargetSummary): Boolean =
        t.arch.startsWith("riscv")

    private fun isXtensa(t: TargetSummary): Boolean =
        t.arch == "xtensa"

    private fun hasFpu(t: TargetSummary): Boolean =
        t.fpu.isNotEmpty() && !t.fpu.equals("none", ignoreCase = true)
}
