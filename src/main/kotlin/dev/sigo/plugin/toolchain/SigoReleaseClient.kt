package dev.sigo.plugin.toolchain

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.intellij.openapi.diagnostic.logger
import com.intellij.util.io.HttpRequests
import java.io.IOException
import java.net.HttpURLConnection

/** One release returned by the GitHub Releases API. */
data class GitHubRelease(
    @SerializedName("tag_name") val tagName: String = "",
    val name: String = "",
    val prerelease: Boolean = false,
    val draft: Boolean = false,
    @SerializedName("published_at") val publishedAt: String = "",
    @SerializedName("html_url") val htmlUrl: String = "",
    val body: String = "",
    val assets: List<GitHubAsset> = emptyList(),
) {
    val isNightly: Boolean get() = tagName.equals(NIGHTLY_TAG, ignoreCase = true)

    /** Human-friendly label for dropdowns and notifications. */
    val displayName: String
        get() = when {
            isNightly -> name.ifBlank { "Nightly" }
            prerelease -> "$tagName (pre-release)"
            else -> tagName
        }

    companion object {
        const val NIGHTLY_TAG = "nightly"
    }
}

/** One downloadable file attached to a [GitHubRelease]. */
data class GitHubAsset(
    val name: String = "",
    val size: Long = 0L,
    @SerializedName("browser_download_url") val browserDownloadUrl: String = "",
    @SerializedName("updated_at") val updatedAt: String = "",
)

/** Metadata saved in `.sigo-managed.json` inside each managed toolchain root. */
data class InstalledToolchain(
    val tag: String = "",
    val name: String = "",
    val prerelease: Boolean = false,
    val nightly: Boolean = false,
    val assetName: String = "",
    val assetUpdatedAt: String = "",
    val publishedAt: String = "",
    val htmlUrl: String = "",
    val sha256: String = "",
    val installedAt: String = "",
    /** Transient: root directory on disk (not persisted in JSON). */
    @Transient val installDir: String = "",
) {
    val isNightly: Boolean get() = nightly || tag.equals(GitHubRelease.NIGHTLY_TAG, ignoreCase = true)

    val displayName: String
        get() = when {
            isNightly -> name.ifBlank { "Nightly" }
            prerelease -> "$tag (pre-release)"
            else -> tag
        }
}

/**
 * Fetches SiGo releases from GitHub with ETag (`If-None-Match` / HTTP 304) and
 * short-lived in-memory caching to stay well within GitHub's unauthenticated
 * rate limit.
 */
class SigoReleaseClient(
    private val releasesUrl: String = DEFAULT_RELEASES_URL,
    private val cacheTtlMillis: Long = 5 * 60_000L,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val gson = Gson()
    private val lock = Any()

    private var cachedReleases: List<GitHubRelease>? = null
    private var cachedEtag: String? = null
    private var cachedAtMillis: Long = 0L

    /** Returns published (non-draft) SiGo releases from GitHub. */
    @Throws(IOException::class)
    fun fetchReleases(forceRefresh: Boolean = false): List<GitHubRelease> {
        val now = clock()
        var etag: String?
        synchronized(lock) {
            val cached = cachedReleases
            if (!forceRefresh && cached != null && now - cachedAtMillis < cacheTtlMillis) {
                return cached
            }
            etag = cachedEtag
        }

        val result = HttpRequests.request(releasesUrl)
            .accept("application/vnd.github+json")
            .userAgent(USER_AGENT)
            .connectTimeout(15_000)
            .readTimeout(20_000)
            .tuner { conn ->
                if (!etag.isNullOrBlank()) {
                    conn.setRequestProperty("If-None-Match", etag)
                }
            }
            .connect { req ->
                val http = req.connection as? HttpURLConnection
                val code = http?.responseCode ?: HttpURLConnection.HTTP_OK
                if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                    synchronized(lock) {
                        cachedAtMillis = clock()
                        return@connect cachedReleases.orEmpty()
                    }
                }
                if (code == HttpURLConnection.HTTP_FORBIDDEN) {
                    val remaining = http?.getHeaderField("X-RateLimit-Remaining")
                    if (remaining == "0") {
                        throw IOException("GitHub API rate limit exceeded; try again later")
                    }
                }
                val newEtag = http?.getHeaderField("ETag")
                val body = req.readString()
                val parsed = gson.fromJson(body, Array<GitHubRelease>::class.java)
                    ?.toList()
                    ?.filter { !it.draft && it.tagName.isNotBlank() }
                    .orEmpty()
                synchronized(lock) {
                    cachedReleases = parsed
                    if (!newEtag.isNullOrBlank()) cachedEtag = newEtag
                    cachedAtMillis = clock()
                }
                parsed
            }
        return result
    }

    /** Returns the most recently cached release list without performing network I/O. */
    fun cached(): List<GitHubRelease>? = synchronized(lock) { cachedReleases }

    companion object {
        private val LOG = logger<SigoReleaseClient>()
        const val DEFAULT_RELEASES_URL = "https://api.github.com/repos/waj334/sigo/releases?per_page=50"
        const val USER_AGENT = "sigo-support-plugin"
    }
}
