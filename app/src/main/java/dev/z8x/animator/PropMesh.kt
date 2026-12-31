package dev.z8x.animator

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

/** Triangle list in hand-local space. Each vertex has XYZ, normal XYZ and sRGB. */
internal class PropMesh(val vertices: FloatBuffer)
internal data class PropAttachment(val mesh: PropMesh, val grip: Prop, val scale: Float)

internal fun Prop.attachmentPart(rig: String) = primaryHand + if (rig == "R6") " Arm" else "Hand"

/** The R6 transform starts at the shoulder. Its grip is at the end of the single arm.
 * Keep the stored offset relative to that grip so a cached model works on either rig. */
internal fun Prop.previewOffset(rig: String): Vec = if (rig == "R6") {
    Vec(position.x + if (primaryHand == "Right") .5f else -.5f, position.y - 1.5f, position.z)
} else position

internal const val PROP_BYTES = 8 * 1024 * 1024
private const val MAX_TRIANGLES = 80_000
private const val GLB_MAGIC = 0x46546c67

/** Read self-contained geometry only. Never resolve a URI or a path supplied by a model. */
internal fun readProp(bytes: ByteArray): PropMesh {
    require(bytes.size in 1..PROP_BYTES) { "Choose a nonempty GLB or OBJ up to 8 MiB." }
    val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val mesh = Triangles()
    if (bytes.size >= 4 && input.getInt(0) == GLB_MAGIC) loadGlb(input, mesh)
    else loadObj(bytes, mesh)
    return mesh.finish()
}

private data class V(val x: Float, val y: Float, val z: Float) {
    operator fun plus(v: V) = V(x + v.x, y + v.y, z + v.z)
    operator fun minus(v: V) = V(x - v.x, y - v.y, z - v.z)
    operator fun times(k: Float) = V(x * k, y * k, z * k)
    fun cross(v: V) = V(y * v.z - z * v.y, z * v.x - x * v.z, x * v.y - y * v.x)
    fun unit(): V? {
        val length = sqrt(x * x + y * y + z * z)
        return if (length > 0 && length.isFinite()) this * (1 / length) else null
    }
}

private val grey = V(.46f, .5f, .56f)
private data class Vertex(val point: V, val normal: V?, val color: V)

private class Triangles {
    private var values = FloatArray(27 * 256)
    private var used = 0
    private var faces = 0
    private val min = FloatArray(3) { Float.POSITIVE_INFINITY }
    private val max = FloatArray(3) { Float.NEGATIVE_INFINITY }

    fun add(a: Vertex, b: Vertex, c: Vertex) {
        require(++faces <= MAX_TRIANGLES) { "Choose a prop with at most 80,000 triangles." }
        val normal = (b.point - a.point).cross(c.point - a.point).unit() ?: return
        if (used + 27 > values.size) values = values.copyOf(minOf(values.size * 2, 27 * MAX_TRIANGLES))
        fun emit(vertex: Vertex) {
            val p = vertex.point
            val n = vertex.normal?.unit() ?: normal
            val color = vertex.color
            values[used] = p.x
            values[used + 1] = p.y
            values[used + 2] = p.z
            for (i in 0..2) {
                val v = values[used + i]
                require(abs(v) <= 1e9f) { "Invalid prop coordinates." }
                min[i] = minOf(min[i], v)
                max[i] = maxOf(max[i], v)
            }
            used += 3
            values[used++] = n.x
            values[used++] = n.y
            values[used++] = n.z
            values[used++] = color.x
            values[used++] = color.y
            values[used++] = color.z
        }
        emit(a)
        emit(b)
        emit(c)
    }

    fun finish(): PropMesh {
        require(used > 0) { "No visible triangles found. Choose an OBJ or uncompressed GLB." }
        // The largest dimension is one stud, so the size control works across source units.
        val span = (0..2).maxOf { max[it] - min[it] }
        for (i in 0..2) {
            val center = (min[i] + max[i]) * .5f
            for (j in i until used step 9) values[j] = (values[j] - center) / span
        }
        val data = ByteBuffer.allocateDirect(used * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        data.put(values, 0, used)
        data.rewind()
        return PropMesh(data)
    }
}

/** OBJ faces accept v, v/vt, v//vn and v/vt/vn, including relative indices. */
private fun loadObj(bytes: ByteArray, mesh: Triangles) {
    val points = ArrayList<V>()
    val colors = ArrayList<V?>()
    val normals = ArrayList<V>()
    fun List<V>.index(s: String): Int {
        val raw = s.toInt()
        val i = if (raw < 0) size + raw else raw - 1
        require(i in indices) { "Invalid OBJ vertex reference." }
        return i
    }
    fun vertex(s: String): Vertex {
        val index = points.index(s.substringBefore('/'))
        val n = s.substringAfter('/', "").substringAfter('/', "")
        val normal = if (n.isEmpty()) null else normals[normals.index(n)]
        return Vertex(points[index], normal, colors[index] ?: grey)
    }
    val spaces = Regex("\\s+")
    bytes.inputStream().bufferedReader().useLines { lines ->
        for (raw in lines) {
            require(raw.length <= 65536) { "OBJ line is too long." }
            val line = raw.substringBefore('#').trim().removePrefix("\uFEFF")
            if (line.isEmpty() || line[0] !in "vf") continue
            val tokens = line.split(spaces)
            fun vec(i: Int): V {
                fun value(j: Int) = tokens[j].toFloat().also { require(it.isFinite()) { "Invalid OBJ number." } }
                return V(value(i), value(i + 1), value(i + 2))
            }
            when (tokens[0]) {
                "v", "vn" -> {
                    require(tokens.size >= 4 && points.size + normals.size < MAX_TRIANGLES * 6) {
                        "Invalid or oversized OBJ vertex list."
                    }
                    if (tokens[0] == "vn") normals.add(vec(1)) else {
                        points.add(vec(1))
                        colors.add(if (tokens.size >= 7) vec(4).let {
                            V(it.x.coerceIn(0f, 1f), it.y.coerceIn(0f, 1f), it.z.coerceIn(0f, 1f))
                        } else null)
                    }
                }
                "f" -> {
                    require(tokens.size >= 4) { "OBJ face needs three vertices." }
                    val first = vertex(tokens[1])
                    var previous = vertex(tokens[2])
                    for (i in 3 until tokens.size) {
                        val next = vertex(tokens[i])
                        mesh.add(first, previous, next)
                        previous = next
                    }
                }
            }
        }
    }
}

private fun JSONArray.number(i: Int) = getDouble(i).toFloat().also { require(it.isFinite()) }
private fun JSONArray.xyz(i: Int = 0) = V(number(i), number(i + 1), number(i + 2))

/** Affine transform with column vectors, matching glTF's column-major node matrices. */
private class Basis(
    val x: V = V(1f, 0f, 0f), val y: V = V(0f, 1f, 0f), val z: V = V(0f, 0f, 1f),
    val origin: V = V(0f, 0f, 0f),
) {
    private val nx = y.cross(z)
    private val ny = z.cross(x)
    private val nz = x.cross(y)
    val mirrored = x.x * nx.x + x.y * nx.y + x.z * nx.z < 0
    private fun rotate(p: V) = x * p.x + y * p.y + z * p.z
    fun point(p: V) = origin + rotate(p)
    // Inverse transpose up to a positive scalar, normalized when the triangle is written.
    fun normal(n: V) = (nx * n.x + ny * n.y + nz * n.z) * if (mirrored) -1f else 1f
    fun child(node: JSONObject): Basis {
        node.optJSONArray("matrix")?.let {
            require(it.length() == 16)
            return Basis(rotate(it.xyz()), rotate(it.xyz(4)), rotate(it.xyz(8)), point(it.xyz(12)))
        }
        val offset = node.optJSONArray("translation")?.xyz() ?: V(0f, 0f, 0f)
        val s = node.optJSONArray("scale")?.xyz() ?: V(1f, 1f, 1f)
        val q = node.optJSONArray("rotation")
        val axis = q?.xyz() ?: V(0f, 0f, 0f)
        val w = q?.number(3) ?: 1f
        fun apply(p: V) = rotate(p + axis.cross(p * w + axis.cross(p)) * 2f)
        return Basis(apply(V(s.x, 0f, 0f)), apply(V(0f, s.y, 0f)), apply(V(0f, 0f, s.z)), point(offset))
    }
}

private fun loadGlb(input: ByteBuffer, mesh: Triangles) {
    require(input.capacity() >= 28 && input.getInt(4) == 2 && input.getInt(8) == input.capacity()) {
        "Choose a complete GLB 2.0 model."
    }
    input.position(12)
    fun chunk(type: Int): Int {
        val size = input.int
        require(input.int == type && size in 1..input.remaining() && size % 4 == 0) { "Invalid GLB chunk." }
        return size
    }
    val jsonSize = chunk(0x4E4F534A)
    require(jsonSize <= 1024 * 1024) { "GLB metadata exceeds 1 MiB." }
    val doc = JSONObject(String(input.array(), input.position(), jsonSize, Charsets.UTF_8))
    input.position(input.position() + jsonSize)
    val binarySize = chunk(0x004E4942)
    val buffer = doc.getJSONArray("buffers").getJSONObject(0)
    val length = buffer.getInt("byteLength")
    require(!buffer.has("uri") && length in 1..binarySize) { "Choose a GLB with embedded mesh data." }
    input.limit(input.position() + length)
    Glb(doc, input.slice().order(ByteOrder.LITTLE_ENDIAN), mesh).read()
}

private class Glb(private val doc: JSONObject, private val bin: ByteBuffer, private val triangles: Triangles) {
    private val meshes = doc.getJSONArray("meshes")
    private var parts = 0

    private inner class Accessor(index: Int, kind: String) {
        val count: Int
        private val start: Int
        private val stride: Int
        private val component: Int

        init {
            val a = doc.getJSONArray("accessors").getJSONObject(index)
            require(!a.has("sparse") && a.has("bufferView")) { "Export dense, uncompressed GLB geometry." }
            val view = doc.getJSONArray("bufferViews").getJSONObject(a.getInt("bufferView"))
            require(view.getInt("buffer") == 0 && a.getString("type") == kind)
            component = a.getInt("componentType")
            val width = if (kind == "VEC3") {
                require(component == 5126) { "Use float GLB positions and normals." }
                12
            } else when (component) {
                5121 -> 1
                5123 -> 2
                5125 -> 4
                else -> error("Unsupported GLB index format.")
            }
            val base = view.optInt("byteOffset", 0)
            val size = view.getInt("byteLength")
            val offset = a.optInt("byteOffset", 0)
            count = a.getInt("count")
            stride = view.optInt("byteStride", width)
            require(base >= 0 && size > 0 && base.toLong() + size <= bin.limit() && offset >= 0 &&
                count in 1..MAX_TRIANGLES * 3 && stride in width..252 &&
                offset.toLong() + (count - 1L) * stride + width <= size) { "Invalid or oversized GLB accessor." }
            start = base + offset
        }

        fun index(i: Int): Int = when (component) {
            5121 -> bin.get(start + i * stride).toInt() and 255
            5123 -> bin.getShort(start + i * stride).toInt() and 65535
            else -> bin.getInt(start + i * stride)
        }

        fun vec(i: Int): V {
            require(i in 0 until count) { "GLB index exceeds vertex count." }
            val at = start + i * stride
            return V(bin.getFloat(at), bin.getFloat(at + 4), bin.getFloat(at + 8)).also {
                require(it.x.isFinite() && it.y.isFinite() && it.z.isFinite()) { "Invalid GLB coordinates." }
            }
        }
    }

    private fun paint(primitive: JSONObject): V {
        if (!primitive.has("material")) return grey
        val color = doc.getJSONArray("materials").getJSONObject(primitive.getInt("material"))
            .optJSONObject("pbrMetallicRoughness")?.optJSONArray("baseColorFactor") ?: return grey
        fun srgb(i: Int) = color.number(i).coerceIn(0f, 1f).let {
            if (it < .0031308f) 12.92f * it else 1.055f * it.pow(1 / 2.4f) - .055f
        }
        return V(srgb(0), srgb(1), srgb(2))
    }

    private fun draw(index: Int, transform: Basis) {
        val primitives = meshes.getJSONObject(index).getJSONArray("primitives")
        parts += primitives.length()
        require(parts <= 16384) { "Too many GLB primitives." }
        for (i in 0 until primitives.length()) {
            val p = primitives.getJSONObject(i)
            val mode = p.optInt("mode", 4)
            if (mode !in 4..6) continue
            val attributes = p.getJSONObject("attributes")
            val positions = Accessor(attributes.getInt("POSITION"), "VEC3")
            val normals = if (attributes.has("NORMAL")) Accessor(attributes.getInt("NORMAL"), "VEC3") else null
            val indices = if (p.has("indices")) Accessor(p.getInt("indices"), "SCALAR") else null
            val color = paint(p)
            fun vertex(at: Int): Vertex {
                val n = indices?.index(at) ?: at
                return Vertex(transform.point(positions.vec(n)), normals?.let { transform.normal(it.vec(n)) }, color)
            }
            val count = indices?.count ?: positions.count
            require(count >= 3 && (mode != 4 || count % 3 == 0)) { "Incomplete GLB faces." }
            for (end in 2 until count step (if (mode == 4) 3 else 1)) {
                val a = vertex(if (mode == 6) 0 else end - 2)
                val b = vertex(end - 1)
                val c = vertex(end)
                if (transform.mirrored != (mode == 5 && end % 2 == 1)) triangles.add(b, a, c)
                else triangles.add(a, b, c)
            }
        }
    }

    fun read() {
        val nodes = doc.optJSONArray("nodes")
        if (nodes == null) {
            for (i in 0 until meshes.length()) draw(i, Basis())
            return
        }
        require(nodes.length() <= 4096) { "Too many GLB nodes." }
        val visited = BooleanArray(nodes.length())
        fun visit(index: Int, parent: Basis, depth: Int) {
            require(depth <= 64 && index in visited.indices && !visited[index]) { "Invalid GLB node hierarchy." }
            visited[index] = true
            val node = nodes.getJSONObject(index)
            val transform = parent.child(node)
            if (node.has("mesh")) draw(node.getInt("mesh"), transform)
            val children = node.optJSONArray("children") ?: return
            for (i in 0 until children.length()) visit(children.getInt(i), transform, depth + 1)
        }
        val scenes = doc.optJSONArray("scenes")
        if (scenes != null) {
            val roots = scenes.getJSONObject(doc.optInt("scene", 0)).getJSONArray("nodes")
            for (i in 0 until roots.length()) visit(roots.getInt(i), Basis(), 0)
        } else {
            val children = mutableSetOf<Int>()
            for (i in visited.indices) {
                val list = nodes.getJSONObject(i).optJSONArray("children") ?: continue
                for (j in 0 until list.length()) children.add(list.getInt(j))
            }
            for (i in visited.indices) if (i !in children) visit(i, Basis(), 0)
            require(visited.all { it }) { "Invalid GLB node hierarchy." }
        }
    }
}
