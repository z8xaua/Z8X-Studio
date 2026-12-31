package dev.z8x.animator

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

class PropMeshTest {
    @Test fun r6GripStartsAtArmEndAndKeepsTheEditableOffset() {
        val right = Prop("Tool", "Right", position = Vec(.25f, .75f, -.5f))
        val left = right.copy(primaryHand = "Left")
        assertEquals("Right Arm", right.attachmentPart("R6"))
        assertEquals("Left Arm", left.attachmentPart("R6"))
        assertEquals(Vec(.75f, -.75f, -.5f), right.previewOffset("R6"))
        assertEquals(Vec(-.25f, -.75f, -.5f), left.previewOffset("R6"))
        assertEquals(Vec(.5f, -1.5f, 0f), Prop("Weapon").previewOffset("R6"))
        assertEquals("RightHand", right.attachmentPart("R15"))
        assertEquals("LeftHand", left.attachmentPart("R15"))
        assertEquals(right.position, right.previewOffset("R15"))
        assertEquals(left.position, left.previewOffset("R15"))
    }

    private val square = """
        v 0 1 2 1 0 0
        v 2 1 2 0 1 0
        v 2 3 2 0 0 1
        v 0 3 2
        vn 0 0 2
    """.trimIndent() + "\n"

    @Test fun objSupportsQuadsNegativeIndicesAndColors() {
        val bytes = (square + "f -4/1/1 -3//1 -2/2 -1 # front\n").toByteArray()
        val data = readProp(bytes).vertices
        assertTrue(data.isDirect)
        assertEquals(ByteOrder.nativeOrder(), data.order())
        assertEquals(54, data.remaining())
        val vertex = FloatArray(9)
        data.get(vertex)
        assertArrayEquals(floatArrayOf(-.5f, -.5f, 0f, 0f, 0f, 1f, 1f, 0f, 0f), vertex, .0001f)
        assertEquals(1f, data[5 * 9 + 5], .0001f)
    }

    @Test fun invalidAndEmptyFilesFail() {
        for (text in listOf("", "html", square + "f 0 2 3", square + "f 1 1 1", square + "f 1 2 9",
            square + "f 1//1 3//2 4//1", square + "v NaN 1 0")) {
            assertTrue(text, runCatching { readProp(text.toByteArray()) }.isFailure)
        }
        assertThrows(IllegalArgumentException::class.java) { readProp(ByteArray(PROP_BYTES + 1)) }
    }

    // GLB containing both interleaved positions/normals and an offset index view.
    private fun glb(edit: (String) -> String = { it }): ByteArray {
        val json = edit("""{
          "asset":{"version":"2.0"}, "scene":0, "scenes":[{"nodes":[0]}],
          "nodes":[{"children":[1],"rotation":[0,0,0.70710678,0.70710678]},
            {"mesh":0,"matrix":[2,0,0,0, 0,1,0,0, 0,0,1,0, 10,12,0,1]}],
          "meshes":[{"primitives":[{"attributes":{"POSITION":0,"NORMAL":1},"indices":2,"material":0}]}],
          "materials":[{"pbrMetallicRoughness":{"baseColorFactor":[0.5,0,1,1]}}],
          "buffers":[{"byteLength":80}],
          "bufferViews":[{"buffer":0,"byteLength":72,"byteStride":24},
            {"buffer":0,"byteOffset":72,"byteLength":8}],
          "accessors":[{"bufferView":0,"componentType":5126,"count":3,"type":"VEC3"},
            {"bufferView":0,"byteOffset":12,"componentType":5126,"count":3,"type":"VEC3"},
            {"bufferView":1,"byteOffset":2,"componentType":5123,"count":3,"type":"SCALAR"}]
        }""")
        val padded = json.padEnd((json.length + 3) / 4 * 4).toByteArray()
        val b = ByteBuffer.allocate(28 + padded.size + 80).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0x46546c67).putInt(2).putInt(b.capacity())
        b.putInt(padded.size).putInt(0x4e4f534a).put(padded).putInt(80).putInt(0x004e4942)
        for ((x, y) in listOf(0f to 0f, 1f to 0f, 0f to 1f)) {
            b.putFloat(x).putFloat(y).putFloat(0f).putFloat(1f).putFloat(1f).putFloat(0f)
        }
        b.putShort(42).putShort(0).putShort(1).putShort(2)
        return b.array()
    }

    @Test fun glbAppliesParentAndChildMatricesAndNormalTransform() {
        val v = readProp(glb()).vertices
        assertEquals(27, v.remaining())
        val values = FloatArray(9)
        v.get(values)
        assertArrayEquals(floatArrayOf(.25f, -.5f, 0f, -2f / sqrt(5f), 1f / sqrt(5f), 0f,
            .735357f, 0f, 1f), values, .0001f)
        assertEquals(.5f, v[10], .0001f)
        assertEquals(-.25f, v[18], .0001f)
    }

    @Test fun glbRejectsInvalidViewsCyclesAndTruncatedPayloads() {
        val invalid = listOf(glb().dropLast(1).toByteArray(),
            glb { it.replace("\"byteOffset\":72", "\"byteOffset\":2147483647") },
            glb { it.replace("\"children\":[1]", "\"children\":[0]") },
            glb { it.replace("\"byteStride\":24", "\"byteStride\":10") },
            glb().apply { this[lastIndex] = 1 })
        for (bad in invalid) assertTrue(runCatching { readProp(bad) }.isFailure)
    }
}
