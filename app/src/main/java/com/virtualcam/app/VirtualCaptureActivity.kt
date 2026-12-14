package com.virtualcam.app

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class VirtualCaptureActivity : AppCompatActivity() {

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val controller = VirtualCamController(this)
        val type = controller.getCustomMediaType()
        val mediaFile = controller.getMediaFile()

        if (!controller.isVirtualCamOn() || type == FeedMediaType.NONE || !mediaFile.exists()) {
            Toast.makeText(
                this,
                "Open VirtualCam, pick Photo/Video, and tap Turn On",
                Toast.LENGTH_LONG
            ).show()
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }

        val outputUri = intent.getParcelableExtra<Uri>(MediaStore.EXTRA_OUTPUT)
        val action = intent.action

        if (action == MediaStore.ACTION_VIDEO_CAPTURE && type == FeedMediaType.VIDEO) {
            if (outputUri != null) {
                val ok = runCatching {
                    contentResolver.openOutputStream(outputUri)?.use { out ->
                        mediaFile.inputStream().use { it.copyTo(out) }
                    }
                    true
                }.getOrDefault(false)
                if (ok) {
                    setResult(Activity.RESULT_OK, Intent().apply { data = outputUri })
                    finish()
                    return
                }
            }
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }

        val sourceBmp = if (type == FeedMediaType.VIDEO) {
            runCatching {
                val r = MediaMetadataRetriever()
                r.setDataSource(mediaFile.absolutePath)
                val frame = r.getFrameAtTime(0)
                r.release()
                frame
            }.getOrNull()
        } else {
            BitmapFactory.decodeFile(
                mediaFile.absolutePath,
                BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888; inScaled = false }
            )
        }

        if (sourceBmp == null) {
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }

        val finalBmp = if (controller.isMirrorFeed()) {
            val m = Matrix().apply { postScale(-1f, 1f, sourceBmp.width / 2f, sourceBmp.height / 2f) }
            val mirrored = Bitmap.createBitmap(sourceBmp, 0, 0, sourceBmp.width, sourceBmp.height, m, true)
            sourceBmp.recycle()
            mirrored
        } else {
            sourceBmp
        }

        if (outputUri != null) {
            val ok = runCatching {
                contentResolver.openOutputStream(outputUri)?.use { out ->
                    finalBmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                }
                true
            }.getOrDefault(false)
            finalBmp.recycle()
            setResult(if (ok) Activity.RESULT_OK else Activity.RESULT_CANCELED)
            finish()
            return
        }

        val thumb = Bitmap.createScaledBitmap(
            finalBmp,
            minOf(512, finalBmp.width),
            minOf(512, finalBmp.height),
            true
        )
        finalBmp.recycle()
        val dataIntent = Intent().putExtra("data", thumb)
        setResult(Activity.RESULT_OK, dataIntent)
        finish()
    }
}
