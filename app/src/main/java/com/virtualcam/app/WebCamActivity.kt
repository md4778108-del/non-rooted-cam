package com.virtualcam.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.virtualcam.app.databinding.ActivityWebCamBinding
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

class WebCamActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWebCamBinding
    private lateinit var controller: VirtualCamController
    private var pendingPermissionRequest: PermissionRequest? = null

    private val requestCamPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val req = pendingPermissionRequest
        pendingPermissionRequest = null
        if (req != null) {
            if (granted) req.grant(req.resources) else req.deny()
        }
    }

    private val pickMedia = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val mime = contentResolver.getType(uri).orEmpty()
        val type = if (mime.startsWith("video/")) FeedMediaType.VIDEO else FeedMediaType.PHOTO
        lifecycleScope.launch {
            controller.saveCustomMedia(uri, type)
            controller.setVirtualCamOn(true)
            syncCameraLock(controller.isKillRealCamEnabled())
            updateModeCaption()
            binding.webView.reload()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWebCamBinding.inflate(layoutInflater)
        setContentView(binding.root)

        controller = VirtualCamController(this)
        if ((!controller.isVirtualCamOn() || controller.getCustomMediaType() == FeedMediaType.NONE) &&
            CameraLockService.isRunning
        ) {
            startService(Intent(this, CameraLockService::class.java).apply { action = CameraLockService.ACTION_STOP })
        }
        updateModeCaption()

        binding.webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = true
            userAgentString = userAgentString.replace("; wv", "")
        }

        binding.webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val hasCam = ContextCompat.checkSelfPermission(
                        this@WebCamActivity,
                        Manifest.permission.CAMERA
                    ) == PackageManager.PERMISSION_GRANTED
                    val usingCustomFeed = controller.isVirtualCamOn() &&
                        controller.getCustomMediaType() != FeedMediaType.NONE
                    if (usingCustomFeed || hasCam) {
                        request.grant(request.resources)
                    } else {
                        pendingPermissionRequest = request
                        requestCamPerm.launch(Manifest.permission.CAMERA)
                    }
                }
            }
        }

        binding.webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                val path = request.url?.path ?: return null
                if (!path.endsWith("/__virtualcam_media__")) return null

                val mediaFile = controller.getMediaFile()
                if (!mediaFile.exists() || mediaFile.length() <= 0L) {
                    return WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        404,
                        "Not Found",
                        mapOf("Access-Control-Allow-Origin" to "*"),
                        ByteArrayInputStream(ByteArray(0))
                    )
                }

                val mime = if (controller.getCustomMediaType() == FeedMediaType.VIDEO) {
                    "video/mp4"
                } else {
                    "image/jpeg"
                }
                return serveFileWithRange(mediaFile, mime, request.requestHeaders["Range"])
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                binding.etUrl.setText(url ?: "")
                injectCameraBridge(view)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                injectCameraBridge(view)
            }
        }

        binding.btnBack.setOnClickListener { finish() }

        binding.btnGo.setOnClickListener {
            var target = binding.etUrl.text?.toString()?.trim().orEmpty()
            if (target.isEmpty()) target = "https://webcamtests.com/"
            if (!target.startsWith("http://") && !target.startsWith("https://")) {
                target = "https://$target"
            }
            binding.webView.loadUrl(target)
        }

        binding.btnModeReal.setOnClickListener {
            controller.clearCustomMedia()
            if (CameraLockService.isRunning) {
                startService(Intent(this, CameraLockService::class.java).apply { action = CameraLockService.ACTION_STOP })
            }
            updateModeCaption()
            binding.webView.reload()
        }

        binding.btnModePhoto.setOnClickListener {
            pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }

        binding.btnModeVideo.setOnClickListener {
            pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        }

        binding.btnWebTurnOn.setOnClickListener {
            val nextOn = !controller.isVirtualCamOn()
            controller.setVirtualCamOn(nextOn)
            val shouldLock = nextOn && controller.isKillRealCamEnabled() && controller.getCustomMediaType() != FeedMediaType.NONE
            syncCameraLock(shouldLock)
            updateModeCaption()
            binding.webView.reload()
        }

        binding.btnQuickWebcamTest.setOnClickListener {
            binding.webView.loadUrl("https://webcamtests.com/")
        }
        binding.btnQuickMeet.setOnClickListener {
            binding.webView.loadUrl("https://meet.google.com/")
        }
        binding.btnQuickDiscord.setOnClickListener {
            binding.webView.loadUrl("https://discord.com/app")
        }
        binding.btnQuickZoom.setOnClickListener {
            binding.webView.loadUrl("https://app.zoom.us/wc")
        }

        val initialUrl = "https://webcamtests.com/"
        binding.etUrl.setText(initialUrl)
        binding.webView.loadUrl(initialUrl)
    }

    private fun syncCameraLock(shouldLock: Boolean) {
        if (shouldLock) {
            val hasCam = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
            if (hasCam) {
                startForegroundService(Intent(this, CameraLockService::class.java))
            }
        } else if (CameraLockService.isRunning) {
            startService(Intent(this, CameraLockService::class.java).apply { action = CameraLockService.ACTION_STOP })
        }
    }

    private fun updateModeCaption() {
        val isOn = controller.isVirtualCamOn()
        val type = controller.getCustomMediaType()
        binding.btnWebTurnOn.text = if (isOn) "Turn Off" else "Turn On"
        binding.tvWebCamMode.text = when {
            !isOn || type == FeedMediaType.NONE -> "Real Camera Active · 1472×3264 @ 60 FPS"
            type == FeedMediaType.PHOTO -> "VirtualCam ON (Photo) · 1472×3264 @ 60 FPS"
            else -> "VirtualCam ON (Video) · 1472×3264 @ 60 FPS"
        }
    }

    private fun injectCameraBridge(view: WebView) {
        val isOn = controller.isVirtualCamOn()
        val type = controller.getCustomMediaType()
        val mirror = controller.isMirrorFeed()
        val modeName = when {
            !isOn || type == FeedMediaType.NONE -> "REAL"
            type == FeedMediaType.VIDEO -> "VIDEO"
            else -> "PHOTO"
        }
        val js = buildString {
            append("(function(){")
            append("var VC_MODE='").append(modeName).append("';")
            append("var VC_MIRROR=").append(mirror).append(";")
            append("var TARGET_W=1472;var TARGET_H=3264;")
            append("if(window.__vcHooked){return;} window.__vcHooked=true;")
            append("if(!navigator.mediaDevices){return;}")
            append("var origGet=navigator.mediaDevices.getUserMedia?navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices):null;")
            append("navigator.mediaDevices.enumerateDevices=function(){")
            append("  return Promise.resolve([{deviceId:'virtualcam-1472x3264',kind:'videoinput',label:'VirtualCam 1472x3264 60fps',groupId:'virtualcam'}]);")
            append("};")
            append("navigator.mediaDevices.getUserMedia=function(constraints){")
            append("  if(!constraints||!constraints.video){return origGet?origGet(constraints):Promise.reject(new Error('No video'));}")
            append("  return new Promise(function(resolve,reject){")
            append("    var mediaUrl=window.location.origin+'/__virtualcam_media__?t='+Date.now();")
            append("    var canvas=document.createElement('canvas');")
            append("    canvas.width=TARGET_W; canvas.height=TARGET_H;")
            append("    var ctx=canvas.getContext('2d',{alpha:false});")
            append("    var active=true;")
            append("    var iv=null;")
            append("    var hwStream=null;")
            append("    function startPump(srcEl,audioSourceStream){")
            append("      canvas.width=TARGET_W; canvas.height=TARGET_H;")
            append("      var stream=canvas.captureStream(60);")
            append("      if(audioSourceStream){")
            append("        audioSourceStream.getAudioTracks().forEach(function(at){stream.addTrack(at);});")
            append("      }")
            append("      var tracks=stream.getVideoTracks();")
            append("      if(tracks&&tracks[0]){")
            append("        var tr=tracks[0];")
            append("        try{Object.defineProperty(tr,'label',{get:function(){return 'VirtualCam 1472x3264 60fps';}});}catch(e){}")
            append("        tr.getSettings=function(){return {width:TARGET_W,height:TARGET_H,frameRate:60,aspectRatio:TARGET_W/TARGET_H,facingMode:'user',deviceId:'virtualcam-1472x3264'};};")
            append("        tr.getCapabilities=function(){return {width:{min:TARGET_W,max:TARGET_W},height:{min:TARGET_H,max:TARGET_H},frameRate:{min:1,max:60},facingMode:['user']};};")
            append("        tr.applyConstraints=function(){return Promise.resolve();};")
            append("        var origStop=tr.stop.bind(tr);")
            append("        tr.stop=function(){active=false;if(iv!==null)clearInterval(iv);if(hwStream){hwStream.getTracks().forEach(function(t){t.stop();});}origStop();};")
            append("      }")
            append("      function drawOnce(){")
            append("        if(!active)return;")
            append("        var sw=srcEl.naturalWidth||srcEl.videoWidth||TARGET_W;")
            append("        var sh=srcEl.naturalHeight||srcEl.videoHeight||TARGET_H;")
            append("        if(sw<=0||sh<=0)return;")
            append("        var scale=Math.max(TARGET_W/sw,TARGET_H/sh);")
            append("        var dw=sw*scale; var dh=sh*scale;")
            append("        ctx.save();")
            append("        ctx.translate(TARGET_W/2,TARGET_H/2);")
            append("        if(VC_MIRROR){ctx.scale(-1,1);}")
            append("        ctx.imageSmoothingEnabled=true;ctx.imageSmoothingQuality='high';")
            append("        ctx.drawImage(srcEl,-dw/2,-dh/2,dw,dh);")
            append("        ctx.restore();")
            append("      }")
            append("      function loop(){if(!active)return;drawOnce();requestAnimationFrame(loop);}")
            append("      drawOnce(); requestAnimationFrame(loop);")
            append("      iv=setInterval(drawOnce,16);")
            append("      resolve(stream);")
            append("    }")
            append("    if(VC_MODE==='REAL'){")
            append("      if(!origGet){reject(new Error('Hardware camera unavailable'));return;}")
            append("      origGet({video:{width:{ideal:TARGET_W},height:{ideal:TARGET_H},frameRate:{ideal:60},facingMode:'user'},audio:!!constraints.audio})")
            append("        .catch(function(){return origGet(constraints);})")
            append("        .then(function(realStream){")
            append("          hwStream=realStream;")
            append("          var vid=document.createElement('video');")
            append("          vid.muted=true;vid.playsInline=true;vid.autoplay=true;vid.srcObject=realStream;")
            append("          vid.onloadedmetadata=function(){vid.play().catch(function(){});startPump(vid,realStream);};")
            append("        }).catch(reject);")
            append("    }else if(VC_MODE==='VIDEO'){")
            append("      var vid=document.createElement('video');")
            append("      vid.muted=true;vid.loop=true;vid.playsInline=true;vid.autoplay=true;vid.crossOrigin='anonymous';")
            append("      vid.onloadeddata=function(){vid.play().catch(function(){});startPump(vid,null);};")
            append("      vid.onerror=function(){reject(new Error('VirtualCam video load error'));};")
            append("      vid.src=mediaUrl;")
            append("    }else{")
            append("      var img=new Image(); img.crossOrigin='anonymous';")
            append("      img.onload=function(){startPump(img,null);};")
            append("      img.onerror=function(){reject(new Error('VirtualCam photo load error'));};")
            append("      img.src=mediaUrl;")
            append("    }")
            append("  });")
            append("};")
            append("})();")
        }
        view.evaluateJavascript(js, null)
    }

    private fun serveFileWithRange(
        file: File,
        mime: String,
        rangeHeader: String?
    ): WebResourceResponse {
        val total = file.length()
        val headers = mutableMapOf(
            "Access-Control-Allow-Origin" to "*",
            "Accept-Ranges" to "bytes",
            "Cache-Control" to "no-store"
        )

        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").split("-")
            val start = spec.getOrNull(0)?.toLongOrNull()?.coerceIn(0L, total - 1L) ?: 0L
            val end = spec.getOrNull(1)?.toLongOrNull()?.coerceIn(start, total - 1L) ?: (total - 1L)
            val len = (end - start + 1L).coerceAtLeast(0L)
            headers["Content-Range"] = "bytes $start-$end/$total"
            headers["Content-Length"] = len.toString()

            val fis = FileInputStream(file)
            var skipped = 0L
            while (skipped < start) {
                val s = fis.skip(start - skipped)
                if (s <= 0L) break
                skipped += s
            }
            return WebResourceResponse(
                mime,
                null,
                206,
                "Partial Content",
                headers,
                BoundedInputStream(fis, len)
            )
        }

        headers["Content-Length"] = total.toString()
        return WebResourceResponse(
            mime,
            null,
            200,
            "OK",
            headers,
            FileInputStream(file)
        )
    }

    private class BoundedInputStream(
        private val inner: InputStream,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = inner.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = inner.read(b, off, toRead)
            if (n > 0) remaining -= n.toLong()
            return n
        }

        override fun close() {
            inner.close()
        }
    }

    override fun onDestroy() {
        binding.webView.destroy()
        super.onDestroy()
    }
}
