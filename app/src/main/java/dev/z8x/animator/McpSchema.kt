package dev.z8x.animator

import org.json.JSONArray
import org.json.JSONObject

internal fun rpcObject(vararg entries: Pair<String, Any>) = JSONObject().apply {
    for ((key, value) in entries) put(key, value)
}

/** Discovery and argument checks use the same schema. Clip validates rig-specific data. */
internal object McpSchema {
    private fun type(kind: String) = rpcObject("type" to kind)
    private fun choices(vararg values: String) = type("string").put("enum", JSONArray(values.toList()))
    private fun array(items: JSONObject) = type("array").put("items", items)
    private fun record(fields: Map<String, JSONObject>, vararg required: String) = type("object")
        .put("properties", JSONObject(fields)).put("required", JSONArray(required.toList()))
        .put("additionalProperties", false)

    private val text = type("string")
    private val flag = type("boolean")
    private val name = type("string").put("pattern", "^[A-Za-z0-9][A-Za-z0-9 _-]{0,63}$")
    private val rig = choices("R6", "R15")
    private val seconds = type("number").put("minimum", 0).put("maximum", 3600)
        .put("description", "Seconds, rounded to six decimal places.")
    private val priority = choices("Idle", "Movement", "Core", "Action", "Action2", "Action3", "Action4")
    private val metadata = mapOf("priority" to priority, "loop" to flag,
        "fps" to type("integer").put("minimum", 1).put("maximum", 1000))
    private val named = mapOf("name" to name)
    private val atTime = named + ("time" to seconds)
    private val vector = array(type("number")).put("minItems", 3).put("maxItems", 3)
    private val pose = record(mapOf("rotation" to vector, "position" to vector)).put("minProperties", 1)
    private val poses = type("object").put("additionalProperties", pose).put("minProperties", 1)
        .put("description", "Rig part names to XYZ rotation (degrees) and/or position (studs).")
    private val marker = record(mapOf("name" to text, "value" to text), "name")
    private val key = mapOf("poses" to poses, "markers" to array(marker),
        "easing_style" to choices("Linear", "Constant", "Cubic", "CubicV2", "Bounce", "Elastic"),
        "easing_direction" to choices("In", "Out", "InOut"))
    private val frame = record(key + mapOf("time" to seconds, "name" to text), "time", "poses")
    private val prop = record(mapOf("prop_name" to text, "primary_hand" to choices("Left", "Right"),
        "two_handed" to flag, "max_grip_distance" to type("number"), "rotation" to vector,
        "position" to vector), "prop_name")
    private val sequence = record(named + metadata + mapOf("rig" to rig, "frames" to array(frame), "prop" to prop), "frames")
    private val preset = named + mapOf("rig" to rig, "replace" to flag, "priority" to priority,
        "duration" to type("number").put("minimum", 0.1).put("maximum", 30))
    private val keyEdit = atTime + key + ("label" to text)
    private val event = mapOf("event" to text, "value" to text)
    private val index = atTime + ("index" to type("integer").put("minimum", 0))
    private val bundle = mapOf("names" to array(name).put("minItems", 1).put("maxItems", 32), "bundle_name" to name)

    private val tools = buildMap<String, JSONObject> {
        fun tool(id: String, description: String, fields: Map<String, JSONObject>, vararg required: String) {
            put(id, rpcObject("name" to id, "description" to description, "inputSchema" to record(fields, *required)))
        }
        tool("list_sequences", "List saved Z8X animations.", emptyMap())
        tool("create_sequence", "Create an empty animation. Defaults to R15, Movement and 60 FPS.",
            named + metadata + ("rig" to rig), "name")
        tool("edit_sequence", "Change priority, looping or FPS without retiming keys.", named + metadata, "name")
        tool("get_sequence", "Read an animation, optionally selecting one key by time.", atTime, "name")
        tool("import_json", "Save a sequence object. Use replace=true to overwrite.",
            named + mapOf("sequence" to sequence, "replace" to flag), "name", "sequence")
        tool("export_json", "Return the editable sequence object.", named, "name")
        for (kind in listOf("walk", "run", "idle")) {
            val options = if (kind == "idle") preset else preset + ("footsteps" to flag)
            tool("generate_${kind}_cycle", "Load a looping $kind preset. Defaults to R15 or the current rig. " +
                "Use replace=true to overwrite existing keys.", options, "name")
        }
        tool("generate_shooter_preset", "Load an armed animation including events and grip metadata. " +
            "Use replace=true to overwrite existing keys.", preset + mapOf("prop_name" to text,
            "preset" to choices("aim_idle", "fire_shot", "reload_mag", "equip_weapon")), "name", "preset")
        tool("add_keyframe", "Insert a key at an unused time.", keyEdit, "name", "time", "poses")
        tool("edit_keyframe", "Merge supplied vectors or replace poses. The markers array replaces all events.",
            keyEdit + mapOf("new_time" to seconds, "replace_poses" to flag), "name", "time")
        tool("delete_keyframe", "Remove a key and its events.", atTime, "name", "time")
        tool("add_marker", "Append an event to a key.", atTime + event, "name", "time", "event")
        tool("edit_marker", "Change an event name or value by zero-based index.", index + event, "name", "time", "index")
        tool("delete_marker", "Remove an event by zero-based index.", index, "name", "time", "index")
        tool("export_luau", "Return a Studio Luau script as code.", named, "name")
        tool("export_zip", "Return one ZIP of Luau scripts as base64.", bundle, "names")
        tool("batch_export", "Return Luau scripts or a base64 ZIP. Default format is luau.",
            bundle + ("format" to choices("luau", "zip")), "names")
    }

    fun list() = JSONArray(tools.values)

    fun validate(tool: String, args: JSONObject) {
        val entry = requireNotNull(tools[tool]) { "Unknown tool: $tool." }
        checkValue(args, entry.getJSONObject("inputSchema"), "arguments")
    }

    private fun checkValue(value: Any, spec: JSONObject, path: String) {
        val kind = spec.getString("type")
        val valid = when (kind) {
            "object" -> value is JSONObject
            "array" -> value is JSONArray
            "string" -> value is String
            "number" -> value is Number && value.toDouble().isFinite()
            "integer" -> value is Number && value.toDouble() == value.toInt().toDouble()
            else -> value is Boolean
        }
        require(valid) { "$path must be of type $kind." }
        when (value) {
            is JSONObject -> {
                require(value.length() >= spec.optInt("minProperties", 0)) { "$path cannot be empty." }
                spec.optJSONArray("required")?.let { fields ->
                    for (i in 0 until fields.length()) {
                        val field = fields.getString(i)
                        require(value.has(field)) { "Missing $path.$field." }
                    }
                }
                for (field in value.keys()) {
                    val child = spec.optJSONObject("properties")?.optJSONObject(field)
                        ?: spec.optJSONObject("additionalProperties")
                    requireNotNull(child) { "Unknown field $path.$field." }
                    checkValue(value.get(field), child, "$path.$field")
                }
            }
            is JSONArray -> {
                require(value.length() in spec.optInt("minItems", 0)..spec.optInt("maxItems", Int.MAX_VALUE)) {
                    "Wrong number of items at $path."
                }
                for (i in 0 until value.length()) checkValue(value.get(i), spec.getJSONObject("items"), "$path[$i]")
            }
            is Number -> require(value.toDouble() in spec.optDouble("minimum", -Double.MAX_VALUE)..
                spec.optDouble("maximum", Double.MAX_VALUE)) { "$path is out of range." }
            is String -> {
                spec.optJSONArray("enum")?.let { options ->
                    require((0 until options.length()).any { value == options.getString(it) }) { "Unknown $path: $value." }
                }
                if (spec.has("pattern")) require(Regex(spec.getString("pattern")).matches(value)) { "Invalid name at $path." }
            }
        }
    }
}
