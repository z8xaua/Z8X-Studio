package dev.z8x.animator

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.Socket

class QuickTunnelTest {
    @get:Rule val temp = TemporaryFolder()
    private val tunnel = QuickTunnel()
    private val host = "a-quick-test.trycloudflare.com"

    @Test fun acceptsOnlyTheFirstCloudflareHttpsHostname() {
        for (bad in listOf("http://$host", "https://$host.example.org", "https://$host@evil.test",
            "https://sub.$host", "https://$host/path", "https://trycloudflare.com")) {
            assertFalse(tunnel.readAddress(bad))
        }
        assertNull(tunnel.endpoint)
        assertTrue(tunnel.readAddress("2026-12-31T00:00:00Z INF |  https://$host   |"))
        assertFalse(tunnel.readAddress("https://different.trycloudflare.com"))
        assertEquals("https://$host/mcp", tunnel.endpoint)
    }

    @Test fun publicModeAuthenticatesEveryRouteEvenBeforeUrlAndRevokesImmediately() {
        McpServer(temp.root, { _, _ -> error("unexpected preset") }, 0, tunnel = tunnel).use { server ->
            server.start()
            fun request(auth: String = "", authority: String = host, path: String = "/health", extra: String = ""): String {
                val body = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""
                val method = if (path == "/mcp") "POST" else "GET"
                return Socket("127.0.0.1", server.port).use { socket ->
                    socket.soTimeout = 3000
                    val data = buildString {
                        append("$method $path HTTP/1.1\r\nHost: $authority\r\n")
                        if (auth.isNotEmpty()) append("Authorization: $auth\r\n")
                        append(extra)
                        if (method == "POST") append("Content-Type: application/json\r\nContent-Length: "+body.length+"\r\n")
                        append("\r\n")
                        if (method == "POST") append(body)
                    }
                    socket.getOutputStream().write(data.toByteArray())
                    socket.getInputStream().bufferedReader().readText()
                }
            }
            val local = "127.0.0.1:" + server.port
            assertTrue(request(authority = local).contains("WWW-Authenticate: Bearer"))
            tunnel.readAddress("INF | https://$host |")
            val auth = "Bearer " + tunnel.token
            assertTrue(request(path = "/mcp").contains("401 Unauthorized"))
            assertTrue(request("Bearer wrong", local).contains("401 Unauthorized"))
            assertTrue(request(auth, "evil.test").contains("403 Forbidden"))
            assertTrue(request(auth, extra = "Origin: https://evil.test\r\n").contains("403 Forbidden"))
            assertTrue(request(auth, extra = "Authorization: $auth\r\n").contains("400 Bad Request"))
            assertTrue(request(auth, path = "/mcp", extra = "Cf-Ray: test\r\n").contains("200 OK"))
            tunnel.regenerate()
            assertTrue(request(auth).contains("401 Unauthorized"))
            assertTrue(request("Bearer " + tunnel.token).contains("200 OK"))
        }
    }
}
