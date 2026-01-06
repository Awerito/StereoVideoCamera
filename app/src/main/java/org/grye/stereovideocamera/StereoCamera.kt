package org.grye.stereovideocamera

import android.content.Context
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaRecorder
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

/**
 * StereoCamera - Manages dual physical camera streaming and recording
 *
 * Uses Camera2 API to access physical cameras (e.g., main + ultrawide)
 * through a logical multi-camera device.
 */
class StereoCamera(private val context: Context) {

    companion object {
        private const val TAG = "StereoCamera"
        private const val LOCK_TIMEOUT_MS = 3000L
    }

    // Camera state
    private var cameraManager: CameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null

    // Camera IDs
    private var logicalCameraId: String = ""
    private var physicalCameraIds: List<String> = emptyList()

    // Threading
    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private val cameraLock = Semaphore(1)

    // Surfaces for preview
    private var previewSurfaces: List<Surface> = emptyList()

    // Recording
    private var mediaRecorder1: MediaRecorder? = null
    private var mediaRecorder2: MediaRecorder? = null
    private var isRecording = false
    private var outputDir: File? = null

    // Callbacks
    var onCameraReady: ((logicalId: String, physicalIds: List<String>) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    // Preview size
    private val previewSize = Size(1920, 1080)

    init {
        findMultiCamera()
    }

    /**
     * Find a logical camera that supports multiple physical cameras
     */
    private fun findMultiCamera() {
        try {
            for (cameraId in cameraManager.cameraIdList) {
                val characteristics = cameraManager.getCameraCharacteristics(cameraId)
                val capabilities = characteristics.get(
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES
                ) ?: continue

                // Check if this is a logical multi-camera
                val isLogicalMultiCamera = capabilities.contains(
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA
                )

                if (isLogicalMultiCamera) {
                    logicalCameraId = cameraId
                    physicalCameraIds = characteristics.physicalCameraIds.toList()
                    Log.d(TAG, "Found logical camera: $cameraId")
                    Log.d(TAG, "Physical cameras: $physicalCameraIds")

                    // Log info about each physical camera
                    for (physicalId in physicalCameraIds) {
                        val physicalChars = cameraManager.getCameraCharacteristics(physicalId)
                        val focalLengths = physicalChars.get(
                            CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS
                        )
                        Log.d(TAG, "Physical camera $physicalId: focal lengths = ${focalLengths?.contentToString()}")
                    }
                    return
                }
            }
            Log.e(TAG, "No logical multi-camera found!")
            onError?.invoke("No logical multi-camera found on this device")
        } catch (e: CameraAccessException) {
            Log.e(TAG, "Error accessing camera: ${e.message}")
            onError?.invoke("Camera access error: ${e.message}")
        }
    }

    /**
     * Start the background thread for camera operations
     */
    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("StereoCameraThread").also {
            it.start()
            backgroundHandler = Handler(it.looper)
        }
    }

    /**
     * Stop the background thread
     */
    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        try {
            backgroundThread?.join()
            backgroundThread = null
            backgroundHandler = null
        } catch (e: InterruptedException) {
            Log.e(TAG, "Error stopping background thread: ${e.message}")
        }
    }

    /**
     * Open the camera and start preview on the given surfaces
     */
    fun openCamera(surface1: Surface, surface2: Surface) {
        if (logicalCameraId.isEmpty() || physicalCameraIds.size < 2) {
            onError?.invoke("Multi-camera not available")
            return
        }

        startBackgroundThread()
        previewSurfaces = listOf(surface1, surface2)

        try {
            if (!cameraLock.tryAcquire(LOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                throw IllegalStateException("Timeout waiting to acquire camera lock")
            }

            cameraManager.openCamera(logicalCameraId, cameraStateCallback, backgroundHandler)
        } catch (e: CameraAccessException) {
            Log.e(TAG, "Error opening camera: ${e.message}")
            onError?.invoke("Failed to open camera: ${e.message}")
        } catch (e: SecurityException) {
            Log.e(TAG, "Camera permission denied")
            onError?.invoke("Camera permission denied")
        }
    }

    private val cameraStateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            cameraDevice = camera
            cameraLock.release()
            Log.d(TAG, "Camera opened successfully")
            createPreviewSession()
            onCameraReady?.invoke(logicalCameraId, physicalCameraIds)
        }

        override fun onDisconnected(camera: CameraDevice) {
            cameraLock.release()
            camera.close()
            cameraDevice = null
            Log.d(TAG, "Camera disconnected")
        }

        override fun onError(camera: CameraDevice, error: Int) {
            cameraLock.release()
            camera.close()
            cameraDevice = null
            Log.e(TAG, "Camera error: $error")
            onError?.invoke("Camera error: $error")
        }
    }

    /**
     * Create a preview-only session (no recording surfaces)
     */
    private fun createPreviewSession() {
        val device = cameraDevice ?: return

        if (previewSurfaces.size < 2 || physicalCameraIds.size < 2) {
            onError?.invoke("Not enough surfaces or physical cameras")
            return
        }

        try {
            // Create output configurations for each physical camera
            val outputConfigs = previewSurfaces.mapIndexed { index, surface ->
                OutputConfiguration(surface).apply {
                    setPhysicalCameraId(physicalCameraIds[index])
                }
            }

            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputConfigs,
                Executors.newSingleThreadExecutor(),
                previewSessionCallback
            )

            device.createCaptureSession(sessionConfig)
        } catch (e: CameraAccessException) {
            Log.e(TAG, "Error creating preview session: ${e.message}")
            onError?.invoke("Failed to create preview session: ${e.message}")
        }
    }

    private val previewSessionCallback = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) {
            captureSession = session
            Log.d(TAG, "Preview session configured")
            startPreview()
        }

        override fun onConfigureFailed(session: CameraCaptureSession) {
            Log.e(TAG, "Preview session configuration failed")
            onError?.invoke("Failed to configure preview session")
        }
    }

    /**
     * Start the preview
     */
    private fun startPreview() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return

        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)

            // Add all preview surfaces
            for (surface in previewSurfaces) {
                builder.addTarget(surface)
            }

            // Auto focus and auto exposure
            builder.set(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            )
            builder.set(
                CaptureRequest.CONTROL_AE_MODE,
                CaptureRequest.CONTROL_AE_MODE_ON
            )

            session.setRepeatingRequest(builder.build(), null, backgroundHandler)
            Log.d(TAG, "Preview started")
        } catch (e: CameraAccessException) {
            Log.e(TAG, "Error starting preview: ${e.message}")
            onError?.invoke("Failed to start preview: ${e.message}")
        }
    }

    /**
     * Start recording video from both cameras
     */
    fun startRecording(): Pair<String, String>? {
        if (isRecording) return null

        outputDir = context.getExternalFilesDir(null)
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file1 = File(outputDir, "stereo_cam1_$timestamp.mp4")
        val file2 = File(outputDir, "stereo_cam2_$timestamp.mp4")

        try {
            // Setup MediaRecorders
            mediaRecorder1 = createMediaRecorder(file1)
            mediaRecorder2 = createMediaRecorder(file2)

            // Recreate session with recording surfaces
            createRecordingSession()

            isRecording = true
            Log.d(TAG, "Recording started: ${file1.absolutePath}, ${file2.absolutePath}")
            return Pair(file1.absolutePath, file2.absolutePath)
        } catch (e: Exception) {
            Log.e(TAG, "Error starting recording: ${e.message}")
            onError?.invoke("Failed to start recording: ${e.message}")
            return null
        }
    }

    @Suppress("DEPRECATION")
    private fun createMediaRecorder(outputFile: File): MediaRecorder {
        return MediaRecorder().apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setOutputFile(outputFile.absolutePath)
            setVideoEncodingBitRate(10_000_000)
            setVideoFrameRate(30)
            setVideoSize(previewSize.width, previewSize.height)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            prepare()
        }
    }

    /**
     * Create a session with both preview and recording surfaces
     */
    private fun createRecordingSession() {
        val device = cameraDevice ?: return
        val recorder1 = mediaRecorder1 ?: return
        val recorder2 = mediaRecorder2 ?: return

        // Close current session
        captureSession?.close()

        try {
            val outputConfigs = mutableListOf<OutputConfiguration>()

            // Preview + Recording for camera 1
            outputConfigs.add(OutputConfiguration(previewSurfaces[0]).apply {
                setPhysicalCameraId(physicalCameraIds[0])
            })
            outputConfigs.add(OutputConfiguration(recorder1.surface).apply {
                setPhysicalCameraId(physicalCameraIds[0])
            })

            // Preview + Recording for camera 2
            outputConfigs.add(OutputConfiguration(previewSurfaces[1]).apply {
                setPhysicalCameraId(physicalCameraIds[1])
            })
            outputConfigs.add(OutputConfiguration(recorder2.surface).apply {
                setPhysicalCameraId(physicalCameraIds[1])
            })

            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputConfigs,
                Executors.newSingleThreadExecutor(),
                recordingSessionCallback
            )

            device.createCaptureSession(sessionConfig)
        } catch (e: CameraAccessException) {
            Log.e(TAG, "Error creating recording session: ${e.message}")
            onError?.invoke("Failed to create recording session: ${e.message}")
        }
    }

    private val recordingSessionCallback = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) {
            captureSession = session
            Log.d(TAG, "Recording session configured")
            startPreviewAndRecording()
        }

        override fun onConfigureFailed(session: CameraCaptureSession) {
            Log.e(TAG, "Recording session configuration failed")
            onError?.invoke("Failed to configure recording session")
        }
    }

    /**
     * Start preview and recording together
     */
    private fun startPreviewAndRecording() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val recorder1 = mediaRecorder1 ?: return
        val recorder2 = mediaRecorder2 ?: return

        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)

            // Add all surfaces
            for (surface in previewSurfaces) {
                builder.addTarget(surface)
            }
            builder.addTarget(recorder1.surface)
            builder.addTarget(recorder2.surface)

            // Auto focus and auto exposure
            builder.set(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            )
            builder.set(
                CaptureRequest.CONTROL_AE_MODE,
                CaptureRequest.CONTROL_AE_MODE_ON
            )

            session.setRepeatingRequest(builder.build(), null, backgroundHandler)

            // Start recording
            recorder1.start()
            recorder2.start()

            Log.d(TAG, "Preview and recording started")
        } catch (e: CameraAccessException) {
            Log.e(TAG, "Error starting preview and recording: ${e.message}")
            onError?.invoke("Failed to start recording: ${e.message}")
        }
    }

    /**
     * Stop recording
     */
    fun stopRecording() {
        if (!isRecording) return

        try {
            mediaRecorder1?.apply {
                stop()
                reset()
                release()
            }
            mediaRecorder2?.apply {
                stop()
                reset()
                release()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping recording: ${e.message}")
        }

        mediaRecorder1 = null
        mediaRecorder2 = null
        isRecording = false

        // Restart preview-only session
        createPreviewSession()

        Log.d(TAG, "Recording stopped")
    }

    /**
     * Check if recording is in progress
     */
    fun isRecording() = isRecording

    /**
     * Close the camera and release resources
     */
    fun close() {
        try {
            cameraLock.acquire()

            if (isRecording) {
                stopRecording()
            }

            captureSession?.close()
            captureSession = null

            cameraDevice?.close()
            cameraDevice = null

            stopBackgroundThread()
        } catch (e: InterruptedException) {
            Log.e(TAG, "Error closing camera: ${e.message}")
        } finally {
            cameraLock.release()
        }
    }
}
