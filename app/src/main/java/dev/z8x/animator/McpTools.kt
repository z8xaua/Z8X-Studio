package dev.z8x.animator

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** The immutable snapshot is published only after the named file is committed. */
internal data class McpChange(val clip: Clip, val action: String, val time: Double?, val joint: String?)

internal class McpTools(
    private val library: ClipLibrary,
    private val preset: (String, String) -> Clip,
) {
    @Volatile var onSaved: ((McpChange) -> Unit)? = null

    private fun publish(clip: Clip, tool: String, args: JSONObject) {
        val notify = onSaved ?: return
        val joint = args.optJSONObject("poses")?.keys()?.asSequence()?.singleOrNull()
        val time = when {
            args.has("new_time") -> args.getDouble("new_time")
            args.has("time") -> args.getDouble("time")
            else -> null
        }
        val action = when (tool) {
            "create_sequence" -> "Created "+clip.name
            "add_keyframe", "edit_keyframe" -> "Updated "+(joint ?: "pose")+" at "+(microseconds(time!!) / 1e6)+" s"
            "delete_keyframe" -> "Removed keyframe"
            "add_marker", "edit_marker", "delete_marker" -> "Updated markers in "+clip.name
            else -> "Saved "+clip.name
        }
        notify(McpChange(clip, action, time, joint))
    }

    fun call(tool: String, args: JSONObject): JSONObject {
        McpSchema.validate(tool, args)
        when (tool) {
            "list_sequences" -> return rpcObject("sequences" to JSONArray(library.list().map {
                rpcObject("name" to it.name, "rig" to it.rig, "duration" to it.duration, "keyframe_count" to it.keyframeCount)
            }))
            "batch_export", "export_zip" -> return batch(args, tool == "export_zip" || args.optString("format") == "zip")
        }
        val name = args.getString("name")
        when (tool) {
            "get_sequence" -> {
                val clip = library.load(name)
                val selected = if (args.has("time")) clip.copy(frames = listOf(clip.frames[clip.index(args)])) else clip
                return selected.toJson().put("duration", clip.duration).put("keyframe_count", clip.frames.size)
            }
            "export_json" -> return rpcObject("sequence" to library.load(name).toJson())
            "export_luau" -> return script(library.load(name))
        }
        val saved = library.edit(name, { publish(it, tool, args) }) { current ->
            when {
                tool == "create_sequence" -> {
                    require(current == null) { "Sequence $name already exists." }
                    Clip(name, args.optString("rig", "R15")).withMetadata(args)
                }
                tool == "import_json" -> {
                    require(current == null || args.optBoolean("replace")) { "Sequence $name already exists. Set replace=true to overwrite." }
                    Clip.parse(args.getJSONObject("sequence")).copy(name = name)
                }
                tool.startsWith("generate_") -> generate(tool, args, current)
                current == null -> throw IllegalArgumentException("Unknown sequence: $name.")
                tool == "edit_sequence" -> current.withMetadata(args)
                tool.endsWith("_marker") -> current.changeMarker(tool, args)
                else -> current.changeKey(tool, args)
            }
        }
        return rpcObject("name" to name, "rig" to saved.rig, "priority" to saved.priority, "loop" to saved.loop,
            "fps" to saved.fps, "duration" to saved.duration, "keyframe_count" to saved.frames.size,
            "times" to JSONArray(saved.frames.map { it.time }))
    }

    private fun script(clip: Clip) = rpcObject("filename" to "${clip.name}.luau", "code" to luau(clip))

    private fun batch(args: JSONObject, zip: Boolean): JSONObject {
        val names = args.getJSONArray("names")
        val clips = library.loadBatch(List(names.length()) { names.getString(it) })
        if (!zip) return rpcObject("files" to JSONArray(clips.map(::script)))
        return rpcObject("filename" to "${args.optString("bundle_name", "Animations")}.zip",
            "base64" to Base64.getEncoder().encodeToString(zipClips(clips)))
    }

    private fun generate(tool: String, args: JSONObject, current: Clip?): Clip {
        require(current == null || current.frames.isEmpty() || args.optBoolean("replace")) {
            "Sequence has keyframes. Use replace=true to replace them."
        }
        val rig = args.optString("rig", current?.rig ?: "R15")
        require(current == null || current.rig == rig) { "Choose another name for a different rig." }
        val slug = if (tool == "generate_shooter_preset") args.getString("preset")
            else tool.removePrefix("generate_").removeSuffix("_cycle")
        val template = preset(rig, slug)
        val duration = args.optDouble("duration", template.duration)
        val keys = template.frames.map { key ->
            val markers = if (args.optBoolean("footsteps", true)) key.markers else key.markers.filter { it.name != "Footstep" }
            key.copy(time = microseconds(key.time / template.duration * duration) / 1e6, markers = markers)
        }
        val prop = template.prop?.let { it.copy(name = args.optString("prop_name", it.name)) }
        return template.copy(name = args.getString("name"), frames = keys, prop = prop,
            priority = args.optString("priority", template.priority), fps = current?.fps ?: template.fps)
    }

    private fun Clip.withMetadata(args: JSONObject) = copy(loop = args.optBoolean("loop", loop),
        priority = args.optString("priority", priority), fps = args.optInt("fps", fps))

    private fun Clip.index(args: JSONObject): Int {
        val time = microseconds(args.getDouble("time"))
        val index = frames.binarySearchBy(time) { microseconds(it.time) }
        require(index >= 0) { "No keyframe at ${time / 1e6}s." }
        return index
    }

    private fun Clip.changeMarker(tool: String, args: JSONObject): Clip {
        val i = index(args)
        val list = frames[i].markers.toMutableList()
        if (tool == "add_marker") {
            list.add(Marker(args.getString("event"), args.optString("value", "")))
        } else {
            val j = args.getInt("index")
            require(j in list.indices) { "No marker at index $j." }
            if (tool == "delete_marker") list.removeAt(j)
            else {
                require(args.has("event") || args.has("value")) { "Provide an event name or value." }
                list[j] = Marker(args.optString("event", list[j].name), args.optString("value", list[j].value))
            }
        }
        return copy(frames = frames.toMutableList().apply { set(i, frames[i].copy(markers = list)) })
    }

    private fun Clip.changeKey(tool: String, args: JSONObject): Clip {
        if (tool == "delete_keyframe") return copy(frames = frames.toMutableList().apply { removeAt(index(args)) })
        val doc = toJson()
        val entries = doc.getJSONArray("frames")
        val frame = if (tool == "add_keyframe") {
            rpcObject("time" to args.getDouble("time"), "poses" to JSONObject()).also { entries.put(it) }
        } else entries.getJSONObject(index(args))
        if (args.has("new_time")) frame.put("time", args.getDouble("new_time"))
        if (args.has("label")) frame.put("name", args.getString("label"))
        for (field in listOf("markers", "easing_style", "easing_direction")) {
            if (args.has(field)) frame.put(field, args.get(field))
        }
        if (args.optBoolean("replace_poses")) {
            require(args.has("poses")) { "replace_poses needs poses." }
            frame.put("poses", args.getJSONObject("poses"))
        } else args.optJSONObject("poses")?.let { patch ->
            val poses = frame.getJSONObject("poses")
            for (joint in patch.keys()) {
                val pose = poses.optJSONObject(joint) ?: JSONObject()
                val updates = patch.getJSONObject(joint)
                for (vector in updates.keys()) pose.put(vector, updates.get(vector))
                poses.put(joint, pose)
            }
        }
        // Reuse the importer for time ordering, collisions and final validation.
        return Clip.parse(doc)
    }
}
