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

    private var textureReady = false
    private val previewSize = Size(1920, 1080)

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

        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        )

        setupUI()
    }

    private fun setupUI() {
        // Use only textureCamera1 for preview (stereo recording uses 1 preview + 2 recorders)
        binding.textureCamera1.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                Log.d(TAG, "Texture available: ${width}x${height}")
                surface.setDefaultBufferSize(previewSize.width, previewSize.height)
                textureReady = true
                checkPermissionsAndStart()
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                textureReady = false
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }

        binding.btnRecord.setOnClickListener {
            toggleRecording()
        }

        binding.btnStream.setOnClickListener {
            toggleStreaming()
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
                    binding.textInfo.text = "Stereo Camera\n${physicalIds[0]} | ${physicalIds[1]}\nReady to record"
                    Log.d(TAG, "Stereo ready: physical cameras $physicalIds")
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

        val surface = Surface(binding.textureCamera1.surfaceTexture)
        stereoCamera?.openCamera(surface)
    }

    private fun toggleRecording() {
        val camera = stereoCamera ?: return

        if (camera.isRecording()) {
            camera.stopRecording()
            binding.textRecording.visibility = View.GONE
            binding.btnRecord.setImageResource(android.R.drawable.ic_media_play)
            Toast.makeText(this, "Recording stopped", Toast.LENGTH_SHORT).show()
        } else {
            val file = camera.startRecording()
            if (file != null) {
                binding.textRecording.visibility = View.VISIBLE
                binding.btnRecord.setImageResource(android.R.drawable.ic_media_pause)
                Toast.makeText(this, "Recording", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Failed to start recording", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun toggleStreaming() {
        val camera = stereoCamera ?: return

        if (camera.isStreaming()) {
            camera.stopStreaming()
            binding.textStreaming.visibility = View.GONE
            binding.textInfo.text = "Stereo Camera\nStreaming stopped"
            Toast.makeText(this, "Streaming stopped", Toast.LENGTH_SHORT).show()
        } else {
            if (camera.startStreaming()) {
                binding.textStreaming.visibility = View.VISIBLE
                binding.textInfo.text = "Stereo Camera\nWaiting for clients...\nPorts: ${StereoCamera.STREAM_PORT_CAM0}, ${StereoCamera.STREAM_PORT_CAM1}"
                Toast.makeText(this, "Waiting for clients on ports ${StereoCamera.STREAM_PORT_CAM0}, ${StereoCamera.STREAM_PORT_CAM1}", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "Failed to start streaming", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (textureReady && stereoCamera == null) {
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
