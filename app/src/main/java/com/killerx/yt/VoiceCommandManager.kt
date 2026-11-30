package com.killerx.yt

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.Locale

class VoiceCommandManager(
    private val context: Context,
    private val callback: Callback
) {
    interface Callback {
        fun onVoiceUiState(visible: Boolean, text: String)
        fun onVoiceCommand(cmd: String, label: String)
    }

    private enum class State {
        IDLE,
        STANDBY,
        AWAITING_COMMAND
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var state: State = State.IDLE
    private var handsFreeEnabled: Boolean = false
    private var isListening: Boolean = false
    private var lastCommandTimeMs: Long = 0L

    private val wakeRegex = Regex(
        """\b(hey|hi|ok|okay|yo|a|he)\s+(killer|killa|kila|kiler|keeler|pillar|miller|keller)\b""",
        RegexOption.IGNORE_CASE
    )

    private val commandTimeoutRunnable = Runnable {
        if (state == State.AWAITING_COMMAND) {
            if (handsFreeEnabled) {
                state = State.STANDBY
                callback.onVoiceUiState(false, "")
                restartListeningSoon(250L)
            } else {
                stopAll()
            }
        }
    }

    private val restartRunnable = Runnable {
        if (state != State.IDLE) {
            startRecognitionInternal()
        }
    }

    fun isAvailable(): Boolean {
        return SpeechRecognizer.isRecognitionAvailable(context)
    }

    fun setHandsFreeEnabled(enabled: Boolean) {
        handsFreeEnabled = enabled
        if (enabled) {
            if (state == State.IDLE) {
                state = State.STANDBY
                callback.onVoiceUiState(false, "")
                restartListeningSoon(200L)
            }
        } else {
            if (state == State.STANDBY) {
                stopAll()
            }
        }
    }

    fun triggerManualCommand() {
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        mainHandler.removeCallbacks(restartRunnable)
        state = State.AWAITING_COMMAND
        vibratePulse()
        callback.onVoiceUiState(true, "🎤 Hey Killer — Say a command...")
        mainHandler.postDelayed(commandTimeoutRunnable, 6500L)
        restartListeningSoon(80L)
    }

    fun onHostPause() {
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        destroyRecognizer()
        isListening = false
        if (state == State.AWAITING_COMMAND) {
            callback.onVoiceUiState(false, "")
            state = if (handsFreeEnabled) State.STANDBY else State.IDLE
        }
    }

    fun onHostResume() {
        if (handsFreeEnabled) {
            state = State.STANDBY
            restartListeningSoon(400L)
        }
    }

    fun stopAll() {
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        state = State.IDLE
        isListening = false
        callback.onVoiceUiState(false, "")
        destroyRecognizer()
    }

    private fun destroyRecognizer() {
        try {
            recognizer?.stopListening()
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        recognizer = null
    }

    private fun restartListeningSoon(delayMs: Long) {
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.postDelayed(restartRunnable, delayMs)
    }

    private fun startRecognitionInternal() {
        if (state == State.IDLE || !isAvailable()) return
        try {
            destroyRecognizer()
            val sr = SpeechRecognizer.createSpeechRecognizer(context)
            recognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    isListening = true
                }

                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    isListening = false
                }

                override fun onError(error: Int) {
                    isListening = false
                    if (state == State.IDLE) return
                    val delay = when (error) {
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 600L
                        SpeechRecognizer.ERROR_AUDIO,
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> 1500L
                        else -> 250L
                    }
                    restartListeningSoon(delay)
                }

                override fun onResults(results: Bundle?) {
                    isListening = false
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    handleSpeechMatches(matches, isFinal = true)
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    handleSpeechMatches(matches, isFinal = false)
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1000L)
            }
            sr.startListening(intent)
        } catch (_: Exception) {
            isListening = false
            restartListeningSoon(900L)
        }
    }

    private fun handleSpeechMatches(matches: ArrayList<String>?, isFinal: Boolean) {
        if (state == State.IDLE) return
        val combined = matches?.joinToString(" | ")?.lowercase(Locale.US)?.trim().orEmpty()
        if (combined.isEmpty()) {
            if (isFinal) restartListeningSoon(200L)
            return
        }

        if (state == State.STANDBY) {
            val wakeMatch = wakeRegex.find(combined)
            if (wakeMatch != null) {
                // Check if the user already spoke a command right after "Hey Killer ..."
                val afterWake = combined.substring(wakeMatch.range.last + 1).trim()
                val directCmd = parseCommand(afterWake)
                if (directCmd != null) {
                    executeCommand(directCmd.first, directCmd.second)
                    return
                }
                // Otherwise wake up like Google Assistant and wait for the command!
                wakeUpForCommand()
                return
            }
            if (isFinal) {
                restartListeningSoon(200L)
            }
            return
        }

        if (state == State.AWAITING_COMMAND) {
            // Strip wake word if repeated
            val cleaned = wakeRegex.replace(combined, " ").trim()
            val parsed = parseCommand(cleaned)
            if (parsed != null) {
                executeCommand(parsed.first, parsed.second)
                return
            }
            if (isFinal) {
                restartListeningSoon(180L)
            }
        }
    }

    private fun wakeUpForCommand() {
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        state = State.AWAITING_COMMAND
        vibratePulse()
        callback.onVoiceUiState(true, "🎤 Hey Killer — Listening...")
        mainHandler.postDelayed(commandTimeoutRunnable, 6500L)
        // Restart recognizer cleanly so the next spoken phrase is captured fresh
        restartListeningSoon(120L)
    }

    private fun executeCommand(cmd: String, label: String) {
        val now = System.currentTimeMillis()
        if (now - lastCommandTimeMs < 900L) return
        lastCommandTimeMs = now

        mainHandler.removeCallbacks(commandTimeoutRunnable)
        vibratePulse()
        callback.onVoiceCommand(cmd, label)
        callback.onVoiceUiState(true, "✓ $label")

        mainHandler.postDelayed({
            if (state != State.AWAITING_COMMAND) {
                callback.onVoiceUiState(false, "")
            }
        }, 1400L)

        if (handsFreeEnabled) {
            state = State.STANDBY
            restartListeningSoon(550L)
        } else {
            state = State.IDLE
            destroyRecognizer()
        }
    }

    private fun parseCommand(text: String): Pair<String, String>? {
        if (text.isBlank()) return null
        return when {
            text.contains("loop off") || text.contains("stop loop") || text.contains("repeat off") || text.contains("no loop") ->
                "loop_off" to "Loop OFF"
            text.contains("loop") || text.contains("repeat") ->
                "loop_on" to "Loop ON"
            text.contains("next") || text.contains("skip") ->
                "next" to "Next Video"
            text.contains("previous") || text.contains("prev") || text.contains("go back") || text.contains("last video") ->
                "prev" to "Previous Video"
            text.contains("home") ->
                "home" to "Home Page"
            text.contains("pause") || text.contains("stop") || text.contains("wait") ->
                "pause" to "Paused"
            text.contains("play") || text.contains("resume") || text.contains("start") || text.contains("continue") ->
                "play" to "Playing"
            text.contains("unmute") || text.contains("sound on") ->
                "unmute" to "Unmuted"
            text.contains("mute") || text.contains("silent") ->
                "mute" to "Muted"
            else -> null
        }
    }

    private fun vibratePulse() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(VibrationEffect.createOneShot(45L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val v = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(VibrationEffect.createOneShot(45L, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    v.vibrate(45L)
                }
            }
        } catch (_: Exception) {
        }
    }
}
