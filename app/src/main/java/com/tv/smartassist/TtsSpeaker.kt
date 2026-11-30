package com.tv.smartassist

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID

/**
 * Plays neural WAV audio from `gemini-3.8-flash-lite-tts` via AudioTrack,
 * with automatic fallback to Android's local TextToSpeech engine.
 */
class TtsSpeaker(context: Context) {

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var tts: TextToSpeech? = null
    @Volatile
    private var ready = false
    @Volatile
    private var activeTrack: AudioTrack? = null
    @Volatile
    private var stopped = false

    private var pendingText: String? = null
    private var pendingLang: String = "en"
    private var pendingOnDone: (() -> Unit)? = null

    /**
     * The local engine binds Google TTS, which keeps ~100 MB resident in its own process. It's created on demand
     * ([warmUp] when the mic opens, or the first [speak]) and released after [IDLE_RELEASE_MS] without speech.
     */
    private val releaseIdle = Runnable {
        synchronized(this) {
            if (pendingText != null) return@Runnable
            val speaking = try { tts?.isSpeaking == true } catch (_: Exception) { false }
            if (speaking) {
                scheduleRelease()
                return@Runnable
            }
            try { tts?.shutdown() } catch (_: Exception) {}
            tts = null
            ready = false
        }
    }

    /** Binds the local engine ahead of time (hides the ~1 s bind while the user is still talking). */
    fun warmUp() {
        engine()
    }

    @Synchronized
    private fun engine(): TextToSpeech {
        main.removeCallbacks(releaseIdle)
        main.postDelayed(releaseIdle, IDLE_RELEASE_MS)
        tts?.let { return it }
        var created: TextToSpeech? = null
        created = TextToSpeech(appContext) { status ->
            val cb: (() -> Unit)?
            val text: String?
            val lang: String
            synchronized(this) {
                if (tts !== created) return@TextToSpeech // released before it finished binding
                ready = (status == TextToSpeech.SUCCESS)
                text = pendingText
                lang = pendingLang
                cb = pendingOnDone
                pendingText = null
                pendingOnDone = null
            }
            if (ready && !text.isNullOrBlank()) speak(text, lang, cb) else if (!ready) cb?.invoke()
        }
        tts = created
        return created
    }

    private fun scheduleRelease() {
        main.removeCallbacks(releaseIdle)
        main.postDelayed(releaseIdle, IDLE_RELEASE_MS)
    }

    suspend fun playWavBytes(wavBytes: ByteArray): Boolean = withContext(Dispatchers.IO) {
        if (wavBytes.size < 44) return@withContext false
        stopped = false

        val parsed = parseWav(wavBytes) ?: return@withContext false
        val channelMask = if (parsed.channels == 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }
        val encoding = if (parsed.bitsPerSample == 8) {
            AudioFormat.ENCODING_PCM_8BIT
        } else {
            AudioFormat.ENCODING_PCM_16BIT
        }

        val minBuf = AudioTrack.getMinBufferSize(parsed.sampleRate, channelMask, encoding)
        val bufSize = maxOf(minBuf, 8192)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(parsed.sampleRate)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setBufferSizeInBytes(bufSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        activeTrack = track
        return@withContext try {
            track.play()
            var offset = parsed.dataOffset
            val end = minOf(wavBytes.size, parsed.dataOffset + parsed.dataSize)
            while (offset < end && !stopped) {
                val chunk = minOf(4096, end - offset)
                val written = track.write(wavBytes, offset, chunk)
                if (written <= 0) break
                offset += written
            }
            if (!stopped) {
                // Allow hardware audio buffer to drain before releasing
                val remainingMs = (bufSize * 1000L) / (parsed.sampleRate * parsed.channels * 2).coerceAtLeast(1)
                Thread.sleep(remainingMs.coerceIn(120L, 450L))
            }
            true
        } catch (_: Exception) {
            false
        } finally {
            try {
                track.stop()
            } catch (_: Exception) {
            }
            try {
                track.release()
            } catch (_: Exception) {
            }
            if (activeTrack === track) activeTrack = null
        }
    }

    fun speak(text: String, languageCode: String, onDone: (() -> Unit)? = null) {
        if (text.isBlank()) {
            onDone?.invoke()
            return
        }
        val engine: TextToSpeech
        synchronized(this) {
            engine = engine()
            if (!ready) {
                pendingText = text
                pendingLang = languageCode
                pendingOnDone = onDone
                return
            }
        }

        val locale = when (languageCode.lowercase().take(2)) {
            "ar" -> Locale("ar")
            "fr" -> Locale.FRENCH
            else -> Locale.ENGLISH
        }
        val res = engine.setLanguage(locale)
        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
            engine.language = Locale.getDefault()
        }

        val utteranceId = UUID.randomUUID().toString()
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) {
                if (id == utteranceId) {
                    scheduleRelease()
                    onDone?.invoke()
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) {
                if (id == utteranceId) onDone?.invoke()
            }

            override fun onError(id: String?, errorCode: Int) {
                if (id == utteranceId) onDone?.invoke()
            }
        })
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    fun stop() {
        stopped = true
        pendingText = null
        pendingOnDone = null
        try {
            activeTrack?.pause()
            activeTrack?.flush()
        } catch (_: Exception) {
        }
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun shutdown() {
        stop()
        main.removeCallbacks(releaseIdle)
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        ready = false
    }

    companion object {
        private const val IDLE_RELEASE_MS = 60_000L
    }

    private data class WavInfo(
        val channels: Int,
        val sampleRate: Int,
        val bitsPerSample: Int,
        val dataOffset: Int,
        val dataSize: Int
    )

    private fun parseWav(bytes: ByteArray): WavInfo? {
        if (bytes.size < 44) return null
        if (String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF") return null
        if (String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE") return null

        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var channels = 1
        var sampleRate = 24000
        var bitsPerSample = 16
        var dataOffset = -1
        var dataSize = 0

        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = bb.getInt(pos + 4)
            val payloadPos = pos + 8
            if (id == "fmt " && payloadPos + 16 <= bytes.size) {
                channels = bb.getShort(payloadPos + 2).toInt() and 0xFFFF
                sampleRate = bb.getInt(payloadPos + 4)
                bitsPerSample = bb.getShort(payloadPos + 14).toInt() and 0xFFFF
            } else if (id == "data") {
                dataOffset = payloadPos
                dataSize = if (size > 0) minOf(size, bytes.size - payloadPos) else (bytes.size - payloadPos)
                break
            }
            if (size <= 0) break
            pos = payloadPos + size + (size and 1)
        }

        if (dataOffset < 0 || dataSize <= 0) return null
        return WavInfo(channels, sampleRate, bitsPerSample, dataOffset, dataSize)
    }
}
