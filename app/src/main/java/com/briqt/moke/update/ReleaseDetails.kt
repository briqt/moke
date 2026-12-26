package com.briqt.moke.update

import org.json.JSONObject

/** What the update panel shows about one release. */
data class ReleaseDetails(val highlights: List<String>, val packageBytes: Long?) {
    /** Whether the release carries the file that can be installed from the app. */
    val hasPackage: Boolean get() = packageBytes != null
}

/** The one file of a release that is installed from within the app. */
internal fun releasePackageName(tag: String): String = "moke-terminal-$tag.apk"

internal fun releasePackageUrl(tag: String): String =
    "${UpdateChecker.REPO_URL}/releases/download/$tag/${releasePackageName(tag)}"

internal fun parseReleaseDetails(json: String, tag: String): ReleaseDetails {
    val release = JSONObject(json)
    val assets = release.optJSONArray("assets")
    val wanted = releasePackageName(tag)
    return ReleaseDetails(
        highlights = releaseHighlights(if (release.isNull("body")) "" else release.optString("body")),
        packageBytes = (0 until (assets?.length() ?: 0)).mapNotNull { assets?.optJSONObject(it) }
            .firstOrNull { it.optString("name") == wanted }?.optLong("size"),
    )
}

private val BULLET = Regex("""^[-*+]\s+(.+)$""")
private val MARKDOWN_LINK = Regex("""\[([^\]]*)]\([^)]*\)""")
private const val MAX_HIGHLIGHTS = 3

/** The list items a release's notes start with: those before the first heading, table or folded part. */
internal fun releaseHighlights(body: String): List<String> = body.lineSequence()
    .takeWhile { line -> line.trimStart().let { !it.startsWith('#') && !it.startsWith('|') && !it.startsWith("<details") } }
    .mapNotNull { BULLET.matchEntire(it.trimEnd())?.groupValues?.get(1) }
    .map { it.replace(MARKDOWN_LINK, "$1").replace("**", "").replace("`", "").trim() }
    .filter { it.isNotEmpty() }
    .take(MAX_HIGHLIGHTS)
    .toList()
