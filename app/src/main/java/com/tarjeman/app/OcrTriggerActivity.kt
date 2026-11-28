package com.tarjeman.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/** Invisible: opening it closes the notification shade, then asks the service to read the screen. */
class OcrTriggerActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (TranslatorService.isRunning) {
            startService(Intent(this, TranslatorService::class.java).setAction(TranslatorService.ACTION_OCR))
        }
        finish()
        overridePendingTransition(0, 0)
    }
}
