package com.pp.jiocall.sip

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * The camera's picture, turned upright and fitted, before it reaches the encoder
 * or the preview.
 *
 * A camera delivers frames in its sensor's orientation: on this phone the front
 * camera's image is rotated 90°, so encoding it as-is sends wherever you are to
 * the far end lying on its side — no amount of aspect handling downstream can
 * undo that. pjmedia does this conversion inside its video pipeline; this does
 * it with a GL pass: camera → texture → rotate + fit → the encoder's surface and
 * the preview's surface, each scaled to fill its frame without stretching.
 */
internal class CameraRotator(
    /** Clockwise degrees needed to make the picture upright. */
    private val rotationDegrees: Int,
    /** Mirror horizontally (the selfie view, not what the far end should see). */
    private val mirror: Boolean,
) {
    private val thread = HandlerThread("JioCall-video-gl").apply { start() }
    private val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var program = 0
    private var textureId = 0
    private lateinit var surfaceTexture: SurfaceTexture
    private var cameraSurface: Surface? = null
    private var positionBuffer: FloatBuffer? = null
    private var texCoordBuffer: FloatBuffer? = null
    private val targets = mutableListOf<Target>()
    private val frameLock = Any()
    private var pendingFrame = false

    private class Target(val egl: EGLSurface, val surface: Surface)

    /** The surface the camera session should render into. Null when GL failed. */
    var input: Surface? = null
        private set

    /** Sets up EGL, the shader and the camera-side texture. */
    fun start(cameraWidth: Int, cameraHeight: Int): Boolean {
        val done = CountDownLatch(1)
        var ok = false
        handler.post {
            ok = runCatching {
                initGl(cameraWidth, cameraHeight)
                true
            }.getOrElse {
                Log.e("JioCall", "video: cannot set up the GL conversion: ${it.message}", it)
                false
            }
            done.countDown()
        }
        done.await(10, TimeUnit.SECONDS)
        if (!ok || input == null) Log.w("JioCall", "video: the GL conversion stage did not start")
        return ok && input != null
    }

    /** Draws into these surfaces (the encoder's first) whenever frames arrive. */
    fun setTargets(surfaces: List<Surface>) {
        val done = CountDownLatch(1)
        handler.post {
            runCatching {
                targets.forEach { target ->
                    if (target.surface !in surfaces) {
                        EGL14.eglDestroySurface(display, target.egl)
                    }
                }
                targets.removeAll { it.surface !in surfaces }
                val have = targets.map { it.surface }.toSet()
                for (surface in surfaces) {
                    if (surface in have) continue
                    val egl = EGL14.eglCreateWindowSurface(
                        display,
                        config,
                        surface,
                        intArrayOf(EGL14.EGL_NONE),
                        0,
                    )
                    if (egl != null && egl != EGL14.EGL_NO_SURFACE) {
                        targets.add(Target(egl, surface))
                    } else {
                        Log.w("JioCall", "video: cannot draw into a ${surface} surface")
                    }
                }
            }.onFailure { Log.w("JioCall", "video: could not set GL targets: ${it.message}") }
            done.countDown()
        }
        done.await(3, TimeUnit.SECONDS)
    }

    fun stop() {
        val done = CountDownLatch(1)
        handler.post {
            runCatching {
                targets.forEach { runCatching { EGL14.eglDestroySurface(display, it.egl) } }
                targets.clear()
                runCatching { surfaceTexture.release() }
                runCatching { cameraSurface?.release() }
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    EGL14.eglDestroyContext(display, context)
                    EGL14.eglTerminate(display)
                }
            }
            done.countDown()
        }
        done.await(3, TimeUnit.SECONDS)
        thread.quitSafely()
    }

    private fun initGl(width: Int, height: Int) {
        cameraWidth = width
        cameraHeight = height
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0) {
            "no EGL config"
        }
        config = configs[0]
        context = EGL14.eglCreateContext(
            display,
            config,
            EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
            0,
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "no EGL context" }
        // Textures and the shader need a current context before any window exists.
        val pbuffer = EGL14.eglCreatePbufferSurface(
            display,
            config,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
            0,
        )
        check(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) { "eglMakeCurrent failed" }

        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        textureId = createExternalTexture()
        surfaceTexture = SurfaceTexture(textureId).apply {
            setDefaultBufferSize(cameraWidth, cameraHeight)
            setOnFrameAvailableListener { drawFrame() }
        }
        cameraSurface = Surface(surfaceTexture)
        input = cameraSurface
        positionBuffer = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        texCoordBuffer = floats(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        Log.i(
            "JioCall",
            "video: camera ${cameraWidth}x$cameraHeight, rotating $rotationDegrees°" +
                if (mirror) " (mirrored)" else "",
        )
    }

    private fun drawFrame() {
        handler.post {
            synchronized(frameLock) {
                if (!pendingFrame) {
                    pendingFrame = true
                    try {
                        draw()
                    } catch (t: Throwable) {
                        Log.w("JioCall", "video: GL draw failed: ${t.message}")
                    } finally {
                        pendingFrame = false
                    }
                }
            }
        }
    }

    private fun draw() {
        if (targets.isEmpty()) return
        surfaceTexture.updateTexImage()
        val st = FloatArray(16)
        surfaceTexture.getTransformMatrix(st)
        // The camera's transform already turns the stream upright on this
        // device (it swaps the picture's axes); only rotate ourselves when the
        // producer did not, or the picture would be turned twice.
        val producerTurns = abs(st[1]) > 0.5f || abs(st[4]) > 0.5f
        val quarter = producerTurns || rotationDegrees % 180 != 0
        val mvp = FloatArray(16)
        Matrix.setIdentityM(mvp, 0)
        if (!producerTurns && quarter) Matrix.rotateM(mvp, 0, rotationDegrees.toFloat(), 0f, 0f, 1f)
        val previewMvp = mvp.copyOf()
        // A selfie view is mirrored; what the far end receives is not.
        if (mirror) Matrix.scaleM(previewMvp, 0, -1f, 1f, 1f)

        // The upright picture's aspect decides the fitting rectangle.
        val imageWidth = if (quarter) cameraHeight else cameraWidth
        val imageHeight = if (quarter) cameraWidth else cameraHeight

        GLES20.glUseProgram(program)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uTexture"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTexMatrix"), 1, false, st, 0)
        GLES20.glVertexAttribPointer(positionSlot, 2, GLES20.GL_FLOAT, false, 0, positionBuffer)
        GLES20.glEnableVertexAttribArray(positionSlot)
        GLES20.glVertexAttribPointer(texSlot, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)
        GLES20.glEnableVertexAttribArray(texSlot)

        for ((index, target) in targets.withIndex()) {
            EGL14.eglMakeCurrent(display, target.egl, target.egl, context)
            GLES20.glUniformMatrix4fv(
                GLES20.glGetUniformLocation(program, "uMvp"),
                1,
                false,
                if (index == 0) mvp else previewMvp,
                0,
            )
            val width = IntArray(1)
            val height = IntArray(1)
            EGL14.eglQuerySurface(display, target.egl, EGL14.EGL_WIDTH, width, 0)
            EGL14.eglQuerySurface(display, target.egl, EGL14.EGL_HEIGHT, height, 0)
            val targetWidth = width[0].takeIf { it > 0 } ?: imageWidth
            val targetHeight = height[0].takeIf { it > 0 } ?: imageHeight
            GLES20.glViewport(0, 0, targetWidth, targetHeight)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            // Fit the picture inside the frame: never stretch it to fill.
            val scale = minOf(
                targetWidth.toFloat() / imageWidth,
                targetHeight.toFloat() / imageHeight,
            )
            val drawWidth = (imageWidth * scale).toInt().coerceAtLeast(1)
            val drawHeight = (imageHeight * scale).toInt().coerceAtLeast(1)
            GLES20.glViewport((targetWidth - drawWidth) / 2, (targetHeight - drawHeight) / 2, drawWidth, drawHeight)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            if (!loggedGeometry) {
                loggedGeometry = true
                Log.i(
                    "JioCall",
                    "video: picture ${imageWidth}x$imageHeight into ${targetWidth}x$targetHeight " +
                        "at ${drawWidth}x$drawHeight, texMatrix=${st.joinToString(",") { "%.2f".format(it) }}",
                )
            }
            val timestamp = surfaceTexture.timestamp
            if (timestamp > 0) {
                runCatching { EGLExt.eglPresentationTimeANDROID(display, target.egl, timestamp) }
            }
            EGL14.eglSwapBuffers(display, target.egl)
        }
    }

    private var cameraWidth = 640
    private var cameraHeight = 480
    private var loggedGeometry = false

    private fun createExternalTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun floats(vararg values: Float): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(values)
            position(0)
        }

    private val positionSlot: Int get() = GLES20.glGetAttribLocation(program, "aPosition")
    private val texSlot: Int get() = GLES20.glGetAttribLocation(program, "aTexCoord")

    private fun buildProgram(vertex: String, fragment: String): Int {
        val vs = GLES20.glCreateShader(GLES20.GL_VERTEX_SHADER)
        GLES20.glShaderSource(vs, vertex)
        GLES20.glCompileShader(vs)
        val fs = GLES20.glCreateShader(GLES20.GL_FRAGMENT_SHADER)
        GLES20.glShaderSource(fs, fragment)
        GLES20.glCompileShader(fs)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) { "shader link failed: ${GLES20.glGetProgramInfoLog(program)}" }
        return program
    }

    private companion object {
        const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            uniform mat4 uMvp;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = uMvp * aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """
    }
}
