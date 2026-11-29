package com.tarjeman.app

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import com.google.mlkit.nl.translate.Translator

/**
 * Subtitle window + translation logic.
 * Each spoken sentence has an id; a new id always starts a NEW line, the previous
 * sentence moves up (dimmed) and is never mixed with the new one.
 */
class CaptionOverlay(
    private val context: Context,
    private val wm: WindowManager,
    private val translator: Translator,
) {
    private class Line(val id: Int) {
        var english = ""
        var arabic = ""
        var final = false
        var speaker = -1
        var seq = 0          // newest partial request
        var applied = 0      // newest partial shown
        var pending: String? = null
        var inFlight = false

        // Instant mode: finished chunks of a long sentence are translated once and frozen,
        // only the last few words are re-translated -> fast and the text stops jumping.
        val frozenEnglish = mutableListOf<String>()   // words already frozen
        val frozenArabic = mutableListOf<String?>()   // translation per frozen chunk (null = pending)
        var tailArabic = ""

        fun liveArabic(): String {
            val head = frozenArabic.takeWhile { it != null }.joinToString(" ")
            return listOf(head, tailArabic).filter { it.isNotBlank() }.joinToString(" ")
        }
    }

    companion object {
        private const val CHUNK_WORDS = 6        // freeze every ~6 stable words
        private const val UNSTABLE_TAIL = 2      // last words the recognizer may still change
        private const val MAX_CHARS = 110        // keep the live line short and readable
    }

    private val main = Handler(Looper.getMainLooper())
    private val container = LinearLayout(context)
    private val prevView = CaptionTextView(context)
    private val curView = CaptionTextView(context)
    private val params: WindowManager.LayoutParams

    private var previous: Line? = null
    private var current: Line? = null
    private val hide = Runnable {
        container.visibility = View.GONE
        previous = null
    }

    init {
        container.orientation = LinearLayout.VERTICAL
        container.gravity = Gravity.CENTER_HORIZONTAL
        for (v in listOf(prevView, curView)) {
            v.gravity = Gravity.CENTER
            v.textDirection = View.TEXT_DIRECTION_RTL
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(2)
            container.addView(v, lp)
        }
        prevView.maxLines = 3
        curView.maxLines = 4
        container.visibility = View.GONE

        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            alpha = 0.8f  // Android 12+: touches pass through only if opacity <= 0.8
        }
        wm.addView(container, params)
        applyStyle()
    }

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics
    ).toInt()

    // ------------------------------------------------------------------
    // Events from the speech engine (main thread)
    // ------------------------------------------------------------------

    fun onPartial(id: Int, english: String, speaker: Int) {
        val line = lineFor(id) ?: return
        if (line.final) return
        if (speaker != line.speaker) { line.speaker = speaker; if (line.arabic.isNotBlank()) render() }
        line.english = english

        if (Prefs.instant(context)) {
            val words = english.split(Regex("\\s+")).filter { it.isNotBlank() }
            // recognizer revised already-frozen words -> start over
            val fz = line.frozenEnglish
            if (words.size < fz.size || !words.subList(0, fz.size).zip(fz).all { (a, b) -> a.equals(b, true) }) {
                fz.clear(); line.frozenArabic.clear()
            }
            // freeze the next stable chunk
            while (words.size - UNSTABLE_TAIL - fz.size >= CHUNK_WORDS) {
                val chunk = words.subList(fz.size, fz.size + CHUNK_WORDS)
                fz.addAll(chunk)
                val slot = line.frozenArabic.size
                line.frozenArabic.add(null)
                translator.translate(chunk.joinToString(" ")).addOnSuccessListener { ar ->
                    if (slot < line.frozenArabic.size && !line.final) {
                        line.frozenArabic[slot] = ar
                        line.arabic = line.liveArabic()
                        render()
                    }
                }
            }
            val tail = words.drop(fz.size).joinToString(" ")
            line.pending = tail
        } else {
            line.pending = english
        }
        if (!line.inFlight) translatePartial(line)
    }

    fun onFinal(id: Int, english: String, speaker: Int) {
        val line = lineFor(id) ?: return
        line.english = english
        line.speaker = speaker
        line.final = true
        line.pending = null
        translator.translate(english).addOnSuccessListener { arabic ->
            line.arabic = arabic
            render()
        }
    }

    fun onDrop(id: Int) {
        if (current?.id == id) {
            current = null
            render()
        }
    }

    /** Returns the line for this sentence; a new id pushes the current line up. */
    private fun lineFor(id: Int): Line? {
        current?.let { if (it.id == id) return it }
        previous?.let { if (it.id == id) return it }   // late final for the older sentence
        if ((current?.id ?: 0) > id) return null         // stale
        val cur = current
        if (cur != null && cur.arabic.isNotBlank()) previous = cur
        current = Line(id)
        return current
    }

    private fun translatePartial(line: Line) {
        val english = line.pending ?: return
        line.pending = null
        if (english.isBlank()) {
            line.tailArabic = ""
            line.arabic = line.liveArabic()
            render()
            return
        }
        line.inFlight = true
        val seq = ++line.seq
        translator.translate(english).addOnCompleteListener { t ->
            line.inFlight = false
            if (t.isSuccessful && !line.final && seq > line.applied) {
                line.applied = seq
                if (Prefs.instant(context)) {
                    line.tailArabic = t.result
                    line.arabic = line.liveArabic()
                } else {
                    line.arabic = t.result
                }
                render()
            }
            if (line.pending != null && !line.final) translatePartial(line)
        }
    }

    /** Long live text: show the newest part only, cut at a word boundary. */
    private fun trimForDisplay(text: String, isFinal: Boolean): String {
        if (isFinal || text.length <= MAX_CHARS) return text
        val cut = text.substring(text.length - MAX_CHARS)
        val sp = cut.indexOf(' ')
        return "… " + if (sp in 0..20) cut.substring(sp + 1) else cut
    }

    // ------------------------------------------------------------------
    // Drawing
    // ------------------------------------------------------------------

    private fun render() {
        val showOriginal = Prefs.showOriginal(context)
        val cur = current?.takeIf { it.arabic.isNotBlank() }
        val prev = previous?.takeIf { Prefs.lines(context) >= 2 && it.arabic.isNotBlank() }

        setLine(curView, cur, showOriginal)
        setLine(prevView, prev, showOriginal)

        if (cur == null && prev == null) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE
        main.removeCallbacks(hide)
        main.postDelayed(hide, Prefs.hideDelayMs(context))
    }

    private fun setLine(v: CaptionTextView, line: Line?, showOriginal: Boolean) {
        if (line == null) {
            v.visibility = View.GONE
            return
        }
        val color = Prefs.speakerColor(context, line.speaker)
        v.fillColor = if (v === prevView)
            Color.argb(175, Color.red(color), Color.green(color), Color.blue(color)) else color
        val sb = SpannableStringBuilder(trimForDisplay(line.arabic, line.final))
        if (showOriginal && line.english.isNotBlank()) {
            val start = sb.length
            sb.append("\n").append(line.english)
            sb.setSpan(RelativeSizeSpan(0.68f), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        v.text = sb
        v.visibility = View.VISIBLE
    }

    fun applyStyle() {
        val size = Prefs.textSize(context).toFloat()
        val color = Prefs.textColor(context)
        val outline = Prefs.outlineColor(context)
        val bg = Prefs.background(context)
        val typeface = if (Prefs.bold(context)) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

        for (v in listOf(curView, prevView)) {
            v.typeface = typeface
            v.outlineColor = outline
            v.setPadding(dp(12), dp(3), dp(12), dp(3))
            v.background = when (bg) {
                "shadow" -> GradientDrawable().apply {
                    setColor(Color.argb(110, 0, 0, 0)); cornerRadius = dp(8).toFloat()
                }
                "solid" -> GradientDrawable().apply {
                    setColor(Color.argb(225, 0, 0, 0)); cornerRadius = dp(8).toFloat()
                }
                else -> null
            }
        }
        curView.setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        curView.fillColor = color
        prevView.setTextSize(TypedValue.COMPLEX_UNIT_SP, size * 0.85f)
        // previous sentence: same colour, faded
        prevView.fillColor = Color.argb(
            170, Color.red(color), Color.green(color), Color.blue(color)
        )

        val landscape = context.resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val pct = if (landscape) Prefs.position(context) / 2 else Prefs.position(context)
        params.y = context.resources.displayMetrics.heightPixels * pct / 100 + dp(8)
        runCatching { wm.updateViewLayout(container, params) }
        render()
    }

    fun clear() {
        previous = null
        current = null
        render()
    }

    fun destroy() {
        main.removeCallbacksAndMessages(null)
        runCatching { wm.removeView(container) }
    }
}
