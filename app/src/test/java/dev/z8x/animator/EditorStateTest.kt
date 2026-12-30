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
