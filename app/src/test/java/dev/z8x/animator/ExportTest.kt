package dev.z8x.animator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.ZipInputStream

class ExportTest {
    private fun example(rig: String): Clip {
        val part = if (rig == "R6") "Left Arm" else "LeftHand"
        val poses = mapOf(part to Pose(Vec(12f, -5f, 2f), Vec(y = 0.25f)))
        val key = Key(0.21, poses, "Start", listOf(Marker("Fire", "a\"b\\c\n7"), Marker("Reload")), "CubicV2", "Out")
        return Clip("Clip $rig", rig, listOf(key), true, "Action", 60, Prop("Grip", "Left"))
    }

    @Test fun offlineScriptIncludesMetadataEventsSparseAncestorsAndRigAxes() {
        val r6 = luau(example("R6"))
        val r15 = luau(example("R15"))
        assertTrue("[\"Left Arm\"] = \"Torso\"" in r6)
        assertTrue("[\"Left Arm\"] = left" in r6)
        assertTrue("\"EclipsePropPart\", \"Left Arm\"" in r6)
        assertTrue("LeftHand = \"LeftLowerArm\"" in r15)
        assertTrue("\"EclipsePropPart\", \"LeftHand\"" in r15)
        assertFalse("Left Arm" in r15)
        assertFalse("LowerTorso" in r6)
        for (code in listOf(r6, r15)) {
            assertTrue("sequence.Priority = Enum.AnimationPriority[\"Action\"]" in code)
            assertTrue("sequence.Loop = true" in code)
            assertTrue("\"EclipseTimelineEnd\", 13" in code)
            assertTrue("\"EclipsePoseSpace\", \"Canonical\"" in code)
            assertTrue("pose.Weight = 0" in code)
            assertTrue("{12, -5, 2, 0, 0.25, 0}" in code)
            assertTrue("\"CubicV2\", \"Out\"" in code)
            assertTrue("""{"Fire", "a\034b\092c\0107"}, {"Reload", ""}""" in code)
            assertTrue("sequence.Parent = game:GetService(\"ServerStorage\")" in code)
        }
    }

    @Test fun zipContainsExactlyTheSelectedScripts() {
        val clips = listOf(example("R6"), example("R15"))
        ZipInputStream(zipClips(clips).inputStream()).use { zip ->
            for (clip in clips) {
                assertEquals(clip.name + ".luau", zip.nextEntry.name)
                assertEquals(luau(clip), zip.readBytes().toString(Charsets.UTF_8))
            }
            assertNull(zip.nextEntry)
        }
    }

    @Test fun scriptUsesRigSpecificPartNamesAndPreservesMicroseconds() {
        for (rig in listOf("R6", "R15")) {
            val clip = example(rig)
            val key = clip.frames.single().copy(time = .000001, style = "Elastic", direction = "InOut")
            val script = luau(clip.copy(frames = listOf(key)))
            assertTrue("""addFrame(0.000001, "Start", "Elastic", "InOut"""" in script)
            assertTrue("pose.Name = part" in script)
            assertTrue("pose.EasingDirection = Enum.PoseEasingDirection[direction]" in script)
            assertTrue("pose.EasingStyle = Enum.PoseEasingStyle[style]" in script)
            if (rig == "R6") {
                assertTrue("""Torso = "HumanoidRootPart", -- RootJoint""" in script)
                assertTrue("""["Right Arm"] = "Torso", -- Right Shoulder""" in script)
                assertTrue("""["Left Leg"] = "Torso", -- Left Hip""" in script)
            } else {
                assertTrue("""LowerTorso = "HumanoidRootPart", -- Root""" in script)
                assertTrue("""RightHand = "RightLowerArm", -- RightWrist""" in script)
                assertTrue("""LeftFoot = "LeftLowerLeg", -- LeftAnkle""" in script)
            }
        }
    }

    @Test fun noEmptyOrAmbiguousExports() {
        val clip = example("R6")
        assertThrows(IllegalArgumentException::class.java) { luau(clip.copy(frames = emptyList())) }
        assertThrows(IllegalArgumentException::class.java) { zipClips(emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { zipClips(listOf(clip, clip)) }
    }
}
