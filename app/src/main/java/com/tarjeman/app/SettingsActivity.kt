package com.tarjeman.app

import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager

class SettingsActivity : AppCompatActivity(), SharedPreferences.OnSharedPreferenceChangeListener {

    private lateinit var preview: CaptionTextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        title = "الإعدادات"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        preview = findViewById(R.id.settingsPreview)
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.settingsContainer, SettingsFragment())
                .commit()
        }
        Prefs.sp(this).registerOnSharedPreferenceChangeListener(this)
        updatePreview()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onDestroy() {
        Prefs.sp(this).unregisterOnSharedPreferenceChangeListener(this)
        super.onDestroy()
    }

    override fun onSharedPreferenceChanged(sp: SharedPreferences?, key: String?) = updatePreview()

    private fun updatePreview() {
        preview.setTextSize(TypedValue.COMPLEX_UNIT_SP, Prefs.textSize(this).toFloat())
        preview.fillColor = Prefs.textColor(this)
        preview.outlineColor = Prefs.outlineColor(this)
        preview.typeface = if (Prefs.bold(this)) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        val r = resources.displayMetrics.density * 8
        preview.background = when (Prefs.background(this)) {
            "shadow" -> GradientDrawable().apply { setColor(Color.argb(110, 0, 0, 0)); cornerRadius = r }
            "solid" -> GradientDrawable().apply { setColor(Color.argb(225, 0, 0, 0)); cornerRadius = r }
            else -> null
        }
        preview.text = if (Prefs.showOriginal(this))
            "معاينة: هكذا ستظهر الترجمة\nPreview: this is how it looks" else "معاينة: هكذا ستظهر الترجمة"
    }

    class SettingsFragment : PreferenceFragmentCompat() {
        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.preferences, rootKey)
            findPreference<Preference>("reset")?.setOnPreferenceClickListener {
                AlertDialog.Builder(requireContext())
                    .setMessage("استعادة كل الإعدادات الافتراضية؟")
                    .setPositiveButton("نعم") { _, _ ->
                        Prefs.sp(requireContext()).edit().clear().apply()
                        PreferenceManager.setDefaultValues(requireContext(), R.xml.preferences, true)
                        onCreatePreferences(null, null)
                        Toast.makeText(requireContext(), "تمت الاستعادة", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("إلغاء", null)
                    .show()
                true
            }
        }
    }
}
