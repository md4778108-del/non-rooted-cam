package com.virtualcam.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.media.ImageWriter
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.Surface
import android.view.SurfaceHolder
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Collections
import java.util.Properties
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LSPosed / LSPatch (non-root) Xposed entry point.
 * - Reads state/media via ContentProvider (with grantUriPermission), externalMediaDirs, /data/local/tmp, or XSharedPreferences.
 * - Passes through the real physical camera by default (FeedMediaType.NONE).
 * - Outputs full-color YV12/NV21 (Camera1) and YUV_420_888/Surface (Camera2) with automatic sensor orientation fix and 60 FPS pacing.
 */
class CameraHookEntry : IXposedHookLoadPackage {

    companion object {
        private val STATE_URI: Uri = Uri.parse("content://com.virtualcam.app.provider/state")
        private val MEDIA_URI: Uri = Uri.parse("content://com.virtualcam.app.provider/media")
        private const val FRAME_INTERVAL_MS = 16L // ~60 FPS pacing
    }

    private data class HookState(
        val selected: Set<String>,
        val killed: Set<String>,
        val mediaPath: String,
        val mediaType: String,
        val mirrorFeed: Boolean
    )

    private val camera1IdMap = Collections.synchronizedMap(WeakHashMap<Any, Int>())
    private val camera1RealSurface = WeakHashMap<Any, Surface>()
    private val camera1DummyTex = WeakHashMap<Any, SurfaceTexture>()
    private val camera2RealSurfaces = WeakHashMap<Any, List<Surface>>()
    private val camera2DummySurface = WeakHashMap<Any, Surface>()
    private val camera2DummyTex = WeakHashMap<Any, SurfaceTexture>()
    private val camera2OrientationMap = Collections.synchronizedMap(WeakHashMap<Any, Int>())
    private val pendingCallbackOrientation = Collections.synchronizedMap(WeakHashMap<Any, Int>())
    private val hookedStateCallbacks = Collections.synchronizedSet(HashSet<String>())
    private val realToDummySurfaceMap = Collections.synchronizedMap(WeakHashMap<Surface, Surface>())
    private val jpegCaptureSurfaces = Collections.newSetFromMap(Collections.synchronizedMap(WeakHashMap<Surface, Boolean>()))
    private val yuvCaptureSurfaces = Collections.newSetFromMap(Collections.synchronizedMap(WeakHashMap<Surface, Boolean>()))
    private val activeStoppers = WeakHashMap<Any, MutableList<() -> Unit>>()
    private val hookedPreviewCallbacks = Collections.synchronizedSet(HashSet<String>())
    private val hqPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)

    private var cachedFrameKey: String = ""
    private var cachedFrameData: ByteArray? = null
    private var cachedFrameAtMs: Long = 0L

    private var cachedRetrieverKey: String = ""
    private var cachedRetriever: MediaMetadataRetriever? = null
    private var cachedVideoDurationMs: Long = 3000L

    private fun getAppContext(): Context? = runCatching {
        val activityThread = Class.forName("android.app.ActivityThread")
        activityThread.getMethod("currentApplication").invoke(null) as? Context
    }.getOrNull()

    private fun externalSharedFile(name: String): File =
        File(Environment.getExternalStorageDirectory(), "Android/media/com.virtualcam.app/$name")

    private fun parseProps(props: Properties): HookState = HookState(
        selected = props.getProperty("selected_packages", "")
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
        killed = props.getProperty("killed_packages", "")
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
        mediaPath = props.getProperty("media_path", ""),
        mediaType = props.getProperty("media_type", "NONE"),
        mirrorFeed = props.getProperty("mirror_feed", "false") == "true"
    )

    private fun readHookState(appContext: Context? = getAppContext()): HookState {
        // 1. Primary: exported ContentProvider with granted URI permissions (works on non-root Android 11+)
        if (appContext != null) {
            val props = Properties()
            val loaded = runCatching {
                appContext.contentResolver.openInputStream(STATE_URI)?.use { props.load(it) }
                true
            }.getOrDefault(false)
            if (loaded) return parseProps(props)
        }

        // 2. Fallback: shared Android/media folder
        val extState = externalSharedFile("virtualcam_state.properties")
        if (extState.exists() && extState.canRead()) {
            val props = Properties()
            val ok = runCatching { extState.inputStream().use { props.load(it) }; true }.getOrDefault(false)
            if (ok) return parseProps(props)
        }

        // 3. Fallback: /data/local/tmp
        val stateFile = File(VirtualCamController.SHARED_STATE_FILE)
        if (stateFile.exists() && stateFile.canRead()) {
            val props = Properties()
            val ok = runCatching { stateFile.inputStream().use { props.load(it) }; true }.getOrDefault(false)
            if (ok) return parseProps(props)
        }

        // 4. Fallback: LSPosed New XSharedPreferences
        val prefs = XSharedPreferences("com.virtualcam.app", VirtualCamController.PREFS_NAME)
        prefs.reload()
        return HookState(
            selected = prefs.getStringSet("selected_packages", emptySet()) ?: emptySet(),
            killed = prefs.getStringSet("killed_camera_packages", emptySet()) ?: emptySet(),
            mediaPath = prefs.getString("custom_media_path", "") ?: "",
            mediaType = prefs.getString("custom_media_type", "NONE") ?: "NONE",
            mirrorFeed = prefs.getBoolean("mirror_feed", false)
        )
    }

    private fun isObsReplaceActive(state: HookState, pkg: String): Boolean =
        state.mediaType != "NONE" && (state.selected.contains(pkg) || state.killed.contains(pkg))

    private fun isHardBlockActive(state: HookState, pkg: String): Boolean =
        state.killed.contains(pkg) && state.mediaType == "NONE"

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val pkg = lpparam.packageName

        if (pkg == "com.virtualcam.app") {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    "com.virtualcam.app.VirtualCamController",
                    lpparam.classLoader,
                    "isXposedActive",
                    XC_MethodReplacement.returnConstant(true)
                )
            }
            return
        }

        // Camera2 openCamera: track sensor orientation and block only when hard-blocked
        XposedBridge.hookAllMethods(
            CameraManager::class.java,
            "openCamera",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cameraId = param.args.firstOrNull() as? String
                    val callback = param.args.firstOrNull { it is CameraDevice.StateCallback }
                    val mgr = param.thisObject as? CameraManager
                    if (cameraId != null && callback != null && mgr != null) {
                        val ori = runCatching {
                            mgr.getCameraCharacteristics(cameraId).get(CameraCharacteristics.SENSOR_ORIENTATION)
                        }.getOrNull() ?: 90
                        pendingCallbackOrientation[callback] = ori
                        hookCameraDeviceStateCallback(callback.javaClass)
                    }

                    val state = readHookState()
                    if (!isHardBlockActive(state, pkg)) return

                    if (callback != null) {
                        XposedHelpers.callMethod(
                            callback,
                            "onError",
                            arrayOf<Class<*>>(
                                CameraDevice::class.java,
                                Int::class.javaPrimitiveType!!
                            ),
                            null,
                            CameraDevice.StateCallback.ERROR_CAMERA_DISABLED
                        )
                    }
                    param.result = null
                    XposedBridge.log("VirtualCam: Hard-blocked Camera2 openCamera() for $pkg")
                }
            }
        )

        // Legacy Camera1 open: track cameraId and block only when hard-blocked
        XposedBridge.hookAllMethods(
            Camera::class.java,
            "open",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val state = readHookState()
                    if (isHardBlockActive(state, pkg)) {
                        XposedBridge.log("VirtualCam: Hard-blocked Camera1 open() for $pkg")
                        param.throwable = RuntimeException("Camera killed by VirtualCam")
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val cam = param.result ?: return
                    val camId = param.args.firstOrNull() as? Int ?: 0
                    camera1IdMap[cam] = camId
                }
            }
        )

        // Camera1: redirect setPreviewDisplay(SurfaceHolder) onto dummy SurfaceTexture
        XposedHelpers.findAndHookMethod(
            Camera::class.java,
            "setPreviewDisplay",
            SurfaceHolder::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val state = readHookState()
                    if (isHardBlockActive(state, pkg)) {
                        param.result = null
                        return
                    }
                    if (!isObsReplaceActive(state, pkg)) return
                    val holder = param.args[0] as? SurfaceHolder ?: return
                    val cam = param.thisObject as? Camera ?: return

                    camera1RealSurface[cam] = holder.surface
                    val dummy = camera1DummyTex.getOrPut(cam) {
                        SurfaceTexture(10).apply { setDefaultBufferSize(1920, 1080) }
                    }
                    runCatching { cam.setPreviewTexture(dummy) }
                    param.result = null
                }
            }
        )

        // Camera1: redirect setPreviewTexture(SurfaceTexture) onto dummy SurfaceTexture
        XposedHelpers.findAndHookMethod(
            Camera::class.java,
            "setPreviewTexture",
            SurfaceTexture::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val state = readHookState()
                    if (isHardBlockActive(state, pkg)) {
                        param.result = null
                        return
                    }
                    if (!isObsReplaceActive(state, pkg)) return
                    val tex = param.args[0] as? SurfaceTexture ?: return
                    val cam = param.thisObject ?: return
                    val dummy = camera1DummyTex[cam]
                    if (tex === dummy) return

                    camera1RealSurface[cam] = Surface(tex)
                    val newDummy = camera1DummyTex.getOrPut(cam) {
                        SurfaceTexture(11).apply { setDefaultBufferSize(1920, 1080) }
                    }
                    param.args[0] = newDummy
                }
            }
        )

        // Camera1: start rendering virtual feed when startPreview() is called
        XposedHelpers.findAndHookMethod(
            Camera::class.java,
            "startPreview",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val state = readHookState()
                    if (!isObsReplaceActive(state, pkg)) return
                    val cam = param.thisObject ?: return
                    val realSurface = camera1RealSurface[cam] ?: return
                    stopRenderersFor(cam)
                    startVirtualFeedOnSurface(cam, realSurface, state, 0)
                }
            }
        )

        // Camera1: handle takePicture with custom photo or video frame
        XposedBridge.hookAllMethods(
            Camera::class.java,
            "takePicture",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val state = readHookState()
                    if (!isObsReplaceActive(state, pkg)) return
                    val cam = param.thisObject as? Camera ?: return
                    val jpegCallback = param.args.lastOrNull { it is Camera.PictureCallback } as? Camera.PictureCallback
                        ?: return
                    val shutterCallback = param.args.firstOrNull { it is Camera.ShutterCallback } as? Camera.ShutterCallback
                    val appContext = getAppContext() ?: return

                    param.result = null
                    Handler(Looper.getMainLooper()).post {
                        shutterCallback?.onShutter()
                        val bytes = buildJpegSnapshot(appContext, state)
                        if (bytes != null) {
                            jpegCallback.onPictureTaken(bytes, cam)
                        }
                    }
                }
            }
        )

        // Camera1: intercept setPreviewCallback* so Chrome & Camera1 apps receive full-color YV12/NV21 frames
        val previewCbHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val cb = param.args.firstOrNull() as? Camera.PreviewCallback ?: return
                hookPreviewCallbackClass(cb.javaClass, pkg)
            }
        }
        listOf(
            "setPreviewCallback",
            "setPreviewCallbackWithBuffer",
            "setOneShotPreviewCallback"
        ).forEach { methodName ->
            XposedBridge.hookAllMethods(Camera::class.java, methodName, previewCbHook)
        }

        // Camera1 cleanup
        listOf("stopPreview", "release").forEach { methodName ->
            XposedHelpers.findAndHookMethod(
                Camera::class.java,
                methodName,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        stopRenderersFor(param.thisObject)
                    }
                }
            )
        }

        // Track ImageReader JPEG & YUV_420_888 surfaces cleanly
        runCatching {
            XposedHelpers.findAndHookMethod(
                ImageReader::class.java,
                "getSurface",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val reader = param.thisObject as? ImageReader ?: return
                        val surface = param.result as? Surface ?: return
                        when (reader.imageFormat) {
                            ImageFormat.JPEG -> jpegCaptureSurfaces.add(surface)
                            ImageFormat.YUV_420_888, ImageFormat.NV21 -> yuvCaptureSurfaces.add(surface)
                        }
                    }
                }
            )
        }

        // Camera2: hook concrete CameraDeviceImpl
        val cameraDeviceImplClass = XposedHelpers.findClassIfExists(
            "android.hardware.camera2.impl.CameraDeviceImpl",
            lpparam.classLoader
        )
        if (cameraDeviceImplClass != null) {
            val sessionHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val state = readHookState()
                    if (!isObsReplaceActive(state, pkg)) return

                    val device = param.thisObject ?: return
                    val sensorOri = camera2OrientationMap[device] ?: 90
                    val dummySurface = camera2DummySurface.getOrPut(device) {
                        val st = SurfaceTexture(12).apply { setDefaultBufferSize(1920, 1080) }
                        camera2DummyTex[device] = st
                        Surface(st)
                    }

                    // Case 1: List<Surface> or List<OutputConfiguration>
                    val listIdx = param.args.indexOfFirst { it is List<*> }
                    if (listIdx >= 0) {
                        val rawList = param.args[listIdx] as List<*>
                        val surfaceList = rawList.filterIsInstance<Surface>()
                        if (surfaceList.isNotEmpty()) {
                            camera2RealSurfaces[device] = surfaceList
                            surfaceList.forEach { realToDummySurfaceMap[it] = dummySurface }
                            param.args[listIdx] = listOf(dummySurface)
                            stopRenderersFor(device)
                            surfaceList.forEach { surface ->
                                startVirtualFeedOnSurface(device, surface, state, sensorOri)
                            }
                            return
                        }
                        val outputConfigList = rawList.filterIsInstance<OutputConfiguration>()
                        if (outputConfigList.isNotEmpty()) {
                            val realSurfaces = outputConfigList.mapNotNull { it.surface }
                            if (realSurfaces.isNotEmpty()) {
                                camera2RealSurfaces[device] = realSurfaces
                                realSurfaces.forEach { realToDummySurfaceMap[it] = dummySurface }
                                param.args[listIdx] = listOf(OutputConfiguration(dummySurface))
                                stopRenderersFor(device)
                                realSurfaces.forEach { surface ->
                                    startVirtualFeedOnSurface(device, surface, state, sensorOri)
                                }
                                return
                            }
                        }
                    }

                    // Case 2: SessionConfiguration (API 28+)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        val config = param.args.firstOrNull { it is SessionConfiguration } as? SessionConfiguration
                        if (config != null) {
                            val realSurfaces = config.outputConfigurations.mapNotNull { it.surface }
                            if (realSurfaces.isNotEmpty()) {
                                camera2RealSurfaces[device] = realSurfaces
                                realSurfaces.forEach { realToDummySurfaceMap[it] = dummySurface }
                                val dummyConfig = SessionConfiguration(
                                    config.sessionType,
                                    listOf(OutputConfiguration(dummySurface)),
                                    config.executor,
                                    config.stateCallback
                                )
                                val cfgIdx = param.args.indexOf(config)
                                if (cfgIdx >= 0) param.args[cfgIdx] = dummyConfig
                                stopRenderersFor(device)
                                realSurfaces.forEach { surface ->
                                    startVirtualFeedOnSurface(device, surface, state, sensorOri)
                                }
                            }
                        }
                    }
                }
            }

            XposedBridge.hookAllMethods(cameraDeviceImplClass, "createCaptureSession", sessionHook)
            XposedBridge.hookAllMethods(
                cameraDeviceImplClass,
                "createCaptureSessionByOutputConfigurations",
                sessionHook
            )
            XposedBridge.hookAllMethods(
                cameraDeviceImplClass,
                "createReprocessableCaptureSession",
                sessionHook
            )
            XposedHelpers.findAndHookMethod(
                cameraDeviceImplClass,
                "close",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        stopRenderersFor(param.thisObject)
                    }
                }
            )
        }

        // Remap CaptureRequest.Builder.addTarget(Surface) to dummySurface
        runCatching {
            XposedHelpers.findAndHookMethod(
                CaptureRequest.Builder::class.java,
                "addTarget",
                Surface::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val state = readHookState()
                        if (!isObsReplaceActive(state, pkg)) return
                        val target = param.args[0] as? Surface ?: return
                        if (jpegCaptureSurfaces.contains(target)) return
                        val mapped = realToDummySurfaceMap[target]
                        if (mapped != null) {
                            param.args[0] = mapped
                        }
                    }
                }
            )
        }

        // Also remap CaptureRequests inside CameraCaptureSessionImpl
        val sessionImplClass = XposedHelpers.findClassIfExists(
            "android.hardware.camera2.impl.CameraCaptureSessionImpl",
            lpparam.classLoader
        )
        if (sessionImplClass != null) {
            val requestRemapHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val state = readHookState()
                    if (!isObsReplaceActive(state, pkg)) return
                    val firstArg = param.args.firstOrNull()
                    if (firstArg is CaptureRequest) {
                        remapCaptureRequestSurfaces(firstArg, state)
                    } else if (firstArg is List<*>) {
                        firstArg.filterIsInstance<CaptureRequest>().forEach { req ->
                            remapCaptureRequestSurfaces(req, state)
                        }
                    }
                }
            }
            listOf("setRepeatingRequest", "setRepeatingBurst", "capture", "captureBurst").forEach { m ->
                XposedBridge.hookAllMethods(sessionImplClass, m, requestRemapHook)
            }
        }
    }

    private fun hookCameraDeviceStateCallback(cbClass: Class<*>) {
        if (!hookedStateCallbacks.add(cbClass.name)) return
        runCatching {
            XposedHelpers.findAndHookMethod(
                cbClass,
                "onOpened",
                CameraDevice::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cb = param.thisObject ?: return
                        val device = param.args[0] ?: return
                        val ori = pendingCallbackOrientation.remove(cb) ?: 90
                        camera2OrientationMap[device] = ori
                    }
                }
            )
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun remapCaptureRequestSurfaces(request: CaptureRequest, state: HookState) {
        runCatching {
            val surfaceSet = XposedHelpers.getObjectField(request, "mSurfaceSet") as? MutableCollection<Surface>
                ?: return
            var dummyReplacement: Surface? = null
            var hadRealSurface = false
            val snapshot = surfaceSet.toList()
            for (s in snapshot) {
                if (jpegCaptureSurfaces.contains(s)) {
                    pushJpegToCaptureSurface(s, state)
                }
                val mapped = realToDummySurfaceMap[s]
                if (mapped != null) {
                    hadRealSurface = true
                    dummyReplacement = mapped
                }
            }
            if (hadRealSurface && dummyReplacement != null) {
                surfaceSet.clear()
                surfaceSet.add(dummyReplacement)
            }
        }
    }

    private fun pushJpegToCaptureSurface(surface: Surface, state: HookState) {
        val appContext = getAppContext() ?: return
        Thread {
            val jpegBytes = buildJpegSnapshot(appContext, state) ?: return@Thread
            runCatching {
                val writer = ImageWriter.newInstance(surface, 1)
                val img = writer.dequeueInputImage()
                val buf = img.planes[0].buffer
                buf.clear()
                val len = minOf(buf.remaining(), jpegBytes.size)
                buf.put(jpegBytes, 0, len)
                writer.queueInputImage(img)
                writer.close()
            }
        }.start()
    }

    private fun stopRenderersFor(owner: Any) {
        activeStoppers.remove(owner)?.forEach { stop -> runCatching { stop() } }
    }

    private fun registerStopper(owner: Any, stopper: () -> Unit) {
        activeStoppers.getOrPut(owner) { mutableListOf() }.add(stopper)
    }

    private fun startVirtualFeedOnSurface(
        owner: Any,
        surface: Surface,
        state: HookState,
        sensorOrientation: Int
    ) {
        if (jpegCaptureSurfaces.contains(surface)) return
        val appContext = getAppContext() ?: return
        val stopped = AtomicBoolean(false)
        val isYuvReader = yuvCaptureSurfaces.contains(surface)
        val yuvRotateDeg = if (isYuvReader) ((360 - sensorOrientation) % 360) else 0

        if (state.mediaType == "VIDEO") {
            if (isYuvReader) {
                startYuvVideoStream(owner, surface, appContext, state, stopped, yuvRotateDeg)
                return
            }
            Handler(Looper.getMainLooper()).post {
                if (stopped.get() || !surface.isValid) return@post
                runCatching {
                    val player = MediaPlayer()
                    player.setSurface(surface)
                    setMediaPlayerSource(player, appContext, state)
                    player.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING)
                    player.isLooping = true
                    player.setVolume(0f, 0f)
                    player.setOnErrorListener { mp, _, _ ->
                        runCatching { mp.release() }
                        startYuvVideoStream(owner, surface, appContext, state, stopped, yuvRotateDeg)
                        true
                    }
                    player.setOnPreparedListener { mp ->
                        if (!stopped.get()) mp.start() else mp.release()
                    }
                    player.prepareAsync()
                    registerStopper(owner) {
                        stopped.set(true)
                        runCatching {
                            if (player.isPlaying) player.stop()
                            player.release()
                        }
                    }
                }.onFailure { err ->
                    XposedBridge.log("VirtualCam video hook fallback: ${err.message}")
                    startYuvVideoStream(owner, surface, appContext, state, stopped, yuvRotateDeg)
                }
            }
        } else {
            val thread = Thread {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
                val bitmap = loadPhotoBitmap(appContext, state) ?: return@Thread
                var useImageWriter = isYuvReader

                if (!useImageWriter) {
                    val firstCanvasOk = runCatching {
                        val canvas: Canvas = surface.lockCanvas(null)
                        drawBitmapCenterCrop(canvas, bitmap, state.mirrorFeed, 0)
                        surface.unlockCanvasAndPost(canvas)
                        true
                    }.getOrDefault(false)
                    if (!firstCanvasOk) useImageWriter = true
                }

                if (!useImageWriter) {
                    while (!stopped.get() && surface.isValid) {
                        val frameStart = System.currentTimeMillis()
                        val ok = runCatching {
                            val canvas: Canvas = surface.lockCanvas(null)
                            drawBitmapCenterCrop(canvas, bitmap, state.mirrorFeed, 0)
                            surface.unlockCanvasAndPost(canvas)
                            true
                        }.getOrDefault(false)
                        if (!ok) break
                        val sleepMs = (FRAME_INTERVAL_MS - (System.currentTimeMillis() - frameStart)).coerceAtLeast(2L)
                        runCatching { Thread.sleep(sleepMs) }
                    }
                } else {
                    val writer = runCatching { ImageWriter.newInstance(surface, 3) }.getOrNull()
                    if (writer != null) {
                        registerStopper(owner) {
                            stopped.set(true)
                            runCatching { writer.close() }
                        }
                        var cachedScaled: Bitmap? = null
                        var cachedW = 0
                        var cachedH = 0
                        while (!stopped.get() && surface.isValid) {
                            val frameStart = System.currentTimeMillis()
                            val pushed = runCatching {
                                val img = writer.dequeueInputImage()
                                if (img.format != ImageFormat.YUV_420_888) {
                                    if (img.format == ImageFormat.JPEG) jpegCaptureSurfaces.add(surface)
                                    img.close()
                                    return@runCatching false
                                }
                                val rotDeg = if (img.width > img.height) ((360 - sensorOrientation) % 360) else 0
                                if (cachedScaled == null || cachedW != img.width || cachedH != img.height) {
                                    cachedScaled?.recycle()
                                    cachedScaled = createCroppedScaledBitmap(
                                        bitmap,
                                        img.width,
                                        img.height,
                                        state.mirrorFeed,
                                        rotDeg
                                    )
                                    cachedW = img.width
                                    cachedH = img.height
                                }
                                cachedScaled?.let { writeBitmapToYuvImage(it, img) }
                                writer.queueInputImage(img)
                                true
                            }.getOrDefault(false)
                            if (!pushed) break
                            val sleepMs = (FRAME_INTERVAL_MS - (System.currentTimeMillis() - frameStart)).coerceAtLeast(2L)
                            runCatching { Thread.sleep(sleepMs) }
                        }
                        cachedScaled?.recycle()
                        runCatching { writer.close() }
                    }
                }
                bitmap.recycle()
            }
            registerStopper(owner) {
                stopped.set(true)
                thread.interrupt()
            }
            thread.start()
        }
    }

    private fun setMediaPlayerSource(player: MediaPlayer, appContext: Context, state: HookState) {
        val ok = runCatching {
            player.setDataSource(appContext, MEDIA_URI)
            true
        }.getOrDefault(false)
        if (ok) return

        val extFile = externalSharedFile("virtualcam_feed.bin")
        if (extFile.exists() && extFile.canRead()) {
            player.setDataSource(extFile.absolutePath)
            return
        }
        if (state.mediaPath.isNotBlank()) {
            player.setDataSource(state.mediaPath)
        }
    }

    private fun configureExtractorSource(extractor: MediaExtractor, appContext: Context, state: HookState): Boolean {
        if (runCatching { extractor.setDataSource(appContext, MEDIA_URI, null); true }.getOrDefault(false)) {
            return true
        }
        val extFile = externalSharedFile("virtualcam_feed.bin")
        if (extFile.exists() && extFile.canRead()) {
            if (runCatching { extractor.setDataSource(extFile.absolutePath); true }.getOrDefault(false)) return true
        }
        if (state.mediaPath.isNotBlank()) {
            if (runCatching { extractor.setDataSource(state.mediaPath); true }.getOrDefault(false)) return true
        }
        return false
    }

    private fun startYuvVideoStream(
        owner: Any,
        surface: Surface,
        appContext: Context,
        state: HookState,
        stopped: AtomicBoolean,
        yuvRotateDeg: Int
    ) {
        val thread = Thread {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            val writer = runCatching { ImageWriter.newInstance(surface, 3) }.getOrNull() ?: return@Thread
            registerStopper(owner) {
                stopped.set(true)
                runCatching { writer.close() }
            }

            // Try fast sequential MediaCodec decoder first for true 60 FPS hardware video streaming
            val codecOk = runCatching {
                streamVideoViaMediaCodec(surface, writer, appContext, state, stopped, yuvRotateDeg)
            }.getOrDefault(false)

            if (!codecOk && !stopped.get() && surface.isValid) {
                streamVideoViaRetriever(surface, writer, appContext, state, stopped, yuvRotateDeg)
            }
            runCatching { writer.close() }
        }
        registerStopper(owner) {
            stopped.set(true)
            thread.interrupt()
        }
        thread.start()
    }

    private fun streamVideoViaMediaCodec(
        surface: Surface,
        writer: ImageWriter,
        appContext: Context,
        state: HookState,
        stopped: AtomicBoolean,
        yuvRotateDeg: Int
    ): Boolean {
        val extractor = MediaExtractor()
        if (!configureExtractorSource(extractor, appContext, state)) {
            runCatching { extractor.release() }
            return false
        }
        var videoTrack = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("video/")) {
                videoTrack = i
                format = fmt
                break
            }
        }
        if (videoTrack < 0 || format == null) {
            runCatching { extractor.release() }
            return false
        }
        extractor.selectTrack(videoTrack)
        val mime = format.getString(MediaFormat.KEY_MIME)
        if (mime == null) {
            runCatching { extractor.release() }
            return false
        }
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        )
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var startWallMs = System.currentTimeMillis()
        var firstPtsMs = -1L

        try {
            while (!stopped.get() && surface.isValid) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(5000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inIdx, 0, 0, 0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10000L)
                if (outIdx >= 0) {
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        codec.releaseOutputBuffer(outIdx, false)
                        extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        codec.flush()
                        inputDone = false
                        firstPtsMs = -1L
                        startWallMs = System.currentTimeMillis()
                        continue
                    }

                    val ptsMs = info.presentationTimeUs / 1000L
                    if (firstPtsMs < 0L) {
                        firstPtsMs = ptsMs
                        startWallMs = System.currentTimeMillis()
                    }
                    val targetWait = (ptsMs - firstPtsMs) - (System.currentTimeMillis() - startWallMs)
                    if (targetWait in 2L..80L) {
                        runCatching { Thread.sleep(targetWait) }
                    }

                    val decoded = codec.getOutputImage(outIdx)
                    if (decoded == null) {
                        codec.releaseOutputBuffer(outIdx, false)
                        return false
                    }
                    val targetImg = writer.dequeueInputImage()
                    if (targetImg.format != ImageFormat.YUV_420_888) {
                        if (targetImg.format == ImageFormat.JPEG) jpegCaptureSurfaces.add(surface)
                        targetImg.close()
                        decoded.close()
                        codec.releaseOutputBuffer(outIdx, false)
                        return true
                    }

                    if (!state.mirrorFeed && yuvRotateDeg == 0 &&
                        decoded.width == targetImg.width && decoded.height == targetImg.height
                    ) {
                        copyYuvImage(decoded, targetImg)
                    } else {
                        val bmp = yuvImageToBitmap(decoded)
                        val rotDeg = if (targetImg.width > targetImg.height && yuvRotateDeg != 0) yuvRotateDeg else 0
                        val scaled = createCroppedScaledBitmap(
                            bmp,
                            targetImg.width,
                            targetImg.height,
                            state.mirrorFeed,
                            rotDeg
                        )
                        bmp.recycle()
                        writeBitmapToYuvImage(scaled, targetImg)
                        scaled.recycle()
                    }
                    decoded.close()
                    codec.releaseOutputBuffer(outIdx, false)
                    writer.queueInputImage(targetImg)
                }
            }
            return true
        } finally {
            runCatching { codec.stop(); codec.release() }
            runCatching { extractor.release() }
        }
    }

    private fun streamVideoViaRetriever(
        surface: Surface,
        writer: ImageWriter,
        appContext: Context,
        state: HookState,
        stopped: AtomicBoolean,
        yuvRotateDeg: Int
    ) {
        val retriever = openRetriever(appContext, state) ?: return
        val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull()?.coerceAtLeast(100L) ?: 3000L
        val startMs = System.currentTimeMillis()

        try {
            while (!stopped.get() && surface.isValid) {
                val frameStart = System.currentTimeMillis()
                val pushed = runCatching {
                    val img = writer.dequeueInputImage()
                    if (img.format != ImageFormat.YUV_420_888) {
                        if (img.format == ImageFormat.JPEG) jpegCaptureSurfaces.add(surface)
                        img.close()
                        return@runCatching false
                    }
                    val targetUs = ((frameStart - startMs) % durationMs) * 1000L
                    val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                        retriever.getScaledFrameAtTime(
                            targetUs,
                            MediaMetadataRetriever.OPTION_CLOSEST,
                            img.width,
                            img.height
                        ) ?: retriever.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    } else {
                        retriever.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST)
                            ?: retriever.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    }
                    if (frame != null) {
                        val rotDeg = if (img.width > img.height && yuvRotateDeg != 0) yuvRotateDeg else 0
                        val scaled = createCroppedScaledBitmap(frame, img.width, img.height, state.mirrorFeed, rotDeg)
                        frame.recycle()
                        writeBitmapToYuvImage(scaled, img)
                        scaled.recycle()
                    }
                    writer.queueInputImage(img)
                    true
                }.getOrDefault(false)
                if (!pushed) break
                val sleepMs = (FRAME_INTERVAL_MS - (System.currentTimeMillis() - frameStart)).coerceAtLeast(2L)
                runCatching { Thread.sleep(sleepMs) }
            }
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun openRetriever(appContext: Context, state: HookState): MediaMetadataRetriever? {
        val r = MediaMetadataRetriever()
        val ok = runCatching { r.setDataSource(appContext, MEDIA_URI); true }.getOrDefault(false) ||
            runCatching {
                val f = externalSharedFile("virtualcam_feed.bin")
                if (f.exists() && f.canRead()) { r.setDataSource(f.absolutePath); true } else false
            }.getOrDefault(false) ||
            runCatching {
                if (state.mediaPath.isNotBlank()) { r.setDataSource(state.mediaPath); true } else false
            }.getOrDefault(false)
        if (!ok) {
            runCatching { r.release() }
            return null
        }
        return r
    }

    private fun copyYuvImage(src: Image, dst: Image) {
        val w = dst.width
        val h = dst.height
        val sPlanes = src.planes
        val dPlanes = dst.planes

        val syBuf = sPlanes[0].buffer
        val dyBuf = dPlanes[0].buffer
        val syRow = sPlanes[0].rowStride
        val syPix = sPlanes[0].pixelStride
        val dyRow = dPlanes[0].rowStride
        val dyPix = dPlanes[0].pixelStride
        val dyLim = dyBuf.limit()
        for (j in 0 until h) {
            for (i in 0 until w) {
                val outPos = j * dyRow + i * dyPix
                if (outPos < dyLim) dyBuf.put(outPos, syBuf.get(j * syRow + i * syPix))
            }
        }

        val suBuf = sPlanes[1].buffer
        val svBuf = sPlanes[2].buffer
        val duBuf = dPlanes[1].buffer
        val dvBuf = dPlanes[2].buffer
        val suRow = sPlanes[1].rowStride; val suPix = sPlanes[1].pixelStride
        val svRow = sPlanes[2].rowStride; val svPix = sPlanes[2].pixelStride
        val duRow = dPlanes[1].rowStride; val duPix = dPlanes[1].pixelStride
        val dvRow = dPlanes[2].rowStride; val dvPix = dPlanes[2].pixelStride
        val duLim = duBuf.limit(); val dvLim = dvBuf.limit()
        val cw = w / 2; val ch = h / 2
        for (j in 0 until ch) {
            for (i in 0 until cw) {
                val uOut = j * duRow + i * duPix
                val vOut = j * dvRow + i * dvPix
                if (uOut < duLim) duBuf.put(uOut, suBuf.get(j * suRow + i * suPix))
                if (vOut < dvLim) dvBuf.put(vOut, svBuf.get(j * svRow + i * svPix))
            }
        }
    }

    private fun yuvImageToBitmap(image: Image): Bitmap {
        val w = image.width
        val h = image.height
        val argb = IntArray(w * h)
        val planes = image.planes
        val yBuf = planes[0].buffer; val uBuf = planes[1].buffer; val vBuf = planes[2].buffer
        val yRow = planes[0].rowStride; val yPix = planes[0].pixelStride
        val uRow = planes[1].rowStride; val uPix = planes[1].pixelStride
        val vRow = planes[2].rowStride; val vPix = planes[2].pixelStride

        for (j in 0 until h) {
            val uvRow = j shr 1
            for (i in 0 until w) {
                val uvCol = i shr 1
                val y = (yBuf.get(j * yRow + i * yPix).toInt() and 0xFF) - 16
                val u = (uBuf.get(uvRow * uRow + uvCol * uPix).toInt() and 0xFF) - 128
                val v = (vBuf.get(uvRow * vRow + uvCol * vPix).toInt() and 0xFF) - 128
                val c = if (y < 0) 0 else y
                val r = (298 * c + 409 * v + 128) shr 8
                val g = (298 * c - 100 * u - 208 * v + 128) shr 8
                val b = (298 * c + 516 * u + 128) shr 8
                argb[j * w + i] = (0xFF shl 24) or
                    (r.coerceIn(0, 255) shl 16) or
                    (g.coerceIn(0, 255) shl 8) or
                    b.coerceIn(0, 255)
            }
        }
        return Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun createCroppedScaledBitmap(
        src: Bitmap,
        targetW: Int,
        targetH: Int,
        mirror: Boolean,
        rotateDeg: Int
    ): Bitmap {
        val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        drawBitmapCenterCrop(canvas, src, mirror, rotateDeg)
        return out
    }

    private fun writeBitmapToYuvImage(bitmap: Bitmap, image: Image) {
        val w = image.width
        val h = image.height
        val argb = IntArray(w * h)
        bitmap.getPixels(argb, 0, w, 0, 0, w, h)

        val planes = image.planes
        val yBuf = planes[0].buffer
        val uBuf = planes[1].buffer
        val vBuf = planes[2].buffer
        val yRowStride = planes[0].rowStride
        val yPixelStride = planes[0].pixelStride
        val uRowStride = planes[1].rowStride
        val uPixelStride = planes[1].pixelStride
        val vRowStride = planes[2].rowStride
        val vPixelStride = planes[2].pixelStride
        val yLim = yBuf.limit()
        val uLim = uBuf.limit()
        val vLim = vBuf.limit()

        for (j in 0 until h) {
            val rowOffset = j * w
            val yOutRow = j * yRowStride
            for (i in 0 until w) {
                val c = argb[rowOffset + i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF

                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                val yPos = yOutRow + i * yPixelStride
                if (yPos < yLim) yBuf.put(yPos, y.coerceIn(0, 255).toByte())

                if ((j and 1) == 0 && (i and 1) == 0 && j + 1 < h && i + 1 < w) {
                    val c01 = argb[rowOffset + i + 1]
                    val c10 = argb[(j + 1) * w + i]
                    val c11 = argb[(j + 1) * w + i + 1]
                    val rAvg = (r + ((c01 shr 16) and 0xFF) + ((c10 shr 16) and 0xFF) + ((c11 shr 16) and 0xFF)) shr 2
                    val gAvg = (g + ((c01 shr 8) and 0xFF) + ((c10 shr 8) and 0xFF) + ((c11 shr 8) and 0xFF)) shr 2
                    val bAvg = (b + (c01 and 0xFF) + (c10 and 0xFF) + (c11 and 0xFF)) shr 2

                    val u = ((-38 * rAvg - 74 * gAvg + 112 * bAvg + 128) shr 8) + 128
                    val v = ((112 * rAvg - 94 * gAvg - 18 * bAvg + 128) shr 8) + 128
                    val uvRow = j shr 1
                    val uvCol = i shr 1
                    val uPos = uvRow * uRowStride + uvCol * uPixelStride
                    val vPos = uvRow * vRowStride + uvCol * vPixelStride
                    if (uPos < uLim) uBuf.put(uPos, u.coerceIn(0, 255).toByte())
                    if (vPos < vLim) vBuf.put(vPos, v.coerceIn(0, 255).toByte())
                }
            }
        }
    }

    private fun hookPreviewCallbackClass(cbClass: Class<*>, pkg: String) {
        val classKey = "$pkg:${cbClass.name}"
        if (!hookedPreviewCallbacks.add(classKey)) return

        runCatching {
            XposedHelpers.findAndHookMethod(
                cbClass,
                "onPreviewFrame",
                ByteArray::class.java,
                Camera::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val state = readHookState()
                        val data = param.args[0] as? ByteArray ?: return
                        val cam = param.args[1] as? Camera ?: return

                        if (isHardBlockActive(state, pkg)) {
                            fillBlackNv21(data)
                            return
                        }
                        if (!isObsReplaceActive(state, pkg)) return

                        val params = runCatching { cam.parameters }.getOrNull() ?: return
                        val size = params.previewSize ?: return
                        val w = size.width
                        val h = size.height
                        if (w <= 0 || h <= 0 || data.size < w * h * 3 / 2) return

                        val format = params.previewFormat
                        val camId = camera1IdMap[cam] ?: 0
                        val sensorOri = runCatching {
                            val info = Camera.CameraInfo()
                            Camera.getCameraInfo(camId, info)
                            info.orientation
                        }.getOrDefault(90)
                        val preRotate = if (w > h) ((360 - sensorOri) % 360) else 0

                        val frameBytes = getOrBuildCamera1Frame(w, h, format, data.size, preRotate, state) ?: return
                        System.arraycopy(frameBytes, 0, data, 0, minOf(data.size, frameBytes.size))
                    }
                }
            )
        }
    }

    private fun fillBlackNv21(data: ByteArray) {
        val yLen = (data.size * 2) / 3
        for (i in 0 until minOf(yLen, data.size)) data[i] = 16
        for (i in yLen until data.size) data[i] = 128.toByte()
    }

    @Synchronized
    private fun getOrBuildCamera1Frame(
        w: Int,
        h: Int,
        format: Int,
        bufSize: Int,
        rotateDeg: Int,
        state: HookState
    ): ByteArray? {
        val now = System.currentTimeMillis()
        val key = "${w}x${h}_${format}_${rotateDeg}_${state.mediaType}_${state.mirrorFeed}_${state.mediaPath}"
        val refreshMs = if (state.mediaType == "VIDEO") 16L else 1200L
        val existing = cachedFrameData
        if (existing != null && cachedFrameKey == key && (now - cachedFrameAtMs) < refreshMs) {
            return existing
        }

        val appContext = getAppContext() ?: return existing
        val srcBitmap = if (state.mediaType == "VIDEO") {
            loadVideoFrameBitmapPersistent(appContext, state, now)
        } else {
            loadPhotoBitmap(appContext, state)
        } ?: return existing

        val scaled = createCroppedScaledBitmap(srcBitmap, w, h, state.mirrorFeed, rotateDeg)
        srcBitmap.recycle()
        val encoded = if (format == ImageFormat.YV12) {
            bitmapToYv12(scaled, w, h, bufSize)
        } else {
            bitmapToNv21(scaled, w, h)
        }
        scaled.recycle()

        cachedFrameKey = key
        cachedFrameData = encoded
        cachedFrameAtMs = now
        return encoded
    }

    @Synchronized
    private fun loadVideoFrameBitmapPersistent(appContext: Context, state: HookState, nowMs: Long): Bitmap? {
        val rKey = "${state.mediaType}_${state.mediaPath}"
        if (cachedRetriever == null || cachedRetrieverKey != rKey) {
            runCatching { cachedRetriever?.release() }
            cachedRetriever = openRetriever(appContext, state)
            cachedRetrieverKey = rKey
            cachedVideoDurationMs = cachedRetriever?.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.coerceAtLeast(100L) ?: 3000L
        }
        val r = cachedRetriever ?: return null
        val targetUs = (nowMs % cachedVideoDurationMs) * 1000L
        return runCatching {
            r.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST)
                ?: r.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: r.getFrameAtTime(0)
        }.getOrNull()
    }

    private fun bitmapToYv12(bitmap: Bitmap, w: Int, h: Int, targetSize: Int): ByteArray {
        val argb = IntArray(w * h)
        bitmap.getPixels(argb, 0, w, 0, 0, w, h)

        val yStride = (w + 15) and -16
        val alignedCStride = ((yStride / 2) + 15) and -16
        val alignedSize = yStride * h + alignedCStride * (h / 2) * 2
        val packedSize = w * h + (w / 2) * (h / 2) * 2
        val useAligned = targetSize >= alignedSize && (w % 16 == 0)
        val effectiveYStride = if (useAligned) yStride else w
        val cStride = if (useAligned) alignedCStride else (w / 2)
        val ySize = effectiveYStride * h
        val cSize = cStride * (h / 2)
        val outSize = maxOf(packedSize, ySize + cSize * 2)
        val yv12 = ByteArray(outSize)

        val vOffset = ySize
        val uOffset = ySize + cSize

        for (j in 0 until h) {
            val rowOffset = j * w
            val yRow = j * effectiveYStride
            for (i in 0 until w) {
                val c = argb[rowOffset + i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                yv12[yRow + i] = y.coerceIn(0, 255).toByte()

                if ((j and 1) == 0 && (i and 1) == 0 && j + 1 < h && i + 1 < w) {
                    val c01 = argb[rowOffset + i + 1]
                    val c10 = argb[(j + 1) * w + i]
                    val c11 = argb[(j + 1) * w + i + 1]
                    val rAvg = (r + ((c01 shr 16) and 0xFF) + ((c10 shr 16) and 0xFF) + ((c11 shr 16) and 0xFF)) shr 2
                    val gAvg = (g + ((c01 shr 8) and 0xFF) + ((c10 shr 8) and 0xFF) + ((c11 shr 8) and 0xFF)) shr 2
                    val bAvg = (b + (c01 and 0xFF) + (c10 and 0xFF) + (c11 and 0xFF)) shr 2

                    val u = ((-38 * rAvg - 74 * gAvg + 112 * bAvg + 128) shr 8) + 128
                    val v = ((112 * rAvg - 94 * gAvg - 18 * bAvg + 128) shr 8) + 128
                    val uvRow = j shr 1
                    val uvCol = i shr 1
                    yv12[vOffset + uvRow * cStride + uvCol] = v.coerceIn(0, 255).toByte()
                    yv12[uOffset + uvRow * cStride + uvCol] = u.coerceIn(0, 255).toByte()
                }
            }
        }
        return yv12
    }

    private fun bitmapToNv21(bitmap: Bitmap, w: Int, h: Int): ByteArray {
        val argb = IntArray(w * h)
        bitmap.getPixels(argb, 0, w, 0, 0, w, h)
        val nv21 = ByteArray(w * h * 3 / 2)
        var yIndex = 0
        var uvIndex = w * h
        for (j in 0 until h) {
            val rowOffset = j * w
            for (i in 0 until w) {
                val c = argb[rowOffset + i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                nv21[yIndex++] = y.coerceIn(0, 255).toByte()
                if ((j and 1) == 0 && (i and 1) == 0 && j + 1 < h && i + 1 < w && uvIndex + 1 < nv21.size) {
                    val c01 = argb[rowOffset + i + 1]
                    val c10 = argb[(j + 1) * w + i]
                    val c11 = argb[(j + 1) * w + i + 1]
                    val rAvg = (r + ((c01 shr 16) and 0xFF) + ((c10 shr 16) and 0xFF) + ((c11 shr 16) and 0xFF)) shr 2
                    val gAvg = (g + ((c01 shr 8) and 0xFF) + ((c10 shr 8) and 0xFF) + ((c11 shr 8) and 0xFF)) shr 2
                    val bAvg = (b + (c01 and 0xFF) + (c10 and 0xFF) + (c11 and 0xFF)) shr 2

                    val u = ((-38 * rAvg - 74 * gAvg + 112 * bAvg + 128) shr 8) + 128
                    val v = ((112 * rAvg - 94 * gAvg - 18 * bAvg + 128) shr 8) + 128
                    nv21[uvIndex++] = v.coerceIn(0, 255).toByte()
                    nv21[uvIndex++] = u.coerceIn(0, 255).toByte()
                }
            }
        }
        return nv21
    }

    private fun loadPhotoBitmap(appContext: Context, state: HookState): Bitmap? {
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
        }
        return runCatching {
            appContext.contentResolver.openInputStream(MEDIA_URI)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            }
        }.getOrNull() ?: runCatching {
            val extFile = externalSharedFile("virtualcam_feed.bin")
            if (extFile.exists() && extFile.canRead()) BitmapFactory.decodeFile(extFile.absolutePath, opts) else null
        }.getOrNull() ?: runCatching {
            if (state.mediaPath.isNotBlank()) BitmapFactory.decodeFile(state.mediaPath, opts) else null
        }.getOrNull()
    }

    private fun drawBitmapCenterCrop(canvas: Canvas, bitmap: Bitmap, mirror: Boolean, rotateDeg: Int) {
        val cw = canvas.width.toFloat()
        val ch = canvas.height.toFloat()
        val bw = bitmap.width.toFloat()
        val bh = bitmap.height.toFloat()
        if (cw <= 0f || ch <= 0f || bw <= 0f || bh <= 0f) return

        val quarterTurn = rotateDeg == 90 || rotateDeg == 270
        val effW = if (quarterTurn) bh else bw
        val effH = if (quarterTurn) bw else bh
        val scale = maxOf(cw / effW, ch / effH)

        val matrix = Matrix()
        matrix.postTranslate(-bw / 2f, -bh / 2f)
        if (mirror) {
            matrix.postScale(-1f, 1f)
        }
        if (rotateDeg != 0) {
            matrix.postRotate(rotateDeg.toFloat())
        }
        matrix.postScale(scale, scale)
        matrix.postTranslate(cw / 2f, ch / 2f)
        canvas.drawBitmap(bitmap, matrix, hqPaint)
    }

    private fun buildJpegSnapshot(appContext: Context, state: HookState): ByteArray? {
        val bmp = if (state.mediaType == "VIDEO") {
            loadVideoFrameBitmapPersistent(appContext, state, System.currentTimeMillis())
        } else {
            loadPhotoBitmap(appContext, state)
        } ?: return null

        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
        bmp.recycle()
        return out.toByteArray()
    }
}
