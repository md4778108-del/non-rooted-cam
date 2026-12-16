package com.virtualcam.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import androidx.core.content.ContextCompat

class CameraLockService : Service() {

    companion object {
        const val ACTION_STOP = "com.virtualcam.app.ACTION_STOP_LOCK"
        private const val CHANNEL_ID = "virtualcam_lock_channel"
        var isRunning: Boolean = false
            private set
    }

    private val lockGuard = Any()
    private var lockThread: HandlerThread? = null
    private var lockHandler: Handler? = null
    private val openDevices = mutableListOf<CameraDevice>()
    private val openSessions = mutableListOf<CameraCaptureSession>()
    private val imageReaders = mutableListOf<ImageReader>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val hasCamPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasCamPerm) {
            stopSelf()
            return START_NOT_STICKY
        }

        startAsForeground()
        acquireAllCameras()
        isRunning = true
        return START_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "VirtualCam Real Camera Kill",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)

        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Real Camera Killed")
            .setContentText("Hardware camera locked by VirtualCam")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(102, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(102, notification)
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun acquireAllCameras() {
        releaseAllCameras()
        val thread = HandlerThread("VirtualCamLockThread").apply { start() }
        val handler = Handler(thread.looper)
        synchronized(lockGuard) {
            lockThread = thread
            lockHandler = handler
        }

        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        runCatching {
            val allIds = manager.cameraIdList.toList()
            val orderedIds = mutableListOf<String>()
            val backId = allIds.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            }
            val frontId = allIds.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_FRONT
            }
            if (backId != null) orderedIds.add(backId)
            if (frontId != null && !orderedIds.contains(frontId)) orderedIds.add(frontId)
            for (id in allIds) {
                if (!orderedIds.contains(id) && orderedIds.size < 3) {
                    orderedIds.add(id)
                }
            }

            for (id in orderedIds) {
                runCatching {
                    manager.openCamera(
                        id,
                        object : CameraDevice.StateCallback() {
                            override fun onOpened(device: CameraDevice) {
                                val reader = ImageReader.newInstance(
                                    640,
                                    480,
                                    ImageFormat.YUV_420_888,
                                    2
                                ).apply {
                                    setOnImageAvailableListener({ r ->
                                        runCatching { r.acquireLatestImage()?.close() }
                                    }, handler)
                                }
                                synchronized(lockGuard) {
                                    openDevices.add(device)
                                    imageReaders.add(reader)
                                }
                                val surface = reader.surface
                                runCatching {
                                    val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                        addTarget(surface)
                                    }.build()
                                    device.createCaptureSession(
                                        listOf(surface),
                                        object : CameraCaptureSession.StateCallback() {
                                            override fun onConfigured(session: CameraCaptureSession) {
                                                synchronized(lockGuard) {
                                                    openSessions.add(session)
                                                }
                                                runCatching {
                                                    session.setRepeatingRequest(req, null, handler)
                                                }
                                            }
                                            override fun onConfigureFailed(session: CameraCaptureSession) {}
                                        },
                                        handler
                                    )
                                }
                            }

                            override fun onDisconnected(device: CameraDevice) {
                                runCatching { device.close() }
                            }

                            override fun onError(device: CameraDevice, error: Int) {
                                runCatching { device.close() }
                            }
                        },
                        handler
                    )
                }
            }
        }
    }

    private fun releaseAllCameras() {
        synchronized(lockGuard) {
            openSessions.forEach { runCatching { it.close() } }
            openSessions.clear()
            openDevices.forEach { runCatching { it.close() } }
            openDevices.clear()
            imageReaders.forEach { runCatching { it.close() } }
            imageReaders.clear()
            lockThread?.quitSafely()
            lockThread = null
            lockHandler = null
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        releaseAllCameras()
    }
}
