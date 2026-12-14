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
import java.util.Properties

data class TargetAppItem(
    val packageName: String,
    val label: String,
    var isSelected: Boolean,
    var isCameraKilled: Boolean
)

enum class FeedMediaType {
    NONE, PHOTO, VIDEO
}

data class EnforcementResult(
    val enforcedByRoot: Boolean,
    val message: String
)

class VirtualCamController(private val context: Context) {

    companion object {
        const val PREFS_NAME = "virtualcam_state"
        const val SHARED_STATE_FILE = "/data/local/tmp/virtualcam_state.properties"
        private const val KEY_SELECTED_PKGS = "selected_packages"
        private const val KEY_KILLED_PKGS = "killed_camera_packages"
        private const val KEY_MEDIA_URI = "custom_media_uri"
        private const val KEY_MEDIA_PATH = "custom_media_path"
        private const val KEY_MEDIA_TYPE = "custom_media_type"
        private const val KEY_MIRROR_FEED = "mirror_feed"
    }

    @Suppress("DEPRECATION")
    private val prefs: SharedPreferences = runCatching {
        // LSPosed New XSharedPreferences allows MODE_WORLD_READABLE when module is enabled
        context.getSharedPreferences(PREFS_NAME, Context.MODE_WORLD_READABLE)
    }.getOrElse {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var availabilityCallback: CameraManager.AvailabilityCallback? = null

    /**
     * Hooked by CameraHookEntry to return true when LSPosed is active for VirtualCam.
     */
    fun isXposedActive(): Boolean = false

    private val suCandidates = listOf(
        "su",
        "/debug_ramdisk/su",
        "/sbin/su",
        "/system/bin/su",
        "/system/xbin/su",
        "/su/bin/su"
    )

    suspend fun checkRootAccess(): Boolean = withContext(Dispatchers.IO) {
        suCandidates.any { suBin ->
            runCatching {
                val process = ProcessBuilder(suBin)
                    .redirectErrorStream(true)
                    .start()
                process.outputStream.bufferedWriter().use { writer ->
                    writer.write("id\nexit\n")
                    writer.flush()
                }
                val output = process.inputStream.bufferedReader().readText()
                process.waitFor() == 0 && output.contains("uid=0")
            }.getOrDefault(false)
        }
    }

    fun getSelectedPackages(): MutableSet<String> =
        prefs.getStringSet(KEY_SELECTED_PKGS, emptySet())?.toMutableSet() ?: mutableSetOf()

    fun saveSelectedPackages(packages: Set<String>) {
        prefs.edit().putStringSet(KEY_SELECTED_PKGS, packages).apply()
        syncSharedStateFileAsync()
    }

    fun getKilledCameraPackages(): MutableSet<String> =
        prefs.getStringSet(KEY_KILLED_PKGS, emptySet())?.toMutableSet() ?: mutableSetOf()

    fun setCameraKilled(packageName: String, killed: Boolean) {
        val current = getKilledCameraPackages()
        if (killed) current.add(packageName) else current.remove(packageName)
        prefs.edit().putStringSet(KEY_KILLED_PKGS, current).apply()
        syncSharedStateFileAsync()
    }

    suspend fun saveCustomMedia(uri: Uri, type: FeedMediaType): Boolean = withContext(Dispatchers.IO) {
        val ext = if (type == FeedMediaType.VIDEO) "mp4" else "jpg"
        val providerFile = File(context.filesDir, "virtualcam_feed.bin")
        val internalFile = File(context.filesDir, "virtualcam_feed.$ext")
        val copied = runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                providerFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            if (providerFile.exists() && providerFile.length() > 0) {
                providerFile.copyTo(internalFile, overwrite = true)
                true
            } else {
                false
            }
        }.getOrDefault(false)

        val sharedPath = if (copied) {
            val tmpTarget = "/data/local/tmp/virtualcam_feed.$ext"
            val rootCopied = runRootCommand(
                "cp '${internalFile.absolutePath}' '$tmpTarget' && chmod 644 '$tmpTarget'"
            )
            if (rootCopied) tmpTarget else internalFile.absolutePath
        } else {
            ""
        }

        prefs.edit()
            .putString(KEY_MEDIA_URI, uri.toString())
            .putString(KEY_MEDIA_PATH, sharedPath)
            .putString(KEY_MEDIA_TYPE, type.name)
            .apply()

        syncSharedStateFile()
        copied
    }

    fun getCustomMediaUri(): Uri? =
        prefs.getString(KEY_MEDIA_URI, null)?.let { Uri.parse(it) }

    fun getCustomMediaType(): FeedMediaType =
        prefs.getString(KEY_MEDIA_TYPE, FeedMediaType.NONE.name)
            ?.let { runCatching { FeedMediaType.valueOf(it) }.getOrDefault(FeedMediaType.NONE) }
            ?: FeedMediaType.NONE

    fun setMirrorFeed(mirror: Boolean) {
        prefs.edit().putBoolean(KEY_MIRROR_FEED, mirror).apply()
        syncSharedStateFileAsync()
    }

    fun isMirrorFeed(): Boolean = prefs.getBoolean(KEY_MIRROR_FEED, false)

    fun loadLaunchableApps(): List<TargetAppItem> {
        val pm = context.packageManager
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = pm.queryIntentActivities(launchIntent, PackageManager.MATCH_ALL)
        val selectedSet = getSelectedPackages()
        val killedSet = getKilledCameraPackages()

        return resolved
            .asSequence()
            .mapNotNull { it.activityInfo?.applicationInfo }
            .distinctBy { it.packageName }
            .filter { it.packageName != context.packageName }
            .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 || selectedSet.contains(it.packageName) }
            .map { info ->
                TargetAppItem(
                    packageName = info.packageName,
                    label = pm.getApplicationLabel(info).toString(),
                    isSelected = selectedSet.contains(info.packageName),
                    isCameraKilled = killedSet.contains(info.packageName)
                )
            }
            .sortedWith(compareByDescending<TargetAppItem> { it.isSelected }.thenBy { it.label.lowercase() })
            .toList()
    }

    /**
     * Enforces camera kill for another app via Root (pm revoke + appops ignore + am force-stop)
     * and writes state to ContentProvider/SHARED_STATE_FILE so CameraHookEntry blocks openCamera() in LSPosed.
     */
    suspend fun killCameraForPackage(packageName: String): EnforcementResult = withContext(Dispatchers.IO) {
        setCameraKilled(packageName, true)
        syncSharedStateFile()

        val cmd = buildString {
            append("pm revoke $packageName android.permission.CAMERA; ")
            append("cmd appops set $packageName CAMERA ignore; ")
            append("am force-stop $packageName")
        }
        val rootOk = runRootCommand(cmd)
        when {
            rootOk -> EnforcementResult(
                enforcedByRoot = true,
                message = "Camera revoked and process stopped for $packageName"
            )
            isXposedActive() -> EnforcementResult(
                enforcedByRoot = false,
                message = "Camera killed via LSPosed hook for $packageName (reopen app if running)"
            )
            else -> EnforcementResult(
                enforcedByRoot = false,
                message = "Root (su) denied for $packageName. Add VirtualCam to Kitsune Mask SuList/Superuser or use Non-Root options."
            )
        }
    }

    suspend fun restoreCameraForPackage(packageName: String): EnforcementResult = withContext(Dispatchers.IO) {
        setCameraKilled(packageName, false)
        syncSharedStateFile()

        val cmd = buildString {
            append("cmd appops set $packageName CAMERA allow; ")
            append("pm grant $packageName android.permission.CAMERA")
        }
        val rootOk = runRootCommand(cmd)
        EnforcementResult(
            enforcedByRoot = rootOk,
            message = if (rootOk) {
                "Restored camera access for $packageName"
            } else {
                "Cleared kill state for $packageName"
            }
        )
    }

    private fun runRootCommand(command: String): Boolean {
        for (suBin in suCandidates) {
            val ok = runCatching {
                val process = ProcessBuilder(suBin)
                    .redirectErrorStream(true)
                    .start()
                process.outputStream.bufferedWriter().use { writer ->
                    writer.write("$command\nexit\n")
                    writer.flush()
                }
                process.waitFor() == 0
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    private fun syncSharedStateFileAsync() {
        Thread { syncSharedStateFile() }.start()
    }

    private fun syncSharedStateFile() {
        runCatching {
            val props = Properties()
            props.setProperty("selected_packages", getSelectedPackages().joinToString(","))
            props.setProperty("killed_packages", getKilledCameraPackages().joinToString(","))
            props.setProperty("media_path", prefs.getString(KEY_MEDIA_PATH, "") ?: "")
            props.setProperty("media_type", prefs.getString(KEY_MEDIA_TYPE, "NONE") ?: "NONE")
            props.setProperty("mirror_feed", isMirrorFeed().toString())

            val localProps = File(context.filesDir, "virtualcam_state.properties")
            localProps.outputStream().use { props.store(it, "VirtualCam State") }
            runRootCommand("cp '${localProps.absolutePath}' '$SHARED_STATE_FILE' && chmod 644 '$SHARED_STATE_FILE'")
        }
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
