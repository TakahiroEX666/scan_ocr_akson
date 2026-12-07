package com.aksonocr.scan

import android.app.Application
import android.util.Log

/**
 * Process entry point. There is no dependency injection framework: the OCR repository is
 * owned by [com.aksonocr.scan.ui.OcrViewModel] so sessions are closed with the screen.
 */
class ScanOcrApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Akson offline OCR scanner starting (offline only = ${BuildConfig.OFFLINE_ONLY})")
    }

    private companion object {
        const val TAG = "ScanOcrApplication"
    }
}
