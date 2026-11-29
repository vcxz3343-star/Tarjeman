package com.tarjeman.app

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import androidx.preference.PreferenceManager

/** All user settings (edited in SettingsActivity, read everywhere). */
object Prefs {

    // keys
    const val AUDIO_SOURCE = "audio_source"          // "playback" | "mic"
    const val ENGLISH_ONLY = "english_only"
    const val SPEED_MODE = "speed_mode"              // "fast" | "balanced" | "accurate"
    const val VOICE_BOOST = "voice_boost"
    const val NOISE_REMOVAL = "noise_removal"
    const val INSTANT = "instant_mode"
    const val SECOND_PASS = "second_pass"
    const val SHOW_ORIGINAL = "show_original"
    const val LINES = "lines"                        // "1" | "2"
    const val HIDE_DELAY = "hide_delay"              // seconds
    const val TEXT_SIZE = "text_size"
    const val TEXT_COLOR = "text_color"
    const val OUTLINE_COLOR = "outline_color"
    const val BACKGROUND = "background"              // "none" | "shadow" | "solid"
    const val BOLD = "bold"
    const val POSITION = "position"                  // % from bottom
    const val SPEAKER_COLORS = "speaker_colors"
    const val SPEAKER_SENSITIVITY = "speaker_sensitivity"   // "low" | "medium" | "high"
    const val OCR_ENABLED = "ocr_enabled"
    const val OCR_BUTTON = "ocr_button"
    const val OCR_STYLE = "ocr_style"                // "match" | "dark" | "light"

    const val MIN_SIZE = 14
    const val MAX_SIZE = 36

    fun sp(c: Context): SharedPreferences = PreferenceManager.getDefaultSharedPreferences(c)

    fun audioSource(c: Context) = sp(c).getString(AUDIO_SOURCE, "playback") ?: "playback"
    fun englishOnly(c: Context) = sp(c).getBoolean(ENGLISH_ONLY, true)
    fun speedMode(c: Context) = sp(c).getString(SPEED_MODE, "balanced") ?: "balanced"
    fun instant(c: Context) = sp(c).getBoolean(INSTANT, true)
    fun noiseRemoval(c: Context) = sp(c).getBoolean(NOISE_REMOVAL, true)
    fun secondPass(c: Context) = sp(c).getBoolean(SECOND_PASS, true)
    fun voiceBoost(c: Context) = sp(c).getBoolean(VOICE_BOOST, true)
    fun showOriginal(c: Context) = sp(c).getBoolean(SHOW_ORIGINAL, false)
    fun lines(c: Context) = (sp(c).getString(LINES, "2") ?: "2").toIntOrNull() ?: 2
    fun hideDelayMs(c: Context) = sp(c).getInt(HIDE_DELAY, 3) * 1000L
    fun textSize(c: Context) = sp(c).getInt(TEXT_SIZE, 20).coerceIn(MIN_SIZE, MAX_SIZE)
    fun textColor(c: Context) = parse(sp(c).getString(TEXT_COLOR, "#FFFFFF"), Color.WHITE)
    fun outlineColor(c: Context): Int? {
        val v = sp(c).getString(OUTLINE_COLOR, "#000000")
        return if (v == "none") null else parse(v, Color.BLACK)
    }
    fun background(c: Context) = sp(c).getString(BACKGROUND, "none") ?: "none"
    fun bold(c: Context) = sp(c).getBoolean(BOLD, true)
    fun position(c: Context) = sp(c).getInt(POSITION, 8)
    fun speakerColors(c: Context) = sp(c).getBoolean(SPEAKER_COLORS, true)
    fun speakerSensitivity(c: Context) = sp(c).getString(SPEAKER_SENSITIVITY, "medium") ?: "medium"

    /** Colour for a speaker: speaker 0 = the chosen text colour, others = distinct colours. */
    fun speakerColor(c: Context, speaker: Int): Int {
        val base = textColor(c)
        if (speaker <= 0) return base
        val palette = listOf("#FFEB3B", "#4DD0E1", "#69F0AE", "#FFB74D", "#F48FB1", "#B39DDB", "#FFFFFF")
            .map { Color.parseColor(it) }
            .filter { it != base }
        return palette[(speaker - 1) % palette.size]
    }

    fun ocrEnabled(c: Context) = sp(c).getBoolean(OCR_ENABLED, false)
    fun ocrButton(c: Context) = sp(c).getBoolean(OCR_BUTTON, true)
    fun ocrStyle(c: Context) = sp(c).getString(OCR_STYLE, "match") ?: "match"

    private fun parse(v: String?, def: Int) = try { Color.parseColor(v) } catch (_: Exception) { def }
}
