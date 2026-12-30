package dev.z8x.animator

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimationTest {
    @Test fun legacyImportDefaultsSortsAndNormalizes() {
        val clip = Clip.parse(JSONObject("""{"frames":[
            {"time":1.1234564,"poses":{"Head":{"rotation":[1,2,3]}}},
            {"time":0,"poses":{"LeftHand":{"position":[0,0.25,0]}},"markers":[{"name":"Reload"}]}
        ]}"""))
        assertEquals("Imported", clip.name)
        assertEquals("R15", clip.rig)
        assertEquals(1.123456, clip.duration, 0.0)
        val expected = Key(0.0, mapOf("LeftHand" to Pose(position = Vec(y = 0.25f))), markers = listOf(Marker("Reload")))
        assertEquals(expected, clip.frames.first())
        assertEquals(Pose(Vec(1f, 2f, 3f)), clip.frames.last().poses["Head"])
        assertEquals(Clip("Imported", "R15", clip.frames), clip)
    }

    @Test fun bridgeJsonRoundTripPreservesJointsEasingEventsAndGrip() {
        for (rig in listOf("R6", "R15")) {
            val parts = joints(rig)
            assertEquals(if (rig == "R6") 6 else 15, parts.toSet().size)
            val poses = parts.associateWith { Pose(Vec(15.25f, -12f, 10f), Vec(y = 0.2f)) }
            val key = Key(0.125, poses, "Contact", listOf(Marker("Footstep", "Left"), Marker("Fire")), "CubicV2", "Out")
            val grip = Prop("Handle", "Left", false, 1.75f, Vec(y = -0.5f), Vec(z = 90f))
            val clip = Clip("Action 1", rig, listOf(key), true, "Action4", 120, grip)
            val json = JSONObject(clip.toJson().toString())
            assertEquals("CubicV2", json.getJSONArray("frames").getJSONObject(0).getString("easing_style"))
            assertEquals("Left", json.getJSONObject("prop").getString("primary_hand"))
            assertEquals(clip, Clip.parse(json))
        }
    }

    @Test fun rejectsInvalidInputsBeforeSaving() {
        val frame = """{"time":0,"poses":{"Left Arm":{"rotation":[0,0,0]}}}"""
        fun parse(frames: String) = Clip.parse(JSONObject("""{"rig":"R6","frames":[$frames]}"""))
        assertThrows(IllegalArgumentException::class.java) { parse(frame.replace("Left Arm", "LeftHand")) }
        assertThrows(IllegalArgumentException::class.java) { parse(frame.replace("[0,0,0]", "[0,0]")) }
        assertThrows(IllegalArgumentException::class.java) { parse(frame.replace("[0,0,0]", "[0,0,\"0\"]")) }
        assertThrows(IllegalArgumentException::class.java) { parse(frame + "," + frame.replace(":0,", ":0.0000001,")) }
        assertThrows(IllegalArgumentException::class.java) { Clip("../unsafe", "R15") }
        assertThrows(IllegalArgumentException::class.java) { Clip("Invalid", "R15", fps = 0) }
        assertThrows(IllegalArgumentException::class.java) { Clip("Invalid", "R6", priority = "Wrong") }
    }

    @Test fun samplesSparseTracksWithoutResettingOtherJoints() {
        val head = Pose(Vec(20f))
        val first = Key(0.0, mapOf("Torso" to Pose(Vec(y = 170f)), "Left Arm" to Pose(Vec(-75f))))
        val middle = Key(0.7, mapOf("Head" to head))
        val last = Key(2.0, mapOf("Torso" to Pose(Vec(y = -170f), Vec(y = 2f)), "Left Arm" to Pose(Vec(165f))))
        val clip = Clip("Test", "R6", listOf(first, middle, last))
        assertEquals(first.poses["Torso"], clip.sample(-1.0)["Torso"])
        assertEquals(last.poses["Torso"], clip.sample(5.0)["Torso"])
        val pose = clip.sample(1.0)
        assertEquals(3, pose.size)
        assertEquals(head, pose["Head"])
        assertEquals(Pose(Vec(y = 180f), Vec(y = 1f)), pose["Torso"])
        assertEquals(Pose(Vec(45f)), pose["Left Arm"])
        assertTrue(Clip("Empty", "R15").sample(0.0).isEmpty())
    }

    @Test fun nativePoseEasingUsesTheOutgoingKey() {
        fun sample(style: String, direction: String, time: Double): Float {
            val a = Key(0.0, mapOf("Head" to Pose()), style = style, direction = direction)
            val b = Key(1.0, mapOf("Head" to Pose(Vec(1f))))
            return Clip("Test", "R15", listOf(a, b)).sample(time).getValue("Head").rotation.x
        }
        assertEquals(0f, sample("Constant", "Out", 0.99), 0f)
        assertEquals(1f, sample("Constant", "Out", 1.0), 0f)
        assertEquals(1f, sample("Constant", "In", 0.01), 0f)
        assertEquals(0f, sample("Constant", "InOut", 0.49), 0f)
        assertEquals(1f, sample("Constant", "InOut", 0.5), 0f)
        assertEquals(0.875f, sample("Cubic", "In", 0.5), 1e-6f)
        assertEquals(0.125f, sample("CubicV2", "Out", 0.5), 1e-6f)
        assertEquals(0.765625f, sample("Bounce", "Out", 0.5), 1e-6f)
        assertTrue(sample("Elastic", "Out", 0.15) > 1f)
    }
}
