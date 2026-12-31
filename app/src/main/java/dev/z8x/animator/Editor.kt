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
    private val checkpoint: (Clip) -> Unit,
    onMenu: () -> Unit,
    onExport: () -> Unit,
    onSwitchRig: () -> Unit,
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
    private val rigSwitch = button("", cyan, surface, action = onSwitchRig)
    private val count = label(12f, muted)
    private val time = label(13f, cyan).apply { typeface = Typeface.MONOSPACE }
    private val event = label(12f, amber).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
    private val undo = button("Undo") { undoDraft() }
    private val redo = button("Redo") { state.redo(); changed() }
    private val play = button("Play", navy, cyan, pauseOnClick = false) { if (playing) pause() else start() }
    private val loop = button("Loop") { commit(clip.copy(loop = !clip.loop)) }
    private val edit = button("Edit", white, surface) { state.frame?.let(forms::key) }
    private val delete = button("Delete", 0xffffacac.toInt(), surface) { state.frame?.let(forms::deleteKey) }
    private val jointButton = button("", white, surface) { chooseJoint() }
    private val axes = listOf(Axis("X", 0xfffe8f85.toInt()), Axis("Y", 0xff61e5ac.toInt()), Axis("Z", 0xff79baff.toInt()))
    private var markerSummary = ""
    private val prefs = activity.getSharedPreferences("workspace", Activity.MODE_PRIVATE)
    private var onion = prefs.getBoolean("onion", false)
    private var remoteSession = false
    private var attachment: PropAttachment? = null
    private val activityText = label(13f, white).apply {
        text = "Waiting for an MCP edit"
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val quickUndo = button("Undo", cyan) { undoDraft() }.apply {
        contentDescription = "Undo last change in draft"
    }
    private val activityBar = row().apply {
        visibility = if (prefs.getBoolean("activity", true)) View.VISIBLE else View.GONE
        setPadding(dp(12), 0, dp(4), 0)
        setBackgroundColor(0xff152b3c.toInt())
        addView(label(13f, cyan).apply { text = "AI"; setTypeface(Typeface.DEFAULT, Typeface.BOLD) }, dp(24), MATCH_PARENT)
        weighted(activityText)
        addView(quickUndo, dp(58), MATCH_PARENT)
        addView(button("×", muted, pauseOnClick = false) { toggleActivity() }.apply {
            contentDescription = "Hide AI Activity Bar"
        }, dp(44), MATCH_PARENT)
    }
    val activityVisible get() = activityBar.visibility == View.VISIBLE
    fun toggleActivity() {
        val visible = !activityVisible
        activityBar.visibility = if (visible) View.VISIBLE else View.GONE
        prefs.edit().putBoolean("activity", visible).apply()
    }
    private val ghost = button("Onion skin", pauseOnClick = false) {
        onion = !onion
        prefs.edit().putBoolean("onion", onion).apply()
        refresh()
    }
    private val paste = button("Paste Pose", white, surface) { state.pastePose(); changed() }
    private enum class Tab { KEYS, POSE, JOINT }
    private var tab: Tab? = Tab.KEYS
    private val panels = mutableMapOf<Tab, View>()
    private val tabs = mutableMapOf<Tab, TextView>()
    private val controls = ScrollView(activity)
    val view: View

    init {
        val toolbar = row().apply {
            setPadding(dp(8), 0, dp(8), 0)
            addView(button("Menu", cyan, surface, action = onMenu), dp(60), dp(44))
            addView(title, LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(button("Export", navy, cyan, action = onExport), dp(70), dp(44))
        }
        val preview = FrameLayout(activity).apply {
            addView(rig, MATCH_PARENT, MATCH_PARENT)
            addView(row().apply {
                setPadding(dp(8), dp(4), dp(4), 0)
                addView(rigSwitch, dp(66), MATCH_PARENT)
                weighted(count)
                addView(ghost, dp(94), MATCH_PARENT)
                addView(button("Center", muted, pauseOnClick = false) { rig.resetCamera() }.apply {
                    contentDescription = "Reset camera"
                }, dp(66), MATCH_PARENT)
            }, FrameLayout.LayoutParams(MATCH_PARENT, dp(48), Gravity.TOP))
        }
        rig.onJoint = ::selectJoint
        val selector = row().apply {
            for ((type, caption) in listOf(Tab.KEYS to "Keys", Tab.POSE to "Pose", Tab.JOINT to "Joints")) {
                val item = button(caption, muted) { showTab(if (tab == type) null else type) }
                tabs[type] = item
                weighted(item)
            }
        }
        panels[Tab.KEYS] = row().apply {
            weighted(button("+ Key", cyan, surface) { forms.key(null) })
            weighted(edit)
            weighted(delete)
            weighted(button("Markers", amber, surface) { forms.markers() }, 1.2f)
        }
        panels[Tab.POSE] = row().apply {
            weighted(button("Copy Pose", white, surface) {
                state.copyPose()
                paste.available(true)
                android.widget.Toast.makeText(activity, "Pose copied", android.widget.Toast.LENGTH_SHORT).show()
            })
            weighted(paste)
            weighted(button("Mirror Pose", cyan, surface) { state.mirrorPose(); changed() })
        }
        panels[Tab.JOINT] = column().apply {
            addView(row().apply {
                weighted(jointButton, 3f)
                weighted(button("Reset", muted) { commit(state.rotated(joint, Vec())) }.apply {
                    contentDescription = "Reset joint rotation"
                })
            }, MATCH_PARENT, dp(48))
            axes.forEach { addView(it.row, MATCH_PARENT, dp(48)) }
        }
        val inspector = column().apply {
            setPadding(dp(10), dp(2), dp(10), dp(6))
            addView(row().apply {
                addView(time, WRAP_CONTENT, MATCH_PARENT)
                weighted(event)
            }, MATCH_PARENT, dp(36))
            event.contentDescription = "Browse and jump to markers"
            event.background = ripple(0)
            event.setOnClickListener { pause(); browseMarkers() }
            addView(timeline, MATCH_PARENT, dp(56))
            addView(row().apply {
                weighted(undo)
                weighted(redo)
                weighted(button("|◀", muted) { step(false) }.apply { contentDescription = "Previous keyframe" })
                weighted(play, 1.25f)
                weighted(button("▶|", muted) { step(true) }.apply { contentDescription = "Next keyframe" })
                weighted(loop, 1.1f)
            }, MATCH_PARENT, dp(48))
            addView(selector, MATCH_PARENT, dp(48))
            for ((type, content) in panels) addView(content, MATCH_PARENT, if (type == Tab.JOINT) WRAP_CONTENT else dp(52))
        }
        controls.setBackgroundColor(panel)
        controls.addView(inspector, MATCH_PARENT, WRAP_CONTENT)
        val workspace = object : LinearLayout(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val width = MeasureSpec.getSize(widthMeasureSpec)
                val height = MeasureSpec.getSize(heightMeasureSpec)
                val side = width >= dp(570) && (width > height || width >= dp(840))
                orientation = if (side) HORIZONTAL else VERTICAL
                val pane = controls.layoutParams
                pane.width = if (side) (width * .42f).toInt().coerceIn(dp(310), dp(454)) else MATCH_PARENT
                val toolsHeight = when (tab) { Tab.JOINT -> 192; null -> 0; else -> 52 }
                pane.height = if (side) MATCH_PARENT else minOf(dp(196 + toolsHeight), (height * .56f).toInt())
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
            addView(toolbar, MATCH_PARENT, dp(52))
            addView(activityBar, MATCH_PARENT, dp(40))
            addView(workspace, MATCH_PARENT, MATCH_PARENT)
        }
        showTab(tab)
        refresh()
    }

    private fun showTab(type: Tab?) {
        tab = type
        for ((id, content) in panels) {
            val active = id == type
            content.visibility = if (active) View.VISIBLE else View.GONE
            tabs.getValue(id).apply {
                isSelected = active
                setTextColor(if (active) cyan else muted)
                background = ripple(if (active) 0xff173d4e.toInt() else 0)
            }
        }
        controls.requestLayout()
        controls.post { controls.fullScroll(if (type == Tab.JOINT) View.FOCUS_DOWN else View.FOCUS_UP) }
    }

    private fun browseMarkers() {
        val keys = clip.frames.filter { it.markers.isNotEmpty() }
        if (keys.isEmpty()) return forms.markers()
        val source = clip
        val labels = keys.map { key -> seconds(key.time) + " s    " + key.markers.joinToString(" · ") { it.name } }
        AlertDialog.Builder(activity).setTitle("Jump to marker")
            .setItems(labels.toTypedArray()) { _, index ->
                if (clip === source) { state.seek(keys[index].time); render() }
            }.setNegativeButton("Cancel", null).show()
    }

    internal fun setAvatar(skin: AvatarSkin?) = rig.setAvatar(skin)

    internal fun loadProp(mesh: PropAttachment?) {
        attachment = mesh
        previewProp(null)
    }

    internal fun previewProp(preview: PropAttachment?) {
        rig.setProp(preview ?: clip.prop?.let { attachment?.copy(grip = it) })
    }

    internal fun attachProp(next: PropAttachment?) {
        if (next != null) attachment = next
        commit(clip.copy(prop = next?.grip))
    }

    internal fun receive(update: McpChange) {
        pause()
        forms.close()
        axes.forEach { it.cancelDrag() }
        val switching = clip.name != update.clip.name || clip.rig != update.clip.rig
        if (!remoteSession && clip != update.clip) {
            checkpoint(clip)
            remoteSession = true
        }
        state.receive(update)
        if (switching) {
            joint = joints(clip.rig).first()
            rig.resetCamera()
            timeline.resetZoom()
        }
        update.joint?.let { joint = it }
        activityText.text = update.action
        refresh()
        onChange(clip)
    }

    private fun undoDraft() {
        state.undo()
        changed()
    }

    fun open(clip: Clip) {
        pause()
        forms.close()
        state.open(clip)
        timeline.resetZoom()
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
        val labels = names.map { it + "   ·   " + motors(clip.rig).getValue(it).name }
        AlertDialog.Builder(activity).setTitle(clip.rig + "   ·   Part and Motor6D")
            .setSingleChoiceItems(labels.toTypedArray(), names.indexOf(joint)) { dialog, index ->
                selectJoint(names[index])
                dialog.dismiss()
            }.show()
    }

    private fun selectJoint(name: String) {
        pause()
        if (name !in joints(clip.rig)) return
        joint = name
        showTab(Tab.JOINT)
        refresh()
    }

    private fun commit(next: Clip, time: Double = state.time) {
        state.commit(next, time)
        changed()
    }

    private fun changed() {
        remoteSession = false
        refresh()
        onChange(clip)
    }

    private fun refresh() {
        if (joint !in joints(clip.rig)) joint = joints(clip.rig).first()
        previewProp(null)
        paste.available(state.canPaste)
        quickUndo.available(state.canUndo)
        ghost.setTextColor(if (onion) cyan else muted)
        ghost.background = ripple(if (onion) 0xff173d4e.toInt() else 0)
        ghost.isSelected = onion
        ghost.contentDescription = "Onion skinning " + if (onion) "on" else "off"
        markerSummary = clip.frames.sumOf { it.markers.size }.let { count ->
            when (count) { 0 -> "+ Marker"; 1 -> "1 marker  ▾"; else -> "$count markers  ▾" }
        }
        title.text = clip.name + "  ▾"
        title.contentDescription = "Edit animation settings for " + clip.name
        rigSwitch.text = clip.rig + "  ⇄"
        rigSwitch.contentDescription = "Switch to " + if (clip.rig == "R15") "R6 draft" else "R15 draft"
        count.text = if (clip.frames.size == 1) "1 key" else clip.frames.size.toString() + " keys"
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

    private fun display(poses: Map<String, Pose>) {
        val neighbors = if (onion) state.neighbors() else null
        rig.display(clip.rig, poses, if (playing) null else joint,
            neighbors?.first?.let { clip.sample(it.time) }, neighbors?.second?.let { clip.sample(it.time) })
    }

    private fun render() {
        val poses = clip.sample(state.time)
        display(poses)
        timeline.followCursor()
        time.text = seconds(state.time) + " / " + seconds(clip.duration) + " s"
        val index = clip.keyIndex(state.time)
        val last = clip.frames.getOrNull(if (index >= 0) index else -index - 2)
        event.text = if (last != null && (index >= 0 || playing && state.time - last.time < .12)) {
            last.markers.joinToString(" · ") { it.name }
        } else ""
        if (event.text.isEmpty()) event.text = markerSummary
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
        private var cancelled = false
        fun cancelDrag() {
            cancelled = dragging
            dragging = false
            pending = null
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
            cancelled = false
            dragging = true
            pending = null
            pause()
        }

        override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
            if (!fromUser || cancelled) return
            val value = range.first + progress / 10f
            if (!dragging) {
                pause()
                apply(value)
                return
            }
            pending = value
            val poses = clip.sample(state.time)
            val pose = (poses[joint] ?: Pose()).copy(rotation = rotated(value))
            display(poses + (joint to pose))
            number.text = (progress + range.first * 10).div(10f).toString() + "°"
        }

        override fun onStopTrackingTouch(seekBar: SeekBar) {
            dragging = false
            cancelled = false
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
