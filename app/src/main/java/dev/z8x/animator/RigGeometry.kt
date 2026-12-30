package dev.z8x.animator

import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private const val SHELL = 0xE8EFF6
private const val ALLOY = 0x96ACC2
private const val DARK = 0x304159
private const val JOINT = 0x1A2535
private const val GLASS = 0x0A1625
private const val CYAN = 0x40E8FC

internal const val VERTEX_FLOATS = 10 // xyz, normal, sRGB and emissive fraction
internal fun vertexBuffer(floats: Int): FloatBuffer =
    ByteBuffer.allocateDirect(floats * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

/** Each panel is a solid with six faces, twelve edge bevels and eight corner caps. */
internal class Panel(
    x: Float, y: Float, z: Float, w: Float, h: Float, d: Float,
    private val paint: Int, bevel: Float = .078f,
) {
    private val center = floatArrayOf(x, y, z)
    private val half = floatArrayOf(w * .5f, h * .5f, d * .5f)
    private val radius = min(bevel, minOf(w, h, d) * .34f)

    fun write(out: FloatBuffer) {
        val corner = FloatArray(3)
        val normal = FloatArray(3)
        fun vertex(face: Int) {
            for (i in 0..2) {
                val distance = if (face == i) half[i] else half[i] - radius
                out.put(center[i] + corner[i] * distance)
            }
            out.put(normal)
            out.put((paint shr 16) / 255f).put((paint shr 8 and 255) / 255f).put((paint and 255) / 255f)
            out.put(if (paint == CYAN) 1f else 0f)
        }
        // For each axis, build its two flat faces and the four bevels parallel to it.
        for (a in 0..2) {
            val b = (a + 1) % 3
            val c = (a + 2) % 3
            for (s in signs) {
                normal.fill(0f)
                normal[a] = s
                corner[a] = s
                for (v in quad) {
                    corner[b] = signs[v and 1]
                    corner[c] = signs[v shr 1]
                    vertex(a)
                }
                for (t in signs) {
                    normal[a] = 0f
                    normal[b] = s
                    normal[c] = t
                    corner[b] = s
                    corner[c] = t
                    for (v in quad) {
                        corner[a] = signs[v and 1]
                        vertex(if (v < 2) b else c)
                    }
                }
            }
        }
        for (s in signs) for (t in signs) for (u in signs) {
            corner[0] = s
            corner[1] = t
            corner[2] = u
            corner.copyInto(normal)
            for (i in 0..2) vertex(i)
        }
    }

    /** Slab intersection in joint space. Keep the closest visible hit under a tap. */
    fun hit(origin: FloatArray, direction: FloatArray, padding: Float): Float {
        var near = 0f
        var far = Float.POSITIVE_INFINITY
        for (i in 0..2) {
            val offset = center[i] - origin[i]
            val extent = half[i] + padding
            if (abs(direction[i]) < .000001f) {
                if (abs(offset) > extent) return Float.POSITIVE_INFINITY
            } else {
                val a = (offset - extent) / direction[i]
                val b = (offset + extent) / direction[i]
                near = max(near, min(a, b))
                far = min(far, max(a, b))
                if (near > far) return Float.POSITIVE_INFINITY
            }
        }
        return near
    }

    companion object {
        const val VERTICES = 6 * 6 + 12 * 6 + 8 * 3
        private val signs = floatArrayOf(-1f, 1f)
        private val quad = intArrayOf(0, 1, 2, 2, 1, 3)
    }
}

internal class RigPart(
    val name: String, private val parent: RigPart?, private val pivot: Vec,
    private vararg val panels: Panel,
) {
    val world = FloatArray(16)
    val vertices = vertexBuffer(panels.size * Panel.VERTICES * VERTEX_FLOATS).also { buffer ->
        for (panel in panels) panel.write(buffer)
        buffer.rewind()
    }

    fun pose(pose: Pose?) {
        if (parent == null) Matrix.setIdentityM(world, 0) else parent.world.copyInto(world)
        val p = pose?.position
        Matrix.translateM(world, 0, pivot.x + (p?.x ?: 0f), pivot.y + (p?.y ?: 0f), pivot.z + (p?.z ?: 0f))
        // Android post-multiplies, matching the bridge's CFrame.Angles Rx * Ry * Rz.
        val r = pose?.rotation ?: return
        if (r.x != 0f) Matrix.rotateM(world, 0, r.x, 1f, 0f, 0f)
        if (r.y != 0f) Matrix.rotateM(world, 0, r.y, 0f, 1f, 0f)
        if (r.z != 0f) Matrix.rotateM(world, 0, r.z, 0f, 0f, 1f)
    }

    fun hit(eye: FloatArray, ray: FloatArray, padding: Float): Float {
        // Rigid transforms only, so the inverse rotation is the transpose.
        val origin = FloatArray(3)
        val direction = FloatArray(3)
        for (axis in 0..2) for (i in 0..2) {
            val element = world[axis * 4 + i]
            origin[axis] += element * (eye[i] - world[12 + i])
            direction[axis] += element * ray[i]
        }
        return panels.minOf { it.hit(origin, direction, padding) }
    }
}

/** Pivots and link lengths use unscaled studs. */
internal class RigGeometry(val rig: String) {
    val parts = ArrayList<RigPart>(15)
    val feet = ArrayList<RigPart>(2)

    private fun part(name: String, parent: RigPart?, offset: Vec, vararg panels: Panel): RigPart =
        RigPart(name, parent, offset, *panels).also { parts.add(it) }

    init {
        val classic = rig == "R6"
        val pelvis = if (classic) null else part("LowerTorso", null, Vec(y = 2f),
            Panel(0f, .23f, 0f, 1.69f, .55f, .88f, DARK),
            Panel(0f, .31f, -.45f, 1.39f, .25f, .09f, ALLOY),
            Panel(0f, .31f, -.51f, .37f, .19f, .06f, JOINT),
            Panel(0f, .31f, -.545f, .20f, .052f, .025f, CYAN))
        val y = if (classic) 0f else .5f
        val chest = part(if (classic) "Torso" else "UpperTorso", pelvis, Vec(y = if (classic) 3f else .5f),
            Panel(0f, if (classic) 0f else .75f, 0f, if (classic) 1.93f else 1.76f,
                if (classic) 1.94f else 1.43f, .93f, SHELL, .115f),
            Panel(0f, y + .43f, -.46f, 1.43f, .49f, .11f, DARK),
            Panel(0f, y + .43f, -.523f, .76f, .074f, .037f, CYAN),
            Panel(0f, y - .025f, .46f, 1.27f, .29f, .12f, DARK),
            Panel(0f, y - .025f, .528f, .48f, .06f, .037f, CYAN))
        part("Head", chest, Vec(y = y + 1f),
            Panel(0f, .05f, 0f, .61f, .24f, .59f, JOINT),
            Panel(0f, .56f, 0f, 1.22f, .94f, 1.01f, SHELL, .15f),
            Panel(0f, .55f, -.473f, 1.085f, .495f, .225f, GLASS, .11f),
            Panel(-.214f, .55f, -.594f, .093f, .20f, .046f, CYAN),
            Panel(.214f, .55f, -.594f, .093f, .20f, .046f, CYAN),
            Panel(-.604f, .535f, 0f, .09f, .35f, .38f, DARK),
            Panel(.604f, .535f, 0f, .09f, .35f, .38f, DARK))
        for (sign in floatArrayOf(-1f, 1f)) {
            val side = if (sign < 0) "Left" else "Right"
            if (classic) {
                part("$side Arm", chest, Vec(1.5f * sign, .6f),
                    Panel(0f, -.6f, 0f, .93f, 1.96f, .94f, SHELL),
                    Panel(0f, -1.16f, 0f, .95f, .19f, .96f, DARK),
                    Panel(0f, -1.16f, -.484f, .44f, .06f, .035f, CYAN))
                feet += part("$side Leg", chest, Vec(.5f * sign, -1f),
                    Panel(0f, -.98f, 0f, .93f, 1.9f, .95f, ALLOY),
                    Panel(0f, -1.82f, 0f, .95f, .36f, .99f, DARK))
                continue
            }
            val upper = part(side + "UpperArm", chest, Vec(1.3f * sign, 1.1f),
                Panel(-.17f * sign, .02f, 0f, .59f, .52f, .55f, JOINT),
                Panel(0f, -.223f, 0f, .72f, 1.125f, .8f, SHELL),
                Panel(.354f * sign, .02f, 0f, .06f, .15f, .48f, DARK),
                Panel(.388f * sign, .02f, 0f, .024f, .056f, .30f, CYAN))
            val lower = part(side + "LowerArm", upper, Vec(y = -.85f),
                Panel(0f, -.01f, 0f, .55f, .4f, .59f, JOINT),
                Panel(0f, -.4f, 0f, .675f, .69f, .74f, ALLOY),
                Panel(0f, -.62f, -.37f, .37f, .056f, .045f, CYAN))
            part(side + "Hand", lower, Vec(y = -.8f),
                Panel(0f, .02f, 0f, .45f, .3f, .51f, JOINT),
                Panel(0f, -.155f, -.026f, .6f, .385f, .68f, SHELL))
            val thigh = part(side + "UpperLeg", pelvis, Vec(x = .5f * sign),
                Panel(0f, .01f, 0f, .62f, .34f, .63f, JOINT),
                Panel(0f, -.5f, 0f, .815f, .91f, .84f, ALLOY))
            val shin = part(side + "LowerLeg", thigh, Vec(y = -1f),
                Panel(0f, -.015f, 0f, .645f, .4f, .69f, JOINT),
                Panel(0f, -.417f, 0f, .77f, .72f, .78f, SHELL),
                Panel(0f, -.063f, -.379f, .52f, .25f, .115f, DARK))
            feet += part(side + "Foot", shin, Vec(y = -1f),
                Panel(0f, .224f, 0f, .58f, .24f, .59f, JOINT),
                Panel(0f, .145f, -.035f, .76f, .29f, .992f, DARK),
                Panel(0f, .135f, -.534f, .41f, .054f, .035f, CYAN))
        }
    }
}
