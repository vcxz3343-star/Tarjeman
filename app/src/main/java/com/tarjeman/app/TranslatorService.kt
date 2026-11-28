package com.tarjeman.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.content.IntentCompat
import com.google.mlkit.nl.translate.Translator
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import kotlin.math.max

/**
 * Runs while translation is enabled from the app:
 *  - captures the audio other apps are playing (YouTube, Facebook, ...)
 *  - recognises English speech offline (Vosk), translates offline to Arabic (ML Kit)
 *  - draws the Arabic text like built-in movie subtitles: outlined text, no box,
 *    touches pass through, and it disappears by itself when nobody is speaking.
 */
class TranslatorService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "com.tarjeman.app.STOP"
        const val ACTION_STYLE = "com.tarjeman.app.STYLE"
        private const val CHANNEL_ID = "tarjeman"
        private const val NOTIF_ID = 7
        private const val SAMPLE_RATE = 16000
        private const val HIDE_AFTER_MS = 2500L
        private const val MAX_PARTIAL_WORDS = 14
        private const val MAX_FINAL_WORDS = 20

        @Volatile
        var isRunning = false
            private set
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager

    private var caption: CaptionTextView? = null
    private var captionParams: WindowManager.LayoutParams? = null

    private var projection: MediaProjection? = null
    @Volatile private var model: Model? = null
    private var translator: Translator? = null

    @Volatile private var listening = false
    private var captureThread: Thread? = null

    // ---- caption state (main thread only) ----
    private var pendingPartial: String? = null
    private var partialInFlight = false
    private var partialSeq = 0
    private var partialApplied = 0
    private var partialBarrier = 0
    private val hideCaption = Runnable { caption?.visibility = View.GONE }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STYLE -> {
                applyStyle()
                return START_NOT_STICKY
            }
        }
        if (projection != null) return START_NOT_STICKY

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = intent?.let { IntentCompat.getParcelableExtra(it, EXTRA_DATA, Intent::class.java) }
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        // Must be in the foreground (type mediaProjection) BEFORE obtaining the projection.
        startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        isRunning = true

        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = mpm.getMediaProjection(resultCode, data)?.also {
            it.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    main.post { stopSelf() }
                }
            }, main)
        }
        if (projection == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        wm = getSystemService(WindowManager::class.java)
        translator = ModelManager.newTranslator()
        addCaptionView()
        loadModelAndStart()
        return START_NOT_STICKY
    }

    private fun loadModelAndStart() {
        Thread {
            try {
                val m = Model(ModelManager.voskModelDir(this).absolutePath)
                main.post {
                    model = m
                    startListening()
                }
            } catch (e: Exception) {
                main.post {
                    toast("تعذر تحميل نموذج الكلام. افتح التطبيق وأعد التفعيل.")
                    stopSelf()
                }
            }
        }.apply { name = "vosk-load" }.start()
    }

    // ------------------------------------------------------------------
    // Audio capture + recognition (runs continuously while enabled)
    // ------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun startListening() {
        val mp = projection ?: return
        val m = model ?: return

        val config = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )

        val record = try {
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(max(minBuf, SAMPLE_RATE))
                .setAudioPlaybackCaptureConfig(config)
                .build()
        } catch (e: Exception) {
            toast("تعذر التقاط الصوت: ${e.message}")
            stopSelf()
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            toast("تعذر التقاط الصوت على هذا الجهاز")
            stopSelf()
            return
        }

        listening = true
        captureThread = Thread {
            val recognizer = Recognizer(m, SAMPLE_RATE.toFloat())
            val buffer = ByteArray(3200) // 100 ms -> low latency
            var lastPartial = ""
            try {
                record.startRecording()
                while (listening) {
                    val n = record.read(buffer, 0, buffer.size)
                    if (n <= 0) continue
                    if (recognizer.acceptWaveForm(buffer, n)) {
                        val text = JSONObject(recognizer.result).optString("text")
                        lastPartial = ""
                        if (text.isNotBlank()) main.post { onFinalText(text) }
                    } else {
                        val partial = JSONObject(recognizer.partialResult).optString("partial")
                        if (partial != lastPartial) {
                            lastPartial = partial
                            if (partial.isNotBlank()) main.post { onPartialText(partial) }
                        }
                    }
                }
            } catch (e: Exception) {
                main.post { toast("توقف الالتقاط: ${e.message}") }
            } finally {
                try { record.stop() } catch (_: Exception) {}
                record.release()
                recognizer.close()
            }
        }.apply { name = "capture"; priority = Thread.MAX_PRIORITY; start() }
    }

    // ------------------------------------------------------------------
    // Translation -> caption
    // ------------------------------------------------------------------

    private fun lastWords(text: String, n: Int): String {
        val words = text.trim().split(Regex("\\s+"))
        return if (words.size <= n) text else words.takeLast(n).joinToString(" ")
    }

    private fun onPartialText(english: String) {
        pendingPartial = lastWords(english, MAX_PARTIAL_WORDS)
        if (!partialInFlight) translateNextPartial()
    }

    /** One partial translation at a time; the newest text always wins. */
    private fun translateNextPartial() {
        val english = pendingPartial ?: return
        val t = translator ?: return
        pendingPartial = null
        partialInFlight = true
        val seq = ++partialSeq
        t.translate(english).addOnCompleteListener { task ->
            partialInFlight = false
            if (task.isSuccessful && seq > partialApplied && seq > partialBarrier) {
                partialApplied = seq
                showCaption(task.result)
            }
            if (pendingPartial != null) translateNextPartial()
        }
    }

    private fun onFinalText(english: String) {
        val t = translator ?: return
        partialBarrier = partialSeq   // drop partials of the sentence that just ended
        pendingPartial = null
        t.translate(lastWords(english, MAX_FINAL_WORDS)).addOnSuccessListener { arabic ->
            showCaption(arabic)
        }
    }

    private fun showCaption(text: String) {
        val v = caption ?: return
        if (text.isBlank()) return
        v.text = text
        v.visibility = View.VISIBLE
        main.removeCallbacks(hideCaption)
        main.postDelayed(hideCaption, HIDE_AFTER_MS)
    }

    // ------------------------------------------------------------------
    // Caption window
    // ------------------------------------------------------------------

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun addCaptionView() {
        val v = CaptionTextView(this).apply {
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            textDirection = View.TEXT_DIRECTION_RTL
            maxLines = 2
            setPadding(dp(20), dp(4), dp(20), dp(4))
            visibility = View.GONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            // Android 12+: touches pass through an overlay only if its opacity is <= 0.8
            alpha = 0.8f
        }
        wm.addView(v, params)
        caption = v
        captionParams = params
        applyStyle()
    }

    /** Applies size/position chosen in the app; in landscape (full-screen video) the caption sits lower. */
    private fun applyStyle() {
        val v = caption ?: return
        val p = captionParams ?: return
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, Prefs.textSize(this).toFloat())
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val percent = if (landscape) Prefs.bottomPercent(this) / 2 else Prefs.bottomPercent(this)
        p.y = resources.displayMetrics.heightPixels * percent / 100 + dp(8)
        runCatching { wm.updateViewLayout(v, p) }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyStyle()
    }

    // ------------------------------------------------------------------
    // Notification / lifecycle
    // ------------------------------------------------------------------

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "ترجمان", NotificationManager.IMPORTANCE_LOW)
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, TranslatorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("الترجمة مفعّلة")
            .setContentText("تظهر الترجمة العربية تلقائياً أسفل أي فيديو")
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, "إيقاف", stopIntent).build())
            .setOngoing(true)
            .build()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        listening = false
        captureThread?.join(500)
        main.removeCallbacksAndMessages(null)
        caption?.let { runCatching { wm.removeView(it) } }
        caption = null
        projection?.stop()
        projection = null
        translator?.close()
        model?.close()
        isRunning = false
        super.onDestroy()
    }
}
