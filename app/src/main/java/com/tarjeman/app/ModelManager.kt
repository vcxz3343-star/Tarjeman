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
import java.io.File
import java.util.concurrent.Executors

/**
 * The offline package = two models:
 *  1. Vosk English speech model (bundled in assets/model-en-us, unpacked to internal storage once)
 *  2. ML Kit English->Arabic translation model (downloaded once, then works fully offline)
 */
object ModelManager {

    private const val ASSET_DIR = "model-en-us"
    private const val MODEL_VERSION = "1"
    private const val SPEECH_WEIGHT = 30      // % of the bar for unpacking the speech model
    private const val TRANSLATION_MB = 30     // approx. size of the Arabic model, for display

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    /** Progress update: [percent] 0..100, or -1 when the exact amount is unknown. */
    data class Progress(val title: String, val percent: Int, val detail: String)

    fun voskModelDir(context: Context): File = File(context.filesDir, "vosk-en")
    private fun markerFile(context: Context) = File(voskModelDir(context), ".ready_v$MODEL_VERSION")
    fun isVoskReady(context: Context) = markerFile(context).exists()

    private val arabicModel = TranslateRemoteModel.Builder(TranslateLanguage.ARABIC).build()

    fun newTranslator(): Translator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.ARABIC)
            .build()
    )

    /** Reports (speechReady, translationReady) on the main thread. */
    fun checkStatus(context: Context, result: (Boolean, Boolean) -> Unit) {
        val speech = isVoskReady(context)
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
        io.execute {
            try {
                copyVoskModel(app) { done, total ->
                    val pct = if (total > 0) (done * SPEECH_WEIGHT / total).toInt() else 0
                    main.post {
                        onProgress(Progress("تجهيز نموذج فهم الكلام الإنجليزي…", pct, "${mb(done)} / ${mb(total)} MB"))
                    }
                }
            } catch (e: Exception) {
                main.post { onError(e.message ?: "خطأ في نموذج الكلام") }
                return@execute
            }
            main.post { downloadTranslation(app, onProgress, onDone, onError) }
        }
    }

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

    // ------------------------------------------------------------------
    // Speech model unpacking
    // ------------------------------------------------------------------

    private fun copyVoskModel(context: Context, progress: (Long, Long) -> Unit) {
        if (isVoskReady(context)) return
        val list = context.assets.list(ASSET_DIR)
        if (list.isNullOrEmpty()) {
            throw IllegalStateException("نموذج الكلام غير موجود داخل التطبيق.")
        }
        val files = mutableListOf<String>()
        collectFiles(context, ASSET_DIR, files)
        val total = files.sumOf { assetSize(context, it) }

        val target = voskModelDir(context)
        target.deleteRecursively()
        var done = 0L
        var lastReport = 0L
        val buf = ByteArray(256 * 1024)
        for (path in files) {
            val out = File(target, path.removePrefix("$ASSET_DIR/"))
            out.parentFile?.mkdirs()
            context.assets.open(path).use { input ->
                out.outputStream().use { output ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        if (done - lastReport > 512 * 1024) {
                            lastReport = done
                            progress(done, total)
                        }
                    }
                }
            }
        }
        progress(total, total)
        markerFile(context).createNewFile()
    }

    private fun collectFiles(context: Context, path: String, out: MutableList<String>) {
        val children = context.assets.list(path) ?: emptyArray()
        if (children.isEmpty()) out += path
        else children.forEach { collectFiles(context, "$path/$it", out) }
    }

    private fun assetSize(context: Context, path: String): Long = try {
        context.assets.openFd(path).use { it.length }
    } catch (_: Exception) {
        // Compressed asset: count its bytes
        context.assets.open(path).use { input ->
            var n = 0L
            val b = ByteArray(64 * 1024)
            while (true) { val r = input.read(b); if (r < 0) break; n += r }
            n
        }
    }
}
