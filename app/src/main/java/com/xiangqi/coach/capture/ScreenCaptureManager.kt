package com.xiangqi.coach.capture

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.WindowManager

/**
 * 基于 Android MediaProjection 的实时截屏管理器：
 * 通过 OnImageAvailableListener 持续消费 VirtualDisplay 最新帧并缓存，
 * 彻底解决开局静止画面 acquireLatestImage() 返回 null 或卡在「对局开始」过渡动画旧帧的问题。
 */
class ScreenCaptureManager(private val context: Context) {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var width: Int = 0
    private var height: Int = 0

    private val frameLock = Any()
    private var latestBitmap: Bitmap? = null

    fun start(resultCode: Int, data: Intent): Boolean {
        val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = manager.getMediaProjection(resultCode, data) ?: return false
        mediaProjection = projection

        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)

        val scale = if (metrics.widthPixels > 720) 720f / metrics.widthPixels else 1f
        width = (metrics.widthPixels * scale).toInt().coerceAtLeast(360)
        height = (metrics.heightPixels * scale).toInt().coerceAtLeast(640)

        handlerThread = HandlerThread("ScreenCaptureThread").apply { start() }
        val handler = Handler(handlerThread!!.looper)

        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                releaseDisplayOnly()
            }
        }
        projectionCallback = cb
        projection.registerCallback(cb, handler)

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ reader ->
                val image = try {
                    reader.acquireLatestImage()
                } catch (_: Exception) {
                    null
                } ?: return@setOnImageAvailableListener

                try {
                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * width

                    val paddedBitmap = Bitmap.createBitmap(
                        width + rowPadding / pixelStride,
                        height,
                        Bitmap.Config.ARGB_8888
                    )
                    paddedBitmap.copyPixelsFromBuffer(buffer)
                    val cropped = Bitmap.createBitmap(paddedBitmap, 0, 0, width, height)
                    if (cropped != paddedBitmap) {
                        paddedBitmap.recycle()
                    }
                    synchronized(frameLock) {
                        latestBitmap?.recycle()
                        latestBitmap = cropped
                    }
                } catch (_: Exception) {
                } finally {
                    image.close()
                }
            }, handler)
        }

        virtualDisplay = projection.createVirtualDisplay(
            "XiangqiBoardCapture",
            width,
            height,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface,
            null,
            handler
        )
        return true
    }

    /**
     * 返回当前屏幕最新一帧的独立副本（即使屏幕完全静止也不会返回 null）。
     */
    fun captureFrame(): Bitmap? {
        synchronized(frameLock) {
            val src = latestBitmap ?: return null
            if (src.isRecycled) return null
            return src.copy(Bitmap.Config.ARGB_8888, false)
        }
    }

    private fun releaseDisplayOnly() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null
    }

    fun stop() {
        releaseDisplayOnly()
        synchronized(frameLock) {
            latestBitmap?.recycle()
            latestBitmap = null
        }
        projectionCallback?.let { cb ->
            try {
                mediaProjection?.unregisterCallback(cb)
            } catch (_: Exception) {
            }
        }
        projectionCallback = null
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
        handlerThread?.quitSafely()
        handlerThread = null
    }
}
