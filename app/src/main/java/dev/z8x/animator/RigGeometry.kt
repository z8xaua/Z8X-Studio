package dev.z8x.animator

import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

internal const val VERTEX_FLOATS = 8 // position, normal and classic clothing UV
internal fun vertexBuffer(floats: Int): FloatBuffer =
    ByteBuffer.allocateDirect(floats * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

/** Rows on the 585 × 559 classic clothing template. The front of the rig faces -Z. */
internal class ClothingUV(name: String) {
    val torso = name.endsWith("Torso")
    private val right = name.startsWith("Right")
    private val first = when {
        name == "LowerTorso" -> 96
        name.endsWith("Hand") || name.endsWith("Foot") -> 91
        "Lower" in name -> 52
        else -> 0
    }
    private val last = when {
        name == "UpperTorso" -> 96
        "Upper" in name -> 52
        "Lower" in name && !torso -> 91
        else -> 128
    }

    // Each face samples inside its own island, including the bevels. Internal joint caps
    // extend the adjacent row instead of repeating the top of the shoulder or the sole.
    fun put(out: FloatBuffer, axis: Int, positive: Boolean, x: Float, y: Float, z: Float) {
        val front = if (torso) 231 else if (right) 217 else 308
        val row = if (torso) 74 else 355
        val col = when (axis) {
            0 -> if (positive) {
                if (torso) 165 else if (right) 151 else 506
            } else {
                if (torso) 361 else if (right) 19 else 374
            }
            2 -> if (!positive) front else if (torso) 427 else if (right) 85 else 440
            else -> front
        }
        val u = when (axis) {
            0 -> if (positive) 1f - z else z
            2 -> if (positive) x else 1f - x
            else -> 1f - x
        }
        val v = when {
            axis == 1 && positive && first == 0 -> row - 66f + (1f - z) * 63f
            axis == 1 && !positive && last == 128 -> row + 130f + z * 63f
            else -> row + first + (1f - y) * (last - first - 1)
        }
        val width = if (torso && axis != 0) 128 else 64
        out.put((col + .5f + u * (width - 1)) / 585f).put((v + .5f) / 559f)
    }
}

/** Generate the neutral mannequin in joint space. Box extents are also the tap targets. */
internal class Panel(x: Float, y: Float, z: Float, w: Float, h: Float, d: Float) {
    private val center = floatArrayOf(x, y, z)
    private val half = floatArrayOf(w * .5f, h * .5f, d * .5f)

    fun block(uv: ClothingUV): FloatBuffer {
        val out = vertexBuffer((6 * 6 + 12 * 6 + 8 * 3) * VERTEX_FLOATS)
        val corner = FloatArray(3)
        val normal = FloatArray(3)
        val bevel = min(.055f, half[1] * .25f)
        fun vertex(face: Int) {
            val axis = normal.indices.maxBy { abs(normal[it]) }
            for (i in 0..2) {
                val distance = if (face == i) half[i] else half[i] - bevel
                out.put(center[i] + corner[i] * distance)
            }
            out.put(normal)
            uv.put(out, axis, normal[axis] > 0f, (1 + corner[0]) / 2, (1 + corner[1]) / 2, (1 + corner[2]) / 2)
        }
        // Give each bevel its own face island, avoiding interpolation across the atlas.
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
        out.rewind()
        return out
    }

    /** Smooth turned head with a rounded lip at the crown and chin. */
    fun head(): FloatBuffer {
        val segments = 32
        val bands = 9
        val out = vertexBuffer(segments * bands * 6 * VERTEX_FLOATS)
        val radius = .145f
        fun vertex(i: Int, band: Int) {
            val angle = (i.toFloat() / segments - .5f) * (2 * PI).toFloat()
            val lower = band < 5
            val plane = (if (lower) band - 4 else band - 5) * (PI / 6).toFloat()
            val cap = band == 0 || band == bands
            val radial = if (cap) 0f else cos(plane)
            val vertical = if (cap) (if (lower) -1f else 1f) else sin(plane)
            val r = if (cap) 0f else half[0] - radius * (1f - radial)
            val h = (half[1] - radius) * (if (lower) -1f else 1f) + vertical * radius
            out.put(r * sin(angle)).put(center[1] + h).put(-r * cos(angle))
            out.put(radial * sin(angle)).put(vertical).put(-radial * cos(angle))
            out.put(angle * half[0]).put(h)
        }
        for (i in 0 until segments) for (b in 0 until bands) {
            for (v in quad) vertex(i + (v and 1), b + (v shr 1))
        }
        out.rewind()
        return out
    }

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
        private val signs = floatArrayOf(-1f, 1f)
        private val quad = intArrayOf(0, 1, 2, 2, 1, 3)
    }
}

// Android post-multiplies, matching the export's CFrame.Angles Rx * Ry * Rz.
internal fun FloatArray.rotateXYZ(r: Vec) {
    if (r.x != 0f) Matrix.rotateM(this, 0, r.x, 1f, 0f, 0f)
    if (r.y != 0f) Matrix.rotateM(this, 0, r.y, 0f, 1f, 0f)
    if (r.z != 0f) Matrix.rotateM(this, 0, r.z, 0f, 0f, 1f)
}

internal class RigPart(val name: String, val parent: RigPart?, val pivot: Vec, private val panel: Panel) {
    val world = FloatArray(16)
    val head = name == "Head"
    val shirt = name.endsWith("Torso") || name.endsWith("Arm") || name.endsWith("Hand")
    val pants = name.endsWith("Torso") || name.endsWith("Leg") || name.endsWith("Foot")
    val vertices = if (head) panel.head() else panel.block(ClothingUV(name))

    fun pose(pose: Pose?) {
        if (parent == null) Matrix.setIdentityM(world, 0) else parent.world.copyInto(world)
        val p = pose?.position
        Matrix.translateM(world, 0, pivot.x + (p?.x ?: 0f), pivot.y + (p?.y ?: 0f), pivot.z + (p?.z ?: 0f))
        pose?.let { world.rotateXYZ(it.rotation) }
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
        return panel.hit(origin, direction, padding)
    }
}

/** Keep the animation skeleton separate from the dimensions of its visible blocks. */
internal class RigGeometry(val rig: String) {
    val parts = ArrayList<RigPart>(15)
    val feet = ArrayList<RigPart>(2)
    val chest: RigPart
    val head: RigPart

    private fun part(name: String, parent: RigPart?, offset: Vec, panel: Panel): RigPart =
        RigPart(name, parent, offset, panel).also { parts.add(it) }

    fun pose(poses: Map<String, Pose>) {
        for (part in parts) part.pose(poses[part.name])
    }

    init {
        val classic = rig == "R6"
        val pelvis = if (classic) null else part("LowerTorso", null, Vec(y = 2f),
            Panel(0f, .25f, 0f, 1.91f, .49f, .94f))
        chest = if (classic) part("Torso", null, Vec(y = 3f), Panel(0f, 0f, 0f, 1.96f, 1.97f, .97f))
            else part("UpperTorso", pelvis, Vec(y = .5f), Panel(0f, .75f, 0f, 1.93f, 1.47f, .96f))
        head = part("Head", chest, Vec(y = if (classic) 1f else 1.5f),
            Panel(0f, .515f, 0f, 1.17f, .99f, 1.17f))
        for (sign in floatArrayOf(-1f, 1f)) {
            val side = if (sign < 0) "Left" else "Right"
            if (classic) {
                // Stock R6 Motor6Ds rotate about the torso edges. The blocks are
                // centered half a stud outside (arms) or inside (legs) those pivots.
                part("$side Arm", chest, Vec(sign, .5f), Panel(.5f * sign, -.5f, 0f, .94f, 1.97f, .96f))
                feet += part("$side Leg", chest, Vec(sign, -1f), Panel(-.5f * sign, -1f, 0f, .95f, 2f, .96f))
                continue
            }
            val upper = part(side + "UpperArm", chest, Vec(1.3f * sign, 1.1f),
                Panel(.14f * sign, -.23f, 0f, .90f, 1.21f, .94f))
            val lower = part(side + "LowerArm", upper, Vec(y = -.85f),
                Panel(.14f * sign, -.4f, 0f, .89f, .77f, .93f))
            part(side + "Hand", lower, Vec(y = -.8f),
                Panel(.14f * sign, -.155f, -.015f, .85f, .30f, .88f))
            val thigh = part(side + "UpperLeg", pelvis, Vec(x = .5f * sign),
                Panel(0f, -.50f, 0f, .93f, .97f, .94f))
            val shin = part(side + "LowerLeg", thigh, Vec(y = -1f),
                Panel(0f, -.36f, 0f, .92f, .69f, .92f))
            feet += part(side + "Foot", shin, Vec(y = -1f),
                Panel(0f, .1325f, -.025f, .92f, .265f, .97f))
        }
    }
}
