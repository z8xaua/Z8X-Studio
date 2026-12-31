package dev.z8x.animator

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A local Studio Command Bar script with the same part-local transforms as the bridge. */
fun luau(clip: Clip): String = buildString {
    require(clip.frames.isNotEmpty()) { "Add a keyframe before exporting ${clip.name}." }
    val hierarchy = motors(clip.rig)
    val endFrame = ((microseconds(clip.duration) * clip.fps + 999_999L) / 1_000_000L).coerceAtLeast(1)
    appendLine("-- Z8X  |  "+clip.rig+"  |  "+clip.frames.size+" keyframes")
    appendLine("-- Run once in the Rustudio or Roblox Studio Command Bar in Edit mode.")
    appendLine("-- The new KeyframeSequence is placed in ServerStorage.")
    appendLine("local sequence = Instance.new(\"KeyframeSequence\")")
    appendLine("sequence.Name = ${quote(clip.name)}")
    appendLine("sequence.Loop = ${clip.loop}")
    appendLine("sequence.Priority = Enum.AnimationPriority[${quote(clip.priority)}]")
    appendLine("sequence:SetAttribute(\"FPS\", ${clip.fps})")
    appendLine("sequence:SetAttribute(\"EclipseTimelineEnd\", $endFrame)")
    appendLine("sequence:SetAttribute(\"EclipsePoseSpace\", \"Canonical\")")
    clip.prop?.let { prop ->
        val part = prop.attachmentPart(clip.rig)
        val pos = prop.position.values()
        val rot = prop.rotation.values().joinToString { "math.rad($it)" }
        appendLine("sequence:SetAttribute(\"EclipsePropName\", ${quote(prop.name)})")
        appendLine("sequence:SetAttribute(\"EclipsePropPart\", ${quote(part)})")
        appendLine("sequence:SetAttribute(\"EclipsePropTwoHanded\", ${prop.twoHanded})")
        appendLine("sequence:SetAttribute(\"EclipsePropMaxGripDistance\", ${prop.maxGripDistance})")
        appendLine("sequence:SetAttribute(\"EclipsePropOffset\", CFrame.new(${pos.joinToString()}) * CFrame.Angles($rot))")
    }
    appendLine()
    appendLine("-- Pose (Part1) to parent (Part0), with the stock Motor6D name alongside.")
    appendLine("local parents = {")
    for ((part, motor) in hierarchy) appendLine("    ${partKey(part)} = ${quote(motor.parent)}, -- ${motor.name}")
    appendLine("}")
    appendLine("local jointOrder = {" + hierarchy.keys.joinToString { quote(it) } + "}")
    appendLine(if (clip.rig == "R6") R6_AXES else "local jointAxes = {}")
    appendLine(BUILDER)
    appendLine("-- Keyframes in seconds. Easing applies to the outgoing pose.")
    for (key in clip.frames) {
        val time = java.math.BigDecimal.valueOf(microseconds(key.time), 6).stripTrailingZeros().toPlainString()
        appendLine("addFrame($time, ${quote(key.name)}, ${quote(key.style)}, ${quote(key.direction)}, {")
        for (part in hierarchy.keys) {
            val pose = key.poses[part] ?: continue
            val values = pose.rotation.values().toMutableList()
            if (pose.position != Vec()) values.addAll(pose.position.values())
            appendLine("    ${partKey(part)} = {${values.joinToString()}},")
        }
        if (key.markers.isEmpty()) appendLine("})") else {
            val markers = key.markers.joinToString { "{${quote(it.name)}, ${quote(it.value)}}" }
            appendLine("}, {$markers})")
        }
    }
    appendLine("sequence.Parent = game:GetService(\"ServerStorage\")")
    appendLine("return sequence")
}

/** One UTF-8 Luau script per clip. Clip names are validated against the bridge's stem rules. */
fun zipClips(clips: List<Clip>): ByteArray {
    require(clips.isNotEmpty()) { "Select a clip to export." }
    require(clips.distinctBy { it.name.lowercase() }.size == clips.size) { "Choose distinct clip names for ZIP export." }
    val buffer = ByteArrayOutputStream()
    ZipOutputStream(buffer).use { zip ->
        for (clip in clips) {
            zip.putNextEntry(ZipEntry("${clip.name}.luau"))
            zip.write(luau(clip).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
    }
    return buffer.toByteArray()
}

private fun Vec.values() = listOf(x, y, z).map { it.toString().removeSuffix(".0") }
private fun partKey(part: String) = if (' ' in part) "[${quote(part)}]" else part

private fun quote(text: String) = buildString {
    append('"')
    for (char in text) {
        // A three-digit escape also works when the next character is a digit.
        if (char.code < 32 || char == '"' || char == '\\') {
            append('\\').append(char.code.toString().padStart(3, '0'))
        } else append(char)
    }
    append('"')
}

private const val R6_AXES = """
-- Convert from local XYZ into stock R6 Motor6D axes.
local center = CFrame.Angles(-math.pi / 2, 0, math.pi)
local left = CFrame.Angles(0, -math.pi / 2, 0)
local right = CFrame.Angles(0, math.pi / 2, 0)
local jointAxes = {
    Torso = center, Head = center,
    ["Left Arm"] = left, ["Left Leg"] = left,
    ["Right Arm"] = right, ["Right Leg"] = right,
}
"""

private const val BUILDER = """
-- Joint values are XYZ degrees followed by optional XYZ studs.
local function addFrame(time, label, style, direction, joints, markers)
    local frame = Instance.new("Keyframe")
    frame.Name = label
    frame.Time = time
    local built = {}
    local function poseFor(part)
        if built[part] then return built[part] end
        local pose = Instance.new("Pose")
        pose.Name = part
        local v = joints[part]
        if v then
            pose.Weight = 1
            local transform = CFrame.new(v[4] or 0, v[5] or 0, v[6] or 0)
                * CFrame.Angles(math.rad(v[1]), math.rad(v[2]), math.rad(v[3]))
            local axes = jointAxes[part]
            pose.CFrame = axes and axes:Inverse() * transform * axes or transform
            pose.EasingStyle = Enum.PoseEasingStyle[style]
            pose.EasingDirection = Enum.PoseEasingDirection[direction]
        else
            -- Keep sparse ancestors unkeyed on import.
            pose.Weight = 0
            pose.CFrame = CFrame.new()
        end
        local parent = parents[part]
        pose.Parent = parent and poseFor(parent) or frame
        built[part] = pose
        return pose
    end
    for _, part in ipairs(jointOrder) do
        if joints[part] then poseFor(part) end
    end
    for _, event in ipairs(markers or {}) do
        local marker = Instance.new("KeyframeMarker")
        marker.Name = event[1]
        marker.Value = event[2]
        marker.Parent = frame
    end
    frame.Parent = sequence
end
"""
