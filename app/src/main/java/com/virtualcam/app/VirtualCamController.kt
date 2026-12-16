package com.virtualcam.app

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class TargetAppItem(
    val packageName: String,
    val label: String
)

enum class FeedMediaType {
    NONE, PHOTO, VIDEO
}

class VirtualCamController(private val context: Context) {

    companion object {
        private const val PREFS_NAME = "virtualcam_prefs"
        private const val KEY_VIRTUAL_ON = "virtualcam_on"
        private const val KEY_KILL_REAL_CAM = "kill_real_cam"
        private const val KEY_MEDIA_URI = "custom_media_uri"
        private const val KEY_MEDIA_TYPE = "custom_media_type"
        private const val KEY_MIRROR_FEED = "mirror_feed"
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var availabilityCallback: CameraManager.AvailabilityCallback? = null

    fun isVirtualCamOn(): Boolean = prefs.getBoolean(KEY_VIRTUAL_ON, false)

    fun setVirtualCamOn(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_VIRTUAL_ON, enabled).apply()
    }

    fun isKillRealCamEnabled(): Boolean = prefs.getBoolean(KEY_KILL_REAL_CAM, true)

    fun setKillRealCamEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_KILL_REAL_CAM, enabled).apply()
    }

    suspend fun saveCustomMedia(uri: Uri, type: FeedMediaType): Boolean = withContext(Dispatchers.IO) {
        val mediaFile = getMediaFile()
        val copied = runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                mediaFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            mediaFile.exists() && mediaFile.length() > 0L
        }.getOrDefault(false)

        prefs.edit()
            .putString(KEY_MEDIA_URI, uri.toString())
            .putString(KEY_MEDIA_TYPE, type.name)
            .apply()

        copied
    }

    fun getMediaFile(): File = File(context.filesDir, "virtualcam_feed.bin")

    fun clearCustomMedia() {
        prefs.edit()
            .remove(KEY_MEDIA_URI)
            .putString(KEY_MEDIA_TYPE, FeedMediaType.NONE.name)
            .apply()
    }

    fun getCustomMediaUri(): Uri? =
        prefs.getString(KEY_MEDIA_URI, null)?.let { Uri.parse(it) }

    fun getCustomMediaType(): FeedMediaType =
        prefs.getString(KEY_MEDIA_TYPE, FeedMediaType.NONE.name)
            ?.let { runCatching { FeedMediaType.valueOf(it) }.getOrDefault(FeedMediaType.NONE) }
            ?: FeedMediaType.NONE

    fun setMirrorFeed(mirror: Boolean) {
        prefs.edit().putBoolean(KEY_MIRROR_FEED, mirror).apply()
    }

    fun isMirrorFeed(): Boolean = prefs.getBoolean(KEY_MIRROR_FEED, false)

    fun loadLaunchableApps(): List<TargetAppItem> {
        val pm = context.packageManager
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = pm.queryIntentActivities(launchIntent, PackageManager.MATCH_ALL)
        val alwaysIncludeSystem = setOf(
            "com.android.chrome",
            "com.android.camera",
            "com.android.camera2",
            "com.android.browser"
        )

        return resolved
            .asSequence()
            .mapNotNull { it.activityInfo?.applicationInfo }
            .distinctBy { it.packageName }
            .filter { it.packageName != context.packageName }
            .filter { info ->
                val isUserApp = (info.flags and ApplicationInfo.FLAG_SYSTEM) == 0
                val isKnown = alwaysIncludeSystem.contains(info.packageName)
                val requestsCamera = runCatching {
                    val pkgInfo = pm.getPackageInfo(info.packageName, PackageManager.GET_PERMISSIONS)
                    pkgInfo.requestedPermissions?.contains(android.Manifest.permission.CAMERA) == true
                }.getOrDefault(false)
                isUserApp || isKnown || requestsCamera
            }
            .map { info ->
                TargetAppItem(
                    packageName = info.packageName,
                    label = pm.getApplicationLabel(info).toString()
                )
            }
            .sortedBy { it.label.lowercase() }
            .toList()
    }

    fun startCameraAvailabilityMonitor(onCameraBusyChanged: (cameraId: String, available: Boolean) -> Unit) {
        val callback = object : CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(cameraId: String) {
                onCameraBusyChanged(cameraId, true)
            }

            override fun onCameraUnavailable(cameraId: String) {
                onCameraBusyChanged(cameraId, false)
            }
        }
        availabilityCallback = callback
        cameraManager.registerAvailabilityCallback(callback, Handler(Looper.getMainLooper()))
    }

    fun stopCameraAvailabilityMonitor() {
        availabilityCallback?.let { cameraManager.unregisterAvailabilityCallback(it) }
        availabilityCallback = null
    }
}
