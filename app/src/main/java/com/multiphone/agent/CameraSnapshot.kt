package com.multiphone.agent

import android.Manifest
import android.content.Context
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Takes one JPEG with CameraX. The camera is opened only for the duration of the capture. */
class CameraSnapshot(private val ctx: Context) {

    /** Blocks the calling (HTTP) thread up to 15 s. [owner] must be at least STARTED (ServerService). */
    @Synchronized
    fun capture(owner: LifecycleOwner, facing: String, quality: Int): ByteArray {
        ctx.need(Manifest.permission.CAMERA)
        val latch = CountDownLatch(1)
        var result: ByteArray? = null
        var error: Throwable? = null
        val main = ContextCompat.getMainExecutor(ctx)
        val future = ProcessCameraProvider.getInstance(ctx)
        future.addListener({
            try {
                val provider = future.get()
                val ic = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setJpegQuality(quality.coerceIn(1, 100))
                    .build()
                val selector = if (facing == "front") CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                provider.unbindAll()
                provider.bindToLifecycle(owner, selector, ic)
                ic.takePicture(main, object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        try {
                            val buf = image.planes[0].buffer
                            val bytes = ByteArray(buf.remaining())
                            buf.get(bytes)
                            result = bytes
                        } catch (t: Throwable) {
                            error = t
                        } finally {
                            image.close()
                            provider.unbindAll()
                            latch.countDown()
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        error = exception
                        provider.unbindAll()
                        latch.countDown()
                    }
                })
            } catch (t: Throwable) {
                error = t
                latch.countDown()
            }
        }, main)
        if (!latch.await(15, TimeUnit.SECONDS)) throw IllegalStateException("camera timeout")
        error?.let { throw IllegalStateException("camera error: ${it.message}") }
        return result ?: throw IllegalStateException("no image")
    }
}
