package com.tarjeman.app

import android.app.DownloadManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.concurrent.Executors

/**
 * The offline package = two models:
 *  1. sherpa-onnx speech models (bundled in the APK assets)
 *  2. ML Kit English->Arabic translation model (downloaded once, then works fully offline)
 */
object ModelManager {

    private const val SPEECH_WEIGHT = 30      // % of the bar for unpacking the speech model
    private const val TRANSLATION_MB = 30     // approx. size of the Arabic model, for display

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    /** Progress update: [percent] 0..100, or -1 when the exact amount is unknown. */
    data class Progress(val title: String, val percent: Int, val detail: String)


    private val arabicModel = TranslateRemoteModel.Builder(TranslateLanguage.ARABIC).build()

    fun newTranslator(): Translator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.ARABIC)
            .build()
    )

    /** Reports (speechReady, translationReady) on the main thread. */
    fun checkStatus(context: Context, result: (Boolean, Boolean) -> Unit) {
        val speech = speechModelsPresent(context)
        RemoteModelManager.getInstance().isModelDownloaded(arabicModel)
            .addOnSuccessListener { result(speech, it) }
            .addOnFailureListener { result(speech, false) }
    }

    private fun isOnline(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** Prepares the whole package. All callbacks arrive on the main thread. */
    fun prepare(
        context: Context,
        onProgress: (Progress) -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ) {
        val app = context.applicationContext
        onProgress(Progress("التحقق من نماذج فهم الكلام…", 5, ""))
        io.execute {
            val ok = speechModelsPresent(app)
            main.post {
                if (!ok) {
                    onError("نماذج الكلام غير موجودة داخل التطبيق. نزّل النسخة الصحيحة من التطبيق.")
                } else {
                    onProgress(Progress("نماذج الكلام جاهزة ✓", SPEECH_WEIGHT, ""))
                    downloadTranslation(app, onProgress, onDone, onError)
                }
            }
        }
    }

    /** Speech models ship inside the APK (assets/asr, assets/lid, assets/punct). */
    fun speechModelsPresent(context: Context): Boolean = try {
        val a = context.assets
        listOf("asr" to "encoder.onnx", "asr" to "tokens.txt", "lid" to "encoder.onnx")
            .all { (dir, f) -> a.list(dir)?.contains(f) == true }
    } catch (_: Exception) { false }

    private fun downloadTranslation(
        app: Context,
        onProgress: (Progress) -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ) {
        RemoteModelManager.getInstance().isModelDownloaded(arabicModel).addOnCompleteListener { check ->
            if (check.isSuccessful && check.result == true) {
                onProgress(Progress("الحزمة جاهزة", 100, ""))
                onDone()
                return@addOnCompleteListener
            }
            if (!isOnline(app)) {
                onError("لا يوجد اتصال بالإنترنت. اتصل بالإنترنت هذه المرة فقط لتنزيل نموذج الترجمة (حوالي $TRANSLATION_MB MB).")
                return@addOnCompleteListener
            }

            onProgress(Progress("تنزيل نموذج الترجمة العربية…", SPEECH_WEIGHT, "جاري البدء…"))
            var finished = false
            val poller = object : Runnable {
                override fun run() {
                    if (finished) return
                    val (done, total) = queryDownload(app)
                    if (total > 0) {
                        val pct = SPEECH_WEIGHT + (done * (100 - SPEECH_WEIGHT) / total).toInt()
                        onProgress(Progress("تنزيل نموذج الترجمة العربية…", pct.coerceAtMost(99), "${mb(done)} / ${mb(total)} MB"))
                    } else {
                        onProgress(Progress("تنزيل نموذج الترجمة العربية…", -1, "حوالي $TRANSLATION_MB MB"))
                    }
                    main.postDelayed(this, 300)
                }
            }
            main.post(poller)

            val translator = newTranslator()
            translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
                .addOnSuccessListener {
                    finished = true
                    translator.close()
                    onProgress(Progress("الحزمة جاهزة", 100, ""))
                    onDone()
                }
                .addOnFailureListener {
                    finished = true
                    translator.close()
                    onError("انقطع التنزيل. تأكد من الإنترنت ثم اضغط «تنزيل الحزمة» مرة أخرى.")
                }
        }
    }

    /** ML Kit downloads through the system DownloadManager; read the bytes of our app's running download. */
    private fun queryDownload(context: Context): Pair<Long, Long> {
        return try {
            val dm = context.getSystemService(DownloadManager::class.java)
            val q = DownloadManager.Query().setFilterByStatus(
                DownloadManager.STATUS_RUNNING or DownloadManager.STATUS_PENDING or DownloadManager.STATUS_PAUSED
            )
            dm.query(q)?.use { c ->
                if (c.moveToFirst()) {
                    val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                    val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                    return done to total
                }
            }
            0L to 0L
        } catch (_: Exception) {
            0L to 0L
        }
    }

    private fun mb(bytes: Long) = String.format(java.util.Locale.US, "%.1f", bytes / 1048576.0)
}
