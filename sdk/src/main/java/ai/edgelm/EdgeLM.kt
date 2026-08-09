package ai.edgelm

import android.content.Context
import android.content.Intent
import android.net.Uri
import ai.edgelm.internal.RuntimeConnection
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** Thrown when the EdgeLM Runtime app is missing or doesn't respond — instead of hanging. */
class EdgeLMUnavailableException(message: String) : RuntimeException(message)

/**
 * EdgeLM public SDK — Phase 0.
 *
 * The entire point of this object is that an app author never sees Binder, AIDL,
 * mmap, or llama.cpp. They call [chat] and collect a Flow of tokens.
 *
 *     EdgeLM.initialize(context)
 *     EdgeLM.chat("llama-3.2-3b", "Hello").collect { print(it) }
 */
object EdgeLM {

    @Volatile private var connection: RuntimeConnection? = null

    /** Scheduling priority classes for [chat] — higher is admitted to the engine first. */
    const val FOREGROUND = 3
    const val INTERACTIVE = 2
    const val BATCH = 1
    const val BACKGROUND = 0

    private const val RUNTIME_PACKAGE = "ai.edgelm.runtime"

    /** Runtime availability on this device — check before [chat] to branch cleanly. */
    enum class Status { AVAILABLE, NOT_INSTALLED }

    /** Cheap presence check (no bind). Lets an app fall back or prompt install up front. */
    fun status(context: Context): Status =
        if (runCatching { context.packageManager.getPackageInfo(RUNTIME_PACKAGE, 0); true }.getOrDefault(false))
            Status.AVAILABLE else Status.NOT_INSTALLED

    /** Send the user to the runtime's store page (market:// with web fallback). Safe no-op on failure. */
    fun promptInstall(context: Context) {
        val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$RUNTIME_PACKAGE"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val web = Intent(Intent.ACTION_VIEW,
            Uri.parse("https://play.google.com/store/apps/details?id=$RUNTIME_PACKAGE"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(market) }
            .onFailure { runCatching { context.startActivity(web) } }
    }

    /** Bind to the shared runtime service. Idempotent. */
    fun initialize(context: Context) {
        if (connection == null) {
            synchronized(this) {
                if (connection == null) {
                    connection = RuntimeConnection(context.applicationContext).also { it.bind() }
                }
            }
        }
    }

    /**
     * Stream a completion from the shared, on-device runtime.
     * Cold Flow: work starts on collect, cancels when the collector's scope cancels
     * (which propagates a Binder cancel() down to the decode loop).
     *
     * Pass a stable [sessionId] to continue a conversation: prior turns stay in the
     * warm KV cache and aren't re-prefilled. Default "" = stateless one-shot.
     */
    fun chat(
        model: String,
        prompt: String,
        sessionId: String = "",
        priority: Int = INTERACTIVE,
    ): Flow<String> {
        val conn = connection ?: error("Call EdgeLM.initialize(context) first")
        return conn.stream(model, sessionId, prompt, priority)
    }

    // ---- Multimodal: vision + speech (Phase 2) --------------------------------
    //
    // Same shape as [chat] — a cold Flow<String> you collect. The bytes travel over a
    // pipe, so a full-resolution photo or a minute of audio is fine; nothing is read
    // until you collect, and cancelling the collector cancels the decode.
    //
    // Your app must declare the matching capability in ITS manifest (the SDK only
    // declares CHAT for you):
    //   <uses-permission android:name="ai.edgelm.VISION" />
    //   <uses-permission android:name="ai.edgelm.AUDIO" />
    // Both are grant-on-first-use, so there's no consent screen to launch.

    /**
     * Ask about an image, entirely on-device. [image] is a content:// or file:// Uri
     * (a photo picker result works directly); [prompt] defaults to a description.
     *
     * Errors surface as an exception on the Flow — most commonly "vision model
     * unavailable" when no vision model has been installed in the EdgeLM Runtime app.
     */
    fun caption(context: Context, image: Uri, prompt: String = ""): Flow<String> {
        val conn = connection ?: error("Call EdgeLM.initialize(context) first")
        val app = context.applicationContext
        return conn.describeImage(prompt) {
            app.contentResolver.openInputStream(image)
                ?: throw EdgeLMUnavailableException("cannot open image $image")
        }
    }

    /** [caption] for bytes you already hold (e.g. a JPEG you just compressed). */
    fun caption(image: ByteArray, prompt: String = ""): Flow<String> {
        val conn = connection ?: error("Call EdgeLM.initialize(context) first")
        return conn.describeImage(prompt) { image.inputStream() }
    }

    /**
     * Transcribe speech — or answer a question about what was said — entirely on-device.
     * [audio] is a wav/mp3/flac Uri; an empty [prompt] transcribes verbatim.
     */
    fun transcribe(context: Context, audio: Uri, prompt: String = ""): Flow<String> {
        val conn = connection ?: error("Call EdgeLM.initialize(context) first")
        val app = context.applicationContext
        return conn.transcribeAudio(prompt) {
            app.contentResolver.openInputStream(audio)
                ?: throw EdgeLMUnavailableException("cannot open audio $audio")
        }
    }

    /** [transcribe] for bytes you already hold (e.g. a WAV you just recorded). */
    fun transcribe(audio: ByteArray, prompt: String = ""): Flow<String> {
        val conn = connection ?: error("Call EdgeLM.initialize(context) first")
        return conn.transcribeAudio(prompt) { audio.inputStream() }
    }

    /**
     * **Live captions.** Opens the microphone and emits transcribed text as the user speaks;
     * cancelling the collector's scope stops the mic and finishes the last utterance.
     *
     *     lifecycleScope.launch {
     *         EdgeLM.liveTranscribe().collect { caption.append(it) }
     *     }
     *
     * Your app must hold Android's `RECORD_AUDIO` (request it as usual — the SDK
     * deliberately does not declare it for you) plus `ai.edgelm.AUDIO`.
     *
     * **Latency is one utterance, not one word** (typically 1–3 s). mtmd audio models have
     * no streaming encoder, so the runtime cuts the stream at natural pauses and transcribes
     * each phrase whole. If the model can't keep up with continuous speech, the runtime drops
     * the oldest pending utterance rather than drifting further behind — expect gaps, not lag.
     *
     * @param prompt "" transcribes verbatim; anything else is applied to every utterance
     *               (e.g. "Translate to French.").
     */
    fun liveTranscribe(prompt: String = ""): Flow<String> {
        val conn = connection ?: error("Call EdgeLM.initialize(context) first")
        return conn.liveTranscribe(prompt) { out, stopped -> captureMic(out, stopped) }
    }

    /**
     * [liveTranscribe] against your own audio source rather than the microphone — a call
     * recording, a media stream, a socket. [pcm] must yield **16 kHz mono signed 16-bit
     * little-endian PCM with no WAV header**; the runtime does the framing.
     */
    fun liveTranscribeFrom(prompt: String = "", pcm: () -> java.io.InputStream): Flow<String> {
        val conn = connection ?: error("Call EdgeLM.initialize(context) first")
        return conn.liveTranscribe(prompt) { out, stopped ->
            pcm().use { input ->
                val buf = ByteArray(8 * 1024)
                while (!stopped()) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) out.write(buf, 0, n)
                }
            }
        }
    }

    // ---- Spoken questions -----------------------------------------------------
    //
    // Ultravox is a speech-LLM, not a transcriber: it takes audio AND a text instruction and
    // generates from both. That gives two genuinely different ways to answer a spoken
    // question, and they are not interchangeable — see each function.

    /**
     * The instruction that turns a speech model from a transcriber into an answerer.
     *
     * Kept plain on purpose. A longer version explaining that "the audio contains a question,
     * do not transcribe it" made small models reply "please provide the transcription" — a
     * meta-instruction about the audio reads as a task about text they were never given.
     * Address the model as something that can hear, because it can.
     */
    private const val ANSWER_PROMPT = "Answer the question."

    /**
     * **Direct**: the speech model itself answers the spoken question — one model, one pass.
     *
     * It hears delivery, not just words, so tone and emphasis are available to it. The
     * trade-off is quality and opacity: the catalog's Ultravox is a Llama-3.2-**1B**, and if
     * it mishears you there's no transcript to explain why the answer is odd. Prefer
     * [askByVoice] when you want good answers; use this to show what a speech-LLM adds.
     */
    fun askSpoken(audio: ByteArray, prompt: String = ""): Flow<String> =
        transcribe(audio, prompt.ifBlank { ANSWER_PROMPT })

    /**
     * **Two-stage**: the speech model transcribes, then your active *chat* model answers.
     *
     * Better answers — the chat model can be several times larger than the speech one — and
     * [onTranscript] hands you what was actually heard, so a misheard question is
     * distinguishable from a bad answer. Costs a second generation, and tone is lost: the
     * chat model only ever sees text.
     *
     * Pass a stable [sessionId] to keep spoken turns in one conversation.
     */
    fun askByVoice(
        audio: ByteArray,
        sessionId: String = "",
        onTranscript: ((String) -> Unit)? = null,
    ): Flow<String> = flow {
        val heard = StringBuilder()
        transcribe(audio, "Transcribe the audio verbatim.").collect { heard.append(it) }
        val question = heard.toString().trim()
        if (question.isEmpty())
            throw EdgeLMUnavailableException("nothing was heard in the recording")
        onTranscript?.invoke(question)
        chat("default", question, sessionId, FOREGROUND).collect { emit(it) }
    }

    /**
     * A microphone recorder with the capture parameters the runtime expects (16 kHz mono
     * s16le, speech-tuned source), emitting a complete WAV.
     *
     * Exposed rather than left to each app because getting this wrong — 44.1 kHz, stereo, an
     * AAC container — produces failures that look like a bad model rather than a bad config.
     */
    fun recorder(): VoiceRecorder = VoiceRecorder()

    /** Start, speak, [stop] — returns a WAV ready for [askByVoice] / [askSpoken]. */
    class VoiceRecorder internal constructor() {
        private var record: android.media.AudioRecord? = null
        private var worker: Thread? = null
        private val pcm = java.io.ByteArrayOutputStream()
        @Volatile private var running = false

        val isRecording: Boolean get() = running

        /** false if the mic can't be opened (permission revoked, device busy). */
        fun start(): Boolean {
            val min = android.media.AudioRecord.getMinBufferSize(
                RATE, android.media.AudioFormat.CHANNEL_IN_MONO,
                android.media.AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) return false
            val r = runCatching {
                android.media.AudioRecord(
                    android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                    android.media.AudioFormat.CHANNEL_IN_MONO,
                    android.media.AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE))
            }.getOrNull() ?: return false
            if (r.state != android.media.AudioRecord.STATE_INITIALIZED) { r.release(); return false }
            synchronized(pcm) { pcm.reset() }
            record = r; running = true
            r.startRecording()
            worker = Thread({
                val buf = ByteArray(4096)
                while (running) {
                    val n = r.read(buf, 0, buf.size)
                    if (n > 0) synchronized(pcm) { pcm.write(buf, 0, n) }
                }
            }, "edgelm-voice").apply { isDaemon = true; start() }
            return true
        }

        /** Stop and return a WAV, or null if nothing usable was captured. */
        fun stop(): ByteArray? {
            running = false
            worker?.join(1_000); worker = null
            record?.let { runCatching { it.stop() }; it.release() }; record = null
            val data = synchronized(pcm) { pcm.toByteArray() }
            return if (data.size < RATE) null else wavOf(data)   // < 0.5 s is not a question
        }
    }

    private const val RATE = 16_000

    /** Raw PCM → WAV. mtmd identifies audio by magic bytes, so the header is what matters. */
    private fun wavOf(pcm: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(44 + pcm.size)
        fun i32(v: Int) = out.write(java.nio.ByteBuffer.allocate(4)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(v).array())
        fun i16(v: Int) = out.write(java.nio.ByteBuffer.allocate(2)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array())
        out.write("RIFF".toByteArray()); i32(36 + pcm.size); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray())
        i32(16); i16(1); i16(1)
        i32(RATE); i32(RATE * 2); i16(2); i16(16)
        out.write("data".toByteArray()); i32(pcm.size); out.write(pcm)
        return out.toByteArray()
    }

    /**
     * Mic → the runtime's pipe, in the format [liveTranscribe] promises. Lives in the SDK so
     * every consumer gets the same capture parameters as the VAD was tuned against; an app
     * quietly recording at 44.1 kHz would break segmentation in ways that look like a bad model.
     */
    private fun captureMic(out: java.io.OutputStream, stopped: () -> Boolean) {
        val min = android.media.AudioRecord.getMinBufferSize(
            RATE, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT)
        require(min > 0) { "microphone unavailable on this device" }
        val record = android.media.AudioRecord(
            android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION,   // the mic tuned for speech
            RATE, android.media.AudioFormat.CHANNEL_IN_MONO,
            android.media.AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE))
        if (record.state != android.media.AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("could not open the microphone — is RECORD_AUDIO granted?")
        }
        try {
            record.startRecording()
            val buf = ByteArray(4 * 1024)
            while (!stopped()) {
                val n = record.read(buf, 0, buf.size)
                if (n > 0) out.write(buf, 0, n) else if (n < 0) break
            }
        } finally {
            runCatching { record.stop() }
            record.release()
        }
    }

    /** Models currently warm in the shared runtime (diagnostics). */
    suspend fun warmModels(): List<String> =
        (connection ?: error("not initialized")).warmModels()

    /** AI capability ids for [permissions]. Match the manifest `ai.edgelm.*` permissions. */
    const val CAP_CHAT = "chat"
    const val CAP_EMBED = "embed"
    const val CAP_VISION = "vision"
    const val CAP_AUDIO = "audio"
    const val CAP_BACKGROUND_INFERENCE = "background_inference"

    /**
     * Permission facade (arch doc Part 7). Low-risk capabilities (chat/embed/vision/audio)
     * are grant-on-first-use — you don't need to request them. High-risk ones
     * (background_inference) require [Permissions.request], which launches the EdgeLM
     * consent screen; re-check [Permissions.has] afterwards.
     */
    fun permissions(): Permissions =
        Permissions(connection ?: error("Call EdgeLM.initialize(context) first"))

    class Permissions internal constructor(private val conn: RuntimeConnection) {
        /** Does this app currently hold [capability]? */
        suspend fun has(capability: String): Boolean = conn.hasCapability(capability)

        /** Is [capability] high-risk (needs [request] + user consent) vs grant-on-first-use? */
        suspend fun needsConsent(capability: String): Boolean = conn.capabilityNeedsConsent(capability)

        /**
         * Launch the EdgeLM consent screen for a high-risk [capability]. Fire-and-forget;
         * poll [has] afterwards (e.g. in onResume) to see the user's decision. No-op-safe:
         * if the runtime isn't installed the Intent simply won't resolve.
         */
        fun request(context: Context, capability: String) {
            val intent = Intent("ai.edgelm.REQUEST_CAPABILITY")
                .setPackage(RUNTIME_PACKAGE)
                .putExtra("ai.edgelm.extra.CAPABILITY", capability)
                .putExtra("ai.edgelm.extra.PACKAGE", context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
        }
    }

    fun shutdown() {
        connection?.unbind()
        connection = null
    }
}
