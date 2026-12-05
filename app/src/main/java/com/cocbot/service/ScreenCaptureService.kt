package com.cocbot.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val NOTIF_ID = 1001
        private const val NOTIF_CHANNEL = "screen_capture"

        // Screen dimensions Infinix Hot 40i
        const val SCREEN_WIDTH = 720
        const val SCREEN_HEIGHT = 1612
        const val SCREEN_DPI = 320

        private var instance: ScreenCaptureService? = null

        fun getInstance(): ScreenCaptureService? = instance

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                putExtra("resultCode", resultCode)
                putExtra("data", data)
            }
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScreenCaptureService::class.java))
        }
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var projectionCallbackRegistered = false
    private val bitmapLock = Any()

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system or user")
            releaseCaptureResources(stopProjection = false)
            stopSelf()
        }
    }

    private val _latestBitmap = MutableStateFlow<Bitmap?>(null)
    val latestBitmap: StateFlow<Bitmap?> = _latestBitmap

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIF_ID,
                    buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIF_ID, buildNotification())
            }

            val resultCode = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED)
                ?: throw IllegalArgumentException("Missing MediaProjection result code")
            val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra("data", Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra("data")
            }
            if (resultCode != Activity.RESULT_OK || data == null) {
                throw IllegalArgumentException("MediaProjection permission result is invalid")
            }

            val projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = projectionManager.getMediaProjection(resultCode, data)
                ?: throw IllegalStateException("Unable to obtain MediaProjection")

            // Android 14 requires a callback to be registered before createVirtualDisplay().
            mediaProjection?.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
            projectionCallbackRegistered = true
            setupVirtualDisplay()
            return START_NOT_STICKY
        } catch (e: Exception) {
            Log.e(TAG, "Unable to start screen capture", e)
            releaseCaptureResources(stopProjection = true)
            stopSelf(startId)
            return START_NOT_STICKY
        }
    }

    private fun setupVirtualDisplay() {
        val reader = ImageReader.newInstance(
            SCREEN_WIDTH,
            SCREEN_HEIGHT,
            PixelFormat.RGBA_8888,
            2
        )
        imageReader = reader

        reader.setOnImageAvailableListener({ source ->
            val image = source.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val plane = image.planes.firstOrNull()
                    ?: throw IllegalStateException("ImageReader returned no image planes")
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                if (pixelStride <= 0) throw IllegalStateException("Invalid pixel stride: $pixelStride")
                val rowPadding = rowStride - pixelStride * SCREEN_WIDTH
                val paddedWidth = SCREEN_WIDTH + (rowPadding / pixelStride)
                val padded = Bitmap.createBitmap(
                    paddedWidth,
                    SCREEN_HEIGHT,
                    Bitmap.Config.ARGB_8888
                )
                buffer.rewind()
                padded.copyPixelsFromBuffer(buffer)
                val frame = if (paddedWidth != SCREEN_WIDTH) {
                    Bitmap.createBitmap(padded, 0, 0, SCREEN_WIDTH, SCREEN_HEIGHT).also {
                        padded.recycle()
                    }
                } else {
                    padded
                }

                synchronized(bitmapLock) {
                    val previous = _latestBitmap.value
                    _latestBitmap.value = frame
                    if (previous != null && previous !== frame && !previous.isRecycled) {
                        previous.recycle()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Unable to decode screen frame", e)
            } finally {
                image.close()
            }
        }, Handler(Looper.getMainLooper()))

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "COCBotCapture",
            SCREEN_WIDTH,
            SCREEN_HEIGHT,
            SCREEN_DPI,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            null
        ) ?: throw IllegalStateException("Unable to create virtual display")

        Log.i(TAG, "VirtualDisplay created: ${SCREEN_WIDTH}x${SCREEN_HEIGHT}; waiting for first frame")
    }

    /**
     * Return a safe copy of the most recent frame received from ImageReader.
     */
    fun captureScreen(): Bitmap? {
        synchronized(bitmapLock) {
            val frame = _latestBitmap.value ?: return null
            if (frame.isRecycled) return null
            return try {
                frame.copy(Bitmap.Config.ARGB_8888, false)
            } catch (e: Exception) {
                Log.e(TAG, "Unable to copy latest screen frame", e)
                null
            }
        }
    }

    private fun releaseCaptureResources(stopProjection: Boolean) {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        val projection = mediaProjection
        mediaProjection = null
        if (projection != null) {
            if (projectionCallbackRegistered) {
                try {
                    projection.unregisterCallback(projectionCallback)
                } catch (e: Exception) {
                    Log.w(TAG, "Unable to unregister projection callback", e)
                }
                projectionCallbackRegistered = false
            }
            if (stopProjection) {
                try {
                    projection.stop()
                } catch (e: Exception) {
                    Log.w(TAG, "Unable to stop projection cleanly", e)
                }
            }
        }
        synchronized(bitmapLock) {
            _latestBitmap.value?.let { if (!it.isRecycled) it.recycle() }
            _latestBitmap.value = null
        }
    }

    override fun onDestroy() {
        releaseCaptureResources(stopProjection = true)
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIF_CHANNEL,
            "Screen Capture",
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, NOTIF_CHANNEL)
            .setContentTitle("COC Bot")
            .setContentText("Screen capture active")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
    }
}
