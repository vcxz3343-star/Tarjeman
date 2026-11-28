package com.tarjeman.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {

    private lateinit var btn: Button
    private lateinit var status: TextView
    private lateinit var preview: TextView
    private lateinit var lblSize: TextView
    private lateinit var lblPos: TextView
    private var busy = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result[Manifest.permission.RECORD_AUDIO] == true) {
                proceed()
            } else {
                status.text = "يجب السماح بإذن الصوت حتى يسمع التطبيق الفيديو."
            }
        }

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == RESULT_OK && data != null) {
                val intent = Intent(this, TranslatorService::class.java).apply {
                    putExtra(TranslatorService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(TranslatorService.EXTRA_DATA, data)
                }
                ContextCompat.startForegroundService(this, intent)
                status.text = "الترجمة مفعّلة ✓ افتح أي فيديو الآن."
                btn.postDelayed({ refreshUi() }, 400)
            } else {
                status.text = "لم تتم الموافقة. اختر «الشاشة بالكامل» ثم «ابدأ»."
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        btn = findViewById(R.id.btnToggle)
        status = findViewById(R.id.txtStatus)
        preview = findViewById(R.id.preview)
        lblSize = findViewById(R.id.lblSize)
        lblPos = findViewById(R.id.lblPos)

        btn.setOnClickListener {
            if (TranslatorService.isRunning) {
                startService(
                    Intent(this, TranslatorService::class.java)
                        .setAction(TranslatorService.ACTION_STOP)
                )
                status.text = "تم إيقاف الترجمة."
                btn.postDelayed({ refreshUi() }, 300)
            } else {
                proceed()
            }
        }
        setupStyleControls()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    private fun refreshUi() {
        val on = TranslatorService.isRunning
        btn.text = if (on) "إيقاف الترجمة" else "تفعيل الترجمة"
        btn.backgroundTintList = android.content.res.ColorStateList.valueOf(
            if (on) 0xFFEF4444.toInt() else 0xFF1E5EFF.toInt()
        )
    }

    // ---------------- subtitle appearance ----------------

    private fun setupStyleControls() {
        val seekSize = findViewById<SeekBar>(R.id.seekSize)
        val seekPos = findViewById<SeekBar>(R.id.seekPos)
        seekSize.max = Prefs.MAX_SIZE - Prefs.MIN_SIZE
        seekPos.max = Prefs.MAX_POS
        seekSize.progress = Prefs.textSize(this) - Prefs.MIN_SIZE
        seekPos.progress = Prefs.bottomPercent(this)

        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                val size = seekSize.progress + Prefs.MIN_SIZE
                val pos = seekPos.progress
                applyPreview(size, pos)
                if (fromUser) {
                    Prefs.save(this@MainActivity, size, pos)
                    if (TranslatorService.isRunning) {
                        startService(
                            Intent(this@MainActivity, TranslatorService::class.java)
                                .setAction(TranslatorService.ACTION_STYLE)
                        )
                    }
                }
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        }
        seekSize.setOnSeekBarChangeListener(listener)
        seekPos.setOnSeekBarChangeListener(listener)
        applyPreview(Prefs.textSize(this), Prefs.bottomPercent(this))
    }

    private fun applyPreview(size: Int, pos: Int) {
        preview.setTextSize(TypedValue.COMPLEX_UNIT_SP, size.toFloat())
        lblSize.text = "حجم الخط: $size"
        lblPos.text = "الارتفاع عن أسفل الشاشة: $pos%"
    }

    // ---------------- activation flow ----------------

    /** Walks through every requirement in order; called again after each one is satisfied. */
    private fun proceed() {
        if (busy) return

        if (!Settings.canDrawOverlays(this)) {
            status.text = "اسمح لـ«ترجمان» بالظهور فوق التطبيقات الأخرى (لعرض الترجمة)، ثم ارجع واضغط تفعيل."
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }

        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.POST_NOTIFICATIONS
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
            return
        }

        busy = true
        btn.isEnabled = false
        ModelManager.prepare(
            this,
            onProgress = { status.text = it },
            onDone = {
                busy = false
                btn.isEnabled = true
                status.text = "النماذج جاهزة ✓"
                val mpm = getSystemService(MediaProjectionManager::class.java)
                projectionLauncher.launch(mpm.createScreenCaptureIntent())
            },
            onError = {
                busy = false
                btn.isEnabled = true
                status.text = it
            }
        )
    }
}
