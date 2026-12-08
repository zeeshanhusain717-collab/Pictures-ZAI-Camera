package com.zai.camera

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_CAMERA_AUDIO = 101
        private const val CROP_SIZE = 48
        private const val FOCAL_LENGTH = 520.0f
        private const val BASELINE_DIST = 0.08f
        private const val CAPTURE_DURATION_SEC = 15
    }

    private lateinit var cameraScreenLayout: LinearLayout
    private lateinit var viewerScreenLayout: LinearLayout

    private lateinit var previewView: PreviewView
    private lateinit var statusTv: TextView
    private lateinit var timerTv: TextView
    private lateinit var debugInfoTv: TextView
    private lateinit var captureBtn: Button
    private lateinit var openViewerBtn: Button
    private lateinit var share3DBtn: Button
    private lateinit var hintTv: TextView
    private lateinit var boundingBoxView: View
    private lateinit var viewerInfoTv: TextView
    private lateinit var timerProgressBar: ProgressBar
    private var glSurfaceView: ZAI3DGLSurfaceView? = null

    private var cameraExecutor: ExecutorService? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null

    @Volatile private var isLocked = false
    @Volatile private var isRecording = false
    private var recordingVideoFile: File? = null

    private val handler = Handler(Looper.getMainLooper())
    private var timerRunnable: Runnable? = null
    private var remainingTimeSec = CAPTURE_DURATION_SEC

    private val zaiFrameBufferList = ArrayList<ZAISliceFrame>()
    private var previousLumaGrid: FloatArray? = null

    private var latestZ3DData: ByteArray? = null
    private var latestShareableUri: Uri? = null
    private var lastSavedVideoPath: String = "None"
    private var lastSavedZ3DPath: String = "None"

    data class ZAISliceFrame(
        val rgbBytes: ByteArray,
        val depthMap: FloatArray
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cameraExecutor = Executors.newSingleThreadExecutor()

        val rootContainer = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            setBackgroundColor(Color.parseColor("#0F172A"))
        }

        setupCameraScreen()
        setupViewerScreen()

        rootContainer.addView(cameraScreenLayout)
        rootContainer.addView(viewerScreenLayout)
        setContentView(rootContainer)

        if (allPermissionsGranted()) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
                REQ_CAMERA_AUDIO
            )
        }
    }

    private fun setupCameraScreen() {
        cameraScreenLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -1)
        }

        val titleTv = TextView(this).apply {
            text = "🤖 ZAI 3D Pro Engine (Dev Mode)"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 28, 0, 6)
        }

        statusTv = TextView(this).apply {
            text = "Status: Ready • Long-press screen to lock object"
            textSize = 13f
            setTextColor(Color.parseColor("#38BDF8"))
            gravity = Gravity.CENTER
            setPadding(16, 0, 16, 6)
        }

        debugInfoTv = TextView(this).apply {
            text = "Slices: 0 | Z3D: 0 KB | Video: Saved in Storage (Not Deleted)"
            textSize = 11f
            setTextColor(Color.parseColor("#CBD5E1"))
            setBackgroundColor(Color.parseColor("#1E293B"))
            gravity = Gravity.CENTER
            setPadding(12, 8, 12, 8)
        }

        val frameLayout = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }

        previewView = PreviewView(this).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
        }

        boundingBoxView = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(440, 440).apply {
                gravity = Gravity.CENTER
            }
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(8, Color.parseColor("#38BDF8"))
                cornerRadius = 20f
            }
        }

        hintTv = TextView(this).apply {
            text = "📦 Long-Press to Lock Object • Auto 15s 360° Capture"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            gravity = Gravity.CENTER
            setPadding(12, 20, 12, 0)
        }

        timerTv = TextView(this).apply {
            text = "⏱️ Timer: 00 / 15s (Idle)"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FBBF24"))
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(12, 12, 12, 12)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC0F172A"))
                cornerRadius = 16f
            }
            layoutParams = FrameLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                setMargins(0, 0, 0, 24)
            }
        }

        frameLayout.addView(previewView)
        frameLayout.addView(boundingBoxView)
        frameLayout.addView(hintTv)
        frameLayout.addView(timerTv)

        val controlLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(20, 18, 20, 28)
            setBackgroundColor(Color.parseColor("#1E293B"))
        }

        timerProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = CAPTURE_DURATION_SEC
            progress = 0
            visibility = View.GONE
            progressTintList = ColorStateList.valueOf(Color.parseColor("#10B981"))
            layoutParams = LinearLayout.LayoutParams(-1, 22).apply {
                setMargins(8, 0, 8, 14)
            }
        }

        captureBtn = Button(this).apply {
            text = "🔴 Start 15s Auto 360° ZAI Capture"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setBackgroundColor(Color.parseColor("#10B981"))
            setTextColor(Color.WHITE)
            setOnClickListener { toggleVideoCapture() }
            layoutParams = LinearLayout.LayoutParams(-1, 130).apply {
                setMargins(0, 0, 0, 14)
            }
        }

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, 125)
        }

        openViewerBtn = Button(this).apply {
            text = "🧊 3D Viewer"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setBackgroundColor(Color.parseColor("#3B82F6"))
            setTextColor(Color.WHITE)
            setOnClickListener { open3DModelViewer() }
            layoutParams = LinearLayout.LayoutParams(0, -1, 1f).apply {
                setMargins(0, 0, 8, 0)
            }
        }

        share3DBtn = Button(this).apply {
            text = "📤 Share 3D Model"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setBackgroundColor(Color.parseColor("#8B5CF6"))
            setTextColor(Color.WHITE)
            setOnClickListener { share3DInteractiveModel() }
            layoutParams = LinearLayout.LayoutParams(0, -1, 1f).apply {
                setMargins(8, 0, 0, 0)
            }
        }

        bottomRow.addView(openViewerBtn)
        bottomRow.addView(share3DBtn)

        controlLayout.addView(timerProgressBar)
        controlLayout.addView(captureBtn)
        controlLayout.addView(bottomRow)

        cameraScreenLayout.addView(titleTv)
        cameraScreenLayout.addView(statusTv)
        cameraScreenLayout.addView(debugInfoTv)
        cameraScreenLayout.addView(frameLayout)
        cameraScreenLayout.addView(controlLayout)

        previewView.setOnLongClickListener {
            if (isRecording) {
                Toast.makeText(this, "Recording chal rahi hai (15s auto stop)", Toast.LENGTH_SHORT).show()
                return@setOnLongClickListener true
            }
            isLocked = !isLocked
            if (isLocked) {
                statusTv.text = "🔒 Locked: Object Ready for 15s Auto 360° Scan"
                statusTv.setTextColor(Color.parseColor("#34D399"))
                hintTv.text = "🔒 OBJECT LOCKED • Tap Start for 15s Capture"
                hintTv.setTextColor(Color.parseColor("#34D399"))
                (boundingBoxView.background as GradientDrawable).setStroke(10, Color.parseColor("#10B981"))
                Toast.makeText(this, "Object Locked!", Toast.LENGTH_SHORT).show()
            } else {
                statusTv.text = "Status: Unlocked • Long-press screen to lock"
                statusTv.setTextColor(Color.parseColor("#38BDF8"))
                hintTv.text = "📦 Long-Press to Lock Object • Auto 15s 360° Capture"
                hintTv.setTextColor(Color.parseColor("#38BDF8"))
                (boundingBoxView.background as GradientDrawable).setStroke(8, Color.parseColor("#38BDF8"))
                Toast.makeText(this, "Object Unlocked", Toast.LENGTH_SHORT).show()
            }
            true
        }
    }

    private fun setupViewerScreen() {
        viewerScreenLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -1)
            setBackgroundColor(Color.parseColor("#020617"))
        }

        val viewerHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(20, 25, 20, 20)
            setBackgroundColor(Color.parseColor("#1E293B"))
        }

        val backToCamBtn = Button(this).apply {
            text = "⬅ Camera"
            setBackgroundColor(Color.parseColor("#475569"))
            setTextColor(Color.WHITE)
            setOnClickListener { close3DModelViewer() }
        }

        viewerInfoTv = TextView(this).apply {
            text = "  🧊 ZAI 3D Mesh Viewer"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }

        val vShareBtn = Button(this).apply {
            text = "📤 Share"
            setBackgroundColor(Color.parseColor("#8B5CF6"))
            setTextColor(Color.WHITE)
            setOnClickListener { share3DInteractiveModel() }
        }

        viewerHeader.addView(backToCamBtn)
        viewerHeader.addView(viewerInfoTv)
        viewerHeader.addView(vShareBtn)

        val glContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        glSurfaceView = ZAI3DGLSurfaceView(this)
        glContainer.addView(glSurfaceView)

        val viewerFooterTv = TextView(this).apply {
            text = "👆 Touch & Drag to rotate 360° | Video & Z3D both saved in storage"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER
            setPadding(16, 20, 16, 30)
            setBackgroundColor(Color.parseColor("#1E293B"))
        }

        viewerScreenLayout.addView(viewerHeader)
        viewerScreenLayout.addView(glContainer)
        viewerScreenLayout.addView(viewerFooterTv)
    }

    private fun open3DModelViewer() {
        val dataToLoad = latestZ3DData ?: loadLatestZ3DFromLocalStorage()
        if (dataToLoad != null && dataToLoad.size >= 20) {
            glSurfaceView?.loadZ3DModel(dataToLoad)
            viewerInfoTv.text = "  🧊 ZAI 3D (${dataToLoad.size / 1024} KB)"
        } else {
            viewerInfoTv.text = "  🧊 Demo 3D Mesh (No scan loaded yet)"
            Toast.makeText(this, "Demo 3D Mesh dikh raha hai. Pehle 15s scan karein.", Toast.LENGTH_LONG).show()
        }
        cameraScreenLayout.visibility = View.GONE
        viewerScreenLayout.visibility = View.VISIBLE
        glSurfaceView?.onResume()
    }

    private fun close3DModelViewer() {
        glSurfaceView?.onPause()
        viewerScreenLayout.visibility = View.GONE
        cameraScreenLayout.visibility = View.VISIBLE
    }

    private fun loadLatestZ3DFromLocalStorage(): ByteArray? {
        return try {
            val localDir = File(filesDir, "ZAI_3D_Lab")
            val latest = localDir.listFiles { f -> f.name.endsWith(".z3d") }?.maxByOrNull { it.lastModified() }
            latest?.readBytes()
        } catch (e: Exception) {
            null
        }
    }

    private fun allPermissionsGranted() = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO
    ).all {
        ContextCompat.checkSelfPermission(baseContext, it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA_AUDIO && allPermissionsGranted()) {
            startCamera()
        } else {
            Toast.makeText(this, "Camera aur Mic ki permission zaroori hai!", Toast.LENGTH_LONG).show()
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.HD))
                .build()
            videoCapture = VideoCapture.withOutput(recorder)

            val imageAnalysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            imageAnalysis.setAnalyzer(cameraExecutor!!) { imageProxy ->
                if (isRecording && isLocked) {
                    extractAndTriangulateDepth(imageProxy)
                }
                imageProxy.close()
            }

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    videoCapture,
                    imageAnalysis
                )
            } catch (exc: Exception) {
                exc.printStackTrace()
                statusTv.text = "Camera Error: ${exc.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun extractAndTriangulateDepth(image: ImageProxy) {
        if (zaiFrameBufferList.size >= 150) return

        val planes = image.planes
        val yBuffer = planes[0].buffer
        val uBuffer = planes[1].buffer
        val vBuffer = planes[2].buffer

        val width = image.width
        val height = image.height
        val startX = ((width - CROP_SIZE) / 2).coerceAtLeast(0)
        val startY = ((height - CROP_SIZE) / 2).coerceAtLeast(0)

        val rgbPacket = ByteArray(CROP_SIZE * CROP_SIZE * 3)
        val currentLuma = FloatArray(CROP_SIZE * CROP_SIZE)
        val depthMap = FloatArray(CROP_SIZE * CROP_SIZE)

        var rgbIdx = 0
        var pixIdx = 0

        for (y in startY until (startY + CROP_SIZE).coerceAtMost(height)) {
            for (x in startX until (startX + CROP_SIZE).coerceAtMost(width)) {
                val yPos = y * width + x
                if (yPos < yBuffer.limit()) {
                    val yVal = (yBuffer.get(yPos).toInt() and 0xFF)
                    currentLuma[pixIdx] = yVal / 255.0f

                    val uPos = (y / 2) * (width / 2) + (x / 2)
                    val vPos = uPos
                    val uVal = if (uPos < uBuffer.limit()) (uBuffer.get(uPos).toInt() and 0xFF) - 128 else 0
                    val vVal = if (vPos < vBuffer.limit()) (vBuffer.get(vPos).toInt() and 0xFF) - 128 else 0

                    val r = (yVal + 1.402f * vVal).coerceIn(0f, 255f).toInt().toByte()
                    val g = (yVal - 0.344136f * uVal - 0.714136f * vVal).coerceIn(0f, 255f).toInt().toByte()
                    val b = (yVal + 1.772f * uVal).coerceIn(0f, 255f).toInt().toByte()

                    rgbPacket[rgbIdx++] = r
                    rgbPacket[rgbIdx++] = g
                    rgbPacket[rgbIdx++] = b
                    pixIdx++
                }
            }
        }

        val prevLuma = previousLumaGrid
        for (row in 0 until CROP_SIZE) {
            for (col in 0 until CROP_SIZE) {
                val idx = row * CROP_SIZE + col
                val curVal = currentLuma[idx]
                var bestShift = 1.0f
                if (prevLuma != null) {
                    var minDiff = 999f
                    for (shift in -2..2) {
                        val searchCol = (col + shift).coerceIn(0, CROP_SIZE - 1)
                        val diff = abs(curVal - prevLuma[row * CROP_SIZE + searchCol])
                        if (diff < minDiff) {
                            minDiff = diff
                            bestShift = abs(shift).toFloat() + 1.0f
                        }
                    }
                }
                val rawTriangulatedZ = (FOCAL_LENGTH * BASELINE_DIST) / (bestShift * 30.0f)
                depthMap[idx] = (0.3f + rawTriangulatedZ.coerceIn(0.05f, 0.5f) * 0.5f + curVal * 0.15f)
            }
        }
        previousLumaGrid = currentLuma

        synchronized(zaiFrameBufferList) {
            zaiFrameBufferList.add(ZAISliceFrame(rgbPacket, depthMap))
        }
    }

    private fun toggleVideoCapture() {
        if (!isLocked) {
            Toast.makeText(this, "Pehle screen par long-press karke object lock karein!", Toast.LENGTH_LONG).show()
            return
        }
        if (!isRecording) {
            startAutoRecording()
        } else {
            stopAutoRecording()
        }
    }

    private fun startAutoRecording() {
        val vidCapture = this.videoCapture ?: return
        synchronized(zaiFrameBufferList) {
            zaiFrameBufferList.clear()
        }
        previousLumaGrid = null

        val labDir = File(filesDir, "ZAI_3D_Lab")
        if (!labDir.exists()) labDir.mkdirs()
        val stamp = System.currentTimeMillis()
        recordingVideoFile = File(labDir, "ZAI_RAW_VIDEO_$stamp.mp4")

        val fileOutputOptions = FileOutputOptions.Builder(recordingVideoFile!!).build()
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return
        }

        activeRecording = vidCapture.output
            .prepareRecording(this, fileOutputOptions)
            .withAudioEnabled()
            .start(ContextCompat.getMainExecutor(this)) { recordEvent ->
                when (recordEvent) {
                    is VideoRecordEvent.Start -> {
                        isRecording = true
                        remainingTimeSec = CAPTURE_DURATION_SEC
                        captureBtn.text = "⏹️ Stop Early (Auto Stops at 15s)"
                        captureBtn.setBackgroundColor(Color.parseColor("#EF4444"))
                        timerProgressBar.progress = 0
                        timerProgressBar.visibility = View.VISIBLE
                        timerTv.visibility = View.VISIBLE
                        timerTv.text = "⏱️ Recording: ${remainingTimeSec}s left"
                        statusTv.text = "🔴 Recording 360° • Rotate around object..."
                        statusTv.setTextColor(Color.parseColor("#F87171"))
                        startCountdownTimer()
                    }
                    is VideoRecordEvent.Finalize -> {
                        isRecording = false
                        stopCountdownTimer()
                        timerProgressBar.visibility = View.GONE
                        timerTv.visibility = View.GONE
                        if (!recordEvent.hasError()) {
                            processLayersAndSaveBothVideoAnd3D(stamp)
                        } else {
                            statusTv.text = "Video Error: ${recordEvent.error}"
                            resetCaptureButton()
                        }
                        activeRecording = null
                    }
                }
            }
    }

    private fun stopAutoRecording() {
        activeRecording?.stop()
    }

    private fun startCountdownTimer() {
        stopCountdownTimer()
        timerRunnable = object : Runnable {
            override fun run() {
                if (!isRecording) return
                val elapsed = CAPTURE_DURATION_SEC - remainingTimeSec
                timerProgressBar.progress = elapsed.coerceIn(0, CAPTURE_DURATION_SEC)
                timerTv.text = "⏱️ Recording: ${remainingTimeSec}s left (${elapsed}/${CAPTURE_DURATION_SEC}s)"
                debugInfoTv.text = "Slices: ${zaiFrameBufferList.size} | Timer: ${elapsed}s / ${CAPTURE_DURATION_SEC}s"

                if (remainingTimeSec <= 0) {
                    stopAutoRecording()
                    return
                }
                remainingTimeSec--
                handler.postDelayed(this, 1000L)
            }
        }
        handler.post(timerRunnable!!)
    }

    private fun stopCountdownTimer() {
        timerRunnable?.let { handler.removeCallbacks(it) }
        timerRunnable = null
        timerProgressBar.progress = 0
    }

    private fun processLayersAndSaveBothVideoAnd3D(stamp: Long) {
        captureBtn.isEnabled = false
        captureBtn.text = "⚙️ Processing Video -> 3D Mesh..."
        captureBtn.setBackgroundColor(Color.parseColor("#F59E0B"))
        statusTv.text = "🟡 Converting frames to 3D Mesh & keeping raw video..."
        statusTv.setTextColor(Color.parseColor("#FBBF24"))

        cameraExecutor?.execute {
            try {
                val videoFile = recordingVideoFile
                if (videoFile == null || !videoFile.exists()) {
                    runOnUiThread {
                        statusTv.text = "❌ Video file missing"
                        resetCaptureButton()
                    }
                    return@execute
                }

                // Export raw video to Downloads/ZAI_3D_Lab as well so user can see/compare both
                val videoBytes = videoFile.readBytes()
                val exportedVideoUri = saveToPublicDownloads("ZAI_RAW_VIDEO_$stamp.mp4", "video/mp4", videoBytes)
                lastSavedVideoPath = exportedVideoUri?.toString() ?: videoFile.absolutePath

                val retriever = MediaMetadataRetriever()
                retriever.setDataSource(videoFile.absolutePath)
                val keyFrameBitmap = retriever.getFrameAtTime(500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                retriever.release()

                val geometryStream = ByteArrayOutputStream()
                geometryStream.write("ZAIMESH7".toByteArray(Charsets.UTF_8))

                val webPointsJs = StringBuilder()
                val sliceCount: Int

                synchronized(zaiFrameBufferList) {
                    sliceCount = zaiFrameBufferList.size
                    geometryStream.write(
                        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(sliceCount).array()
                    )
                    geometryStream.write(
                        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(CROP_SIZE).array()
                    )

                    val effectiveSlices = sliceCount.coerceAtLeast(1)
                    for (i in 0 until sliceCount) {
                        val slice = zaiFrameBufferList[i]
                        val smoothedDepth = applyGaussianSurfaceSmoothing(slice.depthMap, CROP_SIZE, CROP_SIZE)

                        val theta = (2.0 * Math.PI * i) / effectiveSlices
                        val cosT = cos(theta).toFloat()
                        val sinT = sin(theta).toFloat()

                        val projX = (cosT * 110).toInt().toByte()
                        val projZ = (sinT * 110).toInt().toByte()
                        var xorParity: Byte = 0
                        for (b in slice.rgbBytes) {
                            xorParity = (xorParity.toInt() xor b.toInt()).toByte()
                        }

                        geometryStream.write(byteArrayOf(projX, projZ, xorParity))
                        geometryStream.write(slice.rgbBytes)

                        val depthBytes = ByteArray(CROP_SIZE * CROP_SIZE)
                        for (p in smoothedDepth.indices) {
                            depthBytes[p] = (smoothedDepth[p] * 255f).toInt().coerceIn(0, 255).toByte()
                        }
                        geometryStream.write(depthBytes)

                        if (i % 2 == 0) {
                            for (r in 0 until CROP_SIZE step 4) {
                                val yNorm = ((r / (CROP_SIZE - 1f)) - 0.5f) * 1.2f
                                for (c in 0 until CROP_SIZE step 4) {
                                    val idx = r * CROP_SIZE + c
                                    val xLoc = ((c / (CROP_SIZE - 1f)) - 0.5f) * 0.9f
                                    val dZ = smoothedDepth[idx] * 0.9f
                                    val wx = xLoc * cosT + dZ * sinT
                                    val wz = -xLoc * sinT + dZ * cosT
                                    val red = slice.rgbBytes[idx * 3].toInt() and 0xFF
                                    val grn = slice.rgbBytes[idx * 3 + 1].toInt() and 0xFF
                                    val blu = slice.rgbBytes[idx * 3 + 2].toInt() and 0xFF
                                    webPointsJs.append(
                                        String.format("[%.2f,%.2f,%.2f,%d,%d,%d],", wx, -yNorm, wz, red, grn, blu)
                                    )
                                }
                            }
                        }
                    }
                    zaiFrameBufferList.clear()
                }

                val z3dPayload = geometryStream.toByteArray()
                latestZ3DData = z3dPayload

                // Save .z3d in app storage + public Downloads/ZAI_3D_Lab
                val localZ3DFile = File(filesDir, "ZAI_3D_Lab/ZAI_MESH_$stamp.z3d")
                localZ3DFile.writeBytes(z3dPayload)
                val exportedZ3DUri = saveToPublicDownloads("ZAI_MESH_$stamp.z3d", "application/octet-stream", z3dPayload)
                lastSavedZ3DPath = exportedZ3DUri?.toString() ?: localZ3DFile.absolutePath

                // Save PNG preview in Downloads/ZAI_3D_Lab
                if (keyFrameBitmap != null) {
                    val pngStream = ByteArrayOutputStream()
                    keyFrameBitmap.compress(Bitmap.CompressFormat.PNG, 95, pngStream)
                    saveToPublicDownloads("ZAI_KEYFRAME_$stamp.png", "image/png", pngStream.toByteArray())
                    keyFrameBitmap.recycle()
                }

                // Save shareable HTML 3D viewer
                val htmlContent = buildShareable3DHtmlViewer(webPointsJs.toString(), sliceCount, z3dPayload.size)
                latestShareableUri = saveToPublicDownloads(
                    "ZAI_3D_VIEWER_$stamp.html",
                    "text/html",
                    htmlContent.toByteArray(Charsets.UTF_8)
                )

                val videoSizeKb = videoBytes.size / 1024
                val z3dSizeKb = z3dPayload.size / 1024

                runOnUiThread {
                    statusTv.text = "✅ Done! Video (${videoSizeKb} KB) + Z3D (${z3dSizeKb} KB) saved"
                    statusTv.setTextColor(Color.parseColor("#34D399"))
                    debugInfoTv.text = "Slices: $sliceCount | Video: ${videoSizeKb}KB | Z3D: ${z3dSizeKb}KB | Dir: Downloads/ZAI_3D_Lab"
                    Toast.makeText(
                        this,
                        "Video aur 3D dono Downloads/ZAI_3D_Lab mein save hain!",
                        Toast.LENGTH_LONG
                    ).show()
                    resetCaptureButton()
                }
            } catch (e: Exception) {
                e.printStackTrace()
                runOnUiThread {
                    statusTv.text = "❌ Processing Failed: ${e.message}"
                    statusTv.setTextColor(Color.parseColor("#F87171"))
                    resetCaptureButton()
                }
            }
        }
    }

    private fun applyGaussianSurfaceSmoothing(depth: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(depth.size)
        val kernel = floatArrayOf(1f, 2f, 1f, 2f, 4f, 2f, 1f, 2f, 1f)
        val kernelSum = 16f
        for (y in 0 until h) {
            for (x in 0 until w) {
                var sum = 0f
                for (ky in -1..1) {
                    for (kx in -1..1) {
                        val nx = (x + kx).coerceIn(0, w - 1)
                        val ny = (y + ky).coerceIn(0, h - 1)
                        sum += depth[ny * w + nx] * kernel[(ky + 1) * 3 + (kx + 1)]
                    }
                }
                out[y * w + x] = sum / kernelSum
            }
        }
        return out
    }

    private fun buildShareable3DHtmlViewer(pointsArrayJs: String, slices: Int, z3dBytes: Int): String {
        return """
<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,user-scalable=no">
<title>ZAI 3D Camera Capture</title>
<style>
  body{margin:0;background:#020617;color:#38bdf8;font-family:sans-serif;overflow:hidden;text-align:center}
  #bar{position:fixed;top:12px;width:100%;font-size:13px;font-weight:bold;pointer-events:none;padding:0 8px}
  canvas{width:100vw;height:100vh;display:block}
</style>
</head>
<body>
<div id="bar">🤖 ZAI 3D Capture ($slices slices • ${z3dBytes / 1024} KB) • Drag to Rotate 360°</div>
<canvas id="c"></canvas>
<script>
const pts=[$pointsArrayJs];
const c=document.getElementById('c'),ctx=c.getContext('2d');
let w,h,ax=0.2,ay=0.5,drag=false,lx=0,ly=0;
function resize(){w=c.width=innerWidth;h=c.height=innerHeight}
onresize=resize;resize();
c.onpointerdown=e=>{drag=true;lx=e.clientX;ly=e.clientY};
c.onpointerup=()=>drag=false;
c.onpointermove=e=>{if(!drag)return;ay+=(e.clientX-lx)*0.009;ax+=(e.clientY-ly)*0.009;lx=e.clientX;ly=e.clientY};
function draw(){
  ctx.fillStyle='#020617';ctx.fillRect(0,0,w,h);
  if(!drag)ay+=0.006;
  const cx=Math.cos(ax),sx=Math.sin(ax),cy=Math.cos(ay),sy=Math.sin(ay);
  const scale=Math.min(w,h)*0.65;
  const proj=[];
  for(let i=0;i<pts.length;i++){
    const p=pts[i];
    let x1=p[0]*cy-p[2]*sy, z1=p[0]*sy+p[2]*cy;
    let y2=p[1]*cx-z1*sx, z2=p[1]*sx+z1*cx;
    const f=3.0/(3.0+z2);
    proj.push({x:w/2+x1*scale*f,y:h/2+y2*scale*f,z:z2,r:p[3],g:p[4],b:p[5],s:Math.max(2,3.5*f)});
  }
  proj.sort((a,b)=>b.z-a.z);
  for(let i=0;i<proj.length;i++){
    const p=proj[i];
    ctx.fillStyle='rgb('+p.r+','+p.g+','+p.b+')';
    ctx.fillRect(p.x,p.y,p.s,p.s);
  }
  requestAnimationFrame(draw);
}
draw();
</script>
</body>
</html>
        """.trimIndent()
    }

    private fun share3DInteractiveModel() {
        val uri = latestShareableUri
        if (uri == null) {
            Toast.makeText(this, "Pehle 15s 3D scan complete karein!", Toast.LENGTH_LONG).show()
            return
        }
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/html"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "ZAI 3D Camera Interactive Model")
            putExtra(
                Intent.EXTRA_TEXT,
                "ZAI 3D Camera se banaya gaya 3D model.\nVideo: $lastSavedVideoPath\nZ3D: $lastSavedZ3DPath"
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(shareIntent, "Share ZAI 3D Model"))
    }

    private fun saveToPublicDownloads(fileName: String, mimeType: String, data: ByteArray): Uri? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/ZAI_3D_Lab")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(data)
                    }
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    contentResolver.update(uri, values, null, null)
                }
                uri
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "ZAI_3D_Lab"
                )
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, fileName)
                FileOutputStream(file).use { out ->
                    out.write(data)
                }
                Uri.fromFile(file)
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    private fun resetCaptureButton() {
        captureBtn.isEnabled = true
        captureBtn.text = "🔴 Start 15s Auto 360° ZAI Capture"
        captureBtn.setBackgroundColor(Color.parseColor("#10B981"))
    }

    override fun onDestroy() {
        super.onDestroy()
        stopCountdownTimer()
        activeRecording?.stop()
        cameraExecutor?.shutdown()
    }
}
