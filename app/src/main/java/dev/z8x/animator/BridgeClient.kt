package dev.z8x.animator

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URL

data class RemoteClip(val name: String, val rig: String, val duration: Double, val keyframeCount: Int)

private val endpoint = URL("http://127.0.0.1:8765/mcp")
private val protocols = listOf("2025-11-25", "2025-06-18", "2025-03-26")
private val requiredTools = setOf("list_sequences", "get_sequence", "import_json")
private val sequenceFields = arrayOf("name", "rig", "loop", "priority", "fps", "prop", "frames")

/** Synchronous client for the local MCP server. Run all methods on a worker thread. */
class BridgeClient internal constructor(private val open: (URL) -> HttpURLConnection) {
    constructor() : this({ it.openConnection(Proxy.NO_PROXY) as HttpURLConnection })

    private var nextId = 1
    private var protocol: String? = null

    @Synchronized
    fun connect(): String {
        protocol = null
        val init = request("initialize", JSONObject()
            .put("protocolVersion", protocols.first())
            .put("capabilities", JSONObject())
            .put("clientInfo", JSONObject().put("name", "z8x-animator").put("version", BuildConfig.VERSION_NAME)))
        val version = init.getJSONObject("serverInfo").getString("version")
        val negotiated = init.getString("protocolVersion")
        if (negotiated !in protocols) throw IOException("Unsupported MCP version $negotiated.")
        request("notifications/initialized", version = negotiated)
        val tools = request("tools/list", version = negotiated).getJSONArray("tools")
        val missing = requiredTools - List(tools.length()) { tools.getJSONObject(it).getString("name") }
        if (missing.isNotEmpty()) throw IOException("Missing MCP tools include ${missing.joinToString()}.")
        protocol = negotiated
        return version
    }

    fun list(): List<RemoteClip> {
        val clips = call("list_sequences", JSONObject()).getJSONArray("sequences")
        return List(clips.length()) { i ->
            val item = clips.getJSONObject(i)
            RemoteClip(item.getString("name"), item.getString("rig"),
                item.getDouble("duration"), item.getInt("keyframe_count"))
        }
    }

    fun load(name: String): Clip {
        val data = call("get_sequence", JSONObject().put("name", name))
        // get_sequence adds summary fields that import_json rejects.
        if (data.getString("name") != name) throw IOException("The server returned a different sequence.")
        val sequence = JSONObject()
        for (key in sequenceFields) if (data.has(key)) sequence.put(key, data.get(key))
        return Clip.parse(sequence)
    }

    fun save(clip: Clip, replace: Boolean) {
        call("import_json", JSONObject().put("name", clip.name)
            .put("sequence", clip.toJson()).put("replace", replace))
    }

    @Synchronized
    private fun call(name: String, args: JSONObject): JSONObject {
        if (protocol == null) connect()
        val result = request("tools/call", JSONObject().put("name", name).put("arguments", args), protocol)
        val text = result.optJSONArray("content")?.optJSONObject(0)?.optString("text")
        if (result.optBoolean("isError")) throw IOException(text.orEmpty().ifBlank { "Server tool $name failed." })
        return result.optJSONObject("structuredContent") ?: text?.let { JSONObject(it) }
            ?: throw IOException("Server tool $name returned no data.")
    }

    private fun request(method: String, params: JSONObject = JSONObject(), version: String? = null): JSONObject {
        val notification = method == "notifications/initialized"
        val id = if (notification) null else nextId++
        val message = JSONObject().put("jsonrpc", "2.0").put("method", method).put("params", params)
        if (id != null) message.put("id", id)
        val bytes = message.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > 1024 * 1024) throw IOException("This request exceeds the 1 MiB limit.")

        val http = open(endpoint)
        try {
            http.instanceFollowRedirects = false
            http.connectTimeout = 3_000
            http.readTimeout = 15_000
            http.requestMethod = "POST"
            http.doOutput = true
            http.setRequestProperty("Content-Type", "application/json")
            http.setRequestProperty("Accept", "application/json, text/event-stream")
            if (version != null) http.setRequestProperty("MCP-Protocol-Version", version)
            // Local servers expect a byte count for each request.
            http.setFixedLengthStreamingMode(bytes.size)
            http.outputStream.use { it.write(bytes) }
            val status = http.responseCode
            if (notification && status == 202) return JSONObject()
            if (status != 200 || notification) {
                http.errorStream?.close()
                throw IOException("Server returned HTTP $status for $method.")
            }
            val result = http.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
            if (result.optString("jsonrpc") != "2.0" || result.opt("id") != id) {
                throw IOException("Unexpected JSON-RPC response for $method.")
            }
            result.optJSONObject("error")?.let { throw IOException(it.getString("message")) }
            return result.getJSONObject("result")
        } catch (e: ConnectException) {
            throw IOException("Enable the Z8X server on this device at 127.0.0.1:8765.", e)
        } catch (e: SocketTimeoutException) {
            throw IOException("Server timed out during $method.", e)
        } catch (e: JSONException) {
            throw IOException("Invalid server response for $method.", e)
        } finally {
            http.disconnect()
        }
    }
}
