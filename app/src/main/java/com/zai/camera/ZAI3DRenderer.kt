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

    fun loadZ3DModel(z3dBytes: ByteArray) {
        queueEvent {
            renderer.buildRGBPointCloudFromZ3D(z3dBytes)
            requestRender()
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val x = e.x
        val y = e.y
        when (e.action) {
            MotionEvent.ACTION_MOVE -> {
                val dx = x - previousX
                val dy = y - previousY
                renderer.angleY += dx * 0.45f
                renderer.angleX += dy * 0.45f
                requestRender()
            }
        }
        previousX = x
        previousY = y
        return true
    }
}

class ZAI3DRenderer : GLSurfaceView.Renderer {
    @Volatile var angleX = 15f
    @Volatile var angleY = 30f

    private val vPMatrix = FloatArray(16)
    private val projectionMatrix = FloatArray(16)
    private val viewMatrix = FloatArray(16)
    private val rotationMatrixX = FloatArray(16)
    private val rotationMatrixY = FloatArray(16)
    private val modelMatrix = FloatArray(16)

    private var program = 0
    private var vertexBuffer: FloatBuffer? = null
    private var colorBuffer: FloatBuffer? = null
    private var vertexCount = 0

    private val vertexShaderCode = """
        uniform mat4 uMVPMatrix;
        attribute vec4 vPosition;
        attribute vec4 vColor;
        varying vec4 fColor;
        void main() {
            gl_Position = uMVPMatrix * vPosition;
            gl_PointSize = 6.0;
            fColor = vColor;
        }
    """.trimIndent()

    private val fragmentShaderCode = """
        precision mediump float;
        varying vec4 fColor;
        void main() {
            gl_FragColor = fColor;
        }
    """.trimIndent()

    init {
        buildDefaultRGBMesh()
    }

    private fun buildDefaultRGBMesh() {
        val pts = ArrayList<Float>()
        val cols = ArrayList<Float>()
        val rings = 30
        val steps = 30
        for (i in 0 until rings) {
            val theta = (2.0 * Math.PI * i) / rings
            for (j in 0 until steps) {
                val phi = (Math.PI * j) / steps - (Math.PI / 2.0)
                val r = 0.6f + 0.1f * sin(3.0 * theta).toFloat()
                val x = r * cos(phi).toFloat() * cos(theta).toFloat()
                val y = r * sin(phi).toFloat()
                val z = r * cos(phi).toFloat() * sin(theta).toFloat()
                pts.add(x); pts.add(y); pts.add(z)
                cols.add(0.2f + 0.6f * (i.toFloat() / rings))
                cols.add(0.6f + 0.4f * (j.toFloat() / steps))
                cols.add(0.9f)
                cols.add(1.0f)
            }
        }
        uploadBuffers(pts, cols)
    }

    fun buildRGBPointCloudFromZ3D(data: ByteArray) {
        if (data.size < 16) return
        val sliceCount = ((data[8].toInt() and 0xFF) shl 24) or
                ((data[9].toInt() and 0xFF) shl 16) or
                ((data[10].toInt() and 0xFF) shl 8) or
                (data[11].toInt() and 0xFF)

        if (sliceCount <= 0) return
        val cropSize = 48
        val sliceByteLen = cropSize * cropSize * 3
        val recordStride = 3 + sliceByteLen + (cropSize * cropSize)
        var offset = 12

        val pts = ArrayList<Float>()
        val cols = ArrayList<Float>()

        for (s in 0 until sliceCount) {
            if (offset + recordStride > data.size) break
            val theta = (2.0 * Math.PI * s) / sliceCount
            val cosT = cos(theta).toFloat()
            val sinT = sin(theta).toFloat()
            val sliceStart = offset + 3

            for (row in 0 until cropSize step 2) {
                val yNorm = ((row / (cropSize - 1).toFloat()) - 0.5f) * 1.2f
                for (col in 0 until cropSize step 2) {
                    val pixelIdx = sliceStart + (row * cropSize + col) * 3
                    if (pixelIdx + 2 >= data.size) break
                    val red = (data[pixelIdx].toInt() and 0xFF) / 255.0f
                    val green = (data[pixelIdx + 1].toInt() and 0xFF) / 255.0f
                    val blue = (data[pixelIdx + 2].toInt() and 0xFF) / 255.0f

                    val xLocal = ((col / (cropSize - 1).toFloat()) - 0.5f) * 0.8f
                    val depthZ = 0.3f + red * 0.4f

                    val worldX = xLocal * cosT + depthZ * sinT
                    val worldZ = -xLocal * sinT + depthZ * cosT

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
            uploadBuffers(pts, cols)
        }
    }

    private fun uploadBuffers(pts: List<Float>, cols: List<Float>) {
        vertexCount = pts.size / 3
        vertexBuffer = ByteBuffer.allocateDirect(pts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(pts.toFloatArray())
            position(0)
        }
        colorBuffer = ByteBuffer.allocateDirect(cols.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(cols.toFloatArray())
            position(0)
        }
    }

    override fun onSurfaceCreated(unused: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0.01f, 0.02f, 0.09f, 1.0f)
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        val vShader = loadShader(GLES20.GL_VERTEX_SHADER, vertexShaderCode)
        val fShader = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentShaderCode)
        program = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vShader)
            GLES20.glAttachShader(it, fShader)
            GLES20.glLinkProgram(it)
        }
    }

    override fun onSurfaceChanged(unused: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        val ratio = width.toFloat() / height.coerceAtLeast(1).toFloat()
        Matrix.frustumM(projectionMatrix, 0, -ratio, ratio, -1f, 1f, 1.5f, 10f)
    }

    override fun onDrawFrame(unused: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val vb = vertexBuffer ?: return
        val cb = colorBuffer ?: return

        Matrix.setLookAtM(viewMatrix, 0, 0f, 0f, 2.6f, 0f, 0f, 0f, 0f, 1f, 0f)
        Matrix.setIdentityM(modelMatrix, 0)
        Matrix.rotateM(rotationMatrixX, 0, angleX, 1f, 0f, 0f)
        Matrix.rotateM(rotationMatrixY, 0, angleY, 0f, 1f, 0f)
        Matrix.multiplyMM(modelMatrix, 0, rotationMatrixY, 0, rotationMatrixX, 0)

        val mvMatrix = FloatArray(16)
        Matrix.multiplyMM(mvMatrix, 0, viewMatrix, 0, modelMatrix, 0)
        Matrix.multiplyMM(vPMatrix, 0, projectionMatrix, 0, mvMatrix, 0)

        GLES20.glUseProgram(program)
        val posHandle = GLES20.glGetAttribLocation(program, "vPosition")
        val colHandle = GLES20.glGetAttribLocation(program, "vColor")
        val mvpHandle = GLES20.glGetUniformLocation(program, "uMVPMatrix")

        GLES20.glEnableVertexAttribArray(posHandle)
        GLES20.glVertexAttribPointer(posHandle, 3, GLES20.GL_FLOAT, false, 12, vb)

        GLES20.glEnableVertexAttribArray(colHandle)
        GLES20.glVertexAttribPointer(colHandle, 4, GLES20.GL_FLOAT, false, 16, cb)

        GLES20.glUniformMatrix4fv(mvpHandle, 1, false, vPMatrix, 0)
        GLES20.glDrawArrays(GLES20.GL_POINTS, 0, vertexCount)

        GLES20.glDisableVertexAttribArray(posHandle)
        GLES20.glDisableVertexAttribArray(colHandle)
    }

    private fun loadShader(type: Int, shaderCode: String): Int {
        return GLES20.glCreateShader(type).also { shader ->
            GLES20.glShaderSource(shader, shaderCode)
            GLES20.glCompileShader(shader)
        }
    }
}

