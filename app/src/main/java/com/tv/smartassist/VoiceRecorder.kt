package com.tv.smartassist

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Captures remote microphone audio at 48 kHz PCM_16_BIT (bypassing the TV's silent
 * 16 kHz Built-In Mic HAL route), acquires transient audio focus, plays a subtle ready
 * chime, protects noise-floor calibration from the initial remote button pop, trims
 * leading/trailing silence, and downsamples 3:1 to 16 kHz WAV for fast upload.
 */
class VoiceRecorder(private val context: Context) {

    data class RecordedAudio(
        val wavBytes: ByteArray,
        val hasAudibleAudio: Boolean,
        val speechDetected: Boolean,
        val peakRms: Double,
        val durationMs: Long
    )

    private data class FrameRange(
        val startByte: Int,
        val endByte: Int,
        val rms: Double
    )

    @Volatile
    private var stopRequested = false

    @Volatile
    private var cancelRequested = false

    fun stopEarly() {
        stopRequested = true
    }

    fun cancel() {
        cancelRequested = true
        stopRequested = true
    }

    @SuppressLint("MissingPermission")
    suspend fun recordUntilSilence(
        onLevel: (Float) -> Unit
    ): RecordedAudio? = withContext(Dispatchers.IO) {
        stopRequested = false
        cancelRequested = false

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .build()
        audioManager.requestAudioFocus(focusRequest)

        val (recorder, sampleRate, channels) = createBestAudioRecord() ?: run {
            audioManager.abandonAudioFocusRequest(focusRequest)
            return@withContext null
        }

        val frameSamplesPerCh = (sampleRate * FRAME_MS) / 1000
        val frameBytes = frameSamplesPerCh * channels * 2
        val pcmOut = ByteArrayOutputStream(sampleRate * channels * 2 * 5)
        val buffer = ByteArray(frameBytes)
        val frames = ArrayList<FrameRange>(128)

        var speechDetected = false
        var consecutiveVoiceFrames = 0
        var candidateStartIdx = -1
        var speechStartIdx = -1
        var lastVoiceIdx = -1
        var speechStartTimeMs = 0L
        var lastVoiceTimeMs = 0L
        var noiseFloor = 55.0
        var noiseCalibrated = false
        var peakRms = 0.0
        var activeFramesAfterPop = 0
        var frameCount = 0

        val startMs = System.currentTimeMillis()
        try {
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                return@withContext null
            }
            playReadyChimeAsync()

            val routed = recorder.routedDevice
            Log.i(
                TAG,
                "Recording started: rate=$sampleRate ch=$channels src=${recorder.audioSource} dev=${routed?.productName}(${routed?.type})"
            )

            while (isActive && !stopRequested) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read <= 0) continue

                val startOffset = pcmOut.size()
                pcmOut.write(buffer, 0, read)
                val endOffset = pcmOut.size()
                val rms = computeRms(buffer, read)
                frames.add(FrameRange(startOffset, endOffset, rms))
                frameCount++

                val now = System.currentTimeMillis()
                val elapsed = now - startMs

                // Skip first 4 frames (200ms) from calibration so remote button click/pop never poisons noiseFloor
                if (frameCount > POP_GUARD_FRAMES) {
                    if (!noiseCalibrated) {
                        noiseFloor = rms.coerceIn(25.0, 240.0)
                        noiseCalibrated = true
                    } else if (!speechDetected || rms < noiseFloor * 1.6) {
                        noiseFloor = if (rms < noiseFloor) {
                            noiseFloor * 0.75 + rms * 0.25
                        } else {
                            noiseFloor * 0.96 + rms * 0.04
                        }.coerceIn(25.0, 240.0)
                    }

                    val threshold = maxOf(105.0, noiseFloor * 2.2)
                    val normalized = ((rms - noiseFloor * 0.7) / 1400.0).toFloat().coerceIn(0.05f, 1.0f)
                    onLevel(normalized)

                    if (rms > threshold) {
                        if (consecutiveVoiceFrames == 0) {
                            candidateStartIdx = frames.lastIndex
                        }
                        consecutiveVoiceFrames++
                        if (rms > peakRms) peakRms = rms
                        if (!speechDetected && consecutiveVoiceFrames >= MIN_VOICE_FRAMES_ONSET) {
                            speechDetected = true
                            speechStartIdx = candidateStartIdx
                            speechStartTimeMs = now
                        }
                        if (speechDetected) {
                            lastVoiceIdx = frames.lastIndex
                            lastVoiceTimeMs = now
                        }
                    } else {
                        consecutiveVoiceFrames = 0
                        if (rms > peakRms) peakRms = rms
                    }
                    if (rms >= MIN_AUDIBLE_RMS) activeFramesAfterPop++
                } else {
                    onLevel(0.10f)
                }

                if (speechDetected) {
                    val silenceDuration = now - lastVoiceTimeMs
                    val speechDuration = now - speechStartTimeMs
                    if (speechDuration >= MIN_SPEECH_MS && silenceDuration >= trailingSilenceFor(speechDuration)) {
                        break
                    }
                } else if (elapsed >= NO_SPEECH_TIMEOUT_MS) {
                    break
                }

                if (elapsed >= MAX_RECORD_MS) {
                    break
                }
            }
        } finally {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            } catch (_: Exception) {
            }
            recorder.release()
            audioManager.abandonAudioFocusRequest(focusRequest)
        }

        if (cancelRequested) return@withContext null

        val rawPcm = pcmOut.toByteArray()
        val durationMs = System.currentTimeMillis() - startMs
        val hasAudibleAudio = speechDetected || (activeFramesAfterPop >= 5 && peakRms >= MIN_FALLBACK_AUDIBLE_RMS)

        Log.i(
            TAG,
            "Capture ended: dur=${durationMs}ms frames=$frameCount peakRms=${peakRms.toInt()} noise=${noiseFloor.toInt()} speech=$speechDetected audible=$hasAudibleAudio rawBytes=${rawPcm.size}"
        )

        if (rawPcm.isEmpty() || !hasAudibleAudio) {
            return@withContext RecordedAudio(ByteArray(0), false, false, peakRms, durationMs)
        }

        val trimmedPcm = trimSilence(rawPcm, frames, speechDetected, speechStartIdx, lastVoiceIdx)
        val mono16kPcm = toMono16k(trimmedPcm, sampleRate, channels)
        val wavBytes = wrapWav16k(mono16kPcm)

        Log.i(TAG, "Prepared WAV: trimmedBytes=${trimmedPcm.size} wav16kBytes=${wavBytes.size}")

        RecordedAudio(
            wavBytes = wavBytes,
            hasAudibleAudio = true,
            speechDetected = speechDetected,
            peakRms = peakRms,
            durationMs = durationMs
        )
    }

    private fun playReadyChimeAsync() {
        Thread {
            var tg: ToneGenerator? = null
            try {
                tg = ToneGenerator(AudioManager.STREAM_MUSIC, 30)
                tg.startTone(ToneGenerator.TONE_PROP_BEEP, 55)
                Thread.sleep(70L)
            } catch (_: Exception) {
            } finally {
                try {
                    tg?.release()
                } catch (_: Exception) {
                }
            }
        }.start()
    }

    @SuppressLint("MissingPermission")
    private fun createBestAudioRecord(): Triple<AudioRecord, Int, Int>? {
        val configs = listOf(
            48000 to AudioFormat.CHANNEL_IN_MONO,
            48000 to AudioFormat.CHANNEL_IN_STEREO,
            16000 to AudioFormat.CHANNEL_IN_MONO
        )
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.DEFAULT
        )

        for ((rate, channelMask) in configs) {
            val minBuf = AudioRecord.getMinBufferSize(rate, channelMask, AUDIO_FORMAT)
            if (minBuf <= 0) continue
            val ch = if (channelMask == AudioFormat.CHANNEL_IN_STEREO) 2 else 1
            val frameBytes = ((rate * FRAME_MS) / 1000) * ch * 2
            val bufSize = maxOf(minBuf * 2, frameBytes * 4)

            for (source in sources) {
                try {
                    val rec = AudioRecord(source, rate, channelMask, AUDIO_FORMAT, bufSize)
                    if (rec.state == AudioRecord.STATE_INITIALIZED) {
                        return Triple(rec, rate, ch)
                    }
                    rec.release()
                } catch (_: Exception) {
                }
            }
        }
        return null
    }

    private fun trimSilence(
        rawPcm: ByteArray,
        frames: List<FrameRange>,
        speechDetected: Boolean,
        speechStartIdx: Int,
        lastVoiceIdx: Int
    ): ByteArray {
        if (frames.isEmpty()) return rawPcm
        val safeStartIdx = if (speechDetected && speechStartIdx >= 0) {
            maxOf(POP_GUARD_FRAMES, speechStartIdx - PRE_ROLL_FRAMES)
        } else {
            minOf(POP_GUARD_FRAMES, frames.lastIndex)
        }
        val safeEndIdx = if (speechDetected && lastVoiceIdx >= speechStartIdx) {
            minOf(frames.lastIndex, lastVoiceIdx + POST_ROLL_FRAMES)
        } else {
            frames.lastIndex
        }
        val startByte = frames[safeStartIdx].startByte
        val endByte = frames[safeEndIdx].endByte
        if (endByte <= startByte || endByte > rawPcm.size) return rawPcm
        return rawPcm.copyOfRange(startByte, endByte)
    }

    private fun toMono16k(pcm: ByteArray, sampleRate: Int, channels: Int): ByteArray {
        val sampleCount = pcm.size / (2 * channels)
        if (sampleCount == 0) return ByteArray(0)

        val mono = ShortArray(sampleCount)
        val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        if (channels == 1) {
            for (i in 0 until sampleCount) {
                mono[i] = bb.short
            }
        } else {
            for (i in 0 until sampleCount) {
                val l = bb.short.toInt()
                val r = bb.short.toInt()
                mono[i] = ((l + r) / 2).toShort()
            }
        }

        val outSamples = if (sampleRate == 48000) {
            val downCount = mono.size / 3
            ShortArray(downCount) { idx ->
                val base = idx * 3
                ((mono[base].toInt() + mono[base + 1].toInt() + mono[base + 2].toInt()) / 3).toShort()
            }
        } else {
            mono
        }

        val out = ByteBuffer.allocate(outSamples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in outSamples) {
            out.putShort(s)
        }
        return out.array()
    }

    private fun computeRms(bytes: ByteArray, length: Int): Double {
        var sumSq = 0.0
        val sampleCount = length / 2
        if (sampleCount == 0) return 0.0
        var i = 0
        while (i + 1 < length) {
            val lo = bytes[i].toInt() and 0xFF
            val hi = bytes[i + 1].toInt()
            val sample = (hi shl 8) or lo
            sumSq += sample.toDouble() * sample.toDouble()
            i += 2
        }
        return sqrt(sumSq / sampleCount)
    }

    private fun wrapWav16k(pcm: ByteArray): ByteArray {
        val totalDataLen = pcm.size + 36
        val byteRate = TARGET_SAMPLE_RATE * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(totalDataLen)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1)
        header.putShort(1)
        header.putInt(TARGET_SAMPLE_RATE)
        header.putInt(byteRate)
        header.putShort(2)
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcm.size)

        val wav = ByteArray(44 + pcm.size)
        System.arraycopy(header.array(), 0, wav, 0, 44)
        System.arraycopy(pcm, 0, wav, 44, pcm.size)
        return wav
    }

    companion object {
        /** Adaptive end-of-speech (A4): 400 ms after short commands, 650 ms once speech runs past 1.5 s. */
        fun trailingSilenceFor(speechMs: Long): Long =
            if (speechMs > LONG_SPEECH_MS) TRAILING_SILENCE_LONG_MS else TRAILING_SILENCE_MS

        private const val LONG_SPEECH_MS = 1500L
        private const val TRAILING_SILENCE_LONG_MS = 650L
        private const val TAG = "SmartAssistAudio"
        private const val TARGET_SAMPLE_RATE = 16000
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private const val FRAME_MS = 50
        private const val POP_GUARD_FRAMES = 3 // 150ms guard against remote mic power-on click / chime
        private const val MIN_VOICE_FRAMES_ONSET = 3 // 150ms sustained voice to ignore single-frame glitches
        private const val PRE_ROLL_FRAMES = 4  // 200ms pre-roll before detected speech
        private const val POST_ROLL_FRAMES = 4 // 200ms post-roll after speech end
        private const val MIN_SPEECH_MS = 260L
        private const val TRAILING_SILENCE_MS = 400L
        private const val NO_SPEECH_TIMEOUT_MS = 3400L
        private const val MAX_RECORD_MS = 10000L
        private const val MIN_AUDIBLE_RMS = 42.0
        private const val MIN_FALLBACK_AUDIBLE_RMS = 115.0
    }
}
