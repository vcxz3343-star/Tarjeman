package com.tarjeman.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.math.abs

/**
 * On-screen text translation:
 *  capture the screen once (MediaProjection) -> ML Kit OCR (offline) -> translate each English
 *  block -> draw an Arabic label exactly over the English text, coloured like the original
 *  background. Any touch on the screen removes the labels.
 */
class ScreenTranslator(
    private val context: Context,
    private val wm: WindowManager,
    projection: MediaProjection,
    private val translator: Translator,
) {
    private val main = Handler(Looper.getMainLooper())
    private val bgThread = HandlerThread("screen-capture").apply { start() }
    private val bg = Handler(bgThread.looper)
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private var width = 0
    private var height = 0
    private var dpi = 0
    private var reader: ImageReader
    private val display: VirtualDisplay

    private val labels = mutableListOf<View>()
    private var touchWatcher: View? = null
    private var button: TextView? = null
    private var buttonParams: WindowManager.LayoutParams? = null
    private var busy = false

    init {
        readMetrics()
        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        // Created with no surface: nothing is rendered until a capture is requested (saves battery).
        display = projection.createVirtualDisplay(
            "tarjeman-screen", width, height, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, null
        )
    }

    private fun readMetrics() {
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            width = b.width(); height = b.height()
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m)
            width = m.widthPixels; height = m.heightPixels
        }
        dpi = context.resources.displayMetrics.densityDpi
    }

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics
    ).toInt()

    /** Screen rotated: resize the capture surface. */
    fun onConfigurationChanged() {
        clearLabels()
        val oldW = width
        readMetrics()
        if (width != oldW) {
            reader.close()
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            display.resize(width, height, dpi)
        }
    }

    // ------------------------------------------------------------------
    // Floating trigger button (optional, from settings)
    // ------------------------------------------------------------------

    @SuppressLint("ClickableViewAccessibility")
    fun setButtonVisible(visible: Boolean) {
        if (!visible) {
            button?.let { runCatching { wm.removeView(it) } }
            button = null
            return
        }
        if (button != null) return
        val b = TextView(context).apply {
            text = "ع"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#1E5EFF"))
                setStroke(dp(2), Color.WHITE)
            }
            alpha = 0.75f
        }
        val size = dp(40)
        val p = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = context.resources.displayMetrics.widthPixels - size - dp(4)
            y = context.resources.displayMetrics.heightPixels / 4
        }
        var sx = 0; var sy = 0; var tx = 0f; var ty = 0f; var moved = false
        b.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = p.x; sy = p.y; tx = e.rawX; ty = e.rawY; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - tx).toInt(); val dy = (e.rawY - ty).toInt()
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) moved = true
                    if (moved) { p.x = sx + dx; p.y = sy + dy; runCatching { wm.updateViewLayout(b, p) } }
                }
                MotionEvent.ACTION_UP -> if (!moved) {
                    if (labels.isNotEmpty()) clearLabels() else translateScreen()
                }
            }
            true
        }
        wm.addView(b, p)
        button = b
        buttonParams = p
    }

    // ------------------------------------------------------------------
    // Capture + OCR + translate
    // ------------------------------------------------------------------

    fun translateScreen(delayMs: Long = 250) {
        if (busy) return
        busy = true
        clearLabels()
        button?.alpha = 0.3f
        main.postDelayed({ capture() }, delayMs)
    }

    private fun capture() {
        var done = false
        val r = reader
        r.setOnImageAvailableListener({ ir ->
            if (done) return@setOnImageAvailableListener
            val img = runCatching { ir.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            done = true
            display.surface = null
            val bmp = try {
                val plane = img.planes[0]
                val rowPadding = plane.rowStride - plane.pixelStride * img.width
                val full = Bitmap.createBitmap(
                    img.width + rowPadding / plane.pixelStride, img.height, Bitmap.Config.ARGB_8888
                )
                full.copyPixelsFromBuffer(plane.buffer)
                if (rowPadding == 0) full else Bitmap.createBitmap(full, 0, 0, img.width, img.height)
            } catch (e: Exception) {
                null
            } finally {
                img.close()
            }
            main.post { if (bmp != null) recognize(bmp) else finish("تعذر التقاط الشاشة") }
        }, bg)
        display.surface = r.surface
        main.postDelayed({
            if (!done) {
                done = true
                display.surface = null
                finish("تعذر التقاط الشاشة")
            }
        }, 2500)
    }

    private fun recognize(bmp: Bitmap) {
        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { result ->
                val skip = buttonRect()
                val blocks = result.textBlocks.filter { b ->
                    val box = b.boundingBox ?: return@filter false
                    val letters = b.text.count { it in 'a'..'z' || it in 'A'..'Z' }
                    letters >= 2 && box.width() > dp(12) && box.height() > dp(8) &&
                        (skip == null || !Rect.intersects(skip, box))
                }
                if (blocks.isEmpty()) {
                    finish("لا يوجد نص إنجليزي على الشاشة")
                    return@addOnSuccessListener
                }
                var remaining = blocks.size
                for (b in blocks) {
                    val box = b.boundingBox!!
                    val english = b.lines.joinToString(" ") { it.text }
                    val colors = sampleColors(bmp, box)
                    translator.translate(english)
                        .addOnSuccessListener { arabic -> addLabel(box, arabic, colors) }
                        .addOnCompleteListener {
                            remaining--
                            if (remaining == 0) { finish(null); addTouchWatcher() }
                        }
                }
            }
            .addOnFailureListener { finish("تعذرت قراءة النص") }
    }

    private fun finish(message: String?) {
        busy = false
        button?.alpha = 0.75f
        if (message != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    private fun buttonRect(): Rect? {
        val p = buttonParams ?: return null
        if (button == null) return null
        return Rect(p.x, p.y, p.x + p.width, p.y + p.height)
    }

    /** Background colour around the text + a readable text colour. */
    private fun sampleColors(bmp: Bitmap, box: Rect): Pair<Int, Int> {
        return when (Prefs.ocrStyle(context)) {
            "dark" -> Pair(Color.parseColor("#F0202124"), Color.WHITE)
            "light" -> Pair(Color.parseColor("#F5FFFFFF"), Color.BLACK)
            else -> {
                var r = 0L; var g = 0L; var b = 0L; var n = 0
                val pts = listOf(
                    box.left - 3 to box.top - 3, box.right + 3 to box.top - 3,
                    box.left - 3 to box.bottom + 3, box.right + 3 to box.bottom + 3,
                    box.centerX() to box.top - 3, box.centerX() to box.bottom + 3,
                    box.left - 3 to box.centerY(), box.right + 3 to box.centerY(),
                )
                for ((x, y) in pts) {
                    if (x < 0 || y < 0 || x >= bmp.width || y >= bmp.height) continue
                    val c = bmp.getPixel(x, y)
                    r += Color.red(c); g += Color.green(c); b += Color.blue(c); n++
                }
                if (n == 0) return Pair(Color.parseColor("#F0202124"), Color.WHITE)
                val bgc = Color.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
                val lum = (0.299 * Color.red(bgc) + 0.587 * Color.green(bgc) + 0.114 * Color.blue(bgc)) / 255
                Pair(bgc, if (lum > 0.55) Color.BLACK else Color.WHITE)
            }
        }
    }

    private fun overlayParams(x: Int, y: Int, w: Int, h: Int, touchable: Boolean) =
        WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                (if (touchable) WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x; this.y = y
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
        }

    private fun addLabel(box: Rect, arabic: String, colors: Pair<Int, Int>) {
        val pad = dp(2)
        val tv = TextView(context).apply {
            text = arabic
            setTextColor(colors.second)
            gravity = Gravity.CENTER
            textDirection = View.TEXT_DIRECTION_RTL
            typeface = Typeface.DEFAULT_BOLD
            setPadding(pad, 0, pad, 0)
            includeFontPadding = false
            background = GradientDrawable().apply {
                setColor(colors.first)
                cornerRadius = dp(3).toFloat()
            }
            // shrink/grow the Arabic text to fill the original English area
            setAutoSizeTextTypeUniformWithConfiguration(7, 40, 1, TypedValue.COMPLEX_UNIT_SP)
        }
        val p = overlayParams(box.left - pad, box.top - pad, box.width() + pad * 2, box.height() + pad * 2, false)
        runCatching { wm.addView(tv, p); labels += tv }
    }

    /** Tiny invisible window that is told about any touch on the screen -> remove labels. */
    @SuppressLint("ClickableViewAccessibility")
    private fun addTouchWatcher() {
        if (labels.isEmpty() || touchWatcher != null) return
        val v = View(context)
        v.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_OUTSIDE) clearLabels()
            false
        }
        runCatching { wm.addView(v, overlayParams(0, 0, 1, 1, true)); touchWatcher = v }
    }

    fun clearLabels() {
        labels.forEach { runCatching { wm.removeView(it) } }
        labels.clear()
        touchWatcher?.let { runCatching { wm.removeView(it) } }
        touchWatcher = null
    }

    fun destroy() {
        clearLabels()
        setButtonVisible(false)
        main.removeCallbacksAndMessages(null)
        runCatching { display.release() }
        runCatching { reader.close() }
        recognizer.close()
        bgThread.quitSafely()
    }
}
