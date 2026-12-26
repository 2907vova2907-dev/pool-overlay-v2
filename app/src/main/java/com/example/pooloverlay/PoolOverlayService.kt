package com.example.pooloverlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class PoolOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var overlayView: PoolLinesView
    private lateinit var overlayParams: WindowManager.LayoutParams
    private lateinit var controlPanel: LinearLayout
    private lateinit var autoButton: TextView
    private lateinit var modeButton: TextView

    private val tracker = PoolTracker()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var scanThread: HandlerThread? = null
    private var scanHandler: Handler? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureWidth = 0
    private var captureHeight = 0

    private var hasProjection = false
    private var isEditMode = false
    private var isAutoScan = false
    private val isProcessingFrame = AtomicBoolean(false)

    private val scanIntervalMs = 300L

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            mainHandler.post {
                isAutoScan = false
                updateAutoUi()
                hasProjection = false
                releaseCaptureSession()
                mediaProjection = null
            }
        }
    }

    private val autoRunnable = object : Runnable {
        override fun run() {
            if (!isAutoScan) return
            if (!isEditMode && hasProjection) {
                triggerFrameAnalysis()
            }
            mainHandler.postDelayed(this, scanIntervalMs)
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundWithNotification(withProjection = false)

        scanThread = HandlerThread("PoolOverlayScanThread").apply { start() }
        scanHandler = Handler(scanThread!!.looper)

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val layoutType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

        overlayView = PoolLinesView(this)
        overlayParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            layoutType,
            overlayFlags(editMode = false),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        windowManager.addView(overlayView, overlayParams)

        controlPanel = createControlPanel()
        val panelParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 32
            y = 140
        }
        attachDragListener(controlPanel, panelParams)
        windowManager.addView(controlPanel, panelParams)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra(MainActivity.EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(MainActivity.EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(MainActivity.EXTRA_DATA)
        }

        if (resultCode == Activity.RESULT_OK && data != null && mediaProjection == null) {
            try {
                startForegroundWithNotification(withProjection = true)
                val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projection = manager.getMediaProjection(resultCode, data)
                if (projection != null) {
                    projection.registerCallback(projectionCallback, mainHandler)
                    mediaProjection = projection
                    hasProjection = true
                    ensureCaptureSession()
                }
            } catch (_: Exception) {
                hasProjection = false
                Toast.makeText(this, "Захват экрана недоступен", Toast.LENGTH_SHORT).show()
            }
        }
        return START_NOT_STICKY
    }

    private fun overlayFlags(editMode: Boolean): Int {
        val base = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        return if (editMode) base else (base or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
    }

    private fun createControlPanel(): LinearLayout {
        val bg = GradientDrawable().apply {
            setColor(Color.argb(215, 22, 26, 32))
            cornerRadius = 36f
            setStroke(3, Color.argb(180, 0, 255, 180))
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = bg
            setPadding(16, 10, 12, 10)
            gravity = Gravity.CENTER_VERTICAL
        }

        autoButton = TextView(this).apply {
            text = "AUTO"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(14, 8, 12, 8)
            setOnClickListener { toggleAuto() }
        }

        val scanButton = TextView(this).apply {
            text = "RESET"
            setTextColor(Color.rgb(0, 255, 180))
            textSize = 13f
            setPadding(12, 8, 12, 8)
            setOnClickListener {
                tracker.resetFlight()
                overlayView.flightTrail = emptyList()
                overlayView.invalidate()
                triggerFrameAnalysis(showFeedback = true)
            }
        }

        modeButton = TextView(this).apply {
            text = "LOCK"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(12, 8, 12, 8)
            setOnClickListener { toggleEditMode() }
        }

        val closeButton = TextView(this).apply {
            text = "✕"
            setTextColor(Color.rgb(255, 110, 110))
            textSize = 14f
            setPadding(12, 8, 10, 8)
            setOnClickListener { stopSelf() }
        }

        container.addView(autoButton)
        container.addView(scanButton)
        container.addView(modeButton)
        container.addView(closeButton)
        return container
    }

    private fun toggleAuto() {
        if (!hasProjection || mediaProjection == null) {
            Toast.makeText(this, "Нет доступа к захвату экрана", Toast.LENGTH_SHORT).show()
            return
        }
        isAutoScan = !isAutoScan
        updateAutoUi()
        mainHandler.removeCallbacks(autoRunnable)
        if (isAutoScan) {
            ensureCaptureSession()
            mainHandler.post(autoRunnable)
        }
    }

    private fun updateAutoUi() {
        autoButton.text = if (isAutoScan) "AUTO ON" else "AUTO"
        autoButton.setTextColor(if (isAutoScan) Color.rgb(0, 255, 180) else Color.WHITE)
    }

    private fun ensureCaptureSession(): Boolean {
        val projection = mediaProjection ?: return false
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        val width = metrics.widthPixels.coerceAtLeast(1)
        val height = metrics.heightPixels.coerceAtLeast(1)
        val density = metrics.densityDpi

        if (virtualDisplay != null && imageReader != null && width == captureWidth && height == captureHeight) {
            return true
        }
        releaseCaptureSession()

        return try {
            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            val display = projection.createVirtualDisplay(
                "PoolOverlayCapture",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                scanHandler
            )
            imageReader = reader
            virtualDisplay = display
            captureWidth = width
            captureHeight = height
            true
        } catch (_: Exception) {
            releaseCaptureSession()
            false
        }
    }

    private fun triggerFrameAnalysis(showFeedback: Boolean = false) {
        if (!isProcessingFrame.compareAndSet(false, true)) return
        val reader = imageReader
        val worker = scanHandler
        if (reader == null || worker == null) {
            isProcessingFrame.set(false)
            return
        }

        worker.post {
            try {
                val image = reader.acquireLatestImage() ?: return@post
                val bitmap = try {
                    imageToBitmap(image, captureWidth, captureHeight)
                } finally {
                    image.close()
                }

                val result = tracker.analyzeFrame(
                    bitmap = bitmap,
                    tableRect = overlayView.tableRect,
                    ballRadius = overlayView.ballRadius,
                    manualAimDir = overlayView.aimDir
                )
                bitmap.recycle()

                mainHandler.post {
                    if (!isEditMode && result.cueBall != null) {
                        overlayView.cuePos = result.cueBall
                    }
                    overlayView.predictedPath = result.predictedPath
                    overlayView.flightTrail = result.flightTrail
                    overlayView.invalidate()
                    if (showFeedback) {
                        Toast.makeText(
                            this,
                            if (result.cueBall != null) "Трекер обновлён" else "Биток не найден",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (_: Exception) {
            } finally {
                isProcessingFrame.set(false)
            }
        }
    }

    private fun imageToBitmap(image: Image, width: Int, height: Int): Bitmap {
        val plane = image.planes[0]
        val pixelStride = plane.pixelStride.coerceAtLeast(1)
        val rowWidth = (plane.rowStride / pixelStride).coerceAtLeast(width)
        val buffer = plane.buffer
        buffer.rewind()

        val raw = Bitmap.createBitmap(rowWidth, height, Bitmap.Config.ARGB_8888)
        val neededBytes = rowWidth * height * 4
        if (buffer.remaining() >= neededBytes) {
            raw.copyPixelsFromBuffer(buffer)
        } else {
            val safeBytes = ByteArray(buffer.remaining().coerceAtMost(neededBytes))
            buffer.get(safeBytes)
            raw.copyPixelsFromBuffer(ByteBuffer.wrap(safeBytes))
        }

        return if (raw.width == width && raw.height == height) {
            raw
        } else {
            val cropped = Bitmap.createBitmap(
                raw,
                0,
                0,
                width.coerceAtMost(raw.width),
                height.coerceAtMost(raw.height)
            )
            raw.recycle()
            cropped
        }
    }

    private fun releaseCaptureSession() {
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        captureWidth = 0
        captureHeight = 0
    }

    private fun toggleEditMode() {
        isEditMode = !isEditMode
        overlayView.editMode = isEditMode
        overlayParams.flags = overlayFlags(isEditMode)
        windowManager.updateViewLayout(overlayView, overlayParams)
        modeButton.text = if (isEditMode) "EDIT" else "LOCK"
        modeButton.setTextColor(if (isEditMode) Color.rgb(255, 220, 60) else Color.WHITE)
    }

    private fun attachDragListener(target: View, params: WindowManager.LayoutParams) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false

        target.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    params.x = (initialX - dx).coerceAtLeast(0)
                    params.y = (initialY + dy).coerceAtLeast(0)
                    windowManager.updateViewLayout(target, params)
                    moved
                }
                MotionEvent.ACTION_UP -> moved
                else -> false
            }
        }
    }

    private fun startForegroundWithNotification(withProjection: Boolean) {
        val channelId = "pool_overlay_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Pool Overlay",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        val notification = Notification.Builder(this, channelId)
            .setContentTitle("Оверлей длинных линий активен")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val type = if (withProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                @Suppress("DEPRECATION")
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            startForeground(1, notification, type)
        } else {
            startForeground(1, notification)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isAutoScan = false
        mainHandler.removeCallbacksAndMessages(null)
        scanHandler?.removeCallbacksAndMessages(null)
        scanThread?.quitSafely()
        scanThread = null
        scanHandler = null
        releaseCaptureSession()
        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Exception) {}
        mediaProjection = null
        if (::controlPanel.isInitialized) windowManager.removeView(controlPanel)
        if (::overlayView.isInitialized) windowManager.removeView(overlayView)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
