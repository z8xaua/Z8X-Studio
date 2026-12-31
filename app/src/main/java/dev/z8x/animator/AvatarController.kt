package dev.z8x.animator

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal data class AvatarSkin(val colors: Map<String, Int>, val shirt: Bitmap?, val pants: Bitmap?)

private fun isTemplate(bytes: ByteArray): Boolean {
    val options = BitmapFactory.Options().also { it.inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    return options.outWidth == 585 && options.outHeight == 559 && options.outMimeType == "image/png"
}

private fun AvatarData.skin(): AvatarSkin {
    fun decode(bytes: ByteArray): Bitmap {
        require(isTemplate(bytes))
        val options = BitmapFactory.Options().also { it.inPreferredConfig = Bitmap.Config.ARGB_8888 }
        return requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
    }
    return AvatarSkin(previewColors(), shirt?.let(::decode), pants?.let(::decode))
}

/** The appearance is a preview preference and never changes the animation or its rig. */
internal class AvatarController(
    private val activity: Activity,
    private val apply: (AvatarSkin?) -> Unit,
    private val message: (String) -> Unit,
) {
    private companion object { const val PICK_TEMPLATE = 216 }
    private val cache = AvatarCache(activity.filesDir.resolve("avatars"))
    private val prefs = activity.getSharedPreferences("appearance", Context.MODE_PRIVATE)
    private val api = AvatarApi()
    private val worker = Executors.newSingleThreadExecutor()
    // Thumbnails are optional. A slow thumbnail host must not block a local
    // template, a colors-only selection or the next authorized load.
    private val thumbnails = Executors.newSingleThreadExecutor()
    private var pending: Future<*>? = null
    private var generation = 0
    private var dialog: AlertDialog? = null
    private var picker: Bundle? = null

    fun saveState(target: Bundle) = target.putBundle("avatarPicker", picker)
    fun restoreState(saved: Bundle?) { picker = saved?.getBundle("avatarPicker") }

    private fun templates(name: String, colors: Map<String, Int>? = null) {
        dialog?.dismiss()
        val title = if (name == LOCAL_DUMMY) "Grey dummy" else "@$name"
        dialog = AlertDialog.Builder(activity).setTitle("$title • 585 × 559 PNG")
            .setItems(arrayOf("Choose shirt template", "Choose pants template")) { _, part ->
                picker = Bundle().apply {
                    putString("name", name)
                    putBoolean("shirt", part == 0)
                    if (colors != null) putIntArray("colors", joints("R15").map { colors.getValue(it) }.toIntArray())
                }
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("image/png")
                try {
                    activity.startActivityForResult(intent, PICK_TEMPLATE)
                } catch (_: android.content.ActivityNotFoundException) {
                    picker = null
                    message("No document picker available.")
                }
            }.setNegativeButton("Cancel", null).show()
    }

    fun result(requestCode: Int, uri: Uri?): Boolean {
        if (requestCode != PICK_TEMPLATE) return false
        val state = picker
        picker = null
        val name = state?.getString("name") ?: return true
        if (uri == null) return true
        background({
            runCatching {
                val image = requireNotNull(activity.contentResolver.openInputStream(uri)).use(::readTemplate)
                require(isTemplate(image))
                val current = cache.read(name)
                val palette = state.getIntArray("colors")
                val colors = if (palette != null) joints("R15").zip(palette.toList()).toMap()
                    else current?.colors ?: joints("R15").associateWith { 0xA9ADB2 }
                val avatar = AvatarData(colors, current?.shirt, current?.pants)
                save(name, if (state.getBoolean("shirt")) avatar.copy(shirt = image) else avatar.copy(pants = image))
            }.getOrNull()
        }) { result ->
            if (result == null) message("Choose a 585 × 559 classic clothing PNG up to 2 MiB.")
            else {
                install(name, result.skin)
                message(result.status)
            }
        }
        return true
    }

    private fun cancel() {
        generation++
        pending?.cancel(true)
    }

    fun destroy() {
        cancel()
        dialog?.dismiss()
        worker.shutdownNow()
        thumbnails.shutdownNow()
    }

    private fun install(name: String?, skin: AvatarSkin?) {
        prefs.edit().putString("active", name).apply()
        apply(skin)
    }

    private fun cached(name: String) = runCatching { cache.read(name)?.skin() }.getOrNull()

    fun restore() {
        val name = prefs.getString("active", null) ?: return
        background({ cached(name) }) { skin -> install(name.takeIf { skin != null }, skin) }
    }

    private fun <T> background(work: () -> T, done: (T) -> Unit) {
        cancel()
        val ticket = generation
        pending = worker.submit {
            val result = runCatching(work)
            activity.runOnUiThread {
                if (ticket != generation || activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                result.fold(done) { error ->
                    install(null, null)
                    message(if (error is UnknownAvatar) "Username not found. Showing the grey dummy."
                        else "Avatar unavailable. Showing the grey dummy.")
                }
            }
        }
    }

    private fun panel() = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val pad = (24 * resources.displayMetrics.density).toInt()
        setPadding(pad, pad / 2, pad, pad / 2)
    }

    // Activity lifetime only. Never persist the override or include it in saved state.
    private var assetKey: String? = null

    fun settings() {
        dialog?.dismiss()
        val password = EditText(activity).apply {
            hint = "Optional Open Cloud API key"
            contentDescription = hint
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        val form = panel().apply {
            addView(TextView(activity).apply {
                text = (if (assetKey == null) "Using the Cloudflare Worker." else "Personal key active.") +
                    " A personal key overrides clothing delivery for this editor session. " +
                    "It goes only to Roblox and is never saved. Refresh a saved avatar to apply changes."
            })
            addView(password)
        }
        val prompt = AlertDialog.Builder(activity).setTitle("Avatar settings")
            .setView(ScrollView(activity).apply { addView(form) })
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Use proxy") { _, _ -> assetKey = null }
            .setPositiveButton("Use key", null).create()
        prompt.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        prompt.setOnDismissListener { password.text.clear() }
        prompt.show()
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = password.text.toString().trim()
            if (value.isEmpty() || value.any { it.code !in 33..126 }) {
                password.error = "Enter a valid key or choose Use proxy."
            } else {
                assetKey = value
                prompt.dismiss()
            }
        }
        dialog = prompt
    }

    fun show() {
        dialog?.dismiss()
        cancel()
        val active = prefs.getString("active", null)
        val field = EditText(activity).apply {
            hint = "Roblox username"
            contentDescription = hint
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(active?.takeUnless { it == LOCAL_DUMMY })
            setSelectAllOnFocus(true)
        }
        val refresh = CheckBox(activity).apply { text = "Refresh saved appearance online" }
        val form = panel().apply {
            addView(TextView(activity).apply { text = "Enter a username. Online lookups use a Cloudflare Worker. Saved avatars work offline on R6 and R15." })
            addView(field)
            addView(refresh)
            addView(Button(activity).apply {
                text = "Use a local clothing PNG…"
                isAllCaps = false
                setOnClickListener { templates(active ?: LOCAL_DUMMY) }
            })
        }
        val prompt = AlertDialog.Builder(activity).setTitle("Load Roblox Avatar")
            .setView(ScrollView(activity).apply { addView(form) })
            .setNeutralButton("Grey dummy") { _, _ -> cancel(); install(null, null) }
            .setNegativeButton("Cancel", null).setPositiveButton("Load", null).show()
        dialog = prompt
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = field.text.toString().trim().removePrefix("@")
            if (!usernamePattern.matches(name)) {
                field.error = "Use up to 20 letters, numbers or underscores."
            } else {
                prompt.dismiss()
                load(name, refresh.isChecked)
            }
        }
    }

    private data class Appearance(
        val skin: AvatarSkin?, val status: String, val missing: AvatarProfile? = null,
    )

    private fun save(name: String, data: AvatarData): Appearance {
        val skin = data.skin()
        val saved = runCatching { cache.write(name, data) }.isSuccess
        val label = if (name == LOCAL_DUMMY) "local clothing" else "@$name"
        return Appearance(skin, if (saved) "Loaded $label" else "Loaded $label. Offline storage unavailable.")
    }

    private fun load(name: String, refresh: Boolean) {
        val key = assetKey
        message("Loading @$name…")
        background({
            val previous = cached(name)
            if (previous != null && !refresh) return@background Appearance(previous, "Loaded @$name offline")
            val model = try {
                api.lookup(name)
            } catch (error: Exception) {
                if (previous != null) return@background Appearance(previous, "Using saved appearance for @$name")
                throw error
            }
            if (model.shirt == null && model.pants == null) {
                return@background save(name, AvatarData(model.colors, null, null))
            }
            try {
                save(name, api.clothes(model, key, ::isTemplate))
            } catch (_: Exception) {
                // Keep any saved outfit intact until the user chooses a replacement.
                val colors = AvatarData(model.colors, null, null)
                if (previous == null) return@background save(name, colors).copy(
                    status = "Showing body colors.", missing = model)
                Appearance(previous, "Using the saved appearance.", model)
            }
        }) { result ->
            install(name.takeIf { result.skin != null }, result.skin)
            if (result.missing != null) options(name, result.missing, result.status)
            else message(result.status)
        }
    }

    private fun options(name: String, profile: AvatarProfile, status: String) {
        val previews = LinearLayout(activity).apply {
            gravity = android.view.Gravity.CENTER
        }
        val form = panel().apply {
            addView(TextView(activity).apply {
                text = "Classic clothing unavailable. $status You can use a local template or save body colors only."
            })
            addView(previews)
            addView(Button(activity).apply {
                text = "Use a local clothing PNG…"
                isAllCaps = false
                setOnClickListener { templates(name, profile.colors) }
            })
        }
        val prompt = AlertDialog.Builder(activity).setTitle("@$name • Classic clothing")
            .setView(ScrollView(activity).apply { addView(form) })
            .setNegativeButton("Close", null)
            .setNeutralButton("Colors only") { _, _ ->
                background({ save(name, AvatarData(profile.colors, null, null)) }) {
                    install(name, it.skin)
                    message(it.status)
                }
            }.show()
        dialog = prompt
        val task = thumbnails.submit {
            val images = runCatching {
                api.previews(profile).mapNotNull { (id, data) ->
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
                    if (bounds.outHeight == 150 && bounds.outWidth == 150) {
                        BitmapFactory.decodeByteArray(data, 0, data.size)?.let { id to it }
                    } else null
                }
            }.getOrNull().orEmpty()
            activity.runOnUiThread {
                if (!prompt.isShowing || activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                for ((id, image) in images) {
                    val size = (84 * activity.resources.displayMetrics.density).toInt()
                    previews.addView(ImageView(activity).apply {
                        contentDescription = if (profile.shirt == id) "Shirt preview" else "Pants preview"
                        setImageBitmap(image)
                    }, size, size)
                }
            }
        }
        prompt.setOnDismissListener {
            task.cancel(true)
        }
    }
}
