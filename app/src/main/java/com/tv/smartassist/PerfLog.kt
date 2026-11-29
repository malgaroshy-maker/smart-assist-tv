package com.tv.smartassist

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent rolling performance log in app-private filesDir so TV system logcat spam
 * never wipes SmartAssist latency diagnostics.
 */
object PerfLog {
    private const val FILE_NAME = "perf.log"
    private const val MAX_LINES = 60
    private val lock = Any()

    fun append(context: Context, line: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val entry = "[$ts] ${Redact.text(line)}"
        synchronized(lock) {
            try {
                val file = File(context.filesDir, FILE_NAME)
                val existing = if (file.exists()) file.readLines() else emptyList()
                val updated = (existing + entry).takeLast(MAX_LINES)
                file.writeText(updated.joinToString("\n") + "\n")
            } catch (_: Exception) {
            }
        }
    }

    fun recentLines(context: Context, count: Int = 5): List<String> {
        synchronized(lock) {
            return try {
                val file = File(context.filesDir, FILE_NAME)
                if (!file.exists()) emptyList() else file.readLines().takeLast(count)
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    fun dumpToLogcat(context: Context) {
        val lines = recentLines(context, MAX_LINES)
        Log.i("SmartAssistPerfDump", "=== Last ${lines.size} perf entries ===")
        for (l in lines) {
            Log.i("SmartAssistPerfDump", l)
        }
    }
}
