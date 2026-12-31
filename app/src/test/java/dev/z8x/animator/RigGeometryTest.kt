package dev.z8x.animator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RigGeometryTest {
    @Test fun classicRigUsesMotorPivotsAndWholeClothingPanels() {
        val model = RigGeometry("R6")
        val byName = model.parts.associateBy { it.name }
        assertEquals(6, model.parts.size)
        assertEquals(parents("R6"), byName.mapValues { it.value.parent?.name ?: "HumanoidRootPart" })
        assertEquals(Vec(y = 3f), model.chest.pivot)
        assertEquals(Vec(y = 1f), model.head.pivot)
        for ((side, sign) in listOf("Left" to -1f, "Right" to 1f)) {
            val arm = byName.getValue("$side Arm")
            val leg = byName.getValue("$side Leg")
            assertEquals(Vec(sign, .5f), arm.pivot)
            assertEquals(Vec(sign, -1f), leg.pivot)
            assertTrue(arm.shirt && !arm.pants && leg.pants && !leg.shirt)
            for (part in listOf(arm, leg, model.chest)) {
                val uv = vertexBuffer(4)
                val atlas = ClothingUV(part.name)
                atlas.put(uv, 2, false, 0f, 1f, 0f)
                atlas.put(uv, 2, false, 0f, 0f, 0f)
                assertEquals(127, (uv[3] * 559).toInt() - (uv[1] * 559).toInt())
            }
        }
    }

    @Test fun blockMannequinKeepsTheAnimationSkeleton() {
        val model = RigGeometry("R15")
        val byName = model.parts.associateBy { it.name }
        assertEquals(15, model.parts.size)
        assertEquals(joints("R15").toSet(), byName.keys)
        assertEquals(parents("R15"), byName.mapValues { it.value.parent?.name ?: "HumanoidRootPart" })
        assertEquals(Vec(y = 2f), byName.getValue("LowerTorso").pivot)
        assertEquals(Vec(y = .5f), model.chest.pivot)
        assertEquals(Vec(y = 1.5f), model.head.pivot)
        for ((side, sign) in listOf("Left" to -1f, "Right" to 1f)) {
            fun pivot(suffix: String) = byName.getValue(side + suffix).pivot
            assertEquals(Vec(1.3f * sign, 1.1f), pivot("UpperArm"))
            assertEquals(Vec(y = -.85f), pivot("LowerArm"))
            assertEquals(Vec(y = -.8f), pivot("Hand"))
            assertEquals(Vec(x = .5f * sign), pivot("UpperLeg"))
            assertEquals(Vec(y = -1f), pivot("LowerLeg"))
            assertEquals(Vec(y = -1f), pivot("Foot"))
        }
    }

    @Test fun clothingUsesDistinctUnmirroredAtlasRegionsAndRespectsJointRows() {
        fun sample(part: String, top: Boolean, right: Boolean = false): Pair<Int, Int> {
            val uv = vertexBuffer(2)
            ClothingUV(part).put(uv, 2, false, if (right) 1f else 0f, if (top) 1f else 0f, 0f)
            return (uv[0] * 585).toInt() to (uv[1] * 559).toInt()
        }
        assertEquals(231 to 74, sample("UpperTorso", true, true))
        assertEquals(358 to 169, sample("UpperTorso", false))
        assertEquals(358 to 170, sample("LowerTorso", true))
        assertEquals(217 to 355, sample("RightUpperArm", true, true))
        assertEquals(371 to 407, sample("LeftLowerArm", true))
        assertEquals(280 to 446, sample("RightHand", true))
        assertEquals(308 to 482, sample("LeftFoot", false, true))
    }

    @Test fun triangleBuffersAreCompleteAndUvCoordinatesStayInBounds() {
        for (model in listOf(RigGeometry("R15"), RigGeometry("R6"))) {
            for (part in model.parts) {
                val mesh = part.vertices
                assertTrue(mesh.isDirect)
                assertEquals(0, mesh.position())
                assertEquals(0, mesh.capacity() % (3 * VERTEX_FLOATS))
                for (offset in 0 until mesh.capacity() step VERTEX_FLOATS) {
                    assertTrue((0..7).all { mesh[offset + it].isFinite() })
                    assertTrue((3..5).any { mesh[offset + it] != 0f })
                    if (!part.head) assertTrue((6..7).all { mesh[offset + it] in 0f..1f })
                }
            }
            assertEquals(2, model.feet.size)
        }
    }
}
