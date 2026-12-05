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
 * 基于 Android MediaProjection 的按需截屏管理器（兼容 Android 14/15 必需的 Callback 注册）。
 */
class ScreenCaptureManager(private val context: Context) {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var width: Int = 0
    private var height: Int = 0

    fun start(resultCode: Int, data: Intent): Boolean {
        val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = manager.getMediaProjection(resultCode, data) ?: return false
        mediaProjection = projection

        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)

        // 缩小至 720p 宽度以加快识别速度并节省内存
        val scale = if (metrics.widthPixels > 720) 720f / metrics.widthPixels else 1f
        width = (metrics.widthPixels * scale).toInt().coerceAtLeast(360)
        height = (metrics.heightPixels * scale).toInt().coerceAtLeast(640)

        handlerThread = HandlerThread("ScreenCaptureThread").apply { start() }
        val handler = Handler(handlerThread!!.looper)

        // Android 14+ (API 34+) 强制要求在 createVirtualDisplay 之前注册 Callback，否则会直接闪退
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                releaseDisplayOnly()
            }
        }
        projectionCallback = cb
        projection.registerCallback(cb, handler)

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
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
     * 捕获最新一帧屏幕画面，正确处理 Image rowStride 填充，避免图像斜切。
     */
    fun captureFrame(): Bitmap? {
        val image = imageReader?.acquireLatestImage() ?: return null
        return try {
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
            cropped
        } catch (_: Exception) {
            null
        } finally {
            image.close()
        }
    }

    private fun releaseDisplayOnly() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
    }

    fun stop() {
        releaseDisplayOnly()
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
