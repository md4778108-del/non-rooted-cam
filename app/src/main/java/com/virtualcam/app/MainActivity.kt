package com.virtualcam.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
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

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var previewSize: Size = Size(1472, 3264)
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
            controller.setVirtualCamOn(true)
            startOrStopCameraLock(controller.isKillRealCamEnabled())
            renderLivePreview(uri, mediaType)
            refreshTurnOnButton()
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
        refreshTurnOnButton()
        loadApps()

        controller.startCameraAvailabilityMonitor { cameraId, available ->
            binding.tvCameraStatus.text = if (available) {
                "Camera $cameraId: Ready ($activeCameraFpsText)"
            } else {
                "Camera $cameraId: Active stream ($activeCameraFpsText)"
            }
        }
    }

    private fun refreshTurnOnButton() {
        val isOn = controller.isVirtualCamOn()
        val mediaType = controller.getCustomMediaType()
        if (isOn) {
            binding.btnTurnOn.text = "Turn Off"
            binding.btnTurnOn.setBackgroundColor(Color.parseColor("#DC2626"))
            val lockTxt = if (CameraLockService.isRunning) " · Real Cam Killed" else ""
            binding.tvVirtualStatus.text = when (mediaType) {
                FeedMediaType.PHOTO -> "VirtualCam ON · Photo 1472×3264 @ 60 FPS$lockTxt"
                FeedMediaType.VIDEO -> "VirtualCam ON · Video 1472×3264 @ 60 FPS$lockTxt"
                FeedMediaType.NONE -> "VirtualCam ON · Real Camera 1472×3264 @ 60 FPS$lockTxt"
            }
            binding.tvVirtualStatus.setTextColor(Color.parseColor("#16A34A"))
        } else {
            binding.btnTurnOn.text = "Turn On"
            binding.btnTurnOn.setBackgroundColor(Color.parseColor("#16A34A"))
            binding.tvVirtualStatus.text = "VirtualCam OFF · Tap Turn On anytime"
            binding.tvVirtualStatus.setTextColor(Color.parseColor("#64748B"))
        }
    }

    private fun startOrStopCameraLock(shouldLock: Boolean) {
        if (shouldLock) {
            val hasCam = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
            if (hasCam) {
                closeRealCamera()
                startForegroundService(Intent(this, CameraLockService::class.java))
            }
        } else if (CameraLockService.isRunning) {
            startService(
                Intent(this, CameraLockService::class.java).apply {
                    action = CameraLockService.ACTION_STOP
                }
            )
        }
    }

    private fun setupRealCameraTextureListener() {
        binding.tvRealCameraPreview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                if (controller.getCustomMediaType() == FeedMediaType.NONE && !CameraLockService.isRunning) {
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
                    "Real Camera Active · ${previewSize.width}×${previewSize.height} @ $activeCameraFpsText"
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
        val exact = choices.firstOrNull {
            (it.width == 1472 && it.height == 3264) || (it.width == 3264 && it.height == 1472)
        }
        if (exact != null) return exact
        val candidates = choices.filter { it.width <= 3840 && it.height <= 3840 }
        return (if (candidates.isNotEmpty()) candidates else choices.toList())
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: Size(1472, 3264)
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

    private fun setupRecyclerView() {
        adapter = AppAdapter(
            items = emptyList(),
            onLaunchApp = { app ->
                closeRealCamera()
                val launch = packageManager.getLaunchIntentForPackage(app.packageName)
                if (launch != null) {
                    startActivity(launch)
                } else {
                    Toast.makeText(this, "Cannot open ${app.label}", Toast.LENGTH_SHORT).show()
                }
            }
        )
        binding.rvApps.layoutManager = LinearLayoutManager(this)
        binding.rvApps.adapter = adapter
    }

    private fun setupControls() {
        binding.btnUseRealCam.setOnClickListener {
            controller.clearCustomMedia()
            startOrStopCameraLock(false)
            showRealCameraMode()
            refreshTurnOnButton()
            Toast.makeText(this, "Real Camera Active", Toast.LENGTH_SHORT).show()
        }

        binding.btnFlipCamera.setOnClickListener {
            useFrontCamera = !useFrontCamera
            if (controller.getCustomMediaType() == FeedMediaType.NONE && !CameraLockService.isRunning) {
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

        binding.btnTurnOn.setOnClickListener {
            val nextOn = !controller.isVirtualCamOn()
            controller.setVirtualCamOn(nextOn)

            if (nextOn) {
                val shouldKillReal = controller.isKillRealCamEnabled() &&
                    controller.getCustomMediaType() != FeedMediaType.NONE
                startOrStopCameraLock(shouldKillReal)
                if (controller.getCustomMediaType() != FeedMediaType.NONE && Settings.canDrawOverlays(this)) {
                    startForegroundService(Intent(this, FloatingCameraService::class.java))
                    binding.btnFloatOverlay.text = "Stop Float"
                }
                refreshTurnOnButton()
                Toast.makeText(
                    this,
                    if (shouldKillReal) {
                        "VirtualCam ON · Real Camera Killed (1472×3264 @ 60 FPS)"
                    } else {
                        "VirtualCam ON (1472×3264 @ 60 FPS)"
                    },
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                startOrStopCameraLock(false)
                if (FloatingCameraService.isRunning) {
                    startService(
                        Intent(this, FloatingCameraService::class.java).apply {
                            action = FloatingCameraService.ACTION_STOP
                        }
                    )
                    binding.btnFloatOverlay.text = "Float"
                }
                if (controller.getCustomMediaType() == FeedMediaType.NONE) {
                    openRealCameraIfReady()
                }
                refreshTurnOnButton()
                Toast.makeText(this, "VirtualCam Turned OFF", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnWebCam.setOnClickListener {
            closeRealCamera()
            startActivity(Intent(this, WebCamActivity::class.java))
        }

        binding.switchMirror.isChecked = controller.isMirrorFeed()
        binding.switchMirror.setOnCheckedChangeListener { _, isChecked ->
            controller.setMirrorFeed(isChecked)
            val scaleX = if (isChecked) -1f else 1f
            binding.tvRealCameraPreview.scaleX = scaleX
            binding.ivPhotoPreview.scaleX = scaleX
            binding.playerViewPreview.scaleX = scaleX
        }

        binding.switchKillRealCam.isChecked = controller.isKillRealCamEnabled()
        binding.switchKillRealCam.setOnCheckedChangeListener { _, isChecked ->
            controller.setKillRealCamEnabled(isChecked)
            if (controller.isVirtualCamOn() && controller.getCustomMediaType() != FeedMediaType.NONE) {
                startOrStopCameraLock(isChecked)
                refreshTurnOnButton()
            }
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
                binding.btnFloatOverlay.text = "Float"
            } else {
                startForegroundService(Intent(this, FloatingCameraService::class.java))
                binding.btnFloatOverlay.text = "Stop Float"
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
            binding.tvFeedCaption.text = "Virtual Photo Feed · 1472×3264 60 FPS"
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
            binding.tvFeedCaption.text = "Virtual Video Feed · 1472×3264 60 FPS Loop"
        }
    }

    private fun loadApps() {
        allApps = controller.loadLaunchableApps()
        adapter.updateData(allApps)
    }

    private fun releasePlayer() {
        exoPlayer?.release()
        exoPlayer = null
    }

    override fun onResume() {
        super.onResume()
        restoreSavedMediaOrDefaultRealCam()
        refreshTurnOnButton()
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
