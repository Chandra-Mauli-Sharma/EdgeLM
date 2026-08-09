package ai.edgelm.runtime

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale

/**
 * Speaks the model's reply aloud.
 *
 * ⚠️ This is Android's **platform** TextToSpeech, not an EdgeLM model. It runs on-device
 * (assuming the user's TTS engine has offline voices installed — Google TTS downloads them
 * on demand, and without them it may reach the network), but it is not part of the runtime
 * and carries none of its privacy guarantees. A neural TTS in the runtime itself — Piper or
 * Kokoro through ggml, the way whisper was added — would close that gap; this is the
 * pragmatic version that works today without another 100 MB of weights.
 *
 * Streaming-aware by design: [speakIncremental] speaks each complete SENTENCE as it arrives
 * rather than waiting for the full reply, so speech starts within a second or two of the
 * first token instead of after the last one.
 */
class Speaker(context: Context) {

    private companion object { const val TAG = "EdgeLMSpeaker" }

    private var tts: TextToSpeech? = null
    @Volatile private var ready = false
    @Volatile var isSpeaking = false
        private set

    /** Called on the main thread when speech starts / stops, for the waveform. */
    var onStateChange: ((speaking: Boolean) -> Unit)? = null

    /** How much of the incoming text has already been handed to the engine. */
    private var spokenUpTo = 0
    private var seq = 0

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            ready = status == TextToSpeech.SUCCESS
            if (ready) {
                tts?.language = Locale.getDefault().takeIf {
                    tts?.isLanguageAvailable(it) == TextToSpeech.LANG_AVAILABLE
                } ?: Locale.US
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) = setSpeaking(true)
                    override fun onDone(id: String?) = setSpeaking(false)
                    @Deprecated("kept for API < 21 compatibility")
                    override fun onError(id: String?) = setSpeaking(false)
                    override fun onError(id: String?, code: Int) = setSpeaking(false)
                })
            } else {
                Log.w(TAG, "TextToSpeech unavailable (status=$status) — replies stay silent")
            }
        }
    }

    private fun setSpeaking(on: Boolean) {
        // The engine reports per-utterance; with sentence-by-sentence queueing we only want
        // to report "stopped" once the queue actually drains.
        isSpeaking = on || (tts?.isSpeaking == true)
        onStateChange?.let { cb -> android.os.Handler(android.os.Looper.getMainLooper()).post { cb(isSpeaking) } }
    }

    /** Start a new reply; forget anything already spoken. */
    fun reset() {
        spokenUpTo = 0
        runCatching { tts?.stop() }
        setSpeaking(false)
    }

    /**
     * Speak whatever complete sentences [full] has gained since the last call.
     *
     * Sentence granularity rather than per token: handing the engine fragments makes it
     * read with wrong prosody and stutter at every boundary. Waiting for the whole reply
     * would mean silence for the length of a generation.
     */
    fun speakIncremental(full: String) {
        if (!ready) return
        if (full.length <= spokenUpTo) return
        val pending = full.substring(spokenUpTo)
        val cut = lastSentenceEnd(pending)
        if (cut <= 0) return
        enqueue(pending.substring(0, cut))
        spokenUpTo += cut
    }

    /** Speak the tail that [speakIncremental] left unsaid (the final partial sentence). */
    fun flush(full: String) {
        if (!ready || full.length <= spokenUpTo) return
        enqueue(full.substring(spokenUpTo))
        spokenUpTo = full.length
    }

    private fun enqueue(raw: String) {
        val text = strip(raw).trim()
        if (text.isEmpty()) return
        setSpeaking(true)
        tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "edgelm-${seq++}")
    }

    fun stop() {
        runCatching { tts?.stop() }
        spokenUpTo = 0
        setSpeaking(false)
    }

    fun shutdown() {
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
    }

    /** Index just past the last sentence terminator, or 0 if there isn't a complete one. */
    private fun lastSentenceEnd(s: String): Int {
        var idx = -1
        for (i in s.indices) {
            val c = s[i]
            if (c == '.' || c == '!' || c == '?' || c == '\n') idx = i
        }
        return if (idx >= 0) idx + 1 else 0
    }

    /**
     * Strip Markdown before speaking. A TTS engine reads "asterisk asterisk important
     * asterisk asterisk" literally, and code fences turn into unreadable noise.
     */
    private fun strip(s: String): String = s
        .replace(Regex("```[\\s\\S]*?```"), " (code block) ")
        .replace(Regex("`([^`]*)`"), "$1")
        .replace(Regex("^#{1,6}\\s*", RegexOption.MULTILINE), "")
        .replace(Regex("\\*\\*([^*]*)\\*\\*"), "$1")
        .replace(Regex("(?<![*\\w])\\*([^*\\n]+)\\*"), "$1")
        .replace(Regex("~~([^~]*)~~"), "$1")
        .replace(Regex("\\[([^\\]]*)\\]\\([^)]*\\)"), "$1")
        .replace(Regex("^\\s*[-*+]\\s+", RegexOption.MULTILINE), "")
        .replace(Regex("^\\s*&gt;\\s*", RegexOption.MULTILINE), "")
}
