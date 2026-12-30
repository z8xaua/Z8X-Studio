package dev.z8x.animator

import android.content.Context
import android.opengl.GLES20.*
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

private data class Frame(val rig: String, val poses: Map<String, Pose>, val selected: String?)
private data class Orbit(val yaw: Float = -.44f, val pitch: Float = .19f, val zoom: Float = 1f)

/** Tap a visible part to select it, drag to orbit and pinch to dolly. */
class RigView(context: Context) : GLSurfaceView(context) {
    var onJoint: ((String) -> Unit)? = null
    private val scene = RigRenderer()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val camera = scene.camera
            scene.camera = camera.copy(zoom = (camera.zoom * detector.scaleFactor).coerceIn(.45f, 3.25f))
            requestRender()
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    init {
        contentDescription = "3D rig. Drag to orbit, pinch to zoom, tap a joint to select."
        setEGLContextClientVersion(2)
        setEGLConfigChooser(RigConfig())
        setRenderer(scene)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun display(rig: String, poses: Map<String, Pose>, selected: String?) {
        scene.frame = Frame(rig, poses, selected)
        requestRender()
    }

    fun resetCamera() {
        scene.camera = Orbit()
        requestRender()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                lastX = event.x
                lastY = event.y
                dragging = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> dragging = true
            MotionEvent.ACTION_POINTER_UP -> {
                val remaining = if (event.actionIndex == 0) 1 else 0
                lastX = event.getX(remaining)
                lastY = event.getY(remaining)
            }
            MotionEvent.ACTION_MOVE -> if (event.pointerCount == 1) {
                val dx = event.x - lastX
                val dy = event.y - lastY
                if (dragging || dx * dx + dy * dy > slop * slop) {
                    dragging = true
                    val speed = 3.4f / min(width, height).coerceAtLeast(1)
                    val camera = scene.camera
                    scene.camera = camera.copy(yaw = camera.yaw + dx * speed,
                        pitch = (camera.pitch + dy * speed).coerceIn(-1.22f, 1.42f))
                    lastX = event.x
                    lastY = event.y
                    requestRender()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (!dragging && event.actionMasked == MotionEvent.ACTION_UP) {
                    performClick()
                    val x = event.x
                    val y = event.y
                    val rig = scene.frame.rig
                    queueEvent {
                        val part = scene.pick(x, y, rig)
                        if (part != null) post { if (scene.frame.rig == rig) onJoint?.invoke(part) }
                    }
                }
            }
        }
        return true
    }
}

/** Prefer antialiased silhouettes, with a plain depth-buffered fallback for older GPUs. */
private class RigConfig : GLSurfaceView.EGLConfigChooser {
    override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
        val result = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        for (samples in intArrayOf(4, 2, 0)) {
            val attrs = intArrayOf(
                EGL10.EGL_RENDERABLE_TYPE, 4, // EGL_OPENGL_ES2_BIT
                EGL10.EGL_SURFACE_TYPE, EGL10.EGL_WINDOW_BIT,
                EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_DEPTH_SIZE, 16, EGL10.EGL_SAMPLES, samples, EGL10.EGL_NONE,
            )
            if (egl.eglChooseConfig(display, attrs, result, 1, count) && count[0] > 0) return result[0]!!
        }
        error("No RGB8 OpenGL ES 2 window with a depth buffer")
    }
}

/** All mutable geometry, projection matrices and OpenGL resources stay on the GL thread. */
private class RigRenderer : GLSurfaceView.Renderer {
    @Volatile var frame = Frame("R15", emptyMap(), null)
    @Volatile var camera = Orbit()
    private var width = 0
    private var height = 0
    private var rig: RigGeometry? = null
    private val eye = FloatArray(3)
    private val view = FloatArray(16)
    private val projection = FloatArray(16)
    private val vp = FloatArray(16)
    private val inverse = FloatArray(16)
    private val quad = vertexBuffer(8).apply {
        put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        rewind()
    }
    private lateinit var body: Program
    private lateinit var floor: Program

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        body = Program(BODY_VERTEX, BODY_FRAGMENT, "vp", "eye", "world", "selected")
        floor = Program(FLOOR_VERTEX, FLOOR_FRAGMENT, "inverseVP", "eye", "pixel", "leftFoot", "rightFoot")
        glClearColor(12 / 255f, 18 / 255f, 32 / 255f, 1f)
        glEnableVertexAttribArray(0)
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        width = w
        height = h
        glViewport(0, 0, w, h)
    }

    override fun onDrawFrame(gl: GL10?) {
        if (height == 0 || width == 0) return
        val state = frame
        val model = rig?.takeIf { it.rig == state.rig } ?: RigGeometry(state.rig).also { rig = it }
        for (part in model.parts) part.pose(state.poses[part.name])
        val orbit = camera
        val aspect = width.toFloat() / height
        val distance = max(3.27f, 2.55f / aspect) / (.25f * orbit.zoom)
        eye[0] = distance * cos(orbit.pitch) * sin(orbit.yaw)
        eye[1] = 2.52f + distance * sin(orbit.pitch)
        eye[2] = -distance * cos(orbit.pitch) * cos(orbit.yaw)
        Matrix.setLookAtM(view, 0, eye[0], eye[1], eye[2], 0f, 2.52f, 0f, 0f, 1f, 0f)
        // Scale the near plane with the dolly to preserve thin panel edges at 16-bit depth.
        Matrix.perspectiveM(projection, 0, 28.0725f, aspect, distance * .1f, distance + 40f)
        Matrix.multiplyMM(vp, 0, projection, 0, view, 0)
        Matrix.invertM(inverse, 0, vp, 0)
        glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)

        // The grid is a backdrop. A foot below the floor remains visible for correction.
        glDisable(GL_DEPTH_TEST)
        glUseProgram(floor.id)
        glUniformMatrix4fv(floor["inverseVP"], 1, false, inverse, 0)
        glUniform3fv(floor["eye"], 1, eye, 0)
        glUniform1f(floor["pixel"], .5f / height)
        for (i in 0..1) {
            val foot = model.feet[i].world
            val sole = if (state.rig == "R6") -2f else 0f
            glUniform3f(floor[if (i == 0) "leftFoot" else "rightFoot"],
                foot[12] + sole * foot[4], foot[13] + sole * foot[5], foot[14] + sole * foot[6])
        }
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, quad)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)

        glEnable(GL_DEPTH_TEST)
        glUseProgram(body.id)
        glUniformMatrix4fv(body["vp"], 1, false, vp, 0)
        glUniform3fv(body["eye"], 1, eye, 0)
        glEnableVertexAttribArray(1)
        glEnableVertexAttribArray(2)
        for (part in model.parts) {
            glUniformMatrix4fv(body["world"], 1, false, part.world, 0)
            glUniform1f(body["selected"], if (part.name == state.selected) 1f else 0f)
            val data = part.vertices
            data.position(0)
            glVertexAttribPointer(0, 3, GL_FLOAT, false, VERTEX_FLOATS * 4, data)
            data.position(3)
            glVertexAttribPointer(1, 3, GL_FLOAT, false, VERTEX_FLOATS * 4, data)
            data.position(6)
            glVertexAttribPointer(2, 4, GL_FLOAT, false, VERTEX_FLOATS * 4, data)
            glDrawArrays(GL_TRIANGLES, 0, data.capacity() / VERTEX_FLOATS)
        }
        glDisableVertexAttribArray(1)
        glDisableVertexAttribArray(2)
    }

    fun pick(x: Float, y: Float, expectedRig: String): String? {
        val model = rig ?: return null
        if (width <= 0 || height <= 0 || expectedRig != model.rig) return null
        val clip = floatArrayOf(2f * x / width - 1f, 1f - 2f * y / height, 1f, 1f)
        val ray = FloatArray(4)
        Matrix.multiplyMV(ray, 0, inverse, 0, clip, 0)
        for (i in 0..2) ray[i] -= eye[i] * ray[3]
        for (padding in floatArrayOf(0f, .10f)) {
            var closest = Float.POSITIVE_INFINITY
            var name: String? = null
            for (part in model.parts) {
                val depth = part.hit(eye, ray, padding)
                if (depth < closest) {
                    closest = depth
                    name = part.name
                }
            }
            if (name != null) return name
        }
        return null
    }
}

private class Program(vertex: String, fragment: String, vararg uniforms: String) {
    val id = glCreateProgram()
    private val handles: Map<String, Int>

    init {
        val status = IntArray(1)
        fun attach(type: Int, code: String) {
            val shader = glCreateShader(type)
            glShaderSource(shader, code)
            glCompileShader(shader)
            glGetShaderiv(shader, GL_COMPILE_STATUS, status, 0)
            check(status[0] != 0) { glGetShaderInfoLog(shader) }
            glAttachShader(id, shader)
            glDeleteShader(shader)
        }
        attach(GL_VERTEX_SHADER, vertex)
        attach(GL_FRAGMENT_SHADER, fragment)
        glBindAttribLocation(id, 0, "position")
        glBindAttribLocation(id, 1, "normal")
        glBindAttribLocation(id, 2, "paint")
        glLinkProgram(id)
        glGetProgramiv(id, GL_LINK_STATUS, status, 0)
        check(status[0] != 0) { glGetProgramInfoLog(id) }
        handles = uniforms.associateWith { glGetUniformLocation(id, it) }
    }

    operator fun get(uniform: String) = handles.getValue(uniform)
}

private const val BODY_VERTEX = """
attribute vec3 position;
attribute vec3 normal;
attribute vec4 paint;
uniform mat4 vp, world;
uniform vec3 eye;
uniform float selected;
varying mediump vec3 color;
void main() {
    vec4 p = world * vec4(position, 1.0);
    vec3 n = normalize(mat3(world) * normal);
    vec3 v = normalize(eye - p.xyz);
    vec3 light = normalize(vec3(0.52, 0.88, -0.65));
    float diffuse = max(0.0, dot(n, light));
    float rim = pow(1.0 - clamp(dot(n, v), 0.0, 1.0), 3.0);
    float specular = pow(max(0.0, dot(n, normalize(light + v))), 25.0);
    vec3 amber = vec3(1.0, 0.49, 0.11) * (0.64 + 0.54 * paint.r);
    vec3 base = mix(paint.rgb, amber, selected);
    vec3 shade = vec3(0.52, 0.59, 0.70) + 0.14 * n.y + vec3(0.53, 0.48, 0.40) * diffuse;
    shade *= 0.75 + 0.25 * smoothstep(0.0, 0.52, p.y);
    vec3 edge = mix(vec3(0.10, 0.23, 0.29), vec3(0.45, 0.24, 0.08), selected);
    color = base * shade + rim * edge + 0.17 * specular;
    color = mix(color, mix(paint.rgb, vec3(1.0, 0.92, 0.56), selected), paint.a);
    gl_Position = vp * p;
}
"""

private const val BODY_FRAGMENT = """
precision mediump float;
varying mediump vec3 color;
void main() { gl_FragColor = vec4(color, 1.0); }
"""

private const val FLOOR_VERTEX = """
attribute vec2 position;
uniform mat4 inverseVP;
uniform mediump vec3 eye;
varying mediump vec3 ray;
varying mediump vec2 screen;
void main() {
    vec4 p = inverseVP * vec4(position, 1.0, 1.0);
    ray = p.xyz - p.w * eye;
    screen = position;
    gl_Position = vec4(position, 0.0, 1.0);
}
"""

private const val FLOOR_FRAGMENT = """
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
varying mediump vec3 ray;
varying mediump vec2 screen;
uniform mediump vec3 eye;
uniform vec3 leftFoot, rightFoot;
uniform float pixel;
float shadow(vec2 p, vec3 foot) {
    vec2 d = p - foot.xz;
    float h = max(0.0, foot.y);
    return exp(-dot(d,d) * 3.55 / (1.0 + h) - 2.0 * h);
}
void main() {
    vec3 base = vec3(0.0471, 0.0706, 0.1255);
    vec3 c = base + vec3(0.021, 0.048, 0.068) * max(0.0, 1.0 - dot(screen, screen));
    if (ray.y < -0.015 && eye.y > 0.0) {
        float depth = -eye.y / ray.y;
        vec2 p = eye.xz + depth * ray.xz;
        float fade = exp(-0.009 * dot(p,p)) * smoothstep(0.015, 0.13, -ray.y);
        vec2 width = depth * pixel * (1.0 + abs(ray.xz / ray.y));
        vec2 dist = abs(fract(p + 0.5) - 0.5) / max(width, vec2(0.0005));
        float lines = 1.0 - smoothstep(0.12, 0.95, min(dist.x, dist.y));
        vec2 center = p - 0.5 * (leftFoot.xz + rightFoot.xz);
        float shade = 0.5 * exp(-0.39 * dot(center, center));
        shade += 0.56 * (shadow(p, leftFoot) + shadow(p, rightFoot));
        c += fade * (vec3(0.022, 0.039, 0.051) + vec3(0.079, 0.124, 0.15) * lines);
        c *= 1.0 - fade * min(0.84, shade);
    }
    gl_FragColor = vec4(c, 1.0);
}
"""
