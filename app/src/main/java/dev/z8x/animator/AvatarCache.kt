package dev.z8x.animator

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal const val LOCAL_DUMMY = "grey.dummy"

internal fun readTemplate(input: InputStream): ByteArray {
    val output = ByteArrayOutputStream()
    val chunk = ByteArray(8192)
    while (true) {
        check(!Thread.currentThread().isInterrupted)
        val n = input.read(chunk)
        if (n < 0) break
        require(output.size() + n <= MAX_TEMPLATE_BYTES)
        output.write(chunk, 0, n)
    }
    return output.toByteArray()
}

/** Private, atomic appearance snapshots. Never persist keys, network URLs, or request bodies. */
internal class AvatarCache(private val directory: File) {
    private fun file(name: String): File {
        require(name == LOCAL_DUMMY || usernamePattern.matches(name))
        return directory.resolve(name.lowercase() + ".skin")
    }

    fun read(name: String): AvatarData? {
        val input = file(name)
        if (!input.isFile) return null
        return runCatching {
            DataInputStream(input.inputStream().buffered()).use { source ->
                require(source.readInt() == VERSION)
                val colors = joints("R15").associateWith { source.readInt().also { require(it in 0..0xffffff) } }
                fun template(): ByteArray? {
                    val size = source.readInt()
                    if (size == 0) return null
                    require(size in 1..MAX_TEMPLATE_BYTES)
                    return ByteArray(size).also { source.readFully(it) }
                }
                AvatarData(colors, template(), template()).also { require(source.read() == -1) }
            }
        }.getOrNull()
    }

    fun write(name: String, data: AvatarData) {
        val destination = file(name)
        directory.mkdirs()
        val temp = File.createTempFile("avatar", ".tmp", directory)
        try {
            DataOutputStream(temp.outputStream().buffered()).use { out ->
                out.writeInt(VERSION)
                for (part in joints("R15")) {
                    val color = data.colors.getValue(part)
                    require(color in 0..0xffffff)
                    out.writeInt(color)
                }
                for (texture in listOf(data.shirt, data.pants)) {
                    if (texture != null) require(texture.size in 1..MAX_TEMPLATE_BYTES)
                    out.writeInt(texture?.size ?: 0)
                    if (texture != null) out.write(texture)
                }
            }
            check(!Thread.currentThread().isInterrupted)
            Files.move(temp.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
            directory.listFiles().orEmpty().filter { it.extension == "skin" && it != destination }
                .sortedByDescending { it.lastModified() }.drop(3).forEach { it.delete() }
        } finally {
            temp.delete()
        }
    }

    private companion object { const val VERSION = 1 }
}
