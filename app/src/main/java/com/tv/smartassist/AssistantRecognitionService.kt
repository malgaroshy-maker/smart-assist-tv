package com.tv.smartassist

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * One dictation: records until the speaker pauses (same recorder as the assistant), then transcribes with Gemini.
 * Shared by the system speech-to-text service (keyboards such as LeanKey) and [VoiceTypingActivity] (app search mics).
 */
class Dictation(private val context: Context) {
    sealed class Outcome {
        data class Text(val text: String) : Outcome()
        data class Error(val code: Int) : Outcome()
    }

    private val recorder = VoiceRecorder(context)

    fun stopEarly() = recorder.stopEarly()
    fun cancel() = recorder.cancel()

    suspend fun run(onReady: () -> Unit, onLevel: (Float) -> Unit, onEndOfSpeech: () -> Unit): Outcome {
        val key = ConfigStore.getApiKey(context)
        if (key.isEmpty()) return Outcome.Error(SpeechRecognizer.ERROR_CLIENT)
        GeminiClient.warmUp()
        onReady()
        val audio = recorder.recordUntilSilence(onLevel) ?: return Outcome.Error(SpeechRecognizer.ERROR_AUDIO)
        onEndOfSpeech()
        if (!audio.speechDetected) return Outcome.Error(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
        val t0 = System.currentTimeMillis()
        val result = GeminiClient.transcribe(context, key, audio.wavBytes)
        val text = result.getOrNull()
        PerfLog.append(context, "DICTATE ${audio.durationMs}ms audio -> ${System.currentTimeMillis() - t0}ms ok=${!text.isNullOrBlank()}")
        return when {
            result.isFailure -> Outcome.Error(SpeechRecognizer.ERROR_NETWORK)
            text.isNullOrBlank() -> Outcome.Error(SpeechRecognizer.ERROR_NO_MATCH)
            else -> Outcome.Text(text)
        }
    }
}

/**
 * The TV's speech-to-text engine (settings secure voice_recognition_service points here): any app or keyboard that
 * uses Android's SpeechRecognizer gets Gemini dictation, Arabic and English detected automatically.
 */
class AssistantRecognitionService : RecognitionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var dictation: Dictation? = null

    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        if (listener == null) return
        job?.cancel()
        dictation?.cancel()
        val d = Dictation(this).also { dictation = it }
        job = scope.launch {
            try {
                val outcome = d.run(
                    onReady = { safe { listener.readyForSpeech(Bundle()) }; safe { listener.beginningOfSpeech() } },
                    onLevel = { level -> scope.launch { safe { listener.rmsChanged(level * 10f) } } },
                    onEndOfSpeech = { scope.launch { safe { listener.endOfSpeech() } } }
                )
                when (outcome) {
                    is Dictation.Outcome.Text -> safe {
                        listener.results(Bundle().apply {
                            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(outcome.text))
                            putFloatArray(SpeechRecognizer.CONFIDENCE_SCORES, floatArrayOf(0.9f))
                        })
                    }
                    is Dictation.Outcome.Error -> safe { listener.error(outcome.code) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                safe { listener.error(SpeechRecognizer.ERROR_CLIENT) }
            }
        }
    }

    override fun onStopListening(listener: Callback?) {
        dictation?.stopEarly()
    }

    override fun onCancel(listener: Callback?) {
        dictation?.cancel()
        job?.cancel()
    }

    override fun onDestroy() {
        dictation?.cancel()
        job?.cancel()
        super.onDestroy()
    }

    private inline fun safe(block: () -> Unit) {
        try { block() } catch (_: Exception) {}
    }
}
