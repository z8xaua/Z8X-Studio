package dev.z8x.animator

import java.util.ArrayDeque
import kotlin.math.abs

/** Keep undo entries per gesture, sharing immutable frames across edits. */
internal class EditorState(initial: Clip) {
    private data class Revision(val clip: Clip, val time: Double)
    private val past = ArrayDeque<Revision>()
    private val future = ArrayDeque<Revision>()
    val canUndo get() = past.isNotEmpty()
    val canRedo get() = future.isNotEmpty()
    var clip = initial
        private set
    var time = 0.0
        private set
    val frame get() = clip.frames.getOrNull(clip.keyIndex(time))
    private var clipboard: Map<String, Pose>? = null
    private var copiedRig: String? = null
    val canPaste get() = copiedRig == clip.rig

    fun seek(seconds: Double) {
        time = seconds.coerceIn(0.0, clip.duration)
    }

    fun step(forward: Boolean) {
        val i = clip.keyIndex(time)
        val next = if (i >= 0) i + 1 else -i - 1
        val previous = if (i >= 0) i - 1 else -i - 2
        seek(if (forward) clip.frames.getOrNull(next)?.time ?: clip.duration
            else clip.frames.getOrNull(previous)?.time ?: 0.0)
    }

    fun open(newClip: Clip) {
        past.clear()
        future.clear()
        clip = newClip
        time = 0.0
    }

    fun commit(newClip: Clip, cursor: Double = time) {
        if (newClip != clip) {
            past.addLast(Revision(clip, time))
            if (past.size > 64) past.removeFirst()
            future.clear()
            clip = newClip
        }
        seek(cursor)
    }

    fun undo() = restore(past, future)
    fun redo() = restore(future, past)

    fun receive(update: McpChange) {
        val same = clip.name == update.clip.name && clip.rig == update.clip.rig
        val target = update.time?.let { microseconds(it) / 1e6 } ?: if (same) time else 0.0
        commit(update.clip, target)
    }

    // A pose is the complete visible rig, including unkeyed joints at their neutral transform.
    private fun fullPose(): Map<String, Pose> {
        val sampled = clip.sample(time)
        return joints(clip.rig).associateWith { sampled[it] ?: Pose() }
    }

    fun copyPose() {
        clipboard = fullPose()
        copiedRig = clip.rig
    }

    fun pastePose() {
        if (canPaste) replacePose(checkNotNull(clipboard))
    }

    fun mirrorPose() {
        val mirrored = fullPose().map { (joint, pose) ->
            val target = when {
                joint.startsWith("Right") -> "Left" + joint.removePrefix("Right")
                joint.startsWith("Left") -> "Right" + joint.removePrefix("Left")
                else -> joint
            }
            // Reflect across the sagittal plane. XYZ rotations are axial vectors.
            val r = pose.rotation
            val p = pose.position
            target to Pose(Vec(r.x, 0f - r.y, 0f - r.z), p.copy(x = 0f - p.x))
        }.toMap()
        replacePose(mirrored)
    }

    private fun replacePose(poses: Map<String, Pose>) {
        val current = frame
        val key = current?.copy(poses = poses) ?: Key(time, poses)
        commit(clip.withKey(key, current), microseconds(time) / 1e6)
    }

    fun neighbors(): Pair<Key?, Key?> {
        val i = clip.keyIndex(time)
        val prev = if (i >= 0) i - 1 else -i - 2
        val next = if (i >= 0) i + 1 else -i - 1
        return clip.frames.getOrNull(prev) to clip.frames.getOrNull(next)
    }

    private fun restore(source: ArrayDeque<Revision>, destination: ArrayDeque<Revision>) {
        val revision = source.pollLast() ?: return
        destination.addLast(Revision(clip, time))
        clip = revision.clip
        time = revision.time
    }

    /** Insert a sparse joint at the cursor, keeping its interpolated translation. */
    fun rotated(joint: String, rotation: Vec): Clip {
        val pose = (clip.sample(time)[joint] ?: Pose()).copy(rotation = rotation)
        val old = frame
        val poses = old?.poses.orEmpty() + (joint to pose)
        return clip.withKey(old?.copy(poses = poses) ?: Key(time, poses), old)
    }

    fun suggestedTime(): Double {
        if (frame == null) return time
        val next = clip.frames.getOrNull(clip.keyIndex(time) + 1)
        return if (next == null) (time + 0.25).coerceAtMost(3600.0) else (time + next.time) / 2
    }
}

internal fun Clip.keyIndex(time: Double) = frames.binarySearchBy(microseconds(time)) { microseconds(it.time) }

internal fun Clip.snap(seconds: Double, tolerance: Double): Double {
    val i = keyIndex(seconds)
    if (i >= 0) return frames[i].time
    val closest = listOfNotNull(frames.getOrNull(-i - 1), frames.getOrNull(-i - 2))
        .minByOrNull { abs(it.time - seconds) }
    return if (closest != null && abs(closest.time - seconds) <= tolerance) closest.time else seconds
}

internal fun Clip.sampledKey(time: Double) = Key(time, sample(time).ifEmpty {
    joints(rig).associateWith { Pose() }
})

internal fun Clip.withKey(key: Key, previous: Key? = null): Clip {
    require(key.time in 0.0..3600.0) { "Choose a time between 0 and 3600 seconds." }
    val normalized = key.copy(time = microseconds(key.time) / 1e6)
    val frames = this.frames.toMutableList()
    if (previous != null) require(frames.remove(previous)) { "Select a keyframe to edit." }
    val index = frames.binarySearchBy(microseconds(normalized.time)) { microseconds(it.time) }
    require(index < 0) { "A keyframe already exists at this time." }
    frames.add(-index - 1, normalized)
    return copy(frames = frames)
}
