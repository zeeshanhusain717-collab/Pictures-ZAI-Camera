package com.zai.camera

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.view.MotionEvent
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.sin

class ZAI3DGLSurfaceView(context: Context) : GLSurfaceView(context) {
    private val renderer: ZAI3DRenderer
    private var previousX = 0f
    private var previousY = 0f

    init {
        setEGLContextClientVersion(2)
        renderer = ZAI3DRenderer()
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun loadZ3DModel(z3dBytes: ByteArray): Int {
        var loadedVertices = 0
        queueEvent {
            loadedVertices = renderer.buildMeshFromZ3D(z3dBytes)
            requestRender()
        }
        return loadedVertices
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val x = e.x
        val y = e.y
        when (e.action) {
            MotionEvent.ACTION_MOVE -> {
                val dx = x - previousX
                val dy = y - previousY
                renderer.angleY += dx * 0.5f
                renderer.angleX += dy * 0.5f
                requestRender()
            }
        }
        previousX = x
        previousY = y
        return true
    }
}

class ZAI3DRenderer : GLSurfaceView.Renderer {
    @Volatile var angleX = 18f
    @Volatile var angleY = 35f

    private val mvpMatrix = FloatArray(16)
    private val projectionMatrix = FloatArray(16)
    private val viewMatrix = FloatArray(16)
    private val modelMatrix = FloatArray(16)
    private val rotationMatrixX = FloatArray(16)
    private val rotationMatrixY = FloatArray(16)

    private var program = 0
    private var vertexBuffer: FloatBuffer? = null
    private var colorBuffer: FloatBuffer? = null
    private var vertexCount = 0

    private val vs = """
        uniform mat4 uMVPMatrix;
        attribute vec4 vPosition;
        attribute vec4 vColor;
        varying vec4 fColor;
        void main() {
            gl_Position = uMVPMatrix * vPosition;
            gl_PointSize = 5.0;
            fColor = vColor;
        }
    """.trimIndent()

    private val fs = """
        precision mediump float;
        varying vec4 fColor;
        void main() {
            gl_FragColor = fColor;
        }
    """.trimIndent()

    init {
        buildDefaultDemoMesh()
    }

    private fun buildDefaultDemoMesh() {
        val pts = ArrayList<Float>()
        val cols = ArrayList<Float>()
        val rings = 24
        val steps = 24
        for (i in 0 until rings) {
            val theta = (2.0 * Math.PI * i) / rings
            for (j in 0 until steps) {
                val phi = (Math.PI * j) / steps - (Math.PI / 2.0)
                val r = 0.65f + 0.08f * sin(6.0 * phi).toFloat()
                val x = r * cos(phi).toFloat() * cos(theta).toFloat()
                val y = r * sin(phi).toFloat()
                val z = r * cos(phi).toFloat() * sin(theta).toFloat()
                pts.add(x); pts.add(y); pts.add(z)
                cols.add(0.25f + 0.7f * (i.toFloat() / rings))
                cols.add(0.75f)
                cols.add(0.95f)
                cols.add(1.0f)
            }
        }
        updateBuffers(pts, cols)
    }

    /**
     * Format ZAIMESH7:
     * Bytes 0..7   : "ZAIMESH7" (8 bytes)
     * Bytes 8..11  : sliceCount (Big-Endian Int, 4 bytes)
     * Bytes 12..15 : cropSize (Big-Endian Int, 4 bytes)
     * Per slice from offset 16:
     *   - 3 bytes: projX, projZ, xorParity
     *   - cropSize * cropSize * 3 bytes: RGB
     *   - cropSize * cropSize bytes: Smoothed Depth (0..255)
     */
    fun buildMeshFromZ3D(data: ByteArray): Int {
        if (data.size < 20) return 0
        val header = String(data, 0, 8, Charsets.UTF_8)
        if (header != "ZAIMESH7") return 0

        val sliceCount = ByteBuffer.wrap(data, 8, 4).order(ByteOrder.BIG_ENDIAN).getInt()
        val cropSize = ByteBuffer.wrap(data, 12, 4).order(ByteOrder.BIG_ENDIAN).getInt()
        if (sliceCount <= 0 || cropSize <= 0) return 0

        val rgbLen = cropSize * cropSize * 3
        val depthLen = cropSize * cropSize
        val recordStride = 3 + rgbLen + depthLen
        var offset = 16

        val pts = ArrayList<Float>()
        val cols = ArrayList<Float>()

        for (s in 0 until sliceCount) {
            if (offset + recordStride > data.size) break
            val theta = (2.0 * Math.PI * s) / sliceCount.coerceAtLeast(1)
            val cosT = cos(theta).toFloat()
            val sinT = sin(theta).toFloat()

            val rgbStart = offset + 3
            val depthStart = rgbStart + rgbLen

            for (row in 0 until cropSize step 2) {
                val yNorm = ((row / (cropSize - 1).toFloat()) - 0.5f) * 1.3f
                for (col in 0 until cropSize step 2) {
                    val pixIdx = row * cropSize + col
                    val rgbIdx = rgbStart + pixIdx * 3
                    if (rgbIdx + 2 >= data.size || depthStart + pixIdx >= data.size) break

                    val depthVal = (data[depthStart + pixIdx].toInt() and 0xFF) / 255.0f
                    val red = (data[rgbIdx].toInt() and 0xFF) / 255.0f
                    val green = (data[rgbIdx + 1].toInt() and 0xFF) / 255.0f
                    val blue = (data[rgbIdx + 2].toInt() and 0xFF) / 255.0f

                    val xLocal = ((col / (cropSize - 1).toFloat()) - 0.5f) * 1.0f
                    val radialZ = 0.25f + depthVal * 0.65f

                    val worldX = xLocal * cosT + radialZ * sinT
                    val worldZ = -xLocal * sinT + radialZ * cosT

                    pts.add(worldX)
                    pts.add(-yNorm)
                    pts.add(worldZ)

                    cols.add(red)
                    cols.add(green)
                    cols.add(blue)
                    cols.add(1.0f)
                }
            }
            offset += recordStride
        }

        if (pts.isNotEmpty()) {
            updateBuffers(pts, cols)
        }
        return pts.size / 3
    }

    private fun updateBuffers(pts: List<Float>, cols: List<Float>) {
        vertexCount = pts.size / 3
        vertexBuffer = ByteBuffer.allocateDirect(pts.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(pts.toFloatArray())
                position(0)
            }
        colorBuffer = ByteBuffer.allocateDirect(cols.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(cols.toFloatArray())
                position(0)
            }
    }

    override fun onSurfaceCreated(g: GL10?, c: EGLConfig?) {
        GLES20.glClearColor(0.02f, 0.04f, 0.12f, 1.0f)
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        val v = loadShader(GLES20.GL_VERTEX_SHADER, vs)
        val f = loadShader(GLES20.GL_FRAGMENT_SHADER, fs)
        program = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, v)
            GLES20.glAttachShader(it, f)
            GLES20.glLinkProgram(it)
        }
    }

    override fun onSurfaceChanged(g: GL10?, w: Int, h: Int) {
        GLES20.glViewport(0, 0, w, h)
        val ratio = w.toFloat() / h.coerceAtLeast(1).toFloat()
        Matrix.frustumM(projectionMatrix, 0, -ratio, ratio, -1f, 1f, 1.5f, 12f)
    }

    override fun onDrawFrame(g: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val vb = vertexBuffer ?: return
        val cb = colorBuffer ?: return

        Matrix.setLookAtM(viewMatrix, 0, 0f, 0f, 3.2f, 0f, 0f, 0f, 0f, 1.0f, 0f)
        Matrix.setIdentityM(modelMatrix, 0)
        Matrix.rotateM(rotationMatrixX, 0, angleX, 1f, 0f, 0f)
        Matrix.rotateM(rotationMatrixY, 0, angleY, 0f, 1f, 0f)
        Matrix.multiplyMM(modelMatrix, 0, rotationMatrixY, 0, rotationMatrixX, 0)

        val mvMatrix = FloatArray(16)
        Matrix.multiplyMM(mvMatrix, 0, viewMatrix, 0, modelMatrix, 0)
        Matrix.multiplyMM(mvpMatrix, 0, projectionMatrix, 0, mvMatrix, 0)

        GLES20.glUseProgram(program)
        val ph = GLES20.glGetAttribLocation(program, "vPosition")
        val ch = GLES20.glGetAttribLocation(program, "vColor")
        val mh = GLES20.glGetUniformLocation(program, "uMVPMatrix")

        GLES20.glEnableVertexAttribArray(ph)
        GLES20.glVertexAttribPointer(ph, 3, GLES20.GL_FLOAT, false, 12, vb)

        GLES20.glEnableVertexAttribArray(ch)
        GLES20.glVertexAttribPointer(ch, 4, GLES20.GL_FLOAT, false, 16, cb)

        GLES20.glUniformMatrix4fv(mh, 1, false, mvpMatrix, 0)
        GLES20.glDrawArrays(GLES20.GL_POINTS, 0, vertexCount)

        GLES20.glDisableVertexAttribArray(ph)
        GLES20.glDisableVertexAttribArray(ch)
    }

    private fun loadShader(type: Int, code: String): Int {
        return GLES20.glCreateShader(type).also { s ->
            GLES20.glShaderSource(s, code)
            GLES20.glCompileShader(s)
        }
    }
}
