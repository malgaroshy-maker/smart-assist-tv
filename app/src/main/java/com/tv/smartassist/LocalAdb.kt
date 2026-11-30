package com.tv.smartassist

import android.content.Context
import android.util.Log
import com.tananaev.adblib.AdbBase64
import com.tananaev.adblib.AdbConnection
import com.tananaev.adblib.AdbCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.Socket

/**
 * Runs a shell command through the TV's own ADB daemon (127.0.0.1:5555), used to put the TV
 * into real standby (KEYCODE_SLEEP), which normal apps can't do. The first connection makes
 * the TV show "Allow USB debugging?" once; tick "Always allow".
 */
object LocalAdb {
    private const val TAG = "SmartAssistAdb"
    private var crypto: AdbCrypto? = null

    private fun crypto(ctx: Context): AdbCrypto {
        crypto?.let { return it }
        val b64 = AdbBase64 { data -> android.util.Base64.encodeToString(data, android.util.Base64.NO_WRAP) }
        val pub = File(ctx.filesDir, "adb_pub.bin")
        val priv = File(ctx.filesDir, "adb_priv.bin")
        val c = if (pub.exists() && priv.exists()) {
            AdbCrypto.loadAdbKeyPair(b64, priv, pub)
        } else {
            AdbCrypto.generateAdbKeyPair(b64).also { it.saveAdbKeyPair(priv, pub) }
        }
        crypto = c
        return c
    }

    /** Runs [cmd] via local adbd. Returns true when the command was sent. */
    suspend fun shell(ctx: Context, cmd: String, timeoutMs: Long = 20_000L): Boolean = withContext(Dispatchers.IO) {
        withTimeoutOrNull(timeoutMs) {
            try {
                Socket("127.0.0.1", 5555).use { sock ->
                    val conn = AdbConnection.create(sock, crypto(ctx.applicationContext))
                    conn.connect()
                    val stream = conn.open("shell:$cmd")
                    try {
                        while (!stream.isClosed) stream.read()
                    } catch (_: Exception) {
                    }
                    try { conn.close() } catch (_: Exception) {}
                }
                Log.i(TAG, "ran: $cmd")
                true
            } catch (e: Exception) {
                Log.w(TAG, "local adb failed ($cmd): ${e.message}")
                false
            }
        } ?: false
    }

    /** Runs [cmd] and returns its output (null when adb is unavailable or the command timed out). */
    suspend fun exec(ctx: Context, cmd: String, timeoutMs: Long = 20_000L, maxBytes: Int = 1_000_000): String? = withContext(Dispatchers.IO) {
        withTimeoutOrNull(timeoutMs) {
            try {
                val out = java.io.ByteArrayOutputStream()
                Socket("127.0.0.1", 5555).use { sock ->
                    val conn = AdbConnection.create(sock, crypto(ctx.applicationContext))
                    conn.connect()
                    val stream = conn.open("shell:$cmd")
                    try {
                        while (!stream.isClosed && out.size() < maxBytes) {
                            val chunk = stream.read() ?: break
                            out.write(chunk)
                        }
                    } catch (_: Exception) {
                    }
                    try { conn.close() } catch (_: Exception) {}
                }
                out.toString("UTF-8")
            } catch (e: Exception) {
                Log.w(TAG, "local adb exec failed ($cmd): ${e.message}")
                null
            }
        }
    }

    /** Opens a connection once so the "Allow USB debugging?" prompt appears while the user is watching. */
    suspend fun prime(ctx: Context) = shell(ctx, "true", 45_000L)

    suspend fun standby(ctx: Context): Boolean = shell(ctx, "input keyevent KEYCODE_SLEEP")
}
