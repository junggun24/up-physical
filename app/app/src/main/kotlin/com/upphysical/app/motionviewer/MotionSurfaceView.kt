package com.upphysical.app.motionviewer

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import com.upphysical.app.tennis.TennisSceneFrame
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.AvatarPose
import com.upphysical.motion.AvatarSegment
import com.upphysical.motion.GuideSurface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.atan
import kotlin.math.tan

/** Real ES2 geometry, depth testing and perspective; motion data stays read-only. */
internal class MotionSurfaceView(context: Context, onError: (String) -> Unit) : GLSurfaceView(context) {
    private val avatarRenderer = AvatarRenderer { message -> post { onError(message) } }
    fun showCamera(yaw: Float, pitch: Float, distance: Float) {
        avatarRenderer.yaw = yaw
        avatarRenderer.pitch = pitch
        avatarRenderer.distance = distance
        requestRender()
    }

    init {
        setEGLContextClientVersion(2)
        setRenderer(avatarRenderer)
        renderMode = RENDERMODE_WHEN_DIRTY
        contentDescription = "추정 3D 아바타. 드래그로 시점 회전, 두 손가락으로 확대하거나 축소"
    }

    fun showPose(pose: AvatarPose, positionUs: Long? = null) {
        avatarRenderer.setTimedPose(pose, positionUs)
        requestRender()
    }

    fun showTennisRacket(frame: TennisSceneFrame?, pose: MotionFrame?) {
        val direction = racketDirection(frame, pose)
        val inspecting = frame != null
        if (avatarRenderer.racketDirection == direction && avatarRenderer.inspectingRacket == inspecting) return
        avatarRenderer.racketDirection = direction
        avatarRenderer.inspectingRacket = inspecting
        requestRender()
    }

    override fun performClick(): Boolean { super.performClick(); return true }
}

internal class AvatarRenderer(private val onError: (String) -> Unit) : GLSurfaceView.Renderer {
    private data class TimedPose(val avatar: AvatarPose, val positionUs: Long?)
    @Volatile private var timedPose = TimedPose(AvatarPose(), null)
    var pose: AvatarPose
        get() = timedPose.avatar
        set(value) { setTimedPose(value, null) }
    fun setTimedPose(pose: AvatarPose, positionUs: Long?) { timedPose = TimedPose(pose, positionUs) }
    @Volatile var racketDirection: RacketDirection? = null
    @Volatile var inspectingRacket = false
    @Volatile var yaw = 0f
    @Volatile var pitch = 8f
    @Volatile var distance = 3.2f

    private var program = 0
    private val meshes = arrayOfNulls<GpuMesh>(Form.entries.size)
    private data class GpuMesh(val buffer: Int, val count: Int)
    private var position = -1
    private var normal = -1
    private var color = -1
    private var cameraMatrix = -1
    private var model = -1
    private var secondModel = -1
    private var normalMatrix = -1
    private var secondNormal = -1
    private var blendTrunk = -1
    private var camera = -1
    private var unlit = -1
    private var opacity = -1
    private var legMaterial = -1
    private val projection = FloatArray(16)
    private val view = FloatArray(16)
    private val vp = FloatArray(16)
    private val inverse = FloatArray(16)
    private val normalScratch = FloatArray(16)
    private val round = FloatArray(16)
    private val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        program = 0
        meshes.fill(null)
        val background = MannequinMesh.BACKDROP
        GLES20.glClearColor((background shr 16) / 255f, ((background shr 8) and 255) / 255f, (background and 255) / 255f, 1f)
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        try {
            val vertex = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX)
            val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT)
            program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, vertex)
            GLES20.glAttachShader(program, fragment)
            GLES20.glLinkProgram(program)
            val status = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
            GLES20.glDeleteShader(vertex); GLES20.glDeleteShader(fragment)
            check(status[0] == GLES20.GL_TRUE) { GLES20.glGetProgramInfoLog(program) }
            position = GLES20.glGetAttribLocation(program, "aPosition")
            normal = GLES20.glGetAttribLocation(program, "aNormal")
            color = GLES20.glGetAttribLocation(program, "aColor")
            cameraMatrix = GLES20.glGetUniformLocation(program, "uVp")
            model = GLES20.glGetUniformLocation(program, "uModel")
            secondModel = GLES20.glGetUniformLocation(program, "uShoulders")
            normalMatrix = GLES20.glGetUniformLocation(program, "uNormal")
            secondNormal = GLES20.glGetUniformLocation(program, "uShoulderNormal")
            blendTrunk = GLES20.glGetUniformLocation(program, "uTrunk")
            camera = GLES20.glGetUniformLocation(program, "uEye")
            unlit = GLES20.glGetUniformLocation(program, "uUnlit")
            opacity = GLES20.glGetUniformLocation(program, "uOpacity")
            legMaterial = GLES20.glGetUniformLocation(program, "uLegMaterial")
            val ids = IntArray(Form.entries.size)
            GLES20.glGenBuffers(ids.size, ids, 0)
            for (form in Form.entries) {
                val vertices = MannequinMesh.vertices(form)
                val buffer = ByteBuffer.allocateDirect(vertices.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                buffer.put(vertices).position(0)
                val id = ids[form.ordinal]
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, id)
                GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, vertices.size * 4, buffer, GLES20.GL_STATIC_DRAW)
                meshes[form.ordinal] = GpuMesh(id, vertices.size / 9)
            }
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
            check(GLES20.glGetError() == GLES20.GL_NO_ERROR)
        } catch (_: Exception) {
            if (program != 0) GLES20.glDeleteProgram(program)
            program = 0
            onError("이 기기에서 3D 화면을 준비하지 못했습니다")
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        val aspect = width.coerceAtLeast(1).toFloat() / height.coerceAtLeast(1)
        // A narrow viewport still leaves room for an outstretched arm. Never refit to noisy landmarks.
        val verticalFov = Math.toDegrees(2 * atan(tan(Math.toRadians(21.0)) / minOf(1.0, aspect / .86))).toFloat()
        Matrix.perspectiveM(projection, 0, verticalFov, aspect, .05f, 30f)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        if (program == 0) return
        val a = yaw * PI / 180.0
        val b = pitch * PI / 180.0
        val cameraDistance = distance + if (inspectingRacket) 1f else 0f
        val eyeX = (cameraDistance * sin(a) * cos(b)).toFloat()
        val eyeY = (AVATAR_FOCUS_Y + cameraDistance * sin(b)).toFloat()
        val eyeZ = (cameraDistance * cos(a) * cos(b)).toFloat()
        Matrix.setLookAtM(view, 0, eyeX, eyeY, eyeZ, 0f, AVATAR_FOCUS_Y, 0f, 0f, 1f, 0f)
        Matrix.multiplyMM(vp, 0, projection, 0, view, 0)
        GLES20.glUseProgram(program)
        GLES20.glUniformMatrix4fv(cameraMatrix, 1, false, vp, 0)
        GLES20.glUniform3f(camera, eyeX, eyeY, eyeZ)
        GLES20.glEnableVertexAttribArray(position)
        GLES20.glEnableVertexAttribArray(normal)
        GLES20.glEnableVertexAttribArray(color)
        GLES20.glUniform1f(legMaterial, 0f)
        GLES20.glUniform1f(unlit, 1f)
        // The studio surface must never occlude observations, including during a low-angle orbit.
        GLES20.glDepthMask(FloorGrid.DEPTH_WRITE)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUniform1f(opacity, FloorGrid.OPACITY)
        draw(Form.STAGE, identity)
        GLES20.glUniform1f(opacity, 1f)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDepthMask(true)
        GLES20.glUniform1f(unlit, 0f)
        val timed = timedPose
        val frame = timed.avatar
        val torso = frame.torso
        if (torso != null) {
            GLES20.glUniform1f(legMaterial, if (frame.torsoEstimated) 1f else 0f)
            draw(Form.SHIRT, frame.pelvisFrame?.matrix ?: torso.matrix, shoulders = torso.matrix)
            GLES20.glUniform1f(legMaterial, 0f)
        }
        if (frame.headEstimated) GLES20.glUniform1f(legMaterial, 1f)
        frame.neck?.let { draw(Form.NECK, it.matrix) }
        val skull = frame.skull
        if (skull != null) draw(if (frame.hasFaceDirection) Form.HEAD else Form.NEUTRAL_HEAD, skull.matrix)
        else frame.head?.let { drawRound(it) }
        if (frame.headEstimated) GLES20.glUniform1f(legMaterial, 0f)
        for (segment in frame.segments) {
            val form = when (segment.fromId) {
                11, 12 -> Form.ARM
                13, 14 -> Form.FOREARM
                23, 24 -> Form.THIGH
                25, 26 -> Form.CALF
                in 15..22 -> {
                    // Draw the thumb from its observed tip. The other hand rays are subsumed by the palm.
                    if (segment.toId !in 21..22 && frame.palms.any { it.fromId % 2 == segment.fromId % 2 }) continue
                    Form.THUMB
                }
                else -> {
                    if (frame.shoes.any { it.fromId % 2 == segment.fromId % 2 }) continue
                    Form.THUMB
                }
            }
            draw(form, segment.transform.matrix)
        }
        for (part in frame.palms) draw(Form.HAND, part.transform.matrix)
        for (part in frame.shoes) draw(Form.SHOE, part.transform.matrix)
        for (joint in frame.joints) {
            // Shells overlap at joints. Preserve a lone confident observation if its neighbours drop out.
            val coveredByShirt = torso != null && (joint.id in 11..12 || joint.id in 23..24)
            if (!coveredByShirt && !frame.coveredByGuide(joint.id) && frame.segments.none { it.fromId == joint.id || it.toId == joint.id }) drawRound(joint)
        }
        fun drawGuides(links: List<AvatarSegment>) {
            for (link in links) {
                val form = when (link.guideSurface) {
                    GuideSurface.HAND -> Form.HAND
                    GuideSurface.SHOE -> Form.SHOE
                    GuideSurface.LINK -> when (link.fromId) {
                        11, 12 -> Form.ARM
                        13, 14 -> Form.FOREARM
                        23, 24 -> Form.THIGH
                        25, 26 -> Form.CALF
                        else -> Form.THUMB
                    }
                }
                GLES20.glUniform1f(legMaterial, link.guideMaterial)
                draw(form, link.transform.matrix)
            }
        }
        drawGuides(frame.estimatedArms)
        drawGuides(frame.neutralArms)
        drawGuides(frame.estimatedLegs)
        drawGuides(frame.neutralLegs)
        racketDirection?.transformFor(frame, timed.positionUs)?.let {
            GLES20.glUniform1f(legMaterial, 0f)
            draw(Form.RACKET, it.matrix)
        }
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GLES20.glDisableVertexAttribArray(position)
        GLES20.glDisableVertexAttribArray(normal)
        GLES20.glDisableVertexAttribArray(color)
    }

    private fun drawRound(joint: com.upphysical.motion.AvatarJoint) {
        Matrix.setIdentityM(round, 0)
        Matrix.translateM(round, 0, joint.position.x.toFloat(), joint.position.y.toFloat(), joint.position.z.toFloat())
        val radius = joint.radius.toFloat()
        Matrix.scaleM(round, 0, radius, radius, radius)
        draw(Form.ROUND, round)
    }

    private fun draw(form: Form, transform: FloatArray, shoulders: FloatArray? = null) {
        val mesh = meshes[form.ordinal] ?: return
        if (!Matrix.invertM(inverse, 0, transform, 0)) return
        Matrix.transposeM(normalScratch, 0, inverse, 0)
        GLES20.glUniformMatrix4fv(normalMatrix, 1, false, normalScratch, 0)
        GLES20.glUniformMatrix4fv(model, 1, false, transform, 0)
        if (shoulders != null) {
            if (!Matrix.invertM(inverse, 0, shoulders, 0)) return
            Matrix.transposeM(normalScratch, 0, inverse, 0)
            GLES20.glUniformMatrix4fv(secondNormal, 1, false, normalScratch, 0)
            GLES20.glUniformMatrix4fv(secondModel, 1, false, shoulders, 0)
        }
        GLES20.glUniform1f(blendTrunk, if (shoulders != null) 1f else 0f)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, mesh.buffer)
        GLES20.glVertexAttribPointer(position, 3, GLES20.GL_FLOAT, false, 36, 0)
        GLES20.glVertexAttribPointer(normal, 3, GLES20.GL_FLOAT, false, 36, 12)
        GLES20.glVertexAttribPointer(color, 3, GLES20.GL_FLOAT, false, 36, 24)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, mesh.count)
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            val detail = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            error(detail)
        }
        return shader
    }

    companion object {
        private const val VERTEX = """
            uniform mat4 uVp, uModel, uNormal, uShoulders, uShoulderNormal;
            uniform float uTrunk;
            uniform vec3 uEye;
            attribute vec3 aPosition, aNormal, aColor;
            varying mediump vec3 vNormal, vEye, vColor;
            varying mediump float vBand;
            void main() {
                vec4 p = vec4(aPosition, 1.0);
                vec4 n = vec4(aNormal, 0.0);
                vec4 world = uModel * p;
                vec3 norm = (uNormal * n).xyz;
                if (uTrunk > 0.5) {
                    float t = smoothstep(-0.35, 0.35, aPosition.y);
                    world = mix(world, uShoulders * p, t);
                    norm = mix(norm, (uShoulderNormal * n).xyz, t);
                }
                gl_Position = uVp * world;
                vNormal = normalize(norm);
                vEye = uEye - world.xyz;
                vColor = aColor;
                vBand = aPosition.y * 3.4 + aPosition.x * 0.17;
            }
        """
        private const val FRAGMENT = """
            precision mediump float;
            uniform float uUnlit, uLegMaterial, uOpacity;
            varying vec3 vNormal, vEye, vColor;
            varying float vBand;
            void main() {
                vec3 n = normalize(vNormal);
                vec3 v = normalize(vEye);
                vec3 key = normalize(vec3(-0.48, 0.75, 0.60));
                float diffuse = max(dot(n, key), 0.0);
                float fill = max(dot(n, normalize(vec3(0.8, 0.15, -0.60))), 0.0);
                float rim = pow(max(1.0 - max(dot(n, v), 0.0), 0.0), 3.0);
                float gloss = pow(max(dot(n, normalize(key + v)), 0.0), 28.0);
                float stripe = smoothstep(0.60, 0.90, sin(vBand * 6.283));
                vec3 rest = mix(vec3(0.36, 0.44, 0.49), vec3(0.53, 0.61, 0.64), stripe);
                vec3 estimate = vec3(0.76, 0.56, 0.30);
                vec3 material = mix(vColor, estimate, clamp(uLegMaterial, 0.0, 1.0));
                material = mix(material, rest, clamp(uLegMaterial - 1.0, 0.0, 1.0));
                vec3 lit = material * (vec3(0.43, 0.47, 0.50) + vec3(0.58, 0.55, 0.51) * diffuse + 0.19 * fill);
                lit += vec3(0.09, 0.12, 0.12) * rim + vec3(0.12, 0.115, 0.10) * gloss;
                gl_FragColor = vec4(mix(lit, vColor, uUnlit), uOpacity);
            }
        """
    }
}
