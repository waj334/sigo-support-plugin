package dev.sigo.plugin.toolchain

import com.intellij.openapi.util.SystemInfo
import com.intellij.util.system.CpuArch

/**
 * SemVer 2.0.0 version (e.g. `v0.1.0`, `0.2.0-rc.1`). Returns null from [parse]
 * for non-semver tags such as `nightly` or `dev`.
 */
data class SigoVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val prerelease: List<String> = emptyList(),
) : Comparable<SigoVersion> {
    val isPrerelease: Boolean get() = prerelease.isNotEmpty()

    override fun compareTo(other: SigoVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        if (prerelease.isEmpty() && other.prerelease.isEmpty()) return 0
        if (prerelease.isEmpty()) return 1
        if (other.prerelease.isEmpty()) return -1
        val count = minOf(prerelease.size, other.prerelease.size)
        for (i in 0 until count) {
            val a = prerelease[i]
            val b = other.prerelease[i]
            if (a == b) continue
            val ai = a.toLongOrNull()
            val bi = b.toLongOrNull()
            return when {
                ai != null && bi != null -> ai.compareTo(bi)
                ai != null -> -1
                bi != null -> 1
                else -> a.compareTo(b)
            }
        }
        return prerelease.size.compareTo(other.prerelease.size)
    }

    override fun toString(): String = buildString {
        append("v").append(major).append('.').append(minor).append('.').append(patch)
        if (prerelease.isNotEmpty()) append('-').append(prerelease.joinToString("."))
    }

    companion object {
        private val REGEX = Regex("""^v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$""")

        fun parse(raw: String?): SigoVersion? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            val match = REGEX.matchEntire(trimmed) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].toIntOrNull() ?: return null
            val pre = match.groupValues[4]
                .takeIf { it.isNotEmpty() }
                ?.split('.')
                ?.filter { it.isNotEmpty() }
                .orEmpty()
            return SigoVersion(major, minor, patch, pre)
        }
    }
}

/**
 * Host OS and CPU architecture mapped to SiGo release archive suffixes
 * (e.g. `linux-amd64`, `darwin-arm64`, `windows-amd64`).
 */
data class HostPlatform(
    val os: String,
    val arch: String,
) {
    val archiveExtension: String get() = if (os == "windows") "zip" else "tar.gz"
    val executableName: String get() = if (os == "windows") "sigoc.exe" else "sigoc"
    val suffix: String get() = "-$os-$arch.$archiveExtension"

    /** Finds this platform's release archive asset in [release], or null if unsupported. */
    fun findArchiveAsset(release: GitHubRelease): GitHubAsset? =
        release.assets.firstOrNull { asset ->
            asset.name.startsWith("sigo-") &&
                asset.name.endsWith(suffix) &&
                !asset.name.endsWith(".sha256")
        }

    /** Finds the matching `.sha256` checksum asset for [archive], or null if absent. */
    fun findChecksumAsset(release: GitHubRelease, archive: GitHubAsset): GitHubAsset? =
        release.assets.firstOrNull { it.name == "${archive.name}.sha256" }

    companion object {
        fun current(): HostPlatform? {
            val os = when {
                SystemInfo.isWindows -> "windows"
                SystemInfo.isMac -> "darwin"
                SystemInfo.isLinux -> "linux"
                else -> return null
            }
            val arch = when (CpuArch.CURRENT) {
                CpuArch.X86_64 -> "amd64"
                CpuArch.ARM64 -> "arm64"
                else -> {
                    val raw = System.getProperty("os.arch").orEmpty().lowercase()
                    when (raw) {
                        "amd64", "x86_64" -> "amd64"
                        "aarch64", "arm64" -> "arm64"
                        else -> return null
                    }
                }
            }
            return HostPlatform(os, arch)
        }
    }
}
