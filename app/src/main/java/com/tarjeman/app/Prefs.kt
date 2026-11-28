package com.tarjeman.app

import android.content.Context

/** Subtitle appearance settings chosen inside the app. */
object Prefs {
    private const val FILE = "tarjeman"
    private const val KEY_SIZE = "text_size_sp"
    private const val KEY_POS = "bottom_percent"

    const val MIN_SIZE = 14
    const val MAX_SIZE = 34
    const val MAX_POS = 45

    fun textSize(c: Context) =
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(KEY_SIZE, 20)

    /** Distance of the subtitle from the bottom of the screen, in % of screen height. */
    fun bottomPercent(c: Context) =
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(KEY_POS, 8)

    fun save(c: Context, size: Int, bottom: Int) {
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putInt(KEY_SIZE, size).putInt(KEY_POS, bottom).apply()
    }
}
