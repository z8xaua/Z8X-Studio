package dev.z8x.animator

import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Shared by the editor and service. Drafts live outside this named library. */
class ClipLibrary(private val directory: File) {
    // Multiple library handles (including a restarted service) share one process lock.
    private companion object { val lock = Any() }

    private fun file(name: String): File {
        Clip(name, "R15") // Enforce the model's safe filename rule before any lookup.
        return File(directory, "$name.json")
    }

    fun list(): List<RemoteClip> = synchronized(lock) {
        directory.listFiles().orEmpty().filter { it.extension == "json" }.sortedBy { it.name }.map {
            val clip = load(it.nameWithoutExtension)
            RemoteClip(clip.name, clip.rig, clip.duration, clip.frames.size)
        }
    }

    fun load(name: String): Clip = synchronized(lock) {
        val source = file(name)
        require(source.isFile) { "Unknown sequence: $name." }
        Clip.parse(JSONObject(source.readText())).also { require(it.name == name) { "Mismatched sequence name." } }
    }

    internal fun loadBatch(names: List<String>): List<Clip> = synchronized(lock) {
        require(names.distinctBy { it.lowercase() }.size == names.size) { "Choose distinct sequence names." }
        require(names.sumOf { file(it).length() } <= 2L * 1024 * 1024) { "Batch input exceeds 2 MiB. Split the export." }
        names.map(::load)
    }

    fun save(clip: Clip, replace: Boolean = false) {
        edit(clip.name) { previous ->
            require(previous == null || replace) { "Sequence ${clip.name} already exists. Set replace=true to overwrite it." }
            clip
        }
    }

    /** Keep a complete read-modify-write atomic, including validation and conflict checks. */
    internal fun edit(name: String, saved: (Clip) -> Unit = {}, change: (Clip?) -> Clip): Clip = synchronized(lock) {
        val destination = file(name)
        val clip = change(if (destination.exists()) load(name) else null)
        require(clip.name == name)
        val bytes = clip.toJson().toString().toByteArray()
        require(bytes.size <= 1_048_576) { "Saved sequences must fit in 1 MiB." }
        directory.mkdirs()
        val temporary = File.createTempFile("z8x", ".tmp", directory)
        try {
            temporary.outputStream().use { it.write(bytes); it.fd.sync() }
            Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
        // Enqueue while still serialized so two HTTP workers cannot present edits out of order.
        // An observer failure must never turn a successful atomic write into a failed tool call.
        try { saved(clip) } catch (_: Exception) { }
        clip
    }
}
