package dev.z8x.animator

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.round

// A KeyframeSequence Pose is named after Motor6D.Part1. The joint's own name
// is displayed in the picker and documented alongside the exported hierarchy.
internal data class Motor(val parent: String, val name: String)

private val classic = linkedMapOf(
    "Torso" to Motor("HumanoidRootPart", "RootJoint"),
    "Head" to Motor("Torso", "Neck"),
    "Left Arm" to Motor("Torso", "Left Shoulder"),
    "Right Arm" to Motor("Torso", "Right Shoulder"),
    "Left Leg" to Motor("Torso", "Left Hip"),
    "Right Leg" to Motor("Torso", "Right Hip"),
)
private val articulated = linkedMapOf(
    "LowerTorso" to Motor("HumanoidRootPart", "Root"),
    "UpperTorso" to Motor("LowerTorso", "Waist"),
    "Head" to Motor("UpperTorso", "Neck"),
    "LeftUpperArm" to Motor("UpperTorso", "LeftShoulder"),
    "LeftLowerArm" to Motor("LeftUpperArm", "LeftElbow"),
    "LeftHand" to Motor("LeftLowerArm", "LeftWrist"),
    "RightUpperArm" to Motor("UpperTorso", "RightShoulder"),
    "RightLowerArm" to Motor("RightUpperArm", "RightElbow"),
    "RightHand" to Motor("RightLowerArm", "RightWrist"),
    "LeftUpperLeg" to Motor("LowerTorso", "LeftHip"),
    "LeftLowerLeg" to Motor("LeftUpperLeg", "LeftKnee"),
    "LeftFoot" to Motor("LeftLowerLeg", "LeftAnkle"),
    "RightUpperLeg" to Motor("LowerTorso", "RightHip"),
    "RightLowerLeg" to Motor("RightUpperLeg", "RightKnee"),
    "RightFoot" to Motor("RightLowerLeg", "RightAnkle"),
)

internal fun motors(rig: String): Map<String, Motor> = when (rig) {
    "R6" -> classic
    "R15" -> articulated
    else -> throw IllegalArgumentException("Choose R6 or R15.")
}

internal fun parents(rig: String) = motors(rig).mapValues { it.value.parent }
fun joints(rig: String): List<String> = motors(rig).keys.toList()

private val clipName = Regex("[A-Za-z0-9][A-Za-z0-9 _-]{0,63}")
private val priorities = setOf("Idle", "Core", "Movement", "Action", "Action2", "Action3", "Action4")
private val styles = setOf("Linear", "Constant", "Cubic", "CubicV2", "Elastic", "Bounce")
private val directions = setOf("In", "Out", "InOut")

private fun String.validLabel() = codePointCount(0, length) in 1..100
internal fun microseconds(seconds: Double) = round(seconds * 1_000_000).toLong()

data class Vec(val x: Float = 0f, val y: Float = 0f, val z: Float = 0f) {
    internal fun valid() = x in -1e6f..1e6f && y in -1e6f..1e6f && z in -1e6f..1e6f
    internal fun json(): JSONArray = JSONArray().put(x).put(y).put(z)
}

data class Pose(val rotation: Vec = Vec(), val position: Vec = Vec())
data class Marker(val name: String, val value: String = "")
data class Key(
    val time: Double,
    val poses: Map<String, Pose>,
    val name: String = "Keyframe",
    val markers: List<Marker> = emptyList(),
    val style: String = "Linear",
    val direction: String = "In",
)

data class Prop(
    val name: String,
    val primaryHand: String = "Right",
    val twoHanded: Boolean = true,
    val maxGripDistance: Float = 1.6f,
    val position: Vec = Vec(),
    val rotation: Vec = Vec(),
)

/** Times are seconds. Rotations are XYZ degrees in part-local axes, offsets are studs. */
data class Clip(
    val name: String,
    val rig: String,
    val frames: List<Key> = emptyList(),
    val loop: Boolean = false,
    val priority: String = "Movement",
    val fps: Int = 60,
    val prop: Prop? = null,
) {
    val duration: Double get() = frames.lastOrNull()?.time ?: 0.0

    init {
        require(clipName.matches(name)) {
            "Use 1–64 letters, digits, spaces, underscores or hyphens. Start with a letter or digit."
        }
        val parts = motors(rig)
        require(priority in priorities) { "Unknown animation priority: $priority" }
        require(fps in 1..1000) { "FPS must be between 1 and 1000." }
        prop?.run {
            require(name.validLabel() && (primaryHand == "Right" || primaryHand == "Left") &&
                maxGripDistance in 0.01f..100f && position.valid() && rotation.valid()) { "Invalid prop settings." }
        }
        var previous = -1L
        for (key in frames) {
            require(key.time in 0.0..3600.0) { "Time must be between 0 and 3600 seconds." }
            val tick = microseconds(key.time)
            require(tick > previous) { "Times must increase by at least one microsecond after rounding." }
            previous = tick
            require(key.name.validLabel()) { "Keyframe names must have 1–100 characters." }
            require(key.style in styles && key.direction in directions) { "Invalid easing at ${key.time}s." }
            require(key.poses.isNotEmpty()) { "Each keyframe needs at least one pose." }
            for ((part, pose) in key.poses) {
                require(part in parts) { "Unknown $rig part: $part" }
                require(pose.rotation.valid() && pose.position.valid()) { "Invalid vector for $part." }
            }
            for (event in key.markers) {
                require(event.name.validLabel() && event.value.codePointCount(0, event.value.length) <= 1024) {
                    "Markers need a 1–100 character name and at most 1024 characters of data."
                }
            }
        }
    }

    // Index joints once per clip, so unrelated sparse keys never reset or interrupt a track.
    private val tracks by lazy {
        val result = mutableMapOf<String, MutableList<Key>>()
        for (frame in frames) for (part in frame.poses.keys) {
            result.getOrPut(part) { mutableListOf() }.add(frame)
        }
        result
    }

    fun sample(time: Double): Map<String, Pose> = tracks.mapValues { (part, keys) ->
        val found = keys.binarySearchBy(time) { it.time }
        if (found >= 0) return@mapValues keys[found].poses.getValue(part)
        val next = -found - 1
        if (next == 0) return@mapValues keys.first().poses.getValue(part)
        if (next == keys.size) return@mapValues keys.last().poses.getValue(part)
        val a = keys[next - 1]
        val b = keys[next]
        val from = a.poses.getValue(part)
        val to = b.poses.getValue(part)
        val t = a.ease((time - a.time) / (b.time - a.time)).toFloat()
        if (t == 0f) return@mapValues from
        if (t == 1f) return@mapValues to
        Pose(
            from.rotation.mix(to.rotation, t, wrapYaw = part == "Torso" || part == "LowerTorso"),
            from.position.mix(to.position, t),
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("rig", rig)
        put("loop", loop)
        put("priority", priority)
        put("fps", fps)
        put("frames", frames.json { it.json() })
        if (prop != null) put("prop", JSONObject()
            .put("prop_name", prop.name).put("primary_hand", prop.primaryHand)
            .put("two_handed", prop.twoHanded).put("max_grip_distance", prop.maxGripDistance)
            .put("position", prop.position.json()).put("rotation", prop.rotation.json()))
    }

    companion object {
        fun parse(json: JSONObject): Clip {
            val frames = json.field<JSONArray>("frames").objects { it.key() }.sortedBy { it.time }
            val fps = json.field<Number>("fps", 60).toDouble()
            require(fps == fps.toInt().toDouble()) { "FPS must be an integer." }
            return Clip(
                json.field("name", "Imported"), json.field("rig", "R15"), frames,
                json.field("loop", false), json.field("priority", "Movement"), fps.toInt(),
                if (json.has("prop")) json.field<JSONObject>("prop").prop() else null,
            )
        }
    }
}

private fun wrap(degrees: Float): Float {
    val angle = degrees % 360f
    return when {
        angle > 180f -> angle - 360f
        angle < -180f -> angle + 360f
        else -> angle
    }
}

private fun Vec.mix(other: Vec, t: Float, wrapYaw: Boolean = false): Vec {
    // Only the root yaw is unrestricted. Wrapping an arm could take it through the back.
    val dy = other.y - y
    val yaw = if (wrapYaw) wrap(y + t * wrap(dy)) else y + t * dy
    return Vec(x + t * (other.x - x), yaw, z + t * (other.z - z))
}

// Match the native PoseEasingStyle convention on the outgoing key.
private fun Key.ease(t: Double): Double {
    if (style == "Linear" || t <= 0.0 || t >= 1.0) return t
    if (style == "Constant") return when (direction) {
        "In" -> 1.0
        "InOut" -> if (t >= 0.5) 1.0 else 0.0
        else -> 0.0
    }
    fun easeIn(u: Double): Double = when (style) {
        "Elastic" -> {
            val period = if (direction == "InOut") 0.45 else 0.3
            2.0.pow(10 * (u - 1)) * cos((u - 1) * 2 * PI / period)
        }
        "Bounce" -> 1 - bounceOut(1 - u)
        else -> u * u * u
    }
    if (direction == "InOut") {
        if (t < 0.5) return easeIn(2 * t) / 2
        if (style == "Bounce") return 0.5 + easeIn(2 * t - 1) / 2
        return 1 - easeIn(2 - 2 * t) / 2
    }
    val reversed = style == "Cubic" || style == "CubicV2"
    return if ((direction == "In") != reversed) easeIn(t) else 1 - easeIn(1 - t)
}

private fun bounceOut(t: Double): Double {
    val x = t * 2.75
    return when {
        x < 1.0 -> x * x
        x < 2.0 -> (x - 1.5).pow(2) + 0.75
        x < 2.5 -> (x - 2.25).pow(2) + 0.9375
        else -> (x - 2.625).pow(2) + 0.984375
    }
}

// Avoid org.json's implicit string/boolean/number conversions when reading bridge data.
private inline fun <reified T : Any> JSONObject.field(key: String, fallback: T? = null): T {
    if (!has(key) && fallback != null) return fallback
    return opt(key) as? T ?: throw IllegalArgumentException("Missing or invalid $key.")
}

private fun <T> JSONArray.objects(parse: (JSONObject) -> T) = List(length()) { parse(getJSONObject(it)) }
private fun <T> List<T>.json(write: (T) -> JSONObject) = JSONArray().also { array ->
    forEach { array.put(write(it)) }
}

private fun JSONObject.vector(key: String): Vec {
    if (!has(key)) return Vec()
    val array = field<JSONArray>(key)
    require(array.length() == 3) { "$key needs three components." }
    fun component(i: Int): Float {
        val n = (array.get(i) as? Number)?.toDouble()
        require(n != null && n in -1e6..1e6) { "Invalid $key component." }
        return n.toFloat()
    }
    return Vec(component(0), component(1), component(2))
}

private fun JSONObject.prop() = Prop(
    field("prop_name"), field("primary_hand", "Right"), field("two_handed", true),
    field<Number>("max_grip_distance", 1.6).toFloat(), vector("position"), vector("rotation"),
)

private fun JSONObject.key(): Key {
    val time = field<Number>("time").toDouble()
    require(time in 0.0..3600.0) { "Time must be between 0 and 3600 seconds." }
    val raw = field<JSONObject>("poses")
    val poses = raw.keys().asSequence().associateWith { part ->
        val pose = raw.field<JSONObject>(part)
        require(pose.has("rotation") || pose.has("position")) { "Missing pose for $part." }
        Pose(pose.vector("rotation"), pose.vector("position"))
    }
    val markers = field("markers", JSONArray()).objects { Marker(it.field("name"), it.field("value", "")) }
    return Key(
        microseconds(time) / 1e6, poses, field("name", "Keyframe"), markers,
        field("easing_style", "Linear"), field("easing_direction", "In"),
    )
}

private fun Key.json(): JSONObject {
    val parts = JSONObject()
    for ((part, pose) in poses) {
        parts.put(part, JSONObject().put("rotation", pose.rotation.json()).put("position", pose.position.json()))
    }
    return JSONObject().put("time", microseconds(time) / 1e6).put("name", name).put("poses", parts)
        .put("easing_style", style).put("easing_direction", direction)
        .put("markers", markers.json { JSONObject().put("name", it.name).put("value", it.value) })
}
