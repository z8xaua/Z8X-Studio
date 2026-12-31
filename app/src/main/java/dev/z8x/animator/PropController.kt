package dev.z8x.animator

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import android.text.InputType
import android.text.TextUtils
import android.util.AtomicFile
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** A private, reusable mesh. Animation files contain the hand and grip, never the source URI. */
internal class PropController(
    private val activity: Activity,
    private val preview: (PropAttachment?) -> Unit,
    private val commit: (PropAttachment?) -> Unit,
    private val message: (String) -> Unit,
) {
    private companion object {
        const val PICK = 7301
        val disk = Executors.newSingleThreadExecutor()
    }
    private data class Cached(val source: ByteArray, val attachment: PropAttachment)
    private val cache = AtomicFile(activity.filesDir.resolve("prop-v1.bin"))
    private var cached: Cached? = null
    private var dialog: Dialog? = null
    private var numberDialog: Dialog? = null
    private var generation = 0
    private var loadingMesh = false
    private var destroyed = false

    private fun background(restoring: Boolean, read: () -> Cached?, success: (Cached?) -> Unit) {
        val ticket = if (restoring) generation else ++generation
        disk.execute {
            val result = runCatching(read)
            activity.runOnUiThread {
                if (destroyed || activity.isFinishing || !restoring && generation != ticket) return@runOnUiThread
                if (!restoring) loadingMesh = false
                result.fold(success) {
                    message((it as? IllegalArgumentException)?.message?.take(160)
                        ?: "Could not read the prop. Choose a valid OBJ or uncompressed GLB.")
                }
            }
        }
    }

    fun restore(loaded: (PropAttachment?) -> Unit) {
        // A document result can arrive immediately after recreation. Restore the old
        // mesh first so the user can still cancel the new preview and get it back.
        background(true, {
            val file = try { cache.openRead() } catch (_: java.io.FileNotFoundException) { return@background null }
            DataInputStream(file.buffered()).use { input ->
                fun vector() = Vec(input.readFloat(), input.readFloat(), input.readFloat())
                val grip = Prop(input.readUTF(), input.readUTF(), input.readBoolean(), input.readFloat(), vector(), vector())
                val scale = input.readFloat()
                require(scale in .05f..10f && grip.position.valid() && grip.rotation.valid())
                val bytes = readBytes(input)
                Cached(bytes, PropAttachment(readProp(bytes), grip, scale))
            }
        }) {
            cached = it
            loaded(it?.attachment)
        }
    }

    private fun store(value: Cached) {
        cached = value
        disk.execute {
            runCatching {
                val file = cache.startWrite()
                try {
                    val out = DataOutputStream(file.buffered())
                    val grip = value.attachment.grip
                    out.writeUTF(grip.name)
                    out.writeUTF(grip.primaryHand)
                    out.writeBoolean(grip.twoHanded)
                    out.writeFloat(grip.maxGripDistance)
                    for (v in listOf(grip.position, grip.rotation)) {
                        out.writeFloat(v.x)
                        out.writeFloat(v.y)
                        out.writeFloat(v.z)
                    }
                    out.writeFloat(value.attachment.scale)
                    out.write(value.source)
                    out.flush()
                    cache.finishWrite(file)
                } catch (e: Exception) {
                    cache.failWrite(file)
                    throw e
                }
            }.onFailure {
                activity.runOnUiThread { if (!destroyed) message("Prop attached, but the local copy could not be saved.") }
            }
        }
    }

    fun show(current: Prop?, rig: String) {
        val saved = cached
        if (saved != null) return adjust(saved, current, rig)
        val target = if (rig == "R6") "arm" else "hand"
        val choice = AlertDialog.Builder(activity).setTitle("Attach Prop  ·  $rig")
            .setMessage("Choose a GLB or OBJ up to 8 MiB. You can adjust the $target, offset, rotation and size in the live preview.")
            .setPositiveButton("Choose file") { _, _ -> pick() }
            .setNegativeButton("Cancel", null)
        if (current != null) choice.setNeutralButton("Detach") { _, _ -> commit(null) }
        dialog = choice.show()
    }

    private fun pick() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        try {
            activity.startActivityForResult(intent, PICK)
        } catch (_: android.content.ActivityNotFoundException) {
            message("No document picker available on this device.")
        }
    }

    fun result(requestCode: Int, uri: Uri?, current: Prop?, rig: String): Boolean {
        if (requestCode != PICK) return false
        if (uri == null) return true
        val resolver = activity.contentResolver
        loadingMesh = true
        background(false, {
            val bytes = requireNotNull(resolver.openInputStream(uri)) { "Could not open this prop." }.use(::readBytes)
            val mesh = readProp(bytes)
            val name = runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }.getOrNull()?.substringBeforeLast('.')?.take(96)?.trim().orEmpty().ifBlank { "Prop" }
            val grip = current?.copy(name = name) ?: Prop(name, twoHanded = false,
                position = Vec(y = if (rig == "R6") 0f else -.15f, z = -.32f))
            Cached(bytes, PropAttachment(mesh, grip, 1.5f))
        }) { if (it != null) adjust(it, current, rig) }
        return true
    }

    private fun readBytes(input: InputStream): ByteArray {
        val data = ByteArrayOutputStream()
        val chunk = ByteArray(16384)
        while (true) {
            val n = input.read(chunk)
            if (n < 0) return data.toByteArray()
            require(data.size() + n <= PROP_BYTES) { "Choose a GLB or OBJ up to 8 MiB." }
            data.write(chunk, 0, n)
        }
    }

    fun destroy() {
        destroyed = true
        close()
    }

    /** A remote edit can change the target hand or switch clips while this sheet is open. */
    fun close() {
        if (loadingMesh) {
            generation++
            loadingMesh = false
        }
        numberDialog?.dismiss()
        numberDialog = null
        dialog?.dismiss()
        dialog = null
    }

    /** Keep the rig in view while dragging. Cancel restores the editor's current attachment. */
    private fun adjust(saved: Cached, current: Prop?, rig: String) {
        dialog?.dismiss()
        val panel = Dialog(activity).apply { requestWindowFeature(Window.FEATURE_NO_TITLE) }
        dialog = panel
        val original = saved.attachment
        var grip = current?.copy(name = original.grip.name) ?: original.grip
        var scale = original.scale
        var rotating = false
        var applied = false
        fun attachment() = PropAttachment(original.mesh, grip, scale)
        fun dp(n: Int) = (n * activity.resources.displayMetrics.density).roundToInt()
        fun row() = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        fun LinearLayout.item(view: View, weight: Float = 1f) = addView(view, LinearLayout.LayoutParams(0, dp(44), weight))
        fun action(label: String, click: () -> Unit = {}) = Button(activity, null, android.R.attr.borderlessButtonStyle).apply {
            text = label
            isAllCaps = false
            setSingleLine()
            setHorizontallyScrolling(false)
            setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, TypedValue.COMPLEX_UNIT_SP)
            setPadding(0, 0, 0, 0)
            setOnClickListener { click() }
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xff152136.toInt())
            setPadding(dp(10), dp(2), dp(10), dp(2))
        }
        val hand = action("")
        val move = action("Offset")
        val turn = action("Rotate")
        val cyan = 0xff42dcf5.toInt()
        val pale = 0xffabbdd4.toInt()
        content.addView(row().apply {
            item(TextView(activity).apply {
                text = original.grip.name
                textSize = 16f
                gravity = Gravity.CENTER_VERTICAL
                setTypeface(null, Typeface.BOLD)
                setSingleLine()
                ellipsize = TextUtils.TruncateAt.END
            }, 2f)
            item(action("Change…") { panel.dismiss(); pick() })
            item(action("Detach") { applied = true; commit(null); panel.dismiss() }.apply {
                isEnabled = current != null
            })
        })
        content.addView(row().apply { item(hand, 1.5f); item(move); item(turn) })
        val sliders = List(4) { SeekBar(activity) }
        val numbers = List(4) { action("") }
        val labels = listOf("X", "Y", "Z", "Size")
        fun value(i: Int): Float {
            val v = if (rotating) grip.rotation else grip.position
            return when (i) { 0 -> v.x; 1 -> v.y; 2 -> v.z; else -> scale }
        }
        fun range(i: Int) = when {
            i == 3 -> 5..1000
            rotating -> -1800..1800
            else -> -500..500
        }
        fun factor(i: Int) = if (i < 3 && rotating) 10f else 100f
        fun unit(i: Int) = if (i < 3 && rotating) "°" else " st"
        fun display(i: Int) {
            val r = range(i)
            val v = value(i)
            val f = factor(i)
            sliders[i].max = r.last - r.first
            sliders[i].progress = (v * f).roundToInt() - r.first
            sliders[i].contentDescription = if (i == 3) "Longest side in studs" else
                labels[i] + if (rotating) " rotation in degrees" else " offset in studs"
            numbers[i].text = ((v * f).roundToInt() / f).toString() + unit(i)
        }
        fun update(i: Int, v: Float) {
            fun Vec.changed() = when (i) { 0 -> copy(x = v); 1 -> copy(y = v); else -> copy(z = v) }
            when {
                i == 3 -> scale = v
                rotating -> grip = grip.copy(rotation = grip.rotation.changed())
                else -> grip = grip.copy(position = grip.position.changed())
            }
            display(i)
            preview(attachment())
        }
        fun refresh() {
            hand.text = grip.attachmentPart(rig) + " ⇄"
            hand.contentDescription = "Switch attachment. Current part is " + grip.attachmentPart(rig)
            move.isSelected = !rotating
            turn.isSelected = rotating
            move.setTextColor(if (rotating) pale else cyan)
            turn.setTextColor(if (rotating) cyan else pale)
            sliders.indices.forEach(::display)
            preview(attachment())
        }
        hand.setOnClickListener {
            grip = grip.copy(primaryHand = if (grip.primaryHand == "Right") "Left" else "Right")
            refresh()
        }
        move.setOnClickListener { rotating = false; refresh() }
        turn.setOnClickListener { rotating = true; refresh() }
        for (i in sliders.indices) {
            content.addView(row().apply {
                addView(TextView(activity).apply { text = labels[i]; gravity = Gravity.CENTER }, dp(36), MATCH_PARENT)
                item(sliders[i])
                addView(numbers[i], dp(78), dp(44))
            })
            sliders[i].setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
                override fun onProgressChanged(bar: SeekBar, position: Int, user: Boolean) {
                    if (user) update(i, (range(i).first + position) / factor(i))
                }
            })
            numbers[i].setOnClickListener {
                val input = EditText(activity).apply {
                    inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                    setText(value(i).toString())
                    setSelectAllOnFocus(true)
                }
                val r = range(i)
                val bounds = r.first / factor(i)..r.last / factor(i)
                val form = AlertDialog.Builder(activity).setTitle(sliders[i].contentDescription).setView(input)
                    .setNegativeButton("Cancel", null).setPositiveButton("Set", null).show()
                numberDialog = form
                form.setOnDismissListener { if (numberDialog === form) numberDialog = null }
                form.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val v = input.text.toString().replace(',', '.').toFloatOrNull()
                    if (v == null || v !in bounds) input.error = "Enter "+bounds.start+" to "+bounds.endInclusive
                    else { update(i, v); form.dismiss() }
                }
            }
        }
        content.addView(row().apply {
            item(action("Cancel") { panel.dismiss() })
            item(action("Reset") { grip = grip.copy(position = Vec(), rotation = Vec()); scale = 1.5f; refresh() })
            item(action("Attach") {
                applied = true
                val next = attachment()
                store(saved.copy(attachment = next))
                commit(next)
                panel.dismiss()
            }.apply { setTextColor(cyan) })
        })
        val screen = activity.resources.configuration
        val side = screen.screenWidthDp >= 600 && screen.screenWidthDp > screen.screenHeightDp
        panel.setContentView(ScrollView(activity).apply { addView(content) })
        panel.window?.apply {
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setGravity(if (side) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.BOTTOM)
            setBackgroundDrawableResource(android.R.color.transparent)
        }
        panel.setOnDismissListener {
            if (dialog === panel) {
                dialog = null
                if (!applied && !destroyed) preview(null)
            }
        }
        panel.show()
        val height = if (side) screen.screenHeightDp - 36 else screen.screenHeightDp / 2
        panel.window?.setLayout(if (side) dp(330) else MATCH_PARENT, minOf(dp(314), dp(height)))
        refresh()
    }
}
