package com.tv.smartassist

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * TV status & diagnostics screen showing default assistant state, mic permission,
 * API/IPTV status, rate-limit-aware model routing, and recent PerfLog timings.
 */
class MainActivity : Activity() {

    private lateinit var tvDiag: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvDiag = findViewById(R.id.tv_diag)
        val btnTest = findViewById<Button>(R.id.btn_test_voice)
        val btnRefresh = findViewById<Button>(R.id.btn_refresh)

        btnTest.setOnClickListener {
            if (hasMicPermission()) {
                startActivity(Intent(this, AssistActivity::class.java))
            } else {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
            }
        }

        btnRefresh.setOnClickListener {
            AppCatalog.getInstalledApps(this, forceRefresh = true)
            renderStatus()
        }
        btnTest.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        renderStatus()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        renderStatus()
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun renderStatus() {
        val currentAssistant = Settings.Secure.getString(contentResolver, "assistant").orEmpty()
        val isDefault = currentAssistant.contains(packageName)
        val micOk = hasMicPermission()
        val apiKey = ConfigStore.getApiKey(this)
        val keyStatus = if (apiKey.isNotEmpty()) {
            "Configured (${apiKey.take(6)}…${apiKey.takeLast(4)})"
        } else {
            "MISSING (push via ADB)"
        }
        val iptv = ConfigStore.getIptvCredentials(this)
        val iptvStatus = if (iptv != null) "Configured (${iptv.server})" else "MISSING (push via ADB)"
        val apps = AppCatalog.getInstalledApps(this)
        val movies = MovieCatalog.getMovies(this)
        val fastModel = ConfigStore.getFastModel(this)
        val neuralTtsState = if (ConfigStore.isNeuralTtsAllowedToday(this)) "Active (>100ch, 10 RPD)" else "Local TTS (quota)"
        val perfLines = PerfLog.recentLines(this, 4)

        tvDiag.text = buildString {
            appendLine("Default Assistant : ${if (isDefault) "ACTIVE" else currentAssistant.ifEmpty { "None" }}")
            appendLine("Mic Permission    : ${if (micOk) "GRANTED" else "DENIED"}")
            appendLine("Gemini API Key    : $keyStatus")
            appendLine("IPTV Credentials  : $iptvStatus")
            appendLine("Models            : $fastModel -> ${ConfigStore.BACKUP_FAST_MODEL} -> ${ConfigStore.DEEP_MODEL}")
            appendLine("TTS               : Local ~100ms + ${ConfigStore.TTS_MODEL} [$neuralTtsState]")
            appendLine("Catalog           : ${apps.size} TV apps | ${movies.size} working movies")
            if (perfLines.isNotEmpty()) {
                appendLine("--- Recent Perf ---")
                for (l in perfLines) appendLine(l)
            }
        }.trimEnd()
    }
}
