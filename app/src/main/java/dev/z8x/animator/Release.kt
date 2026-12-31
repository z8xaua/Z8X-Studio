package dev.z8x.animator

import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

internal const val MAX_APK_BYTES = 256L * 1024 * 1024
private const val MAX_RESPONSE_BYTES = 1024 * 1024

internal data class Release(
    val version: String,
    val notes: String,
    val url: String,
    val bytes: Long,
    val sha256: String?,
)

private fun versionParts(version: String): List<Int> {
    require(version.matches(Regex("[0-9]{1,9}([.][0-9]{1,9}){2}"))) { "Expected a version like 1.2.3." }
    return version.split('.').map(String::toInt)
}

private fun newer(version: String, installed: String): Boolean {
    val release = versionParts(version)
    val current = versionParts(installed)
    val index = release.indices.firstOrNull { release[it] != current[it] } ?: return false
    return release[index] > current[index]
}

internal fun parseRelease(json: JSONObject, repo: String, installed: String, debug: Boolean = false): Release? {
    if (json.optBoolean("draft") || json.optBoolean("prerelease")) return null
    val tag = json.getString("tag_name")
    val version = tag.removePrefix("v")
    if (!newer(version, installed)) return null
    val assets = json.getJSONArray("assets")
    // Debug and production builds have different application IDs and signing keys.
    val filename = if (debug) "Z8X-debug.apk" else "Z8X.apk"
    val apk = (0 until assets.length()).map(assets::getJSONObject).singleOrNull {
        it.getString("name").equals(filename, ignoreCase = true) && it.optString("state") == "uploaded"
    } ?: error("The release must include one $filename file.")
    val url = apk.getString("browser_download_url")
    val uri = URI(url)
    val path = "/$repo/releases/download/$tag/" + apk.getString("name")
    require(uri.scheme == "https" && uri.rawAuthority.equals("github.com", ignoreCase = true) &&
        uri.path.equals(path, ignoreCase = true) && !apk.getString("name").contains('/') &&
        uri.query == null && uri.fragment == null) { "Unexpected release download URL." }
    val bytes = apk.getLong("size")
    require(bytes in 1..MAX_APK_BYTES) { "Invalid APK size." }
    val digest = if (apk.isNull("digest")) null else apk.getString("digest").let {
        require(it.matches(Regex("sha256:[a-fA-F0-9]{64}"))) { "Invalid APK checksum." }
        it.substringAfter(':')
    }
    val notes = if (json.isNull("body")) "" else json.getString("body").trim().take(6000)
    return Release(version, notes, url, bytes, digest)
}

internal fun latestRelease(repo: String, installed: String, debug: Boolean): Release? {
    val connection = URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpsURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 10_000
        connection.readTimeout = 15_000
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("User-Agent", "Z8X/$installed")
        val code = connection.responseCode
        check(code == 200) { "Release information unavailable (HTTP $code)." }
        val response = connection.inputStream.use { input ->
            val data = ByteArray(MAX_RESPONSE_BYTES + 1)
            var count = 0
            while (count < data.size) {
                val read = input.read(data, count, data.size - count)
                if (read < 0) break
                count += read
            }
            require(count <= MAX_RESPONSE_BYTES) { "Release information is too large." }
            String(data, 0, count, Charsets.UTF_8)
        }
        return parseRelease(JSONObject(response), repo, installed, debug)
    } finally {
        connection.disconnect()
    }
}

/** Copy to private storage before allowing the installer to read the package. */
internal fun copyApk(input: InputStream, output: OutputStream, expectedSize: Long, sha256: String?) {
    require(expectedSize in 1..MAX_APK_BYTES) { "Invalid APK size." }
    val md = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var count = 0L
    while (true) {
        val read = input.read(buffer)
        if (read == -1) break
        count += read
        require(count <= expectedSize) { "The download exceeded the published size." }
        md.update(buffer, 0, read)
        output.write(buffer, 0, read)
    }
    check(count == expectedSize) { "The download was incomplete." }
    if (sha256 != null) {
        val actual = md.digest().joinToString("") { "%02x".format(it) }
        check(actual.equals(sha256, ignoreCase = true)) { "The APK checksum did not match the release." }
    }
}
