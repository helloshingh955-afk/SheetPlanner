package com.abhishek.sheetplanner

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.os.Environment
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.File

class MainActivity : Activity() {
    private lateinit var webView: WebView

    inner class BackupBridge {
        @JavascriptInterface
        fun saveDailyBackup(json: String) {
            try {
                val localFile = File(filesDir, "SheetPlanner_daily_backup.json")
                localFile.writeText(json)

                val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (dlDir != null && (dlDir.exists() || dlDir.mkdirs())) {
                    val dlFile = File(dlDir, "SheetPlanner_daily_backup.json")
                    dlFile.writeText(json)
                }
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun loadDailyBackup(): String {
            return try {
                val dlFile = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "SheetPlanner_daily_backup.json"
                )
                val localFile = File(filesDir, "SheetPlanner_daily_backup.json")
                when {
                    localFile.exists() -> localFile.readText()
                    dlFile.exists() -> dlFile.readText()
                    else -> ""
                }
            } catch (_: Exception) {
                ""
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this)
        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.setSupportZoom(true)
        settings.textZoom = 100
        webView.addJavascriptInterface(BackupBridge(), "AndroidBackup")
        webView.webViewClient = WebViewClient()
        webView.loadUrl("file:///android_asset/index.html")
        setContentView(webView)
    }

    override fun onPause() {
        super.onPause()
        if (::webView.isInitialized) {
            webView.evaluateJavascript("if(window.flushBackupNow)window.flushBackupNow();", null)
        }
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
}
