package org.grye.stereovideocamera

import android.content.Context
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * StereoCamera - Uses OpenGL to bypass physical camera multi-surface limitation.
 *
 * Each physical camera outputs to a single SurfaceTexture.
 * OpenGL renders both textures side-by-side to preview + encoder.
 */
class StereoCamera(private val context: Context) {

    companion object {
        private const val TAG = "StereoCamera"
        private const val LOCK_TIMEOUT_MS = 3000L
        private const val MIME_TYPE = "video/avc"
        private const val BIT_RATE = 10_000_000
        private const val FRAME_RATE = 30
        private const val I_FRAME_INTERVAL = 1
        private const val TIMEOUT_US = 10000L
    }

    private var cameraManager: CameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var logicalCameraId: String = ""
    private var physicalCameraIds: List<String> = emptyList()

    // Two physical cameras
    private var cameraDevice0: CameraDevice? = null
    private var cameraDevice1: CameraDevice? = null
    private var captureSession0: CameraCaptureSession? = null
    private var captureSession1: CameraCaptureSession? = null

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private val cameraLock = Semaphore(1)

    private var previewSurface: Surface? = null

    // OpenGL renderer
    private var glRenderer: GlRenderer? = null
    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    // MediaCodec encoder
    private var encoder: MediaCodec? = null
    private var encoderSurface: Surface? = null

    // MediaMuxer
    private var muxer: MediaMuxer? = null
    private var videoTrackIndex = -1
    private var muxerStarted = false
    private var encoderFormat: MediaFormat? = null

    private val isRecording = AtomicBoolean(false)
    private var currentFile: File? = null

    // Drain thread
    private var drainThread: Thread? = null
    private val stopDrain = AtomicBoolean(false)

    // Render thread
    private var renderThread: Thread? = null
    private val stopRender = AtomicBoolean(false)

    var onCameraReady: ((logicalId: String, physicalIds: List<String>) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    private val previewSize = Size(1920, 1080)

    // Track how many cameras are open
    private val camerasOpen = AtomicInteger(0)

    init {
        findMultiCamera()
    }

    private fun findMultiCamera() {
        try {
            for (cameraId in cameraManager.cameraIdList) {
                val characteristics = cameraManager.getCameraCharacteristics(cameraId)
                val capabilities = characteristics.get(
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES
                ) ?: continue

                val isLogicalMultiCamera = capabilities.contains(
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA
                )

                if (isLogicalMultiCamera) {
                    logicalCameraId = cameraId
                    physicalCameraIds = characteristics.physicalCameraIds.toList()
                    Log.d(TAG, "Found logical camera: $cameraId")
                    Log.d(TAG, "Physical cameras: $physicalCameraIds")
                    return
                }
            }
            onError?.invoke("No logical multi-camera found on this device")
        } catch (e: CameraAccessException) {
            onError?.invoke("Camera access error: ${e.message}")
        }
    }

    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("CameraThread").also {
            it.start()
            backgroundHandler = Handler(it.looper)
        }
        glThread = HandlerThread("GLThread").also {
            it.start()
            glHandler = Handler(it.looper)
        }
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        glThread?.quitSafely()
        try {
            backgroundThread?.join()
            backgroundThread = null
            backgroundHandler = null
            glThread?.join()
            glThread = null
            glHandler = null
        } catch (e: InterruptedException) {
            Log.e(TAG, "Error stopping thread: ${e.message}")
        }
    }

    fun openCamera(surface: Surface) {
        if (logicalCameraId.isEmpty() || physicalCameraIds.size < 2) {
            onError?.invoke("Need 2 physical cameras, found: ${physicalCameraIds.size}")
            return
        }

        startBackgroundThread()
        previewSurface = surface

        // Initialize GL on GL thread
        glHandler?.post {
            try {
                glRenderer = GlRenderer().apply {
                    init(previewSize.width, previewSize.height)
                }

                // Setup encoder
                if (!setupEncoder()) {
                    onError?.invoke("Failed to setup encoder")
                    return@post
                }

                // Set output surfaces for GL renderer
                glRenderer?.setOutputSurfaces(surface, encoderSurface!!)

                // Start drain thread
                startDrainThread()

                // Start render loop
                startRenderThread()

                // Open both physical cameras
                openPhysicalCameras()

            } catch (e: Exception) {
                Log.e(TAG, "GL init error: ${e.message}")
                e.printStackTrace()
                onError?.invoke("GL init failed: ${e.message}")
            }
        }
    }

    private fun setupEncoder(): Boolean {
        return try {
            val format = MediaFormat.createVideoFormat(
                MIME_TYPE,
                previewSize.width,
                previewSize.height
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL)
            }

            encoder = MediaCodec.createEncoderByType(MIME_TYPE).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                encoderSurface = createInputSurface()
                start()
            }

            Log.d(TAG, "Encoder setup complete")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error setting up encoder: ${e.message}")
            e.printStackTrace()
            false
        }
    }

    private fun startDrainThread() {
        stopDrain.set(false)
        drainThread = Thread {
            val bufferInfo = MediaCodec.BufferInfo()
            while (!stopDrain.get()) {
                try {
                    drainEncoder(bufferInfo)
                } catch (e: Exception) {
                    Log.e(TAG, "Drain error: ${e.message}")
                }
            }
            Log.d(TAG, "Drain thread stopped")
        }.apply {
            name = "EncoderDrain"
            start()
        }
    }

    private fun startRenderThread() {
        stopRender.set(false)
        renderThread = Thread {
            // Wait for cameras to be ready
            while (camerasOpen.get() < 2 && !stopRender.get()) {
                Thread.sleep(50)
            }

            Log.d(TAG, "Render thread starting")

            while (!stopRender.get()) {
                try {
                    glHandler?.post {
                        glRenderer?.render()
                    }
                    // ~30fps
                    Thread.sleep(33)
                } catch (e: Exception) {
                    Log.e(TAG, "Render error: ${e.message}")
                }
            }
            Log.d(TAG, "Render thread stopped")
        }.apply {
            name = "GLRender"
            start()
        }
    }

    private fun drainEncoder(bufferInfo: MediaCodec.BufferInfo) {
        val enc = encoder ?: return

        val outputIndex = enc.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)

        when {
            outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                // No output available yet
            }
            outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                encoderFormat = enc.outputFormat
                Log.d(TAG, "Encoder format received and saved")

                if (isRecording.get() && !muxerStarted && muxer != null) {
                    startMuxer()
                }
            }
            outputIndex >= 0 -> {
                val buffer = enc.getOutputBuffer(outputIndex)

                if (isRecording.get() && !muxerStarted && muxer != null && encoderFormat != null) {
                    startMuxer()
                }

                if (buffer != null && isRecording.get() && muxerStarted && bufferInfo.size > 0) {
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        buffer.position(bufferInfo.offset)
                        buffer.limit(bufferInfo.offset + bufferInfo.size)
                        muxer?.writeSampleData(videoTrackIndex, buffer, bufferInfo)
                    }
                }

                enc.releaseOutputBuffer(outputIndex, false)
            }
        }
    }

    private fun startMuxer() {
        val format = encoderFormat ?: return
        val m = muxer ?: return

        videoTrackIndex = m.addTrack(format)
        m.start()
        muxerStarted = true
        Log.d(TAG, "Muxer started with saved format")
    }

    private fun openPhysicalCameras() {
        try {
            if (!cameraLock.tryAcquire(LOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                throw IllegalStateException("Timeout waiting to acquire camera lock")
            }

            val physId0 = physicalCameraIds[0]
            val physId1 = physicalCameraIds[1]

            Log.d(TAG, "Opening physical cameras: $physId0 and $physId1")

            // Open camera 0
            cameraManager.openCamera(physId0, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice0 = camera
                    Log.d(TAG, "Camera 0 ($physId0) opened")
                    createSessionForCamera(camera, 0)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice0 = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice0 = null
                    onError?.invoke("Camera 0 error: $error")
                }
            }, backgroundHandler)

            // Open camera 1
            cameraManager.openCamera(physId1, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice1 = camera
                    Log.d(TAG, "Camera 1 ($physId1) opened")
                    createSessionForCamera(camera, 1)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice1 = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice1 = null
                    onError?.invoke("Camera 1 error: $error")
                }
            }, backgroundHandler)

            cameraLock.release()

        } catch (e: CameraAccessException) {
            Log.e(TAG, "Error opening cameras: ${e.message}")
            onError?.invoke("Failed to open cameras: ${e.message}")
            cameraLock.release()
        } catch (e: SecurityException) {
            onError?.invoke("Camera permission denied")
            cameraLock.release()
        }
    }

    private fun createSessionForCamera(device: CameraDevice, index: Int) {
        val surfaceTexture = if (index == 0) {
            glRenderer?.surfaceTexture0
        } else {
            glRenderer?.surfaceTexture1
        }

        if (surfaceTexture == null) {
            Log.e(TAG, "SurfaceTexture $index is null")
            onError?.invoke("SurfaceTexture $index not ready")
            return
        }

        surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
        val surface = Surface(surfaceTexture)

        try {
            // Single surface per physical camera - this should avoid green screen
            val outputConfig = OutputConfiguration(surface)
            val outputConfigs = listOf(outputConfig)

            Log.d(TAG, "Creating session for camera $index with 1 surface")

            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputConfigs,
                Executors.newSingleThreadExecutor(),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (index == 0) {
                            captureSession0 = session
                        } else {
                            captureSession1 = session
                        }
                        Log.d(TAG, "Session $index configured")
                        startStreamingForCamera(device, session, surface)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        onError?.invoke("Session $index config failed")
                    }
                }
            )

            device.createCaptureSession(sessionConfig)
        } catch (e: CameraAccessException) {
            Log.e(TAG, "Error creating session $index: ${e.message}")
            onError?.invoke("Failed to create session $index")
        }
    }

    private fun startStreamingForCamera(
        device: CameraDevice,
        session: CameraCaptureSession,
        surface: Surface
    ) {
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(surface)
            builder.set(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            )
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)

            session.setRepeatingRequest(builder.build(), null, backgroundHandler)

            val count = camerasOpen.incrementAndGet()
            Log.d(TAG, "Camera streaming started ($count/2 ready)")

            if (count == 2) {
                onCameraReady?.invoke(logicalCameraId, physicalCameraIds)
            }
        } catch (e: CameraAccessException) {
            onError?.invoke("Failed to start streaming")
        }
    }

    fun startRecording(): String? {
        if (isRecording.get()) return null

        val outputDir = context.getExternalFilesDir(null)
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        currentFile = File(outputDir, "stereo_$timestamp.mp4")

        return try {
            muxer = MediaMuxer(
                currentFile!!.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )
            muxerStarted = false
            videoTrackIndex = -1
            isRecording.set(true)
            Log.d(TAG, "Recording started")
            currentFile!!.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "Error starting recording: ${e.message}")
            null
        }
    }

    fun stopRecording() {
        if (!isRecording.get()) return

        isRecording.set(false)

        try {
            Thread.sleep(100)
            if (muxerStarted) {
                muxer?.stop()
            }
            muxer?.release()
            muxer = null
            muxerStarted = false
            Log.d(TAG, "Recording stopped")
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping: ${e.message}")
        }
    }

    fun isRecording() = isRecording.get()

    fun close() {
        try {
            cameraLock.acquire()

            isRecording.set(false)
            stopDrain.set(true)
            stopRender.set(true)

            drainThread?.join(1000)
            drainThread = null

            renderThread?.join(1000)
            renderThread = null

            captureSession0?.close()
            captureSession0 = null
            captureSession1?.close()
            captureSession1 = null

            cameraDevice0?.close()
            cameraDevice0 = null
            cameraDevice1?.close()
            cameraDevice1 = null

            camerasOpen.set(0)

            encoder?.stop()
            encoder?.release()
            encoder = null
            encoderSurface = null

            glRenderer?.release()
            glRenderer = null

            if (muxerStarted) {
                muxer?.stop()
            }
            muxer?.release()
            muxer = null

            currentFile?.let { if (it.exists() && it.length() == 0L) it.delete() }

            stopBackgroundThread()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing: ${e.message}")
        } finally {
            cameraLock.release()
        }
    }
}
