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
import android.os.Environment
import java.io.DataOutputStream
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * StereoCamera - Records or streams both physical cameras.
 *
 * Each physical camera outputs to a single SurfaceTexture.
 * OpenGL renders to preview (side-by-side) and two separate encoders.
 *
 * Modes:
 * - Recording: saves to cam0.mp4 and cam1.mp4
 * - Streaming: sends h264 over TCP (ports 5000, 5001)
 */
class StereoCamera(private val context: Context) {

    companion object {
        private const val TAG = "StereoCamera"
        private const val LOCK_TIMEOUT_MS = 3000L
        private const val MIME_TYPE = "video/avc"
        private const val BIT_RATE = 10_000_000
        private const val FRAME_RATE = 60
        private const val I_FRAME_INTERVAL = 1
        private const val TIMEOUT_US = 10000L
        const val STREAM_PORT_CAM0 = 9556
        const val STREAM_PORT_CAM1 = 9557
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

    // Two MediaCodec encoders
    private var encoder0: MediaCodec? = null
    private var encoder1: MediaCodec? = null
    private var encoderSurface0: Surface? = null
    private var encoderSurface1: Surface? = null

    // Two MediaMuxers
    private var muxer0: MediaMuxer? = null
    private var muxer1: MediaMuxer? = null
    private var videoTrackIndex0 = -1
    private var videoTrackIndex1 = -1
    private var muxerStarted0 = false
    private var muxerStarted1 = false
    private var encoderFormat0: MediaFormat? = null
    private var encoderFormat1: MediaFormat? = null

    private val isRecording = AtomicBoolean(false)
    private var currentFile0: File? = null
    private var currentFile1: File? = null

    // Streaming
    private val isStreaming = AtomicBoolean(false)
    private var serverSocket0: ServerSocket? = null
    private var serverSocket1: ServerSocket? = null
    private var clientSocket0: Socket? = null
    private var clientSocket1: Socket? = null
    private var outputStream0: DataOutputStream? = null
    private var outputStream1: DataOutputStream? = null
    private var serverThread: Thread? = null
    private val clientsConnected = AtomicInteger(0)

    // Saved codec config (SPS/PPS) for streaming
    private var codecConfig0: ByteArray? = null
    private var codecConfig1: ByteArray? = null

    // Drain threads
    private var drainThread0: Thread? = null
    private var drainThread1: Thread? = null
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

                // Setup both encoders
                if (!setupEncoders()) {
                    onError?.invoke("Failed to setup encoders")
                    return@post
                }

                // Set output surfaces for GL renderer
                glRenderer?.setOutputSurfaces(surface, encoderSurface0!!, encoderSurface1!!)

                // Start drain threads
                startDrainThreads()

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

    private fun setupEncoders(): Boolean {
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

            encoder0 = MediaCodec.createEncoderByType(MIME_TYPE).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                encoderSurface0 = createInputSurface()
                start()
            }

            encoder1 = MediaCodec.createEncoderByType(MIME_TYPE).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                encoderSurface1 = createInputSurface()
                start()
            }

            Log.d(TAG, "Both encoders setup complete")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error setting up encoders: ${e.message}")
            e.printStackTrace()
            false
        }
    }

    private fun startDrainThreads() {
        stopDrain.set(false)

        drainThread0 = Thread {
            val bufferInfo = MediaCodec.BufferInfo()
            while (!stopDrain.get()) {
                try {
                    drainEncoder(0, bufferInfo)
                } catch (e: Exception) {
                    Log.e(TAG, "Drain0 error: ${e.message}")
                }
            }
            Log.d(TAG, "Drain thread 0 stopped")
        }.apply {
            name = "EncoderDrain0"
            start()
        }

        drainThread1 = Thread {
            val bufferInfo = MediaCodec.BufferInfo()
            while (!stopDrain.get()) {
                try {
                    drainEncoder(1, bufferInfo)
                } catch (e: Exception) {
                    Log.e(TAG, "Drain1 error: ${e.message}")
                }
            }
            Log.d(TAG, "Drain thread 1 stopped")
        }.apply {
            name = "EncoderDrain1"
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
                    // ~60fps
                    Thread.sleep(16)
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

    private fun drainEncoder(index: Int, bufferInfo: MediaCodec.BufferInfo) {
        val enc = if (index == 0) encoder0 else encoder1
        enc ?: return

        val outputIndex = enc.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)

        when {
            outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                // No output available yet
            }
            outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                if (index == 0) {
                    encoderFormat0 = enc.outputFormat
                } else {
                    encoderFormat1 = enc.outputFormat
                }
                Log.d(TAG, "Encoder $index format received and saved")
            }
            outputIndex >= 0 && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 -> {
                // Save codec config (SPS/PPS) for streaming
                val buffer = enc.getOutputBuffer(outputIndex)
                if (buffer != null && bufferInfo.size > 0) {
                    val config = ByteArray(bufferInfo.size)
                    buffer.position(bufferInfo.offset)
                    buffer.get(config)
                    if (index == 0) {
                        codecConfig0 = config
                    } else {
                        codecConfig1 = config
                    }
                    Log.d(TAG, "Saved codec config for cam$index: ${config.size} bytes")
                }
                enc.releaseOutputBuffer(outputIndex, false)

                // If already recording, start muxer now
                val muxer = if (index == 0) muxer0 else muxer1
                val muxerStarted = if (index == 0) muxerStarted0 else muxerStarted1
                if (isRecording.get() && !muxerStarted && muxer != null) {
                    startMuxer(index)
                }
            }
            outputIndex >= 0 -> {
                val buffer = enc.getOutputBuffer(outputIndex)

                val muxer = if (index == 0) muxer0 else muxer1
                var muxerStarted = if (index == 0) muxerStarted0 else muxerStarted1
                val encoderFormat = if (index == 0) encoderFormat0 else encoderFormat1

                if (isRecording.get() && !muxerStarted && muxer != null && encoderFormat != null) {
                    startMuxer(index)
                    muxerStarted = if (index == 0) muxerStarted0 else muxerStarted1
                }

                val trackIndex = if (index == 0) videoTrackIndex0 else videoTrackIndex1

                // Write to file if recording
                if (buffer != null && isRecording.get() && muxerStarted && bufferInfo.size > 0) {
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        buffer.position(bufferInfo.offset)
                        buffer.limit(bufferInfo.offset + bufferInfo.size)
                        muxer?.writeSampleData(trackIndex, buffer, bufferInfo)
                    }
                }

                // Stream over TCP if streaming (include ALL data, even codec config)
                if (buffer != null && isStreaming.get() && bufferInfo.size > 0) {
                    try {
                        val outStream = if (index == 0) outputStream0 else outputStream1
                        if (outStream != null) {
                            val data = ByteArray(bufferInfo.size)
                            buffer.position(bufferInfo.offset)
                            buffer.get(data)
                            synchronized(outStream) {
                                outStream.writeInt(data.size)
                                outStream.write(data)
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Stream write error cam$index: ${e.message}")
                    }
                }

                enc.releaseOutputBuffer(outputIndex, false)
            }
        }
    }

    private fun startMuxer(index: Int) {
        if (index == 0) {
            val format = encoderFormat0 ?: return
            val m = muxer0 ?: return
            videoTrackIndex0 = m.addTrack(format)
            m.start()
            muxerStarted0 = true
            Log.d(TAG, "Muxer 0 started")
        } else {
            val format = encoderFormat1 ?: return
            val m = muxer1 ?: return
            videoTrackIndex1 = m.addTrack(format)
            m.start()
            muxerStarted1 = true
            Log.d(TAG, "Muxer 1 started")
        }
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

        // Save to DCIM/StereoCamera for gallery visibility
        val dcim = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
        val outputDir = File(dcim, "StereoCamera")
        if (!outputDir.exists()) {
            outputDir.mkdirs()
        }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        currentFile0 = File(outputDir, "stereo_${timestamp}_cam0.mp4")
        currentFile1 = File(outputDir, "stereo_${timestamp}_cam1.mp4")

        return try {
            muxer0 = MediaMuxer(
                currentFile0!!.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )
            muxer1 = MediaMuxer(
                currentFile1!!.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )

            muxerStarted0 = false
            muxerStarted1 = false
            videoTrackIndex0 = -1
            videoTrackIndex1 = -1

            isRecording.set(true)
            Log.d(TAG, "Recording started: cam0 + cam1")

            // Return directory for user info
            outputDir?.absolutePath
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

            if (muxerStarted0) {
                muxer0?.stop()
            }
            muxer0?.release()
            muxer0 = null
            muxerStarted0 = false

            if (muxerStarted1) {
                muxer1?.stop()
            }
            muxer1?.release()
            muxer1 = null
            muxerStarted1 = false

            Log.d(TAG, "Recording stopped")
            Log.d(TAG, "File 0: ${currentFile0?.absolutePath}")
            Log.d(TAG, "File 1: ${currentFile1?.absolutePath}")
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping: ${e.message}")
        }
    }

    fun isRecording() = isRecording.get()

    fun startStreaming(): Boolean {
        if (isStreaming.get()) return false

        try {
            serverSocket0 = ServerSocket(STREAM_PORT_CAM0)
            serverSocket1 = ServerSocket(STREAM_PORT_CAM1)

            Log.d(TAG, "Waiting for clients on ports $STREAM_PORT_CAM0, $STREAM_PORT_CAM1")

            serverThread = Thread {
                try {
                    // Accept cam0 client
                    Thread {
                        try {
                            clientSocket0 = serverSocket0?.accept()
                            outputStream0 = DataOutputStream(clientSocket0?.getOutputStream())
                            Log.d(TAG, "Cam0 client connected")

                            // Send codec config first
                            codecConfig0?.let { config ->
                                outputStream0?.writeInt(config.size)
                                outputStream0?.write(config)
                                Log.d(TAG, "Sent codec config to cam0: ${config.size} bytes")
                            }

                            val count = clientsConnected.incrementAndGet()
                            if (count == 2) {
                                isStreaming.set(true)
                                Log.d(TAG, "Both clients connected, streaming started")
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Cam0 accept error: ${e.message}")
                        }
                    }.start()

                    // Accept cam1 client
                    Thread {
                        try {
                            clientSocket1 = serverSocket1?.accept()
                            outputStream1 = DataOutputStream(clientSocket1?.getOutputStream())
                            Log.d(TAG, "Cam1 client connected")

                            // Send codec config first
                            codecConfig1?.let { config ->
                                outputStream1?.writeInt(config.size)
                                outputStream1?.write(config)
                                Log.d(TAG, "Sent codec config to cam1: ${config.size} bytes")
                            }

                            val count = clientsConnected.incrementAndGet()
                            if (count == 2) {
                                isStreaming.set(true)
                                Log.d(TAG, "Both clients connected, streaming started")
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Cam1 accept error: ${e.message}")
                        }
                    }.start()

                } catch (e: Exception) {
                    Log.e(TAG, "Server thread error: ${e.message}")
                }
            }.apply {
                name = "StreamServer"
                start()
            }

            return true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start streaming: ${e.message}")
            return false
        }
    }

    fun stopStreaming() {
        isStreaming.set(false)
        clientsConnected.set(0)

        try {
            outputStream0?.close()
            outputStream1?.close()
            clientSocket0?.close()
            clientSocket1?.close()
            serverSocket0?.close()
            serverSocket1?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing streams: ${e.message}")
        }

        outputStream0 = null
        outputStream1 = null
        clientSocket0 = null
        clientSocket1 = null
        serverSocket0 = null
        serverSocket1 = null

        Log.d(TAG, "Streaming stopped")
    }

    fun isStreaming() = isStreaming.get()

    var onStreamingReady: (() -> Unit)? = null

    fun close() {
        try {
            cameraLock.acquire()

            isRecording.set(false)
            stopStreaming()
            stopDrain.set(true)
            stopRender.set(true)

            drainThread0?.join(1000)
            drainThread0 = null
            drainThread1?.join(1000)
            drainThread1 = null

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

            encoder0?.stop()
            encoder0?.release()
            encoder0 = null
            encoderSurface0 = null

            encoder1?.stop()
            encoder1?.release()
            encoder1 = null
            encoderSurface1 = null

            glRenderer?.release()
            glRenderer = null

            if (muxerStarted0) {
                muxer0?.stop()
            }
            muxer0?.release()
            muxer0 = null

            if (muxerStarted1) {
                muxer1?.stop()
            }
            muxer1?.release()
            muxer1 = null

            currentFile0?.let { if (it.exists() && it.length() == 0L) it.delete() }
            currentFile1?.let { if (it.exists() && it.length() == 0L) it.delete() }

            stopBackgroundThread()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing: ${e.message}")
        } finally {
            cameraLock.release()
        }
    }
}
