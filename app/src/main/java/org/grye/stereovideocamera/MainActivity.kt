package org.grye.stereovideocamera

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.grye.stereovideocamera.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private val REQUIRED_PERMISSIONS = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
    }

    private lateinit var binding: ActivityMainBinding
    private var stereoCamera: StereoCamera? = null

    // Track texture readiness
    private var texture1Ready = false
    private var texture2Ready = false
    private val previewSize = Size(1920, 1080)

    // Permission request launcher
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.all { it.value }
        if (allGranted) {
            Log.d(TAG, "All permissions granted")
            setupCamera()
        } else {
            Toast.makeText(this, "Camera permissions required", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Hide system UI for immersive experience
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        )

        setupUI()
    }

    private fun setupUI() {
        // Setup texture listeners
        binding.textureCamera1.surfaceTextureListener = createTextureListener(1)
        binding.textureCamera2.surfaceTextureListener = createTextureListener(2)

        // Record button
        binding.btnRecord.setOnClickListener {
            toggleRecording()
        }
    }

    private fun createTextureListener(cameraNum: Int) = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            Log.d(TAG, "Texture $cameraNum available: ${width}x${height}")
            surface.setDefaultBufferSize(previewSize.width, previewSize.height)

            when (cameraNum) {
                1 -> texture1Ready = true
                2 -> texture2Ready = true
            }

            // When both textures are ready, start camera
            if (texture1Ready && texture2Ready) {
                checkPermissionsAndStart()
            }
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            Log.d(TAG, "Texture $cameraNum size changed: ${width}x${height}")
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            Log.d(TAG, "Texture $cameraNum destroyed")
            when (cameraNum) {
                1 -> texture1Ready = false
                2 -> texture2Ready = false
            }
            return true
        }

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
            // Called every frame - don't log here
        }
    }

    private fun checkPermissionsAndStart() {
        val hasPermissions = REQUIRED_PERMISSIONS.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

        if (hasPermissions) {
            setupCamera()
        } else {
            permissionLauncher.launch(REQUIRED_PERMISSIONS)
        }
    }

    private fun setupCamera() {
        stereoCamera = StereoCamera(this).apply {
            onCameraReady = { logicalId, physicalIds ->
                runOnUiThread {
                    binding.textInfo.text = "Stereo Ready\n$logicalId → ${physicalIds.joinToString(", ")}"
                    Log.d(TAG, "Camera ready: $logicalId with physical cameras: $physicalIds")
                }
            }

            onError = { error ->
                runOnUiThread {
                    binding.textInfo.text = "Error: $error"
                    Toast.makeText(this@MainActivity, error, Toast.LENGTH_LONG).show()
                    Log.e(TAG, "Camera error: $error")
                }
            }
        }

        // Open camera with both surfaces
        val surface1 = Surface(binding.textureCamera1.surfaceTexture)
        val surface2 = Surface(binding.textureCamera2.surfaceTexture)

        stereoCamera?.openCamera(surface1, surface2)
    }

    private fun toggleRecording() {
        val camera = stereoCamera ?: return

        if (camera.isRecording()) {
            // Stop recording
            camera.stopRecording()
            binding.textRecording.visibility = View.GONE
            binding.btnRecord.setImageResource(android.R.drawable.ic_media_play)
            Toast.makeText(this, "Recording stopped", Toast.LENGTH_SHORT).show()
        } else {
            // Start recording
            val files = camera.startRecording()
            if (files != null) {
                binding.textRecording.visibility = View.VISIBLE
                binding.btnRecord.setImageResource(android.R.drawable.ic_media_pause)
                Toast.makeText(this, "Recording to:\n${files.first}\n${files.second}", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "Failed to start recording", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // If textures are already available, restart camera
        if (texture1Ready && texture2Ready && stereoCamera == null) {
            checkPermissionsAndStart()
        }
    }

    override fun onPause() {
        super.onPause()
        stereoCamera?.close()
        stereoCamera = null
    }

    override fun onDestroy() {
        super.onDestroy()
        stereoCamera?.close()
        stereoCamera = null
    }
}
