package dev.z8x.animator

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import org.json.JSONObject
import kotlin.math.roundToInt

private val navy = 0xff0c1220.toInt()
private val panel = 0xff131d2d.toInt()
private val surface = 0xff203047.toInt()
private val white = 0xffedf5ff.toInt()
private val muted = 0xffabbdd4.toInt()
private val cyan = 0xff42dcf5.toInt()
private val amber = 0xffffa34b.toInt()

/** The editor owns preview state. Persistence receives only completed operations. */
class Editor(
    private val activity: Activity,
    initial: Clip,
    private val onChange: (Clip) -> Unit,
    onMenu: () -> Unit,
    onExport: () -> Unit,
) : Choreographer.FrameCallback {
    private val state = EditorState(initial)
    val clip get() = state.clip
    private val forms = EditDialogs(activity, state, ::commit)
    private val limits = activity.assets.open("limits.json").bufferedReader().use { JSONObject(it.readText()) }
    private val density = activity.resources.displayMetrics.density
    private val rig = RigView(activity)
    private val timeline = TimelineView(activity, state) { time ->
        pause()
        state.seek(time)
        render()
    }
    private val clock = Choreographer.getInstance()
    private var playing = false
    private var lastNanos = 0L
    private var joint = joints(initial.rig).first()
    private val title = button("") { forms.metadata() }.apply {
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        textSize = 15f
        setPadding(dp(8), 0, dp(4), 0)
    }
    private val count = label(12f, muted)
    private val time = label(13f, cyan).apply { typeface = Typeface.MONOSPACE }
    private val event = label(12f, amber).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
    private val undo = button("Undo") { state.undo(); changed() }
    private val redo = button("Redo") { state.redo(); changed() }
    private val play = button("Play", navy, cyan, pauseOnClick = false) { if (playing) pause() else start() }
    private val loop = button("Loop") { commit(clip.copy(loop = !clip.loop)) }
    private val edit = button("Edit", white, surface) { state.frame?.let(forms::key) }
    private val delete = button("Delete", 0xffffacac.toInt(), surface) { state.frame?.let(forms::deleteKey) }
    private val jointButton = button("", white, surface) { chooseJoint() }
    private val axes = listOf(Axis("X", 0xfffe8f85.toInt()), Axis("Y", 0xff61e5ac.toInt()), Axis("Z", 0xff79baff.toInt()))
    private val controls = ScrollView(activity)
    val view: View

    init {
        val toolbar = row().apply {
            setPadding(dp(8), 0, dp(8), 0)
            addView(label(19f, white).apply {
                text = "Z8X"
                setTypeface(Typeface.DEFAULT, Typeface.BOLD_ITALIC)
            }, dp(48), dp(48))
            addView(button("Menu", cyan, surface, action = onMenu), dp(58), dp(44))
            addView(title, LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(button("Export", navy, cyan, action = onExport), dp(68), dp(44))
        }
        val preview = FrameLayout(activity).apply {
            addView(rig, MATCH_PARENT, MATCH_PARENT)
            addView(count, FrameLayout.LayoutParams(WRAP_CONTENT, dp(48), Gravity.TOP or Gravity.START)
                .apply { marginStart = dp(14) })
            addView(button("Center", muted) { rig.resetCamera() }.apply {
                contentDescription = "Reset camera"
            }, FrameLayout.LayoutParams(dp(74), dp(48), Gravity.TOP or Gravity.END))
        }
        rig.onJoint = { selectJoint(it) }
        val inspector = column().apply {
            setPadding(dp(10), dp(6), dp(10), dp(8))
            addView(row().apply {
                addView(time, WRAP_CONTENT, MATCH_PARENT)
                weighted(event, 1f)
            }, MATCH_PARENT, dp(24))
            addView(timeline, MATCH_PARENT, dp(48))
            addView(row().apply {
                weighted(undo)
                weighted(redo)
                weighted(button("|◀", muted) { step(false) }.apply { contentDescription = "Previous keyframe" })
                weighted(play, 1.25f)
                weighted(button("▶|", muted) { step(true) }.apply { contentDescription = "Next keyframe" })
                weighted(loop, 1.1f)
            }, MATCH_PARENT, dp(48))
            addView(row().apply {
                weighted(button("+ Key", cyan, surface) { forms.key(null) })
                weighted(edit)
                weighted(delete)
                weighted(button("Markers", amber, surface) { forms.markers() }, 1.2f)
            }, MATCH_PARENT, dp(48))
            addView(row().apply {
                weighted(label(11f, muted).apply { text = "JOINT" })
                weighted(jointButton, 3.1f)
                weighted(button("Reset", muted) { commit(state.rotated(joint, Vec())) }.apply {
                    contentDescription = "Reset joint rotation"
                }, 1.2f)
            }, MATCH_PARENT, dp(50))
            axes.forEach { addView(it.row, MATCH_PARENT, dp(44)) }
        }
        controls.setBackgroundColor(panel)
        controls.addView(inspector, MATCH_PARENT, WRAP_CONTENT)
        val workspace = object : LinearLayout(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val width = MeasureSpec.getSize(widthMeasureSpec)
                val height = MeasureSpec.getSize(heightMeasureSpec)
                val side = width >= dp(600) && (width > height || width >= dp(840))
                orientation = if (side) HORIZONTAL else VERTICAL
                val pane = controls.layoutParams
                pane.width = if (side) (width * .44f).toInt().coerceIn(dp(316), dp(480)) else MATCH_PARENT
                pane.height = if (side) MATCH_PARENT else minOf(dp(364), (height * .58f).toInt())
                preview.layoutParams.width = if (side) 0 else MATCH_PARENT
                preview.layoutParams.height = if (side) MATCH_PARENT else 0
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            addView(preview, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(controls)
        }
        view = column().apply {
            setBackgroundColor(navy)
            addView(toolbar, MATCH_PARENT, dp(56))
            addView(workspace, MATCH_PARENT, MATCH_PARENT)
        }
        refresh()
    }

    fun open(clip: Clip) {
        pause()
        state.open(clip)
        joint = joints(clip.rig).first()
        controls.scrollTo(0, 0)
        rig.resetCamera()
        changed()
    }

    fun onResume() = rig.onResume()

    fun onPause() {
        pause()
        rig.onPause()
    }

    private fun start() {
        if (clip.duration <= 0.0) return
        if (state.time >= clip.duration) state.seek(0.0)
        playing = true
        lastNanos = 0L
        play.text = "Pause"
        clock.postFrameCallback(this)
    }

    private fun pause() {
        if (!playing) return
        playing = false
        clock.removeFrameCallback(this)
        play.text = "Play"
        render()
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!playing) return
        val elapsed = if (lastNanos == 0L) 0.0 else (frameTimeNanos - lastNanos) / 1e9
        lastNanos = frameTimeNanos
        val next = state.time + elapsed
        state.seek(if (clip.loop) next % clip.duration else next)
        if (!clip.loop && next >= clip.duration) return pause()
        render()
        clock.postFrameCallback(this)
    }

    private fun step(forward: Boolean) {
        state.step(forward)
        render()
    }

    private fun chooseJoint() {
        val names = joints(clip.rig)
        AlertDialog.Builder(activity).setTitle("Select joint")
            .setSingleChoiceItems(names.toTypedArray(), names.indexOf(joint)) { dialog, index ->
                selectJoint(names[index])
                dialog.dismiss()
            }.show()
    }

    private fun selectJoint(name: String) {
        pause()
        joint = name
        refresh()
    }

    private fun commit(next: Clip, time: Double = state.time) {
        state.commit(next, time)
        changed()
    }

    private fun changed() {
        refresh()
        onChange(clip)
    }

    private fun refresh() {
        title.text = clip.name + "  ▾"
        title.contentDescription = "Edit animation settings for " + clip.name
        count.text = clip.rig + "   /   " + clip.frames.size + " keys"
        jointButton.text = joint + "  ▾"
        jointButton.contentDescription = "Select joint. Current joint is $joint"
        undo.available(state.canUndo)
        redo.available(state.canRedo)
        loop.setTextColor(if (clip.loop) cyan else muted)
        loop.background = ripple(if (clip.loop) 0xff173d4e.toInt() else 0)
        loop.contentDescription = "Loop " + if (clip.loop) "on" else "off"
        play.available(clip.duration > 0.0)
        val ranges = limits.getJSONArray(joint)
        axes.forEachIndexed { i, axis ->
            val range = ranges.getJSONArray(i)
            axis.range = range.getInt(0)..range.getInt(1)
        }
        render()
    }

    private fun render() {
        val poses = clip.sample(state.time)
        rig.display(clip.rig, poses, if (playing) null else joint)
        timeline.invalidate()
        time.text = seconds(state.time) + " / " + seconds(clip.duration) + " s"
        val index = clip.keyIndex(state.time)
        val last = clip.frames.getOrNull(if (index >= 0) index else -index - 2)
        event.text = if (last != null && (index >= 0 || playing && state.time - last.time < .12)) {
            last.markers.joinToString(" · ") { it.name }
        } else ""
        edit.available(index >= 0)
        delete.available(index >= 0)
        val angles = poses[joint]?.rotation ?: Vec()
        axes[0].display(angles.x)
        axes[1].display(angles.y)
        axes[2].display(angles.z)
    }

    private inner class Axis(private val label: String, color: Int) : SeekBar.OnSeekBarChangeListener {
        private val slider = SeekBar(activity).apply {
            progressTintList = ColorStateList.valueOf(color)
            thumbTintList = ColorStateList.valueOf(color)
            contentDescription = "Rotate $label"
            setOnSeekBarChangeListener(this@Axis)
        }
        private val number = button("", color) {
            forms.angle(label, current(), range) { apply(it) }
        }
        val row = row().apply {
            addView(label(14f, color).apply { text = label }, dp(28), MATCH_PARENT)
            weighted(slider)
            addView(number, dp(70), MATCH_PARENT)
        }
        var range = -180..180
            set(value) {
                field = value
                slider.max = (value.last - value.first) * 10
            }
        private var dragging = false
        private var pending: Float? = null

        private fun vector() = clip.sample(state.time)[joint]?.rotation ?: Vec()
        private fun current() = vector().let { when (label) { "X" -> it.x; "Y" -> it.y; else -> it.z } }
        private fun rotated(value: Float) = vector().let { when (label) {
            "X" -> it.copy(x = value)
            "Y" -> it.copy(y = value)
            else -> it.copy(z = value)
        } }

        fun display(angle: Float) {
            if (dragging) return
            slider.progress = ((angle - range.first) * 10).roundToInt()
            number.text = ((angle * 10).roundToInt() / 10f).toString() + "°"
        }

        private fun apply(value: Float) = commit(state.rotated(joint, rotated(value)))

        override fun onStartTrackingTouch(seekBar: SeekBar) {
            dragging = true
            pending = null
            pause()
        }

        override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
            if (!fromUser) return
            val value = range.first + progress / 10f
            if (!dragging) {
                pause()
                apply(value)
                return
            }
            pending = value
            val poses = clip.sample(state.time)
            val pose = (poses[joint] ?: Pose()).copy(rotation = rotated(value))
            rig.display(clip.rig, poses + (joint to pose), joint)
            number.text = (progress + range.first * 10).div(10f).toString() + "°"
        }

        override fun onStopTrackingTouch(seekBar: SeekBar) {
            dragging = false
            pending?.let { apply(it) } ?: render()
            pending = null
        }
    }

    private fun dp(size: Int) = (size * density).roundToInt()
    private fun row() = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun LinearLayout.weighted(child: View, weight: Float = 1f) {
        addView(child, LinearLayout.LayoutParams(0, MATCH_PARENT, weight).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
    }
    private fun View.available(value: Boolean) {
        isEnabled = value
        alpha = if (value) 1f else .43f
    }
    private fun label(size: Float, ink: Int) = TextView(activity).apply {
        gravity = Gravity.CENTER
        textSize = size
        setTextColor(ink)
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.END
    }
    private fun ripple(color: Int) = RippleDrawable(ColorStateList.valueOf(0x44ffffff),
        GradientDrawable().apply { setColor(color); cornerRadius = dp(10).toFloat() }, null)
    private fun button(text: String, ink: Int = white, backgroundColor: Int = 0,
                       pauseOnClick: Boolean = true, action: () -> Unit): TextView =
        label(14f, ink).apply {
            this.text = text
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setHorizontallyScrolling(false)
            setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, TypedValue.COMPLEX_UNIT_SP)
            background = ripple(backgroundColor)
            isFocusable = true
            setOnClickListener {
                if (pauseOnClick) pause()
                action()
            }
        }
}
