package com.jegly.offlineLLM.utils

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.widget.Toast
import java.util.Locale
import java.util.UUID

/**
 * Thin wrapper around the system TextToSpeech engine.
 *
 * Works with any installed engine (Google, Samsung, eSpeak-NG, RHVoice, ...), which requires the
 * <queries> TTS_SERVICE entry in AndroidManifest.xml on Android 11+.
 */
class TtsHelper(context: Context) {

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())

    private var tts: TextToSpeech? = null
    private var isReady = false
    private var initFailed = false

    private var onDoneCallback: (() -> Unit)? = null
    private var pending: Pair<String, () -> Unit>? = null

    /** IDs of the chunks of the current speak() call; the last one completing means "done". */
    private var activeUtterances = mutableSetOf<String>()
    private var sessionId = 0

    init {
        tts = TextToSpeech(appContext) { status ->
            handler.post { onInit(status) }
        }
    }

    private fun onInit(status: Int) {
        val engine = tts
        if (status != TextToSpeech.SUCCESS || engine == null) {
            Log.w(TAG, "TTS init failed, status=$status")
            initFailed = true
            pending?.let { (_, done) -> showToast(MSG_UNAVAILABLE); done() }
            pending = null
            return
        }

        isReady = selectLanguage(engine)
        if (!isReady) initFailed = true

        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onDone(utteranceId: String?) {
                handler.post { chunkFinished(utteranceId) }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                handler.post { chunkFinished(utteranceId, failed = true) }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                Log.w(TAG, "TTS error $errorCode")
                handler.post { chunkFinished(utteranceId, failed = true) }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                handler.post { chunkFinished(utteranceId) }
            }
        })

        pending?.let { (text, done) ->
            pending = null
            speak(text, done)
        }
    }

    /** Pick a usable language. Many non-Google engines report MISSING_DATA for the device locale. */
    private fun selectLanguage(engine: TextToSpeech): Boolean {
        fun usable(r: Int) = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED

        // 1. Device locale
        if (usable(engine.setLanguage(Locale.getDefault()))) return true
        // 2. English
        if (usable(engine.setLanguage(Locale.ENGLISH))) return true
        // 3. Whatever the engine itself defaults to
        val def = engine.defaultVoice?.locale
        if (def != null && usable(engine.setLanguage(def))) return true
        // 4. Engine's own default voice may still work even if setLanguage() complained
        return engine.defaultVoice != null || engine.voices?.isNotEmpty() == true
    }

    fun speak(text: String, onDone: () -> Unit = {}) {
        val engine = tts
        if (engine == null || initFailed) {
            showToast(MSG_UNAVAILABLE)
            handler.post { onDone() }
            return
        }

        // Engine still starting up: remember the request and run it when ready.
        if (!isReady) {
            pending = text to onDone
            return
        }

        val clean = cleanForSpeech(text)
        if (clean.isBlank()) {
            handler.post { onDone() }
            return
        }

        // Replace anything currently playing
        engine.stop()
        sessionId++
        activeUtterances.clear()
        onDoneCallback = onDone

        val chunks = chunk(clean, maxChunkLength(engine))
        val base = UUID.randomUUID().toString()
        chunks.forEachIndexed { i, _ -> activeUtterances.add("$base:$sessionId:$i") }

        chunks.forEachIndexed { i, chunk ->
            val id = "$base:$sessionId:$i"
            val mode = if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val result = engine.speak(chunk, mode, Bundle(), id)
            if (result != TextToSpeech.SUCCESS) {
                Log.w(TAG, "speak() returned $result")
                activeUtterances.clear()
                showToast("TTS failed to start.")
                finish()
                return
            }
        }
    }

    private fun chunkFinished(utteranceId: String?, failed: Boolean = false) {
        if (utteranceId == null) return
        if (!activeUtterances.remove(utteranceId)) return
        if (failed) {
            // Abort the rest of the queue so the UI resets right away
            tts?.stop()
            activeUtterances.clear()
        }
        if (activeUtterances.isEmpty()) finish()
    }

    private fun finish() {
        val cb = onDoneCallback
        onDoneCallback = null
        cb?.invoke()
    }

    fun stop() {
        tts?.stop()
        activeUtterances.clear()
        pending = null
        finish()
    }

    fun isSpeaking(): Boolean = tts?.isSpeaking == true

    fun shutdown() {
        handler.removeCallbacksAndMessages(null)
        pending = null
        activeUtterances.clear()
        onDoneCallback = null
        tts?.stop()
        tts?.shutdown()
        tts = null
        isReady = false
    }

    private fun showToast(msg: String) {
        handler.post { Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show() }
    }

    // --- text helpers -------------------------------------------------------------------------

    private fun maxChunkLength(engine: TextToSpeech): Int {
        // getMaxSpeechInputLength() is 4000 on most engines; some engines allow less.
        val max = TextToSpeech.getMaxSpeechInputLength()
        return (max - 100).coerceIn(500, 3900)
    }

    /** Remove markdown/think-tag noise so the engine doesn't read "asterisk asterisk". */
    private fun cleanForSpeech(text: String): String =
        text
            .replace(Regex("(?s)<think>.*?</think>"), " ")
            .replace(Regex("(?s)```.*?```"), " code block. ")
            .replace(Regex("`([^`]*)`"), "$1")
            .replace(Regex("!?\\[([^\\]]*)]\\([^)]*\\)"), "$1")
            .replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")
            .replace(Regex("(?m)^\\s*[-*+]\\s+"), "")
            .replace(Regex("[*_~]{1,3}"), "")
            .replace(Regex("\\s+"), " ")
            .trim()

    /** Split on sentence boundaries so every piece stays under the engine's input limit. */
    private fun chunk(text: String, max: Int): List<String> {
        if (text.length <= max) return listOf(text)
        val out = mutableListOf<String>()
        val sentences = text.split(Regex("(?<=[.!?。！？])\\s+"))
        val sb = StringBuilder()
        for (s in sentences) {
            if (s.length > max) {
                if (sb.isNotEmpty()) { out.add(sb.toString()); sb.clear() }
                s.chunked(max).forEach { out.add(it) }
            } else if (sb.length + s.length + 1 > max) {
                out.add(sb.toString()); sb.clear(); sb.append(s)
            } else {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(s)
            }
        }
        if (sb.isNotEmpty()) out.add(sb.toString())
        return out
    }

    private companion object {
        const val TAG = "TtsHelper"
        const val MSG_UNAVAILABLE =
            "TTS unavailable. Go to Settings > System > Languages > Text-to-speech to pick an engine."
    }
}
