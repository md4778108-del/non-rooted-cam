package com.virtualcam.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.recyclerview.widget.LinearLayoutManager
import com.virtualcam.app.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var controller: VirtualCamController
    private lateinit var adapter: AppAdapter
    private var exoPlayer: ExoPlayer? = null
    private var allApps: List<TargetAppItem> = emptyList()
    private var hasRootAccess = false

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var previewSize: Size = Size(1920, 1080)
    private var useFrontCamera: Boolean = true
    private var activeCameraFpsText: String = "60 FPS"

    private val requestCameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted && controller.getCustomMediaType() == FeedMediaType.NONE) {
            openRealCameraIfReady()
        } else if (!granted) {
            binding.tvFeedCaption.text = "Allow Camera permission for Real Cam or pick Photo/Video"
        }
    }

    private val pickVisualMedia = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        val mime = contentResolver.getType(uri).orEmpty()
        val mediaType = if (mime.startsWith("video/")) FeedMediaType.VIDEO else FeedMediaType.PHOTO
        lifecycleScope.launch {
            closeRealCamera()
            controller.saveCustomMedia(uri, mediaType)
            renderLivePreview(uri, mediaType)
            if (FloatingCameraService.isRunning) {
                startService(Intent(this@MainActivity, FloatingCameraService::class.java))
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        controller = VirtualCamController(this)
        setupRecyclerView()
        setupControls()
        setupRealCameraTextureListener()
        restoreSavedMediaOrDefaultRealCam()
        loadApps()
        refreshPrivilegeStatus()

        controller.startCameraAvailabilityMonitor { cameraId, available ->
            binding.tvCameraStatus.text = if (available) {
                "Camera $cameraId: Ready ($activeCameraFpsText)"
            } else {
                "Camera $cameraId: Active stream ($activeCameraFpsText)"
            }
        }
    }

    private fun refreshPrivilegeStatus() {
        lifecycleScope.launch {
            hasRootAccess = controller.checkRootAccess()
            val xposedActive = controller.isXposedActive()
            binding.tvPrivilegeStatus.text = when {
                hasRootAccess && xposedActive -> "Root + LSPosed · 1080p 60 FPS Hook Active"
                hasRootAccess -> "Root Ready · Default Real Cam + 60 FPS Media"
                xposedActive -> "Non-Root (LSPatch/LSPosed Active) · 1080p 60 FPS Ready"
                else -> "Non-Root Ready · Real Cam Default, 60 FPS Media & Float"
            }
        }
    }

    private fun setupRealCameraTextureListener() {
        binding.tvRealCameraPreview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                if (controller.getCustomMediaType() == FeedMediaType.NONE) {
                    openRealCameraIfReady()
                }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                configurePreviewTransform(width, height)
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                closeRealCamera()
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }
    }

    @SuppressLint("MissingPermission")
    private fun openRealCameraIfReady() {
        if (controller.getCustomMediaType() != FeedMediaType.NONE) return
        if (!binding.tvRealCameraPreview.isAvailable) return

        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            requestCameraPermission.launch(Manifest.permission.CAMERA)
            return
        }

        closeRealCamera()
        startCameraThread()

        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = selectCameraId(manager, useFrontCamera) ?: return

        runCatching {
            val chars = manager.getCameraCharacteristics(cameraId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val choices = map?.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
            previewSize = chooseBestHighResSize(choices)

            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            val bestFps = chooseBestFpsRange(fpsRanges)
            activeCameraFpsText = if (bestFps != null) "${bestFps.upper} FPS" else "Auto FPS"

            runOnUiThread {
                configurePreviewTransform(
                    binding.tvRealCameraPreview.width,
                    binding.tvRealCameraPreview.height
                )
                binding.tvFeedCaption.text =
                    "Real Camera Active · ${previewSize.width}x${previewSize.height} @ $activeCameraFpsText"
            }

            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        cameraDevice = device
                        startCamera2PreviewSession(device, bestFps)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        device.close()
                        if (cameraDevice === device) cameraDevice = null
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        device.close()
                        if (cameraDevice === device) cameraDevice = null
                        runOnUiThread {
                            binding.tvFeedCaption.text = "Real camera busy — pick Photo or Video"
                        }
                    }
                },
                cameraHandler
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun startCamera2PreviewSession(device: CameraDevice, bestFps: Range<Int>?) {
        val st = binding.tvRealCameraPreview.surfaceTexture ?: return
        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        previewSurface?.release()
        val surface = Surface(st)
        previewSurface = surface

        runCatching {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                if (bestFps != null) {
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, bestFps)
                }
            }

            device.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice == null) return
                        captureSession = session
                        runCatching {
                            session.setRepeatingRequest(builder.build(), null, cameraHandler)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        runOnUiThread {
                            binding.tvFeedCaption.text = "Real camera configure failed"
                        }
                    }
                },
                cameraHandler
            )
        }
    }

    private fun selectCameraId(manager: CameraManager, preferFront: Boolean): String? {
        val targetFacing = if (preferFront) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        return manager.cameraIdList.firstOrNull { id ->
            val facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
            facing == targetFacing
        } ?: manager.cameraIdList.firstOrNull()
    }

    private fun chooseBestHighResSize(choices: Array<Size>): Size {
        val candidates = choices.filter { it.width <= 1920 && it.height <= 1080 }
        return (if (candidates.isNotEmpty()) candidates else choices.toList())
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: Size(1280, 720)
    }

    private fun chooseBestFpsRange(ranges: Array<Range<Int>>?): Range<Int>? {
        if (ranges.isNullOrEmpty()) return null
        return ranges.filter { it.upper <= 60 }
            .maxWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })
            ?: ranges.maxByOrNull { it.upper }
    }

    @Suppress("DEPRECATION")
    private fun configurePreviewTransform(viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val rotation = windowManager.defaultDisplay.rotation
        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        val bufferRect = RectF(0f, 0f, previewSize.height.toFloat(), previewSize.width.toFloat())
        val centerX = viewRect.centerX()
        val centerY = viewRect.centerY()
        if (Surface.ROTATION_90 == rotation || Surface.ROTATION_270 == rotation) {
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = maxOf(
                viewHeight.toFloat() / previewSize.height.toFloat(),
                viewWidth.toFloat() / previewSize.width.toFloat()
            )
            matrix.postScale(scale, scale, centerX, centerY)
            matrix.postRotate((90 * (rotation - 2)).toFloat(), centerX, centerY)
        } else if (Surface.ROTATION_180 == rotation) {
            matrix.postRotate(180f, centerX, centerY)
        }
        binding.tvRealCameraPreview.setTransform(matrix)
    }

    private fun startCameraThread() {
        if (cameraThread != null) return
        cameraThread = HandlerThread("VirtualCamCamera2").apply {
            start()
            cameraHandler = Handler(looper)
        }
    }

    private fun closeRealCamera() {
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { previewSurface?.release() }
        previewSurface = null
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
    }

    private fun showNonRootKillDialog(packageNames: List<String>, reason: String) {
        val primaryPkg = packageNames.firstOrNull() ?: return
        val adbCmd = packageNames.joinToString("; ") { pkg ->
            "pm revoke $pkg android.permission.CAMERA; cmd appops set $pkg CAMERA ignore; am force-stop $pkg"
        }

        AlertDialog.Builder(this)
            .setTitle("Non-Root Device Options")
            .setMessage(
                "$reason\n\n" +
                    "On non-rooted Android devices, choose one of these options:\n" +
                    "1. Open App Info -> Permissions -> Camera -> Don't allow (and tap Force Stop).\n" +
                    "2. Copy ADB Command and run via Wireless Debugging / PC ADB.\n" +
                    "3. For replacing another app's live camera feed without root, patch the target APK with LSPatch using VirtualCam."
            )
            .setPositiveButton("Open App Info") { _, _ ->
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$primaryPkg")
                }
                startActivity(intent)
            }
            .setNeutralButton("Copy ADB Cmd") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("adb_kill_camera", "adb shell '$adbCmd'"))
                Toast.makeText(this, "Copied ADB kill command", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun setupRecyclerView() {
        adapter = AppAdapter(
            items = emptyList(),
            onToggleSelected = { _, _ ->
                val selected = allApps.filter { it.isSelected }.map { it.packageName }.toSet()
                controller.saveSelectedPackages(selected)
                updateSelectedSummary()
            },
            onToggleKillCamera = { app, killed ->
                lifecycleScope.launch {
                    val result = if (killed) {
                        controller.killCameraForPackage(app.packageName)
                    } else {
                        controller.restoreCameraForPackage(app.packageName)
                    }
                    if (killed && !result.enforcedByRoot && !controller.isXposedActive()) {
                        showNonRootKillDialog(listOf(app.packageName), result.message)
                    } else {
                        Toast.makeText(this@MainActivity, result.message, Toast.LENGTH_SHORT).show()
                    }
                    updateSelectedSummary()
                }
            },
            onLaunchApp = { app ->
                closeRealCamera()
                if (app.isCameraKilled) {
                    lifecycleScope.launch {
                        controller.killCameraForPackage(app.packageName)
                        val launch = packageManager.getLaunchIntentForPackage(app.packageName)
                        if (launch != null) {
                            startActivity(launch)
                        } else {
                            Toast.makeText(
                                this@MainActivity,
                                "Cannot launch ${app.packageName}",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                } else {
                    val launch = packageManager.getLaunchIntentForPackage(app.packageName)
                    if (launch != null) {
                        startActivity(launch)
                    } else {
                        Toast.makeText(this, "Cannot launch ${app.packageName}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )

        binding.rvApps.layoutManager = LinearLayoutManager(this)
        binding.rvApps.adapter = adapter
    }

    private fun setupControls() {
        binding.btnUseRealCam.setOnClickListener {
            controller.clearCustomMedia()
            showRealCameraMode()
            Toast.makeText(this, "Switched to Real Camera (default)", Toast.LENGTH_SHORT).show()
        }

        binding.btnFlipCamera.setOnClickListener {
            useFrontCamera = !useFrontCamera
            if (controller.getCustomMediaType() == FeedMediaType.NONE) {
                openRealCameraIfReady()
            }
        }

        binding.btnPickPhoto.setOnClickListener {
            pickVisualMedia.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }

        binding.btnPickVideo.setOnClickListener {
            pickVisualMedia.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
            )
        }

        binding.switchMirror.isChecked = controller.isMirrorFeed()
        binding.switchMirror.setOnCheckedChangeListener { _, isChecked ->
            controller.setMirrorFeed(isChecked)
            val scaleX = if (isChecked) -1f else 1f
            binding.tvRealCameraPreview.scaleX = scaleX
            binding.ivPhotoPreview.scaleX = scaleX
            binding.playerViewPreview.scaleX = scaleX
        }

        binding.btnFloatOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
                Toast.makeText(this, "Allow 'Display over other apps' first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            if (FloatingCameraService.isRunning) {
                startService(
                    Intent(this, FloatingCameraService::class.java).apply {
                        action = FloatingCameraService.ACTION_STOP
                    }
                )
                binding.btnFloatOverlay.text = "Float Feed"
            } else {
                startForegroundService(Intent(this, FloatingCameraService::class.java))
                binding.btnFloatOverlay.text = "Stop Float"
            }
        }

        binding.btnKillSelectedApps.setOnClickListener {
            val targets = allApps.filter { it.isSelected }
            if (targets.isEmpty()) {
                Toast.makeText(this, "Select at least one target app first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            lifecycleScope.launch {
                var anyRootEnforced = false
                targets.forEach { app ->
                    app.isCameraKilled = true
                    val res = controller.killCameraForPackage(app.packageName)
                    if (res.enforcedByRoot) anyRootEnforced = true
                }
                adapter.updateData(allApps)
                updateSelectedSummary()
                if (!anyRootEnforced && !controller.isXposedActive()) {
                    showNonRootKillDialog(
                        targets.map { it.packageName },
                        "Non-rooted devices cannot silently revoke another app's camera permission without ADB or LSPatch."
                    )
                } else {
                    val hasMedia = controller.getCustomMediaType() != FeedMediaType.NONE
                    Toast.makeText(
                        this@MainActivity,
                        if (hasMedia) {
                            "OBS Virtual Feed (60 FPS) armed for ${targets.size} app(s)"
                        } else {
                            "Blocked camera on ${targets.size} selected app(s)"
                        },
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun restoreSavedMediaOrDefaultRealCam() {
        val uri = controller.getCustomMediaUri()
        val type = controller.getCustomMediaType()
        if (uri != null && type != FeedMediaType.NONE) {
            renderLivePreview(uri, type)
        } else {
            showRealCameraMode()
        }
    }

    private fun showRealCameraMode() {
        releasePlayer()
        val mirrorScale = if (controller.isMirrorFeed()) -1f else 1f
        binding.ivPhotoPreview.visibility = View.GONE
        binding.playerViewPreview.visibility = View.GONE
        binding.tvRealCameraPreview.visibility = View.VISIBLE
        binding.tvRealCameraPreview.scaleX = mirrorScale
        binding.btnFlipCamera.visibility = View.VISIBLE
        binding.tvFeedCaption.text = "Real Camera Active (Default)"
        openRealCameraIfReady()
    }

    private fun renderLivePreview(uri: Uri, type: FeedMediaType) {
        releasePlayer()
        closeRealCamera()
        val mirrorScale = if (controller.isMirrorFeed()) -1f else 1f
        binding.tvRealCameraPreview.visibility = View.GONE
        binding.btnFlipCamera.visibility = View.GONE

        if (type == FeedMediaType.PHOTO) {
            binding.playerViewPreview.visibility = View.GONE
            binding.ivPhotoPreview.visibility = View.VISIBLE
            binding.ivPhotoPreview.scaleX = mirrorScale
            binding.ivPhotoPreview.setImageURI(uri)
            binding.tvFeedCaption.text = "Virtual Photo Feed · High Res 60 FPS Output"
        } else if (type == FeedMediaType.VIDEO) {
            binding.ivPhotoPreview.visibility = View.GONE
            binding.playerViewPreview.visibility = View.VISIBLE
            binding.playerViewPreview.scaleX = mirrorScale

            exoPlayer = ExoPlayer.Builder(this).build().also { player ->
                binding.playerViewPreview.player = player
                player.setMediaItem(MediaItem.fromUri(uri))
                player.repeatMode = Player.REPEAT_MODE_ALL
                player.volume = 0f
                player.prepare()
                player.play()
            }
            binding.tvFeedCaption.text = "Virtual Video Feed · 60 FPS Loop Active"
        }
    }

    private fun loadApps() {
        allApps = controller.loadLaunchableApps()
        adapter.updateData(allApps)
        updateSelectedSummary()
    }

    private fun updateSelectedSummary() {
        val selectedCount = allApps.count { it.isSelected }
        val obsCount = allApps.count { it.isCameraKilled }
        binding.tvSelectionSummary.text =
            "$selectedCount selected · $obsCount OBS replaced"
    }

    private fun releasePlayer() {
        exoPlayer?.release()
        exoPlayer = null
    }

    override fun onResume() {
        super.onResume()
        if (controller.getCustomMediaType() == FeedMediaType.NONE) {
            openRealCameraIfReady()
        }
    }

    override fun onPause() {
        super.onPause()
        closeRealCamera()
    }

    override fun onDestroy() {
        super.onDestroy()
        closeRealCamera()
        controller.stopCameraAvailabilityMonitor()
        releasePlayer()
    }
}
