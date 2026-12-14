package com.virtualcam.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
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
        restoreSavedMedia()
        loadApps()
        refreshPrivilegeStatus()

        controller.startCameraAvailabilityMonitor { cameraId, available ->
            binding.tvCameraStatus.text = if (available) {
                "Camera $cameraId: Ready for feed"
            } else {
                "Camera $cameraId: Occupied by active app"
            }
        }
    }

    private fun refreshPrivilegeStatus() {
        lifecycleScope.launch {
            hasRootAccess = controller.checkRootAccess()
            val xposedActive = controller.isXposedActive()
            binding.tvPrivilegeStatus.text = when {
                hasRootAccess && xposedActive -> "Root: Granted · Hook: Active"
                hasRootAccess -> "Root: Granted · Hook: Inactive (Use LSPosed for feed injection)"
                xposedActive -> "Non-Root (LSPatch Active) · Feed Hook Ready"
                else -> "Non-Root Mode · Float Overlay, App Info Kill & LSPatch Ready"
            }
        }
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
                            "OBS Virtual Feed armed for ${targets.size} app(s)"
                        } else {
                            "Blocked camera on ${targets.size} selected app(s)"
                        },
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun restoreSavedMedia() {
        val uri = controller.getCustomMediaUri() ?: return
        val type = controller.getCustomMediaType()
        if (type != FeedMediaType.NONE) {
            renderLivePreview(uri, type)
        }
    }

    private fun renderLivePreview(uri: Uri, type: FeedMediaType) {
        releasePlayer()
        val mirrorScale = if (controller.isMirrorFeed()) -1f else 1f
        if (type == FeedMediaType.PHOTO) {
            binding.playerViewPreview.visibility = View.GONE
            binding.ivPhotoPreview.visibility = View.VISIBLE
            binding.ivPhotoPreview.scaleX = mirrorScale
            binding.ivPhotoPreview.setImageURI(uri)
            binding.tvFeedCaption.text = "Live Virtual Photo Feed Active"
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
            binding.tvFeedCaption.text = "Live Looping Video Feed Active"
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

    override fun onDestroy() {
        super.onDestroy()
        controller.stopCameraAvailabilityMonitor()
        releasePlayer()
    }
}
