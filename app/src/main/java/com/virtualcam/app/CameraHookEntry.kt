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
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.media.ImageWriter
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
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
 * - Uses ContentProvider (content://com.virtualcam.app.provider/...) so target apps read state &
 *   custom 1080p/60fps photo/video cleanly without root or SELinux denials.
 * - Passes through the real physical camera by default (FeedMediaType.NONE).
 * - Redirects Camera1/Camera2 sessions + CaptureRequests safely across diverse Android apps.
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

    private val camera1RealSurface = WeakHashMap<Any, Surface>()
    private val camera1DummyTex = WeakHashMap<Any, SurfaceTexture>()
    private val camera2RealSurfaces = WeakHashMap<Any, List<Surface>>()
    private val camera2DummySurface = WeakHashMap<Any, Surface>()
    private val realToDummySurfaceMap = Collections.synchronizedMap(WeakHashMap<Surface, Surface>())
    private val jpegCaptureSurfaces = Collections.newSetFromMap(Collections.synchronizedMap(WeakHashMap<Surface, Boolean>()))
    private val activeStoppers = WeakHashMap<Any, MutableList<() -> Unit>>()
    private val hookedPreviewCallbacks = Collections.synchronizedSet(HashSet<String>())
    private val hqPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private var cachedNv21Key: String = ""
    private var cachedNv21Data: ByteArray? = null
    private var cachedNv21AtMs: Long = 0L

    private fun getAppContext(): Context? = runCatching {
        val activityThread = Class.forName("android.app.ActivityThread")
        activityThread.getMethod("currentApplication").invoke(null) as? Context
    }.getOrNull()

    private fun readHookState(appContext: Context? = getAppContext()): HookState {
        // 1. Primary: exported ContentProvider (bypasses SELinux across apps)
        if (appContext != null) {
            val props = Properties()
            val loaded = runCatching {
                appContext.contentResolver.openInputStream(STATE_URI)?.use { props.load(it) }
                true
            }.getOrDefault(false)
            if (loaded) {
                return HookState(
                    selected = props.getProperty("selected_packages", "")
                        .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
                    killed = props.getProperty("killed_packages", "")
                        .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
                    mediaPath = props.getProperty("media_path", ""),
                    mediaType = props.getProperty("media_type", "NONE"),
                    mirrorFeed = props.getProperty("mirror_feed", "false") == "true"
                )
            }
        }

        // 2. Fallback: shared file
        val stateFile = File(VirtualCamController.SHARED_STATE_FILE)
        if (stateFile.exists() && stateFile.canRead()) {
            val props = Properties()
            runCatching { stateFile.inputStream().use { props.load(it) } }
            return HookState(
                selected = props.getProperty("selected_packages", "")
                    .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
                killed = props.getProperty("killed_packages", "")
                    .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
                mediaPath = props.getProperty("media_path", ""),
                mediaType = props.getProperty("media_type", "NONE"),
                mirrorFeed = props.getProperty("mirror_feed", "false") == "true"
            )
        }

        // 3. Fallback: LSPosed New XSharedPreferences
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

        // Block ALL Camera2 openCamera overloads ONLY when hard-blocked (no replacement media)
        XposedBridge.hookAllMethods(
            CameraManager::class.java,
            "openCamera",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val state = readHookState()
                    if (!isHardBlockActive(state, pkg)) return

                    val callback = param.args.firstOrNull { it is CameraDevice.StateCallback }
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

        // Block ALL legacy Camera1 Camera.open() overloads ONLY when hard-blocked (no replacement media)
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
                    startVirtualFeedOnSurface(cam, realSurface, state)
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

        // Camera1: intercept setPreviewCallback* so Chrome (LEGACY Camera1) & apps reading onPreviewFrame get virtual NV21 frames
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

        // Camera2: hook concrete CameraDeviceImpl (abstract CameraDevice methods are not hookable directly)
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
                    val dummySurface = camera2DummySurface.getOrPut(device) {
                        val st = SurfaceTexture(12).apply { setDefaultBufferSize(1920, 1080) }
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
                                startVirtualFeedOnSurface(device, surface, state)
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
                                    startVirtualFeedOnSurface(device, surface, state)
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
                                    startVirtualFeedOnSurface(device, surface, state)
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

        // Track ImageReader JPEG still-capture surfaces cleanly (API 19+)
        runCatching {
            XposedHelpers.findAndHookMethod(
                ImageReader::class.java,
                "getSurface",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val reader = param.thisObject as? ImageReader ?: return
                        if (reader.imageFormat == ImageFormat.JPEG) {
                            (param.result as? Surface)?.let { jpegCaptureSurfaces.add(it) }
                        }
                    }
                }
            )
        }

        // Remap CaptureRequest.Builder.addTarget(Surface) to dummySurface so Camera2 sessions never throw unconfigured Surface errors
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

        // Also remap CaptureRequests inside CameraCaptureSessionImpl if built before createCaptureSession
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

    private fun startVirtualFeedOnSurface(owner: Any, surface: Surface, state: HookState) {
        if (jpegCaptureSurfaces.contains(surface)) return
        val appContext = getAppContext() ?: return
        val stopped = AtomicBoolean(false)

        if (state.mediaType == "VIDEO") {
            Handler(Looper.getMainLooper()).post {
                if (stopped.get() || !surface.isValid) return@post
                runCatching {
                    val player = MediaPlayer()
                    player.setSurface(surface)
                    player.setDataSource(appContext, MEDIA_URI)
                    player.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING)
                    player.isLooping = true
                    player.setVolume(0f, 0f)
                    player.setOnErrorListener { mp, _, _ ->
                        runCatching { mp.release() }
                        startImageWriterVideoFallback(owner, surface, appContext, state, stopped)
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
                    startImageWriterVideoFallback(owner, surface, appContext, state, stopped)
                }
            }
        } else {
            val thread = Thread {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
                val bitmap = loadPhotoBitmap(appContext, state) ?: return@Thread
                var useImageWriter = false

                // Probe whether this Surface accepts Canvas (SurfaceView/TextureView) or requires ImageWriter (ImageReader YUV)
                val firstCanvasOk = runCatching {
                    val canvas: Canvas = surface.lockCanvas(null)
                    drawBitmapCenterCrop(canvas, bitmap, state.mirrorFeed)
                    surface.unlockCanvasAndPost(canvas)
                    true
                }.getOrDefault(false)

                if (!firstCanvasOk) {
                    useImageWriter = true
                }

                if (!useImageWriter) {
                    while (!stopped.get() && surface.isValid) {
                        val frameStart = System.currentTimeMillis()
                        val ok = runCatching {
                            val canvas: Canvas = surface.lockCanvas(null)
                            drawBitmapCenterCrop(canvas, bitmap, state.mirrorFeed)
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
                                    if (img.format == ImageFormat.JPEG) {
                                        jpegCaptureSurfaces.add(surface)
                                    }
                                    img.close()
                                    return@runCatching false
                                }
                                if (cachedScaled == null || cachedW != img.width || cachedH != img.height) {
                                    cachedScaled?.recycle()
                                    cachedScaled = createCroppedScaledBitmap(
                                        bitmap,
                                        img.width,
                                        img.height,
                                        state.mirrorFeed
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

    private fun startImageWriterVideoFallback(
        owner: Any,
        surface: Surface,
        appContext: Context,
        state: HookState,
        stopped: AtomicBoolean
    ) {
        val thread = Thread {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            val writer = runCatching { ImageWriter.newInstance(surface, 3) }.getOrNull() ?: return@Thread
            val retriever = MediaMetadataRetriever()
            val opened = runCatching {
                runCatching { retriever.setDataSource(appContext, MEDIA_URI) }
                    .onFailure {
                        if (state.mediaPath.isNotBlank()) retriever.setDataSource(state.mediaPath)
                    }
                true
            }.getOrDefault(false)
            if (!opened) {
                runCatching { retriever.release() }
                runCatching { writer.close() }
                return@Thread
            }

            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.coerceAtLeast(100L) ?: 3000L

            registerStopper(owner) {
                stopped.set(true)
                runCatching { writer.close() }
            }
            val startMs = System.currentTimeMillis()
            while (!stopped.get() && surface.isValid) {
                val frameStart = System.currentTimeMillis()
                val pushed = runCatching {
                    val img = writer.dequeueInputImage()
                    if (img.format != ImageFormat.YUV_420_888) {
                        if (img.format == ImageFormat.JPEG) {
                            jpegCaptureSurfaces.add(surface)
                        }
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
                        val scaled = createCroppedScaledBitmap(frame, img.width, img.height, state.mirrorFeed)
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
            runCatching { retriever.release() }
            runCatching { writer.close() }
        }
        registerStopper(owner) {
            stopped.set(true)
            thread.interrupt()
        }
        thread.start()
    }

    private fun createCroppedScaledBitmap(
        src: Bitmap,
        targetW: Int,
        targetH: Int,
        mirror: Boolean
    ): Bitmap {
        val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        drawBitmapCenterCrop(canvas, src, mirror)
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

        for (j in 0 until h) {
            val rowOffset = j * w
            val yOutRow = j * yRowStride
            for (i in 0 until w) {
                val c = argb[rowOffset + i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF

                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                yBuf.put(yOutRow + i * yPixelStride, y.coerceIn(0, 255).toByte())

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
                    uBuf.put(uvRow * uRowStride + uvCol * uPixelStride, u.coerceIn(0, 255).toByte())
                    vBuf.put(uvRow * vRowStride + uvCol * vPixelStride, v.coerceIn(0, 255).toByte())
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

                        val size = runCatching { cam.parameters.previewSize }.getOrNull() ?: return
                        val w = size.width
                        val h = size.height
                        if (w <= 0 || h <= 0 || data.size < w * h * 3 / 2) return

                        val nv21 = getOrBuildNv21Frame(w, h, state) ?: return
                        System.arraycopy(nv21, 0, data, 0, minOf(data.size, nv21.size))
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
    private fun getOrBuildNv21Frame(w: Int, h: Int, state: HookState): ByteArray? {
        val now = System.currentTimeMillis()
        val key = "${w}x${h}_${state.mediaType}_${state.mirrorFeed}_${state.mediaPath}"
        val refreshMs = if (state.mediaType == "VIDEO") 16L else 1500L
        val existing = cachedNv21Data
        if (existing != null && cachedNv21Key == key && (now - cachedNv21AtMs) < refreshMs) {
            return existing
        }

        val appContext = getAppContext() ?: return existing
        val srcBitmap = if (state.mediaType == "VIDEO") {
            loadVideoFrameBitmap(appContext, state, (now % 30_000L) * 1000L)
        } else {
            loadPhotoBitmap(appContext, state)
        } ?: return existing

        val scaled = createCroppedScaledBitmap(srcBitmap, w, h, state.mirrorFeed)
        srcBitmap.recycle()
        val nv21 = bitmapToNv21(scaled, w, h)
        scaled.recycle()

        cachedNv21Key = key
        cachedNv21Data = nv21
        cachedNv21AtMs = now
        return nv21
    }

    private fun loadVideoFrameBitmap(appContext: Context, state: HookState, timeUs: Long): Bitmap? {
        return runCatching {
            val retriever = MediaMetadataRetriever()
            runCatching { retriever.setDataSource(appContext, MEDIA_URI) }
                .onFailure {
                    if (state.mediaPath.isNotBlank()) retriever.setDataSource(state.mediaPath)
                }
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.coerceAtLeast(1L) ?: 3000L
            val targetUs = ((timeUs / 1000L) % durationMs) * 1000L
            val frame = retriever.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST)
                ?: retriever.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(0)
            retriever.release()
            frame
        }.getOrNull()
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
            if (state.mediaPath.isNotBlank()) BitmapFactory.decodeFile(state.mediaPath, opts) else null
        }.getOrNull()
    }

    private fun drawBitmapCenterCrop(canvas: Canvas, bitmap: Bitmap, mirror: Boolean) {
        val cw = canvas.width.toFloat()
        val ch = canvas.height.toFloat()
        val bw = bitmap.width.toFloat()
        val bh = bitmap.height.toFloat()
        if (cw <= 0f || ch <= 0f || bw <= 0f || bh <= 0f) return

        val scale = maxOf(cw / bw, ch / bh)
        val drawW = bw * scale
        val drawH = bh * scale
        val dx = (cw - drawW) / 2f
        val dy = (ch - drawH) / 2f

        val matrix = Matrix()
        matrix.postScale(scale, scale)
        matrix.postTranslate(dx, dy)
        if (mirror) {
            matrix.postScale(-1f, 1f, cw / 2f, ch / 2f)
        }
        canvas.drawBitmap(bitmap, matrix, hqPaint)
    }

    private fun buildJpegSnapshot(appContext: Context, state: HookState): ByteArray? {
        val bmp = if (state.mediaType == "VIDEO") {
            runCatching {
                val retriever = MediaMetadataRetriever()
                retriever.setDataSource(appContext, MEDIA_URI)
                val frame = retriever.getFrameAtTime(0)
                retriever.release()
                frame
            }.getOrNull()
        } else {
            loadPhotoBitmap(appContext, state)
        } ?: return null

        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
        bmp.recycle()
        return out.toByteArray()
    }
}
