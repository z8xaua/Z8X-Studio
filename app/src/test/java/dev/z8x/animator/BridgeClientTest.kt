package dev.z8x.animator

import java.io.ByteArrayOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Script exceptional responses here. McpServerTest exercises the real HTTP transport. */
class BridgeClientTest {
    private data class Reply(val code: Int, val body: (JSONObject) -> String)
    private val replies = java.util.ArrayDeque<Reply>()
    private val messages = mutableListOf<JSONObject>()
    private val client = BridgeClient { url ->
        assertEquals("http://127.0.0.1:8765/mcp", url.toString())
        Connection(url)
    }

    private inner class Connection(url: URL) : HttpURLConnection(url) {
        private val output = ByteArrayOutputStream()
        private lateinit var response: ByteArray
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun disconnect() = Unit
        override fun getOutputStream() = output
        override fun getInputStream() = response.inputStream()
        override fun getResponseCode(): Int {
            assertFalse(instanceFollowRedirects)
            assertEquals("POST", requestMethod)
            assertEquals("application/json", getRequestProperty("Content-Type"))
            assertEquals(output.size(), fixedContentLength)
            val request = JSONObject(output.toString("UTF-8"))
            assertEquals("2.0", request.getString("jsonrpc"))
            if (request.getString("method") != "initialize") {
                assertEquals("2025-06-18", getRequestProperty("MCP-Protocol-Version"))
            }
            messages.add(request)
            val reply = replies.removeFirst()
            response = reply.body(request).toByteArray()
            return reply.code
        }
    }

    private fun result(json: String) {
        replies.add(Reply(200) { """{"jsonrpc":"2.0","id":${it.getInt("id")},"result":$json}""" })
    }

    private fun discovery(complete: Boolean = true) {
        result("""{"protocolVersion":"2025-06-18","serverInfo":{"name":"eclipse-mcp-bridge","version":"3.1.0"}}""")
        replies.add(Reply(202) { "" })
        val tools = if (complete) """,{"name":"import_json"}""" else ""
        result("""{"tools":[{"name":"list_sequences"},{"name":"get_sequence"}$tools]}""")
    }

    @Test fun reconnectsAndNegotiatesProtocolBeforeCallingTools() {
        repeat(2) {
            discovery()
            assertEquals("3.1.0", client.connect())
        }
        result("""{"structuredContent":{"sequences":[{"name":"Wave","rig":"R6","duration":0.8,"keyframe_count":2}]}}""")
        assertEquals(listOf(RemoteClip("Wave", "R6", 0.8, 2)), client.list())
        val handshake = listOf("initialize", "notifications/initialized", "tools/list")
        assertEquals(handshake + handshake + "tools/call", messages.map { it.getString("method") })
        assertEquals("2025-11-25", messages.first().getJSONObject("params").getString("protocolVersion"))
        assertFalse(messages[1].has("id"))
        assertEquals("list_sequences", messages.last().getJSONObject("params").getString("name"))
    }

    @Test fun loadAndSavePreserveMetadataAndRespectReplace() {
        discovery()
        result("""{"structuredContent":{"name":"Wave","rig":"R6","priority":"Action2","fps":30,"loop":true,
            "keyframe_count":1,"duration":0.8,"prop":{"prop_name":"Flag"},
            "frames":[{"time":0.8,"poses":{"Right Arm":{"rotation":[7,0,65]}},
            "markers":[{"name":"Wave","value":"مرحبا"}]}]}}""")
        val loaded = client.load("Wave")
        assertEquals("get_sequence", messages.last().getJSONObject("params").getString("name"))
        assertEquals(30, loaded.fps)
        assertEquals("Flag", loaded.prop?.name)
        assertEquals("مرحبا", loaded.frames.single().markers.single().value)
        for (replace in listOf(false, true)) {
            result("""{"structuredContent":{"name":"Wave"}}""")
            client.save(loaded, replace)
            val params = messages.last().getJSONObject("params")
            assertEquals("import_json", params.getString("name"))
            val args = params.getJSONObject("arguments")
            assertEquals("Wave", args.getString("name"))
            assertEquals(replace, args.getBoolean("replace"))
            val clip = args.getJSONObject("sequence")
            assertFalse(clip.has("duration") || clip.has("keyframe_count"))
            assertEquals(loaded, Clip.parse(clip))
        }
    }

    @Test fun missingToolsPreventWritesUntilSuccessfulDiscovery() {
        discovery(complete = false)
        val error = assertThrows(IOException::class.java) { client.save(Clip("New", "R15"), false) }
        assertTrue(error.message.orEmpty().contains("import_json"))
        assertEquals(3, messages.size)
        discovery()
        result("""{"isError":true,"content":[{"type":"text","text":"Already exists."}]}""")
        val conflict = assertThrows(IOException::class.java) { client.save(Clip("New", "R15"), false) }
        assertEquals("Already exists.", conflict.message)
        assertEquals(7, messages.size)
    }

    @Test fun oversizedUtf8PayloadIsRejectedBeforeUpload() {
        discovery()
        val marker = Marker("Note", "س".repeat(1024))
        val key = Key(0.0, mapOf("Head" to Pose()), markers = List(550) { marker })
        val clip = Clip("Large", "R15", frames = listOf(key))
        val error = assertThrows(IOException::class.java) { client.save(clip, true) }
        assertTrue(error.message.orEmpty().contains("1 MiB"))
        assertEquals(3, messages.size)
    }

    @Test fun rejectsRedirectsAndMismatchedResponses() {
        discovery()
        replies.add(Reply(307) { "" })
        val redirect = assertThrows(IOException::class.java) { client.list() }
        assertTrue(redirect.message.orEmpty().contains("307"))
        assertEquals(4, messages.size)
        replies.add(Reply(200) { """{"jsonrpc":"2.0","id":-1,"result":{"structuredContent":{"sequences":[]}}}""" })
        assertThrows(IOException::class.java) { client.list() }
    }
}
