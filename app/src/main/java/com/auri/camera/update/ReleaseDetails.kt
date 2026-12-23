package com.auri.camera.update

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The file of a release that fits this phone. */
data class ReleaseApk(val url: String, val size: Long, val sha256: String?)

/** [apk] is null where the release has no file for this kind of phone. */
data class ReleaseDetails(val notes: String, val apk: ReleaseApk?) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        @Serializable
        private data class Page(val body: String? = null, val assets: List<Asset> = emptyList())

        @Serializable
        private data class Asset(val name: String, val size: Long, val digest: String? = null, @SerialName("browser_download_url") val url: String)

        /** [text]: GitHub's description of a release. [snapdragon]: the app was built with Qualcomm's library. */
        fun parse(text: String, snapdragon: Boolean): ReleaseDetails? {
            val page = try {
                json.decodeFromString<Page>(text)
            } catch (_: IllegalArgumentException) {
                return null
            }
            val asset = page.assets.firstOrNull {
                it.name.endsWith(".apk") && it.name.endsWith("-snapdragon.apk") == snapdragon && it.size > 0 && it.url.startsWith(Updates.PAGES + "download/")
            }
            return ReleaseDetails(page.body.orEmpty().trim(), asset?.let { ReleaseApk(it.url, it.size, it.digest?.removePrefix("sha256:")?.takeIf { d -> d.length == 64 }) })
        }
    }
}

/** One line of release notes. [parts]: text, and whether it is bold. */
data class NoteLine(val kind: Kind, val parts: List<Pair<String, Boolean>>) {
    enum class Kind { HEADING, BULLET, TEXT }

    companion object {
        private val link = Regex("""\[([^\]]*)]\([^)]*\)""")

        /** The little Markdown that release notes use. */
        fun parse(notes: String): List<NoteLine> = notes.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
            val kind = when {
                line.startsWith("#") -> Kind.HEADING
                line.startsWith("- ") || line.startsWith("* ") -> Kind.BULLET
                else -> Kind.TEXT
            }
            val text = when (kind) {
                Kind.HEADING -> line.trimStart('#').trim()
                Kind.BULLET -> line.drop(2).trim()
                Kind.TEXT -> line
            }.replace(link, "$1").replace("`", "")
            NoteLine(kind, text.split("**").mapIndexed { i, s -> s to (i % 2 == 1) }.filter { it.first.isNotEmpty() })
        }
    }
}
