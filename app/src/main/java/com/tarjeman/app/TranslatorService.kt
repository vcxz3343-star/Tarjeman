package com.tarjeman.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.google.mlkit.nl.translate.Translator
import kotlin.math.max

/**
 * Runs while translation is enabled from the app. Owns the MediaProjection and wires:
 * audio -> SpeechEngine -> CaptionOverlay, and (optionally) ScreenTranslator.
 */
class TranslatorService : Service(), SpeechEngine.Listener,
    SharedPreferences.OnSharedPreferenceChangeListener {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "com.tarjeman.app.STOP"
        const val ACTION_OCR = "com.tarjeman.app.OCR"
        private const val CHANNEL_ID = "tarjeman"
        private const val NOTIF_ID = 7

        @Volatile
        var isRunning = false
            private set
    }

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var translator: Translator? = null
    private var captions: CaptionOverlay? = null
    private var screen: ScreenTranslator? = null
    private var engine: SpeechEngine? = null
    @Volatile private var destroyed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_OCR -> {
                val sc = screen
                if (sc != null && Prefs.ocrEnabled(this)) sc.translateScreen(700)
                else toast("فعّل «ترجمة نص الشاشة» من الإعدادات")
                return START_NOT_STICKY
            }
        }
        if (projection != null) return START_NOT_STICKY

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = intent?.let { IntentCompat.getParcelableExtra(it, EXTRA_DATA, Intent::class.java) }
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        // Must be foreground (type mediaProjection) BEFORE obtaining the projection.
        startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        isRunning = true

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = mpm.getMediaProjection(resultCode, data)
        if (mp == null) { stopSelf(); return START_NOT_STICKY }
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { main.post { stopSelf() } }
        }, main)
        projection = mp

        val wm = getSystemService(android.view.WindowManager::class.java)
        val t = ModelManager.newTranslator()
        translator = t
        // warm up: the first translation loads the model; do it now, not on the first sentence
        t.translate("Hello, how are you?")
        captions = CaptionOverlay(this, wm, t)
        // The capture display must be created once per projection (Android 14 rule), so always create it.
        screen = runCatching { ScreenTranslator(this, wm, mp, t) }.getOrNull()
        screen?.setButtonVisible(Prefs.ocrEnabled(this) && Prefs.ocrButton(this))

        Prefs.sp(this).registerOnSharedPreferenceChangeListener(this)
        startEngine()
        return START_NOT_STICKY
    }

    // ------------------------------------------------------------------
    // Speech
    // ------------------------------------------------------------------

    private fun startEngine() {
        Thread {
            try {
                SpeechEngine.load(this)
            } catch (e: Throwable) {
                main.post { toast("تعذر تحميل نموذج الكلام: ${e.message}"); stopSelf() }
                return@Thread
            }
            main.post {
                if (destroyed) return@post
                val record = buildAudioRecord() ?: return@post
                engine = SpeechEngine(this, this).also { it.start(record) }
            }
        }.apply { name = "model-load" }.start()
    }

    private fun restartEngine() {
        engine?.shutdown()
        engine = null
        captions?.clear()
        startEngine()
    }

    @SuppressLint("MissingPermission")
    private fun buildAudioRecord(): AudioRecord? {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) { toast("إذن الصوت غير مفعّل"); return null }

        val rate = SpeechEngine.SAMPLE_RATE
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val bufSize = max(
            AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT),
            rate * 2
        )
        val record = try {
            val b = AudioRecord.Builder().setAudioFormat(format).setBufferSizeInBytes(bufSize)
            if (Prefs.audioSource(this) == "mic") {
                b.setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            } else {
                val mp = projection ?: return null
                b.setAudioPlaybackCaptureConfig(
                    AudioPlaybackCaptureConfiguration.Builder(mp)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build()
                )
            }
            b.build()
        } catch (e: Exception) {
            toast("تعذر التقاط الصوت: ${e.message}")
            return null
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            toast("تعذر التقاط الصوت. جرّب «الميكروفون» من الإعدادات.")
            return null
        }
        return record
    }

    override fun onPartial(id: Int, english: String, speaker: Int) { main.post { captions?.onPartial(id, english, speaker) } }
    override fun onFinal(id: Int, english: String, speaker: Int) { main.post { captions?.onFinal(id, english, speaker) } }
    override fun onDrop(id: Int) { main.post { captions?.onDrop(id) } }

    // ------------------------------------------------------------------
    // Live settings
    // ------------------------------------------------------------------

    override fun onSharedPreferenceChanged(sp: SharedPreferences?, key: String?) {
        when (key) {
            Prefs.AUDIO_SOURCE, Prefs.SPEED_MODE, Prefs.SPEAKER_COLORS -> restartEngine()
            Prefs.OCR_ENABLED, Prefs.OCR_BUTTON -> {
                screen?.setButtonVisible(Prefs.ocrEnabled(this) && Prefs.ocrButton(this))
                if (!Prefs.ocrEnabled(this)) screen?.clearLabels()
            }
            else -> captions?.applyStyle()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        captions?.applyStyle()
        screen?.onConfigurationChanged()
    }

    // ------------------------------------------------------------------
    // Notification / lifecycle
    // ------------------------------------------------------------------

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "ترجمان", NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, TranslatorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        // An activity collapses the notification shade before the screen is captured.
        val ocr = PendingIntent.getActivity(
            this, 3, Intent(this, OcrTriggerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
            PendingIntent.FLAG_IMMUTABLE
        )
        val open = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("الترجمة مفعّلة")
            .setContentText("تظهر الترجمة العربية تلقائياً أسفل أي فيديو")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "ترجمة الشاشة", ocr).build())
            .addAction(Notification.Action.Builder(null, "إيقاف", stop).build())
            .setOngoing(true)
            .build()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    override fun onDestroy() {
        destroyed = true
        Prefs.sp(this).unregisterOnSharedPreferenceChangeListener(this)
        engine?.shutdown()
        engine = null
        main.removeCallbacksAndMessages(null)
        captions?.destroy()
        screen?.destroy()
        projection?.stop()
        projection = null
        translator?.close()
        isRunning = false
        super.onDestroy()
    }
}
