package dev.z8x.animator

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

internal fun seconds(time: Double, digits: Int = 3) = String.format(Locale.US, "%." + digits + "f", time)

/** Keep dialogs open on invalid input, and apply each accepted form as a single undo step. */
internal class EditDialogs(
    private val activity: Activity,
    private val state: EditorState,
    private val commit: (Clip, Double) -> Unit,
) {
    private val clip get() = state.clip
    private var active: AlertDialog? = null
    fun close() {
        active?.dismiss()
        active = null
    }
    private val decimal = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL

    fun metadata() {
        val form = Form()
        val name = form.text("Animation name", clip.name)
        val fps = form.text("Frames per second", clip.fps.toString(), InputType.TYPE_CLASS_NUMBER)
        val priority = form.choice("Priority", clip.priority,
            listOf("Core", "Idle", "Movement", "Action", "Action2", "Action3", "Action4"))
        form.show("Animation  ·  "+clip.rig) {
            val rate = requireNotNull(fps.text.toString().toIntOrNull()) { "Enter a whole number for FPS." }
            commit(clip.copy(name = name.text.toString().trim(), fps = rate,
                priority = priority.selectedItem.toString()), state.time)
        }
    }

    fun key(previous: Key?) {
        val form = Form()
        val default = previous ?: clip.sampledKey(state.suggestedTime())
        val time = form.text("Time in seconds", seconds(default.time, 6), decimal)
        val name = form.text("Keyframe name", default.name)
        val style = form.choice("Easing style", default.style,
            listOf("Linear", "Constant", "Cubic", "CubicV2", "Elastic", "Bounce"))
        val direction = form.choice("Easing direction", default.direction, listOf("In", "Out", "InOut"))
        form.show(if (previous == null) "Add keyframe" else "Edit keyframe") {
            val t = time.text.toString().replace(',', '.').toDoubleOrNull()
            require(t != null && t in 0.0..3600.0) { "Enter a time between 0 and 3600 seconds." }
            val target = microseconds(t) / 1e6
            val key = (previous ?: clip.sampledKey(target)).copy(time = target, name = name.text.toString().trim(),
                style = style.selectedItem.toString(), direction = direction.selectedItem.toString())
            commit(clip.withKey(key, previous), target)
        }
    }

    fun deleteKey(key: Key) {
        active = AlertDialog.Builder(activity).setTitle("Delete keyframe?")
            .setMessage("Remove the pose and all markers at "+seconds(key.time)+" s?")
            .setNegativeButton("Cancel", null).setPositiveButton("Delete") { _, _ ->
                commit(clip.copy(frames = clip.frames - key), key.time)
            }.show()
    }

    fun markers() {
        val current = state.frame
        val frame = current ?: clip.sampledKey(state.time)
        fun edit(index: Int) {
            val old = frame.markers.getOrNull(index)
            val form = Form()
            val name = form.text("Event name", old?.name.orEmpty())
            val data = form.text("Value (optional)", old?.value.orEmpty())
            fun apply(marker: Marker?) {
                val list = frame.markers.toMutableList()
                when {
                    marker == null -> list.removeAt(index)
                    old == null -> list.add(marker)
                    else -> list[index] = marker
                }
                commit(clip.withKey(frame.copy(markers = list), current), frame.time)
            }
            val remove: (() -> Unit)? = if (old != null) ({ apply(null) }) else null
            form.show(if (current == null) "Add keyframe and marker" else "Marker at "+seconds(frame.time)+" s", remove) {
                apply(Marker(name.text.toString().trim(), data.text.toString()))
            }
        }
        if (frame.markers.isEmpty()) return edit(0)
        val labels = frame.markers.map { it.name + if (it.value.isEmpty()) "" else "  ·  " + it.value } + "+ Add marker"
        active = AlertDialog.Builder(activity).setTitle("Markers at "+seconds(frame.time)+" s")
            .setItems(labels.toTypedArray()) { _, which -> edit(which) }.show()
    }

    fun angle(axis: String, value: Float, range: IntRange, apply: (Float) -> Unit) {
        val form = Form()
        val field = form.text("Degrees ("+range.first+" to "+range.last+")", value.toString(),
            decimal or InputType.TYPE_NUMBER_FLAG_SIGNED)
        form.show("Rotate $axis") {
            val angle = field.text.toString().replace(',', '.').toFloatOrNull()
            require(angle != null && angle >= range.first && angle <= range.last) {
                "Enter an angle from "+range.first+"° to "+range.last+"°."
            }
            apply(angle)
        }
    }

    private inner class Form {
        private val margin = (24 * activity.resources.displayMetrics.density).toInt()
        private val fields = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(margin, margin / 2, margin, margin / 2)
        }

        private fun label(text: String) {
            fields.addView(TextView(activity).apply {
                this.text = text
                setPadding(0, margin / 3, 0, 0)
            })
        }

        fun text(label: String, value: String, type: Int = InputType.TYPE_CLASS_TEXT): EditText {
            label(label)
            return EditText(activity).apply {
                inputType = type
                setSingleLine()
                setText(value)
                setSelectAllOnFocus(true)
                contentDescription = label
                fields.addView(this)
            }
        }

        fun choice(label: String, value: String, values: List<String>): Spinner {
            label(label)
            return Spinner(activity).apply {
                adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, values)
                setSelection(values.indexOf(value))
                contentDescription = label
                fields.addView(this, -1, margin * 2)
            }
        }

        fun show(title: String, remove: (() -> Unit)? = null, save: () -> Unit) {
            val builder = AlertDialog.Builder(activity).setTitle(title)
                .setView(ScrollView(activity).apply { addView(fields) })
                .setPositiveButton("Save", null).setNegativeButton("Cancel", null)
            if (remove != null) builder.setNeutralButton("Delete") { _, _ -> remove() }
            val dialog = builder.show()
            active = dialog
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    save()
                    dialog.dismiss()
                } catch (e: IllegalArgumentException) {
                    Toast.makeText(activity, e.message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
