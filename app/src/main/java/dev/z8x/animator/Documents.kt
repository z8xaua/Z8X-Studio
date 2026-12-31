package dev.z8x.animator

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.AtomicFile
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.Executors

internal val presets = linkedMapOf(
    "walk" to "Walk", "run" to "Run", "idle" to "Idle", "aim_idle" to "Aim idle",
    "fire_shot" to "Fire shot", "reload_mag" to "Reload magazine", "equip_weapon" to "Equip weapon",
)

internal fun Context.preset(rig: String, slug: String): Clip {
    require(rig in listOf("R6", "R15") && slug in presets) { "Unknown preset." }
    return assets.open("presets/${rig}_$slug.json").use { readClip(it) }
}

private fun readClip(input: InputStream): Clip {
    val data = ByteArrayOutputStream()
    val block = ByteArray(8192)
    while (true) {
        val size = input.read(block)
        if (size == -1) break
        require(data.size() + size <= 4 * 1024 * 1024) { "Choose a JSON file under 4 MiB." }
        data.write(block, 0, size)
    }
    return try {
        Clip.parse(JSONObject(data.toString("UTF-8")))
    } catch (_: StackOverflowError) {
        error("The file contains too many nested objects.")
    }
}

internal enum class Format(val extension: String, val mime: String) {
    JSON("json", "application/json"), LUAU("luau", "application/octet-stream"), ZIP("zip", "application/zip");

    fun encode(clip: Clip) = when (this) {
        JSON -> clip.toJson().toString().toByteArray()
        LUAU -> luau(clip).toByteArray()
        ZIP -> zipClips(listOf(clip))
    }
}

/** Serialize disk operations across activity recreation, including a pending draft write. */
internal class Documents(private val activity: Activity, saved: Bundle?,
                         private val notify: (String) -> Unit) {
    private companion object {
        val disk = Executors.newSingleThreadExecutor()
        const val OPEN = 21
        const val SAVE = 22
    }
    private val app = activity.applicationContext
    private val draft = AtomicFile(app.filesDir.resolve("draft.json"))
    private var active: Clip? = null
    private fun rigDraft(rig: String) = AtomicFile(app.filesDir.resolve("draft-$rig.json"))
    private val checkpoint = AtomicFile(app.filesDir.resolve("before-mcp.json"))
    private var pending = saved?.getString("pendingExport")
    val library = ClipLibrary(app.filesDir.resolve("library"))

    fun saveState(state: Bundle) = state.putString("pendingExport", pending)

    fun <T> background(action: () -> T, success: (T) -> Unit) {
        disk.execute {
            val result = runCatching(action)
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    result.fold(success) { notify(it.message ?: "Could not complete the operation.") }
                }
            }
        }
    }

    fun restore(success: (Clip) -> Unit) {
        background({
            val result = runCatching {
                val bytes = try { draft.readFully() } catch (_: java.io.FileNotFoundException) { null }
                bytes?.let { Clip.parse(JSONObject(String(it, Charsets.UTF_8))) }
            }
            Pair(result.getOrNull() ?: app.preset("R15", "walk"), result.isFailure)
        }) { (clip, failed) ->
            if (failed) notify("The draft could not be opened. Editing will replace it.")
            active = clip
            success(clip)
        }
    }

    // Keep draft.json as the launch document for existing installations. Only write
    // the outgoing rig's separate snapshot when switching, including via MCP or undo.
    fun autosave(clip: Clip) {
        active?.takeIf { it.rig != clip.rig }?.let { saveDraft(rigDraft(it.rig), it) }
        active = clip
        saveDraft(draft, clip)
    }

    fun otherRig(current: String, success: (Clip) -> Unit) {
        val next = if (current == "R15") "R6" else "R15"
        background({
            val bytes = try { rigDraft(next).readFully() } catch (_: java.io.FileNotFoundException) { null }
            if (bytes == null) app.preset(next, "walk")
            else Clip.parse(JSONObject(String(bytes, Charsets.UTF_8))).also { require(it.rig == next) }
        }, success)
    }

    fun checkpoint(clip: Clip) = saveDraft(checkpoint, clip)

    fun recover(success: (Clip) -> Unit) {
        background({
            val bytes = try { checkpoint.readFully() } catch (_: java.io.FileNotFoundException) {
                error("No previous MCP session to recover.")
            }
            Clip.parse(JSONObject(String(bytes, Charsets.UTF_8)))
        }, success)
    }

    private fun saveDraft(target: AtomicFile, clip: Clip) {
        disk.execute {
            try {
                val bytes = clip.toJson().toString().toByteArray()
                val out = target.startWrite()
                try {
                    out.write(bytes)
                    target.finishWrite(out)
                } catch (e: Exception) {
                    target.failWrite(out)
                    throw e
                }
            } catch (e: Exception) {
                activity.runOnUiThread { notify("Draft could not be saved. " + e.message.orEmpty()) }
            }
        }
    }

    fun importJson() {
        launch(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*"), OPEN)
    }

    private fun launch(intent: Intent, request: Int) {
        try {
            activity.startActivityForResult(intent, request)
        } catch (_: android.content.ActivityNotFoundException) {
            notify("No document picker available on this device.")
        }
    }

    // Keep the exact export snapshot across the document picker, even after process death.
    fun export(clip: Clip, format: Format) {
        background({
            val bytes = format.encode(clip)
            File.createTempFile("z8x-export-", ".tmp", app.cacheDir).apply { writeBytes(bytes) }
        }) { file ->
            pending = file.name
            launch(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(format.mime).putExtra(Intent.EXTRA_TITLE, "${clip.name}.${format.extension}"), SAVE)
        }
    }

    fun result(request: Int, uri: Uri?, open: (Clip) -> Unit) {
        when (request) {
            OPEN -> if (uri != null) background({
                checkNotNull(app.contentResolver.openInputStream(uri)) { "Could not read this file." }.use(::readClip)
            }, open)
            SAVE -> {
                val file = pending?.let { app.cacheDir.resolve(it) } ?: return
                pending = null
                background({
                    try {
                        if (uri != null) file.inputStream().use { source ->
                            checkNotNull(app.contentResolver.openOutputStream(uri, "wt")) {
                                "Could not write this file."
                            }.use { source.copyTo(it) }
                        }
                    } finally { file.delete() }
                }) { if (uri != null) notify("Export saved") }
            }
        }
    }
}
