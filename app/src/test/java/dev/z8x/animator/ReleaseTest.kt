package dev.z8x.animator

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream

class ReleaseTest {
    private val repo = "z8x/android"
    private fun release(tag: String = "v1.10.0", file: String = "Z8X.apk") = JSONObject()
        .put("tag_name", tag).put("body", "New animations")
        .put("assets", JSONArray().put(JSONObject()
            .put("name", file).put("state", "uploaded").put("size", 3)
            .put("browser_download_url", "https://github.com/$repo/releases/download/$tag/$file")))

    @Test fun detectsNewStableVersionsNumerically() {
        val newest = parseRelease(release(), repo, "1.9.12")!!
        assertEquals("1.10.0", newest.version)
        assertEquals("New animations", newest.notes)
        assertNull(newest.sha256)
        assertNull(parseRelease(release(), repo, "1.10.0"))
        assertNull(parseRelease(release(), repo, "1.10.1"))
        assertNull(parseRelease(release(), repo, "2.0.0"))
        assertNull(parseRelease(release().put("prerelease", true), repo, "1.2.0"))
        assertNull(parseRelease(release().put("draft", true), repo, "1.2.0"))
        assertThrows(IllegalArgumentException::class.java) { parseRelease(release("latest"), repo, "1.0.0") }
    }

    @Test fun prefersNamedAssetAndKeepsPublishedChecksum() {
        val json = release()
        val assets = json.getJSONArray("assets")
        val digest = "a0".repeat(32)
        assets.getJSONObject(0).put("digest", "sha256:$digest")
        assets.put(release(file = "other.apk").getJSONArray("assets").getJSONObject(0))
        val result = parseRelease(json, repo, "1.9.12")!!
        assertEquals("https://github.com/$repo/releases/download/v1.10.0/Z8X.apk", result.url)
        assertEquals(digest, result.sha256)
        assertEquals(3, result.bytes)
    }

    @Test fun selectsOnlyTheInstalledBuildType() {
        val debug = release(file = "Z8X-debug.apk")
        val production = release()
        assertThrows(IllegalStateException::class.java) { parseRelease(debug, repo, "1.0.0") }
        assertThrows(IllegalStateException::class.java) { parseRelease(production, repo, "1.0.0", debug = true) }
        production.getJSONArray("assets").put(debug.getJSONArray("assets").getJSONObject(0))
        val base = "https://github.com/$repo/releases/download/v1.10.0/"
        assertEquals(base + "Z8X-debug.apk", parseRelease(production, repo, "1.0.0", debug = true)!!.url)
        assertEquals(base + "Z8X.apk", parseRelease(production, repo, "1.0.0")!!.url)
    }

    @Test fun rejectsUnexpectedOrAmbiguousPackages() {
        val json = release(file = "other.apk")
        json.getJSONArray("assets").put(release(file = "other2.apk").getJSONArray("assets").getJSONObject(0))
        assertThrows(IllegalStateException::class.java) { parseRelease(json, repo, "1.0.0") }
        assertThrows(IllegalStateException::class.java) { parseRelease(release(file = "notes.txt"), repo, "1.0.0") }
        for ((field, value) in listOf(
            "size" to 0, "size" to MAX_APK_BYTES + 1, "state" to "new", "digest" to "sha256:abc",
            "browser_download_url" to "https://github.com.evil.invalid/$repo/releases/download/v1.10.0/Z8X.apk",
            "browser_download_url" to "https://github.com/not/the-repo/releases/download/v1.10.0/Z8X.apk",
            "browser_download_url" to "http://github.com/$repo/releases/download/v1.10.0/Z8X.apk",
        )) {
            val invalid = release()
            invalid.getJSONArray("assets").getJSONObject(0).put(field, value)
            assertThrows(RuntimeException::class.java) { parseRelease(invalid, repo, "1.0.0") }
        }
    }

    @Test fun requiresMatchingLengthAndChecksumWhenPresent() {
        val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val output = ByteArrayOutputStream()
        copyApk("abc".byteInputStream(), output, 3, digest)
        assertEquals("abc", output.toString("UTF-8"))
        assertThrows(IllegalStateException::class.java) { copyApk("abc".byteInputStream(), output, 4, null) }
        assertThrows(IllegalArgumentException::class.java) { copyApk("abcd".byteInputStream(), output, 3, null) }
        assertThrows(IllegalStateException::class.java) { copyApk("abd".byteInputStream(), output, 3, digest) }
    }
}
