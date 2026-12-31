package dev.z8x.animator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorStateTest {
    private val first = Key(0.0, mapOf("Left Arm" to Pose(), "Head" to Pose()),
        markers = listOf(Marker("Fire")), style = "Cubic")
    private val last = Key(1.0, mapOf("Head" to Pose(Vec(20f), Vec(y = 1f))))
    private val clip = Clip("Test", "R6", listOf(first, last))

    @Test fun copyPastesAllInterpolatedPartsWithoutCopyingSourceEvents() {
        val state = EditorState(clip)
        state.seek(.5)
        state.copyPose()
        state.seek(0.0)
        state.pastePose()
        assertEquals(first.markers, state.frame!!.markers)
        assertEquals(first.style, state.frame!!.style)
        assertEquals(clip.sample(.5)["Head"], state.frame!!.poses["Head"])
        assertEquals(joints("R6").toSet(), state.frame!!.poses.keys)
        state.undo()
        assertEquals(clip, state.clip)
        state.open(Clip("Blank", "R15"))
        assertFalse(state.canPaste)
        state.pastePose()
        assertTrue(state.clip.frames.isEmpty())
    }

    @Test fun mirrorReflectsLocalAxesAndSwapsLimbsWithoutChangingTiming() {
        val frame = Key(.08, joints("R15").associateWith { joint ->
            if (joint.startsWith("Left")) Pose() else Pose(Vec(-28f, 22f, 8f), Vec(1f, 2f, 3f))
        }, "Impact", listOf(Marker("Impact")), "CubicV2", "Out")
        val state = EditorState(Clip("BulletImpact_R15", "R15", listOf(frame)))
        state.seek(.08)
        state.mirrorPose()
        val expected = Pose(Vec(-28f, -22f, -8f), Vec(-1f, 2f, 3f))
        val mirrored = state.frame!!
        assertEquals(frame.copy(poses = mirrored.poses), mirrored)
        for ((part, pose) in mirrored.poses) assertEquals(if (part.startsWith("Right")) Pose() else expected, pose)
        state.mirrorPose()
        assertEquals(frame, state.frame)
        state.undo()
        assertEquals(mirrored, state.frame)
    }

    @Test fun onionNeighborsAndUndoAcrossIncomingRigChanges() {
        val state = EditorState(clip)
        assertEquals(null to last, state.neighbors())
        state.seek(.33)
        assertEquals(first to last, state.neighbors())
        val walk = Clip("Walk R15", "R15", listOf(Key(.125, mapOf("RightHand" to Pose()))))
        state.receive(McpChange(walk, "Saved Walk R15", .125, "RightHand"))
        assertEquals(walk.frames.single(), state.frame)
        assertEquals(null to null, state.neighbors())
        state.undo()
        assertEquals(clip, state.clip)
        assertEquals(.33, state.time, 0.0)
        state.redo()
        assertEquals(walk.frames.single(), state.frame)
        state.receive(McpChange(walk.copy(frames = emptyList()), "Removed", .125, null))
        assertEquals(0.0, state.time, 0.0)
    }

    @Test fun r6MirrorAndClipboardSurviveSwitchingToAnIndependentR15Animation() {
        val right = Pose(Vec(71f, 12f, -8f), Vec(.3f, 0f, -.2f))
        val reflected = Pose(Vec(71f, -12f, 8f), Vec(-.3f, 0f, -.2f))
        val key = first.copy(poses = mapOf("Right Arm" to right, "Left Leg" to right, "Torso" to right))
        val original = clip.copy(frames = listOf(key, last))
        val state = EditorState(original)
        state.copyPose()
        state.mirrorPose()
        val mirrored = state.frame!!
        assertEquals(joints("R6").toSet(), mirrored.poses.keys)
        for (part in listOf("Left Arm", "Right Leg", "Torso")) assertEquals(reflected, mirrored.poses[part])
        assertEquals(Pose(), mirrored.poses["Left Leg"])
        assertEquals(first.markers, mirrored.markers)
        assertEquals(first.style, mirrored.style)
        state.open(Clip("Walk R15", "R15"))
        assertFalse(state.canPaste)
        state.open(original)
        state.seek(1.0)
        state.pastePose()
        assertEquals(right, state.frame!!.poses["Right Arm"])
        assertEquals(emptyList<Marker>(), state.frame!!.markers)
        assertEquals(key, original.frames.first())
    }

    @Test fun rotationPreservesMetadataAndInterpolatedTranslation() {
        val state = EditorState(clip)
        val rotated = state.rotated("Head", Vec(5f))
        assertEquals(first.copy(poses = first.poses + ("Head" to Pose(Vec(5f)))), rotated.frames[0])
        state.seek(.5)
        assertNull(state.frame)
        val inserted = state.rotated("Head", Vec(3f))
        assertEquals(Key(.5, mapOf("Head" to Pose(Vec(3f), Vec(y = .875f)))), inserted.frames[1])
        assertEquals(clip, state.clip)
        state.commit(inserted)
        assertEquals(inserted.frames[1], state.frame)
    }

    @Test fun undoRedoIncludesCursorAndClearsFutureOnNewEdit() {
        val state = EditorState(clip)
        state.commit(clip.copy(frames = listOf(last)), last.time)
        state.undo()
        assertEquals(first, state.frame)
        state.redo()
        assertEquals(last, state.frame)
        state.undo()
        state.commit(clip.copy(name = "Renamed"))
        assertFalse(state.canRedo)
        assertTrue(state.canUndo)
        state.open(clip)
        assertFalse(state.canUndo)
    }

    @Test fun movingAndAddingFramesPreservesUniqueRoundedTimes() {
        val changed = clip.withKey(first.copy(time = 1.34567881), first)
        assertEquals(last, changed.frames.first())
        assertEquals(first.copy(time = 1.345679), changed.frames.last())
        assertThrows(IllegalArgumentException::class.java) { clip.withKey(last.copy(time = .00000041), last) }
        assertThrows(IllegalArgumentException::class.java) { clip.withKey(last.copy(time = .9999999)) }
        for (rig in listOf("R6", "R15")) {
            val blank = Clip("Blank", rig)
            assertEquals(joints(rig).toSet(), blank.sampledKey(0.0).poses.keys)
        }
    }

    @Test fun scrubbingAndSteppingTargetExactKeyframes() {
        val state = EditorState(clip)
        assertEquals(.5, state.suggestedTime(), 0.0)
        assertEquals(1.0, clip.snap(.991, .01), 0.0)
        assertEquals(.98, clip.snap(.98, .01), 0.0)
        state.seek(.28)
        state.step(true)
        assertEquals(last, state.frame)
        assertEquals(1.25, state.suggestedTime(), 0.0)
        state.step(false)
        assertEquals(first, state.frame)
    }
}
