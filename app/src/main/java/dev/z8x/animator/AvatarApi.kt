package dev.z8x.animator

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URL
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection

internal const val MAX_TEMPLATE_BYTES = 2 * 1024 * 1024
internal val usernamePattern = Regex("[A-Za-z0-9_]{1,20}")
internal data class AvatarProfile(val colors: Map<String, Int>, val shirt: Long?, val pants: Long?)
internal data class AvatarData(val colors: Map<String, Int>, val shirt: ByteArray?, val pants: ByteArray?) {
    // Keep saved palettes in the original R15 order. One uploaded skin can then
    // follow a switch of rigs without another decode, download or cache rewrite.
    fun previewColors(): Map<String, Int> = colors + mapOf(
        "Torso" to colors.getValue("UpperTorso"),
        "Left Arm" to colors.getValue("LeftUpperArm"),
        "Right Arm" to colors.getValue("RightUpperArm"),
        "Left Leg" to colors.getValue("LeftUpperLeg"),
        "Right Leg" to colors.getValue("RightUpperLeg"),
    )
}

internal class AvatarApi(
    private val fetch: (String, JSONObject?, String?) -> ByteArray = ::requestAvatarData,
) {
    private fun json(url: String, body: JSONObject? = null) =
        JSONObject(String(fetch(url, body, null), Charsets.UTF_8))

    fun lookup(name: String): AvatarProfile {
        require(usernamePattern.matches(name))
        val users = json("https://users.roblox.com/v1/usernames/users", JSONObject()
            .put("usernames", JSONArray().put(name)).put("excludeBannedUsers", true)).getJSONArray("data")
        val userId = users.optJSONObject(0)?.optLong("id") ?: 0L
        if (userId <= 0) throw UnknownAvatar()
        val model = json("https://avatar.roblox.com/v4/avatar/users/$userId?selectionTypes=AvatarModel")
            .getJSONObject("avatarModel")
        val body = model.getJSONObject("bodyColors")
        val colors = joints("R15").associateWith { part ->
            val group = when {
                part == "Head" -> "head"
                part.endsWith("Torso") -> "torso"
                else -> (if (part.startsWith("Right")) "right" else "left") +
                    (if (part.endsWith("Arm") || part.endsWith("Hand")) "Arm" else "Leg")
            }
            val rgb = body.getString(group + "Color").removePrefix("#")
            require(rgb.length == 6 && rgb.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' })
            rgb.toInt(16)
        }
        val items = model.optJSONArray("assets") ?: JSONArray()
        var shirt: Long? = null
        var pants: Long? = null
        for (i in 0 until items.length()) {
            val asset = items.getJSONObject(i)
            val type = asset.optJSONObject("assetType")?.optInt("id") ?: asset.optInt("assetTypeId")
            when (type) {
                11 -> shirt = asset.getLong("id").also { require(it > 0) }
                12 -> pants = asset.getLong("id").also { require(it > 0) }
            }
        }
        return AvatarProfile(colors, shirt, pants)
    }

    // Marketplace thumbnails depict a posed mannequin, never UV-map them onto a rig.
    fun previews(profile: AvatarProfile): Map<Long, ByteArray> {
        val ids = listOfNotNull(profile.shirt, profile.pants)
        if (ids.isEmpty()) return emptyMap()
        val items = json("https://thumbnails.roblox.com/v1/assets?assetIds=" + ids.joinToString(",") +
            "&returnPolicy=PlaceHolder&size=150x150&format=Png&isCircular=false").getJSONArray("data")
        val previews = mutableMapOf<Long, ByteArray>()
        for (index in 0 until minOf(items.length(), ids.size)) {
            val item = items.getJSONObject(index)
            val id = item.optLong("targetId")
            if (id !in ids || item.optString("state") != "Completed") continue
            // An unavailable shirt thumbnail should not suppress the pants preview.
            if (Thread.currentThread().isInterrupted) break
            runCatching { fetch(cdn(item.getString("imageUrl")), null, null) }
                .onSuccess { previews[id] = it }
        }
        return previews
    }

    fun clothes(profile: AvatarProfile, key: String, isTemplate: (ByteArray) -> Boolean): AvatarData {
        fun load(id: Long, property: String): ByteArray {
            fun asset(assetId: Long): ByteArray {
                val url = "https://apis.roblox.com/asset-delivery-api/v1/assetId/$assetId"
                val response = fetch(url, null, key)
                // Open Cloud returns a signed CDN location. Accept a direct stream
                // too, but still validate it as a PNG or clothing XML below.
                if (response.firstOrNull { it.toInt() !in 0..32 }?.toInt() != '{'.code) return response
                val location = JSONObject(String(response, Charsets.UTF_8)).getString("location")
                return fetch(cdn(location), null, null)
            }
            val source = asset(id)
            if (isTemplate(source)) return source
            // Classic clothing XML points to the image by ID. Never follow arbitrary
            // links in an asset or forward the API key to a CDN host.
            require(source.size < 128 * 1024)
            val reference = Regex("""<Content\s+name=["']$property["']\s*>\s*<(?:url|uri)>\s*(?:rbxassetid://|https?://(?:www\.)?roblox\.com/asset/?\?id=)([0-9]+)\s*</(?:url|uri)>""", RegexOption.IGNORE_CASE)
            val textureId = requireNotNull(reference.find(String(source, Charsets.UTF_8))).groupValues[1].toLong()
            require(textureId > 0 && textureId != id)
            return asset(textureId).also { require(isTemplate(it)) }
        }
        return AvatarData(profile.colors, profile.shirt?.let { load(it, "ShirtTemplate") },
            profile.pants?.let { load(it, "PantsTemplate") })
    }

    private fun cdn(value: String): String {
        val uri = URI(value)
        require(uri.scheme == "https" && uri.host?.endsWith(".rbxcdn.com") == true &&
            uri.rawUserInfo == null && uri.port in listOf(-1, 443))
        return value
    }
}

internal class UnknownAvatar : Exception()

private fun requestAvatarData(url: String, body: JSONObject?, key: String?): ByteArray {
    check(!Thread.currentThread().isInterrupted)
    val connection = URL(url).openConnection() as HttpsURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 5_000
        connection.readTimeout = 8_000
        if (key != null) {
            require(connection.url.host == "apis.roblox.com" && key.all { it.code in 33..126 })
            connection.setRequestProperty("x-api-key", key)
        }
        if (body != null) {
            val payload = body.toString().toByteArray()
            connection.requestMethod = "POST"
            connection.setRequestProperty("Content-Type", "application/json")
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }
        }
        check(connection.responseCode == 200)
        val max = if (key != null || connection.url.host.endsWith(".rbxcdn.com")) MAX_TEMPLATE_BYTES else 512 * 1024
        connection.inputStream.buffered().use { stream ->
            stream.mark(2)
            val compressed = stream.read() == 31 && stream.read() == 139
            stream.reset()
            val input = if (compressed) GZIPInputStream(stream) else stream
            input.use {
                val data = ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (true) {
                    check(!Thread.currentThread().isInterrupted)
                    val count = input.read(chunk)
                    if (count < 0) break
                    require(data.size() + count <= max)
                    data.write(chunk, 0, count)
                }
                return data.toByteArray()
            }
        }
    } finally {
        connection.disconnect()
    }
}
