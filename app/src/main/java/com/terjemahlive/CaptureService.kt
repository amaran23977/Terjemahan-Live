package com.terjemahlive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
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
import android.os.SystemClock
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.math.abs

/**
 * Layanan latar belakang: tangkap layar -> OCR -> terjemahan -> overlay.
 * Gambar layar tidak pernah disimpan ke penyimpanan.
 */
class CaptureService : Service() {

    companion object {
        const val ACTION_START = "com.terjemahlive.START"
        const val ACTION_STOP = "com.terjemahlive.STOP"
        const val ACTION_PAUSE = "com.terjemahlive.PAUSE"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_FULL = "full"

        private const val CHANNEL_ID = "terjemahlive"
        private const val NOTIF_ID = 1
        private const val INTERVAL_FAST = 500L   // ada teks
        private const val INTERVAL_SLOW = 1500L  // tidak ada teks
        private const val SCALE = 2              // gambar dikecilkan 1/2
        private const val CHANGE_THRESHOLD = 6   // sensitivitas deteksi perubahan layar
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private val ui = Handler(Looper.getMainLooper())

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }
    private val translator by lazy {
        Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
                .setTargetLanguage(TranslateLanguage.INDONESIAN)
                .build()
        )
    }
    private val cache = LruCache<String, String>(200)

    private var overlay: TextView? = null
    private var windowManager: WindowManager? = null

    private var fullScreen = false
    @Volatile private var paused = false
    @Volatile private var modelReady = false
    @Volatile private var busy = false
    @Volatile private var overlayHeight = 0

    private var lastTime = 0L
    private var interval = INTERVAL_FAST
    private var emptyCount = 0
    private var lastText = ""
    private var prevSignature: IntArray? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
            }
            ACTION_PAUSE -> {
                paused = !paused
                if (paused) setOverlay("")
            }
            ACTION_START -> if (projection == null) start(intent)
        }
        return START_NOT_STICKY
    }

    private fun start(intent: Intent) {
        fullScreen = intent.getBooleanExtra(EXTRA_FULL, false)
        createChannel()
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
        val code = intent.getIntExtra(EXTRA_CODE, 0)
        if (data == null) {
            stopSelf()
            return
        }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(code, data)
        projection = proj

        val t = HandlerThread("terjemahlive-capture").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        handler = h

        // Wajib didaftarkan sebelum membuat VirtualDisplay (Android 14+)
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                ui.post { stopSelf() }
            }
        }, h)

        val dm = resources.displayMetrics
        val w = dm.widthPixels / SCALE
        val hgt = dm.heightPixels / SCALE
        val r = ImageReader.newInstance(w, hgt, PixelFormat.RGBA_8888, 2)
        reader = r
        display = proj.createVirtualDisplay(
            "terjemahlive", w, hgt, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            r.surface, null, h
        )
        r.setOnImageAvailableListener({ onImage(it) }, h)

        createOverlay()
        setOverlay("Menyiapkan model terjemahan...")
        translator.downloadModelIfNeeded()
            .addOnSuccessListener {
                modelReady = true
                setOverlay("")
            }
            .addOnFailureListener {
                setOverlay("Gagal mengunduh model. Sambungkan internet untuk pertama kali.")
            }
    }

    private fun onImage(r: ImageReader) {
        val image = r.acquireLatestImage() ?: return
        try {
            val now = SystemClock.elapsedRealtime()
            if (paused || !modelReady || busy || now - lastTime < interval) return
            lastTime = now

            val full = toBitmap(image)

            // Tutup area overlay agar teks terjemahan tidak ikut terbaca OCR
            val oh = overlayHeight / SCALE
            if (oh > 0) {
                Canvas(full).drawRect(
                    0f, 0f, full.width.toFloat(), oh.toFloat(),
                    Paint().apply { color = Color.BLACK }
                )
            }

            val bmp = Bitmap.createBitmap(full, 0, 0, image.width, image.height)
            val target = if (fullScreen) {
                bmp
            } else {
                // Mode area dialog: 40% bagian bawah layar
                val top = (bmp.height * 0.6).toInt()
                Bitmap.createBitmap(bmp, 0, top, bmp.width, bmp.height - top)
            }

            if (!hasChanged(target)) return

            busy = true
            recognizer.process(InputImage.fromBitmap(target, 0))
                .addOnSuccessListener { handleText(it.text.trim()) }
                .addOnFailureListener { busy = false }
        } finally {
            image.close()
        }
    }

    private fun toBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val rowPadding = plane.rowStride - plane.pixelStride * image.width
        val bmp = Bitmap.createBitmap(
            image.width + rowPadding / plane.pixelStride,
            image.height,
            Bitmap.Config.ARGB_8888
        )
        bmp.copyPixelsFromBuffer(plane.buffer)
        return bmp
    }

    /** Bandingkan versi mini (32x18) dari gambar. Kalau mirip, lewati OCR. */
    private fun hasChanged(bmp: Bitmap): Boolean {
        val small = Bitmap.createScaledBitmap(bmp, 32, 18, true)
        val px = IntArray(32 * 18)
        small.getPixels(px, 0, 32, 0, 0, 32, 18)
        val sig = IntArray(px.size) { i ->
            val c = px[i]
            (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10
        }
        val prev = prevSignature
        if (prev != null) {
            var diff = 0L
            for (i in sig.indices) diff += abs(sig[i] - prev[i])
            if (diff / sig.size < CHANGE_THRESHOLD) return false
        }
        prevSignature = sig
        return true
    }

    private fun handleText(text: String) {
        if (text.length < 3) {
            busy = false
            emptyCount++
            if (emptyCount >= 4) {
                interval = INTERVAL_SLOW
                setOverlay("")
                lastText = ""
            }
            return
        }
        emptyCount = 0
        interval = INTERVAL_FAST
        if (text == lastText) {
            busy = false
            return
        }
        lastText = text

        val cached = cache.get(text)
        if (cached != null) {
            setOverlay(cached)
            busy = false
            return
        }
        translator.translate(text)
            .addOnSuccessListener {
                cache.put(text, it)
                setOverlay(it)
                busy = false
            }
            .addOnFailureListener { busy = false }
    }

    // ---------- Overlay ----------

    private fun createOverlay() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm
        val tv = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(32, 20, 32, 20)
            setBackgroundColor(0xCC000000.toInt())
            visibility = View.GONE
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP }
        wm.addView(tv, lp)
        overlay = tv
    }

    private fun setOverlay(text: String) {
        ui.post {
            val tv = overlay ?: return@post
            tv.text = text
            tv.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            tv.post { overlayHeight = if (text.isEmpty()) 0 else tv.height }
        }
    }

    // ---------- Notifikasi ----------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "TerjemahLive", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(): Notification {
        fun action(act: String, code: Int) = PendingIntent.getService(
            this, code,
            Intent(this, CaptureService::class.java).setAction(act),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("TerjemahLive aktif")
            .setContentText("Menerjemahkan teks game secara langsung")
            .setOngoing(true)
            .addAction(0, "Jeda / Lanjut", action(ACTION_PAUSE, 1))
            .addAction(0, "Berhenti", action(ACTION_STOP, 2))
            .build()
    }

    override fun onDestroy() {
        try { display?.release() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        try { overlay?.let { windowManager?.removeView(it) } } catch (_: Exception) {}
        thread?.quitSafely()
        try { translator.close() } catch (_: Exception) {}
        try { recognizer.close() } catch (_: Exception) {}
        super.onDestroy()
    }
}
