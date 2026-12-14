package com.virtualcam.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageWriter
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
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
import java.util.Properties
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LSPosed / Xposed entry point.
 * - Uses ContentProvider (content://com.virtualcam.app.provider/...) so target apps read state &
 *   custom photo/video cleanly without SELinux permission denials.
 * - Redirects hardware Camera1/Camera2 output onto an isolated dummy SurfaceTexture so the
 *   app's real preview Surface stays free for MediaPlayer (video) or Canvas (photo).
 */
class CameraHookEntry : IXposedHookLoadPackage {

    companion object {
        private val STATE_URI: Uri = Uri.parse("content://com.virtualcam.app.provider/state")
        private val MEDIA_URI: Uri = Uri.parse("content://com.virtualcam.app.provider/media")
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
    private val activeStoppers = WeakHashMap<Any, MutableList<() -> Unit>>()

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

        // Block ALL Camera2 openCamera overloads when killed
        XposedBridge.hookAllMethods(
            CameraManager::class.java,
            "openCamera",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val state = readHookState()
                    if (!state.killed.contains(pkg)) return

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
                    XposedBridge.log("VirtualCam: Killed Camera2 openCamera() for $pkg")
                }
            }
        )

        // Block ALL legacy Camera1 Camera.open() overloads when killed
        XposedBridge.hookAllMethods(
            Camera::class.java,
            "open",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val state = readHookState()
                    if (state.killed.contains(pkg)) {
                        XposedBridge.log("VirtualCam: Killed Camera1 open() for $pkg")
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
                    if (state.killed.contains(pkg)) {
                        param.result = null
                        return
                    }
                    if (!state.selected.contains(pkg) || state.mediaType == "NONE") return
                    val holder = param.args[0] as? SurfaceHolder ?: return
                    val cam = param.thisObject as? Camera ?: return

                    camera1RealSurface[cam] = holder.surface
                    val dummy = camera1DummyTex.getOrPut(cam) {
                        SurfaceTexture(10).apply { setDefaultBufferSize(1280, 720) }
                    }
                    cam.setPreviewTexture(dummy)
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
                    if (state.killed.contains(pkg)) {
                        param.result = null
                        return
                    }
                    if (!state.selected.contains(pkg) || state.mediaType == "NONE") return
                    val tex = param.args[0] as? SurfaceTexture ?: return
                    val cam = param.thisObject ?: return
                    val dummy = camera1DummyTex[cam]
                    if (tex === dummy) return

                    camera1RealSurface[cam] = Surface(tex)
                    val newDummy = camera1DummyTex.getOrPut(cam) {
                        SurfaceTexture(11).apply { setDefaultBufferSize(1280, 720) }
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
                    if (state.killed.contains(pkg) || !state.selected.contains(pkg)) return
                    if (state.mediaType == "NONE") return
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
                    if (state.killed.contains(pkg) || !state.selected.contains(pkg)) return
                    if (state.mediaType == "NONE") return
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
                    if (state.killed.contains(pkg) || !state.selected.contains(pkg)) return
                    if (state.mediaType == "NONE") return

                    val device = param.thisObject ?: return
                    val dummySurface = camera2DummySurface.getOrPut(device) {
                        val st = SurfaceTexture(12).apply { setDefaultBufferSize(1280, 720) }
                        Surface(st)
                    }

                    // Case 1: List<Surface> or List<OutputConfiguration>
                    val listIdx = param.args.indexOfFirst { it is List<*> }
                    if (listIdx >= 0) {
                        val rawList = param.args[listIdx] as List<*>
                        val surfaceList = rawList.filterIsInstance<Surface>()
                        if (surfaceList.isNotEmpty()) {
                            camera2RealSurfaces[device] = surfaceList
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
    }

    private fun stopRenderersFor(owner: Any) {
        activeStoppers.remove(owner)?.forEach { stop -> runCatching { stop() } }
    }

    private fun registerStopper(owner: Any, stopper: () -> Unit) {
        activeStoppers.getOrPut(owner) { mutableListOf() }.add(stopper)
    }

    private fun startVirtualFeedOnSurface(owner: Any, surface: Surface, state: HookState) {
        val appContext = getAppContext() ?: return
        val stopped = AtomicBoolean(false)

        if (state.mediaType == "VIDEO") {
            Handler(Looper.getMainLooper()).post {
                if (stopped.get() || !surface.isValid) return@post
                runCatching {
                    val player = MediaPlayer()
                    player.setSurface(surface)
                    player.setDataSource(appContext, MEDIA_URI)
                    player.isLooping = true
                    player.setVolume(0f, 0f)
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
                    XposedBridge.log("VirtualCam video hook error: ${err.message}")
                }
            }
        } else {
            val thread = Thread {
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
                        val ok = runCatching {
                            val canvas: Canvas = surface.lockCanvas(null)
                            drawBitmapCenterCrop(canvas, bitmap, state.mirrorFeed)
                            surface.unlockCanvasAndPost(canvas)
                            true
                        }.getOrDefault(false)
                        if (!ok) break
                        runCatching { Thread.sleep(33) }
                    }
                } else {
                    val writer = runCatching { ImageWriter.newInstance(surface, 2) }.getOrNull()
                    if (writer != null) {
                        registerStopper(owner) {
                            stopped.set(true)
                            runCatching { writer.close() }
                        }
                        var cachedScaled: Bitmap? = null
                        var cachedW = 0
                        var cachedH = 0
                        while (!stopped.get() && surface.isValid) {
                            val pushed = runCatching {
                                val img = writer.dequeueInputImage()
                                if (img.format == ImageFormat.YUV_420_888) {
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
                                }
                                writer.queueInputImage(img)
                                true
                            }.getOrDefault(false)
                            if (!pushed) break
                            runCatching { Thread.sleep(66) }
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
            for (i in 0 until w) {
                val c = argb[j * w + i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF

                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                yBuf.put(j * yRowStride + i * yPixelStride, y.coerceIn(0, 255).toByte())

                if ((j and 1) == 0 && (i and 1) == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    val uvRow = j / 2
                    val uvCol = i / 2
                    uBuf.put(uvRow * uRowStride + uvCol * uPixelStride, u.coerceIn(0, 255).toByte())
                    vBuf.put(uvRow * vRowStride + uvCol * vPixelStride, v.coerceIn(0, 255).toByte())
                }
            }
        }
    }

    private fun loadPhotoBitmap(appContext: Context, state: HookState): Bitmap? {
        return runCatching {
            appContext.contentResolver.openInputStream(MEDIA_URI)?.use { stream ->
                BitmapFactory.decodeStream(stream)
            }
        }.getOrNull() ?: runCatching {
            if (state.mediaPath.isNotBlank()) BitmapFactory.decodeFile(state.mediaPath) else null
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
        canvas.drawBitmap(bitmap, matrix, null)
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
