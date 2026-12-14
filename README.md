# VirtualCam (Remade)

Remade Android project with:
- Multi-app selection and local persistence via SharedPreferences
- Per-app and batch **Kill Camera** controls (`VirtualCamController` + `CameraHookEntry`)
- Custom selected **Photo or Video** live feed preview and Surface injection (`Media3 ExoPlayer` + `Bitmap` Surface rendering)
- Ready-to-run **GitHub Actions** workflow (`.github/workflows/android-build.yml`) to build the APK directly on GitHub

## Build APK on GitHub (No Android Studio Needed)
1. Download the project ZIP from VirtualCam Studio and extract the contents of `VirtualCam/` into a new GitHub repository (make sure `.github/workflows/android-build.yml` is at the root of the repo).
2. Push to the `main` or `master` branch.
3. Open the **Actions** tab in your GitHub repository, click the **Build Android APK** workflow run, and download the **VirtualCam-debug-apk** artifact (`app-debug.apk`).

## Important Android Platform Notes
1. **Non-Root Modes (No Root Required)**:
   - **Real Cam (Default)**: Opens your hardware camera live at up to 1080p 60 FPS on launch, with instant switching to **Photo** or **Video**.
   - **Web Cam (No Root)**: Built-in `WebCamActivity` lets you open `webcamtests.com` or web video calls with your Real Cam by default or custom Photo/Video at true native resolution and 60 FPS.
   - **System Camera Picker & Floating Feed**: `VirtualCaptureActivity` answers Android `IMAGE_CAPTURE` / `VIDEO_CAPTURE` intents, and `FloatingCameraService` overlays your live feed on any app.
   - **LSPatch (Rootless Per-App Hook)**: Patch a target app with LSPatch + VirtualCam embedded to inject full-color `YV12`/`NV21`/`YUV_420_888` 60 FPS feeds without root.
2. **Optional Root + LSPosed Mode**: When root (`su`) or LSPosed is installed, `CameraHookEntry.kt` automatically hooks selected apps system-wide.

## Build Locally
Open in Android Studio (JDK 17, Android SDK 34, AGP 8.2.2, Kotlin 1.9.22) and build the `:app` debug variant.
