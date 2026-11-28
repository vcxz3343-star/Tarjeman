package com.tarjeman.app

import android.content.Context
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import java.io.File
import java.util.concurrent.Executors

/**
 * Prepares the two offline models:
 *  1. Vosk English speech model (bundled in assets/model-en-us, copied to internal storage once)
 *  2. ML Kit English->Arabic translation model (downloaded once, then works fully offline)
 */
object ModelManager {

    private const val ASSET_DIR = "model-en-us"
    private const val MODEL_VERSION = "1"
    private val io = Executors.newSingleThreadExecutor()

    fun voskModelDir(context: Context): File = File(context.filesDir, "vosk-en")

    private fun markerFile(context: Context) = File(voskModelDir(context), ".ready_v$MODEL_VERSION")

    fun isVoskReady(context: Context) = markerFile(context).exists()

    fun newTranslator(): Translator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.ARABIC)
            .build()
    )

    /** Runs both preparation steps. Callbacks arrive on the main thread. */
    fun prepare(
        context: Context,
        onProgress: (String) -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ) {
        val app = context.applicationContext
        val main = android.os.Handler(android.os.Looper.getMainLooper())

        onProgress("جاري تجهيز نموذج التعرف على الكلام…")
        io.execute {
            try {
                copyVoskModel(app)
            } catch (e: Exception) {
                main.post { onError(e.message ?: "خطأ في نموذج الكلام") }
                return@execute
            }
            main.post {
                onProgress("جاري تجهيز نموذج الترجمة (يحتاج إنترنت في أول مرة فقط)…")
                val translator = newTranslator()
                translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
                    .addOnSuccessListener {
                        translator.close()
                        onDone()
                    }
                    .addOnFailureListener {
                        translator.close()
                        onError("تعذر تنزيل نموذج الترجمة. اتصل بالإنترنت مرة واحدة فقط ثم أعد المحاولة.")
                    }
            }
        }
    }

    private fun copyVoskModel(context: Context) {
        if (isVoskReady(context)) return
        val list = context.assets.list(ASSET_DIR)
        if (list.isNullOrEmpty()) {
            throw IllegalStateException(
                "نموذج الكلام غير موجود داخل التطبيق. شغّل سكربت download_model قبل البناء."
            )
        }
        val target = voskModelDir(context)
        target.deleteRecursively()
        copyAssetDir(context, ASSET_DIR, target)
        markerFile(context).createNewFile()
    }

    private fun copyAssetDir(context: Context, assetPath: String, target: File) {
        val children = context.assets.list(assetPath) ?: emptyArray()
        if (children.isEmpty()) {
            // It's a file
            target.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            return
        }
        target.mkdirs()
        for (child in children) {
            copyAssetDir(context, "$assetPath/$child", File(target, child))
        }
    }
}
