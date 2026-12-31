package dev.z8x.animator

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private val versions = listOf("2025-11-25", "2025-06-18", "2025-03-26")
private const val MAX_BODY = 1_048_576
private const val MAX_HEADER = 16_384

/** Stateless MCP over HTTP. One bounded JSON request per connection, no SSE channel. */
internal class McpServer(
    directory: File,
    preset: (String, String) -> Clip,
    port: Int = 8765,
    version: String = BuildConfig.VERSION_NAME,
    private val tunnel: QuickTunnel? = null,
) : Closeable {
    private val tools = McpTools(ClipLibrary(directory), preset)
    internal var onSaved: ((McpChange) -> Unit)?
        get() = tools.onSaved
        set(value) { tools.onSaved = value }
    private val info = rpcObject("name" to "Z8X", "version" to version)
    private val listener = ServerSocket()
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val pool = ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(4)) { work ->
        Thread(work, "Z8X request").apply { isDaemon = true }
    }
    var port = port
        private set

    @Synchronized fun start() {
        check(!listener.isBound && !listener.isClosed) { "Create a new server to restart." }
        try {
            listener.reuseAddress = true
            listener.bind(InetSocketAddress("127.0.0.1", port), 8)
            port = listener.localPort
        } catch (e: Exception) {
            close()
            throw e
        }
        thread(name = "Z8X MCP", isDaemon = true) {
            while (!listener.isClosed) {
                val socket = try { listener.accept() } catch (_: IOException) { break }
                clients.add(socket)
                try {
                    pool.execute {
                        try {
                            socket.use { serve(it) }
                        } catch (_: IOException) {
                            // Client disconnected, timed out or the foreground service was stopped.
                        } finally {
                            clients.remove(socket)
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    clients.remove(socket)
                    runCatching { socket.close() }
                }
            }
        }
    }

    @Synchronized override fun close() {
        runCatching { listener.close() }
        pool.shutdownNow()
        for (client in clients) runCatching { client.close() }
        clients.clear()
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 8_000
        val input = DataInputStream(socket.getInputStream().buffered())
        fun reply(status: String, json: JSONObject? = null) {
            val bytes = json?.toString()?.toByteArray() ?: ByteArray(0)
            val headers = buildString {
                append("HTTP/1.1 $status\r\nConnection: close\r\nCache-Control: no-store\r\n")
                if (status.startsWith("401")) append("WWW-Authenticate: Bearer\r\n")
                if (status.startsWith("405")) append("Allow: POST\r\n")
                if (json != null) append("Content-Type: application/json; charset=utf-8\r\n")
                append("Content-Length: ${bytes.size}\r\n\r\n")
            }
            socket.getOutputStream().run { write(headers.toByteArray()); write(bytes); flush() }
        }
        val raw = StringBuilder()
        while (!raw.endsWith("\r\n\r\n")) {
            if (raw.length >= MAX_HEADER) return reply("431 Request Header Fields Too Large")
            raw.append(input.readUnsignedByte().toChar())
        }
        val lines = raw.dropLast(4).toString().split("\r\n")
        val request = lines.first().split(' ')
        if (request.size != 3 || request.last() !in listOf("HTTP/1.1", "HTTP/1.0")) return reply("400 Bad Request")
        val headers = mutableMapOf<String, String>()
        for (line in lines.drop(1)) {
            val field = line.substringBefore(':').lowercase()
            if (':' !in line || field.isBlank() || field.trim() != field || headers.containsKey(field)) {
                return reply("400 Bad Request")
            }
            headers[field] = line.substringAfter(':').trim()
        }
        // The proxy connects from loopback too. Never infer authentication from Host or client IP.
        if (tunnel != null && !tunnel.authorized(headers["authorization"])) return reply("401 Unauthorized")
        if (tunnel == null && headers.keys.any { it.startsWith("cf-") || it.startsWith("x-forwarded-") || it == "forwarded" }) {
            return reply("403 Forbidden")
        }
        val host = headers["host"] ?: return reply("403 Forbidden")
        val origin = when (host) {
            "127.0.0.1:$port", "localhost:$port" -> "http://$host"
            tunnel?.host -> "https://$host"
            else -> return reply("403 Forbidden")
        }
        if ("origin" in headers && headers["origin"] != origin) return reply("403 Forbidden")
        if (request[0] == "GET" && request[1] == "/health") {
            return reply("200 OK", rpcObject("ok" to true, "name" to "Z8X", "version" to info.getString("version")))
        }
        if (request[1] != "/mcp") return reply("404 Not Found")
        if (request[0] != "POST") return reply("405 Method Not Allowed")
        if (!headers["content-type"]?.substringBefore(';')?.trim().equals("application/json", true)) {
            return reply("415 Unsupported Media Type")
        }
        if ("mcp-protocol-version" in headers && headers["mcp-protocol-version"] !in versions) return reply("400 Bad Request")
        if ("transfer-encoding" in headers || "content-length" !in headers) return reply("411 Length Required")
        val length = headers.getValue("content-length").toIntOrNull() ?: return reply("400 Bad Request")
        if (length !in 0..MAX_BODY) return reply("413 Payload Too Large")
        val body = ByteArray(length)
        input.readFully(body)
        val message = try {
            val reader = JSONTokener(body.toString(Charsets.UTF_8))
            val value = reader.nextValue()
            if (reader.nextClean() != '\u0000') throw JSONException("Trailing data")
            value as? JSONObject ?: return reply("200 OK", errorResponse(-32600, "Expected a JSON-RPC object."))
        } catch (_: JSONException) {
            return reply("400 Bad Request", errorResponse(-32700, "Invalid JSON."))
        } catch (_: StackOverflowError) {
            return reply("400 Bad Request", errorResponse(-32700, "JSON is too deeply nested."))
        }
        val result = dispatch(message)
        if (result == null) reply("202 Accepted") else reply("200 OK", result)
    }

    private fun errorResponse(code: Int, message: String, id: Any = JSONObject.NULL) =
        rpcObject("jsonrpc" to "2.0", "id" to id, "error" to rpcObject("code" to code, "message" to message))

    private fun dispatch(message: JSONObject): JSONObject? {
        val method = message.opt("method")
        val id = message.opt("id")
        if (message.opt("jsonrpc") != "2.0" || method !is String ||
            (id != null && id !is String && id !is Int && id !is Long)) {
            return errorResponse(-32600, "Invalid JSON-RPC request.")
        }
        // Notifications cannot invoke a tool or mutate the library.
        if (id == null) return null
        val params = message.opt("params") ?: JSONObject()
        if (params !is JSONObject) return errorResponse(-32602, "Expected a params object.", id)
        val result = when (method) {
            "initialize" -> {
                val protocol = params.optString("protocolVersion").takeIf { it in versions } ?: versions.first()
                rpcObject("protocolVersion" to protocol, "serverInfo" to info,
                    "capabilities" to rpcObject("tools" to rpcObject("listChanged" to false)))
            }
            "ping" -> JSONObject()
            "tools/list" -> rpcObject("tools" to McpSchema.list())
            "tools/call" -> {
                val name = params.opt("name")
                val args = params.opt("arguments") ?: JSONObject()
                if (name !is String || args !is JSONObject) return errorResponse(-32602, "Invalid tool call.", id)
                try {
                    val data = tools.call(name, args)
                    toolResult(data.toString(), false).put("structuredContent", data)
                } catch (e: Exception) {
                    val reason = when (e) {
                        is IOException -> "Could not read or write the Z8X library."
                        is IllegalArgumentException, is JSONException -> e.message ?: "Invalid tool arguments."
                        else -> "Unable to complete this tool call."
                    }
                    toolResult(reason, true)
                }
            }
            else -> return errorResponse(-32601, "Method not found.", id)
        }
        return rpcObject("jsonrpc" to "2.0", "id" to id, "result" to result)
    }

    private fun toolResult(text: String, error: Boolean) = rpcObject("isError" to error,
        "content" to JSONArray().put(rpcObject("type" to "text", "text" to text)))
}
