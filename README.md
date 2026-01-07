# StereoVideoCamera

Android app for capturing synchronized stereo video from dual rear cameras. Designed for 3D computer vision applications like body tracking and depth estimation.

## Features

- **Dual Camera Recording**: Captures from both physical rear cameras simultaneously (e.g., Main + Ultrawide)
- **Real-time Streaming**: Streams H.264 video over TCP for PC-based processing
- **Separate Files**: Saves each camera to individual MP4 files for stereo calibration
- **OpenGL Rendering**: Uses SurfaceTexture + OpenGL to bypass Android's multi-surface limitations
- **Side-by-Side Preview**: Shows both cameras in real-time on device

## Requirements

- Android device with logical multi-camera support (dual rear cameras)
- Android 9.0+ (API 28)
- USB debugging enabled (for streaming via ADB)

### Tested Devices

| Device | Status | Physical Camera IDs |
|--------|--------|---------------------|
| Xiaomi 14T | Working | 3 (Main), 6 (Ultrawide) |

## Installation

### From Android Studio

1. Open project in Android Studio
2. Connect device via USB
3. Run > Run 'app'

### Build APK

```bash
./gradlew assembleDebug
```

APK location: `app/build/outputs/apk/debug/app-debug.apk`

Install via ADB:
```bash
adb install app/build/outputs/apk/debug/app-debug.apk
```

> **Note**: This generates an unsigned debug APK. It works fine for personal use but cannot be distributed on the Play Store.

## Usage

### Recording

1. Open the app
2. Grant camera and microphone permissions
3. Press the **red record button** to start recording
4. Press again to stop
5. Files are saved to `DCIM/StereoCamera/`:
   - `stereo_YYYYMMDD_HHMMSS_cam0.mp4`
   - `stereo_YYYYMMDD_HHMMSS_cam1.mp4`

### Streaming

Stream both cameras to a PC for real-time processing:

1. Connect phone via USB
2. Setup ADB port forwarding:
   ```bash
   adb forward tcp:9556 tcp:9556
   adb forward tcp:9557 tcp:9557
   ```
3. Press the **blue stream button** on the app
4. Connect your receiver to `localhost:9556` (cam0) and `localhost:9557` (cam1)

#### Stream Protocol

- TCP sockets on ports 9556 and 9557
- Each frame: `[4-byte size (big-endian)] [H.264 NAL unit data]`
- SPS/PPS codec config sent on client connect

## Architecture

```
┌─────────────────────────────────────────────────────────────┐
│                        Android App                          │
├─────────────────────────────────────────────────────────────┤
│  Physical Camera 0 ──► SurfaceTexture ──┐                   │
│                                         ├──► OpenGL ──┐     │
│  Physical Camera 1 ──► SurfaceTexture ──┘             │     │
│                                                       ▼     │
│                              ┌────────────────────────────┐ │
│                              │  Preview (side-by-side)    │ │
│                              │  Encoder 0 (cam0 H.264)    │ │
│                              │  Encoder 1 (cam1 H.264)    │ │
│                              └────────────────────────────┘ │
│                                         │                   │
│                    ┌────────────────────┴────────────────┐  │
│                    ▼                                     ▼  │
│             MediaMuxer (MP4)                    TCP Stream  │
│             DCIM/StereoCamera/                  :9556/:9557 │
└─────────────────────────────────────────────────────────────┘
```

### Why OpenGL?

Android's Camera2 API has a limitation on Xiaomi devices (and possibly others): using `setPhysicalCameraId()` with multiple output surfaces causes green screen corruption.

The workaround uses a single SurfaceTexture per physical camera, then OpenGL copies the texture to multiple destinations (preview + encoder).

## Project Structure

```
app/src/main/java/org/grye/stereovideocamera/
├── MainActivity.kt    # UI, permissions, button handlers
├── StereoCamera.kt    # Camera2 + MediaCodec + streaming logic
└── GlRenderer.kt      # EGL context + OpenGL shaders

app/src/main/res/layout/
└── activity_main.xml  # UI layout with preview and controls
```

## Configuration

Edit `StereoCamera.kt` to adjust:

```kotlin
companion object {
    private const val BIT_RATE = 10_000_000      // 10 Mbps
    private const val FRAME_RATE = 60
    const val STREAM_PORT_CAM0 = 9556
    const val STREAM_PORT_CAM1 = 9557
}
```

## Troubleshooting

### Black screen on preview
- Check logcat for camera errors: `adb logcat -s StereoCamera:D`
- Ensure both physical cameras are available

### Green screen on recording
- This was fixed by the OpenGL approach
- If it reappears, check that GlRenderer is properly initialized

### Streaming not connecting
- Verify ADB forwarding is active: `adb forward --list`
- Check that the app shows "Waiting for clients..." after pressing stream
- Ensure your receiver connects to both ports

### Files not visible in gallery
- Recordings are saved to `DCIM/StereoCamera/`
- May need to restart the gallery app or rescan media

## License

MIT

## Acknowledgments

- Built for stereo body tracking in table tennis simulation
- Uses pure Camera2 API + MediaCodec (no external camera libraries)
