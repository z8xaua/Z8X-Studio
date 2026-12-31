package dev.z8x.animator

import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** One credential per public session. Rotation affects the next request on every connection. */
internal class QuickTunnel {
    private val random = SecureRandom()
    private fun generate() = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
    @Volatile var token = generate()
        private set
    @Volatile var host: String? = null
        private set
    val endpoint get() = host?.let { "https://$it/mcp" }

    fun regenerate() { token = generate() }

    fun authorized(header: String?): Boolean = header != null && header.startsWith("Bearer ", ignoreCase = true) &&
        MessageDigest.isEqual(token.toByteArray(), header.substring(7).toByteArray())

    private val address = Regex("""(?:^|[\s|])https://([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.trycloudflare\.com)/?(?=$|[\s|])""")
    fun readAddress(line: String): Boolean {
        if (host != null) return false
        host = address.find(line)?.groupValues?.get(1) ?: return false
        return true
    }

    private var stopped = false
    private var child: Process? = null

    @Synchronized fun start(binary: File, home: File): Process? {
        if (stopped) return null
        return ProcessBuilder(binary.absolutePath, "tunnel", "--url", "http://127.0.0.1:8765")
            .directory(home).redirectErrorStream(true).apply {
                environment()["HOME"] = home.absolutePath
                environment()["TUNNEL_NO_AUTOUPDATE"] = "true"
            }.start().also { child = it }
    }

    @Synchronized fun stop() {
        stopped = true
        child?.destroyForcibly()
    }
}
