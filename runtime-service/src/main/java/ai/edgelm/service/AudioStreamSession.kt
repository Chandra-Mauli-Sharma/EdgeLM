package ai.edgelm.service

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Live captions on top of a model that has no streaming encoder.
 *
 * Ultravox (and every other mtmd audio model) is **one-shot**: it wants a complete clip,
 * encodes it in a single pass, and answers. There is no partial/causal decode to tap. So
 * "live" here means *utterance-live*, not word-live: we watch the incoming PCM, cut it at
 * natural speech boundaries, and transcribe each utterance the moment the speaker pauses.
 * Latency is therefore one utterance (typically 1–3 s), not one word.
 *
 * The alternative — fixed sliding windows — re-encodes overlapping audio and forces you to
 * stitch and de-duplicate the resulting text, which reads worse and costs more. Cutting on
 * silence gives the model exactly the input shape it was trained on: a whole spoken phrase.
 *
 * **Input format is fixed and unwrapped**: 16 kHz, mono, signed 16-bit little-endian PCM,
 * no WAV header. We are doing the framing, so a container would only get in the way; each
 * cut utterance gets its own RIFF header on the way out to mtmd (which sniffs magic bytes).
 *
 * Threading: [run] reads and segments on the calling thread; a second thread drains the
 * utterance queue and transcribes. That split matters — transcription can easily be slower
 * than real time on CPU, and if it ran inline the pipe would fill, blocking the *app's*
 * recording thread and corrupting the capture. See [queue] for what happens when it does
 * fall behind.
 */
class AudioStreamSession(
    private val input: InputStream,
    /** WAV bytes → transcript. Blocking; runs on the transcriber thread. */
    private val transcribe: (ByteArray) -> String,
    /** Called with each utterance's text, in order. */
    private val emit: (String) -> Unit,
    private val cancelled: () -> Boolean,
) {

    companion object {
        private const val TAG = "EdgeLMAudioStream"

        const val RATE = 16_000
        private const val FRAME_MS = 20
        private const val FRAME_SAMPLES = RATE * FRAME_MS / 1000      // 320
        const val FRAME_BYTES = FRAME_SAMPLES * 2                     // 640

        // Onset needs 3 loud frames (60 ms) so a door click doesn't open an utterance.
        private const val ONSET_FRAMES = 3
        // Release waits 500 ms of quiet — shorter and we'd cut mid-sentence on the natural
        // pauses inside a phrase ("the thing is ... it broke").
        private const val RELEASE_FRAMES = 25
        // Keep 200 ms of pre-onset audio: by the time energy crosses the threshold the first
        // consonant is already gone, and models mis-hear a clipped leading phoneme.
        private const val PREROLL_FRAMES = 10

        private const val MIN_UTTERANCE_MS = 400          // shorter than this is a cough
        private const val MAX_UTTERANCE_MS = 12_000       // force a cut; someone is monologuing

        // Speech must be this many times above the tracked noise floor, with an absolute
        // floor so a perfectly silent room doesn't make every rustle "speech".
        private const val SPEECH_FACTOR = 3.0
        private const val MIN_ABS_RMS = 220.0

        /** Utterances waiting on the transcriber. Small on purpose — see [run]. */
        private const val QUEUE_DEPTH = 3
    }

    private val queue = ArrayBlockingQueue<ByteArray>(QUEUE_DEPTH)
    @Volatile private var producerDone = false
    @Volatile private var dropped = 0

    /**
     * Read until EOF (or cancellation), emitting a transcript per utterance.
     * Blocking; call on a worker thread. Returns the number of utterances transcribed.
     */
    fun run(): Int {
        var transcribed = 0
        val consumer = Thread({
            while (true) {
                val wav = queue.poll(100, TimeUnit.MILLISECONDS)
                if (wav == null) {
                    if (producerDone && queue.isEmpty()) break
                    if (cancelled()) break
                    continue
                }
                if (cancelled()) break
                val text = runCatching { transcribe(wav) }.getOrElse {
                    Log.w(TAG, "utterance transcribe failed: ${it.message}"); ""
                }.trim()
                if (text.isNotEmpty()) { transcribed++; runCatching { emit("$text ") } }
            }
        }, "edgelm-caption").apply { isDaemon = true }
        consumer.start()

        try {
            segment()
        } finally {
            producerDone = true
            consumer.join(30_000)
        }
        if (dropped > 0) Log.w(TAG, "dropped $dropped utterance(s): transcription slower than speech")
        return transcribed
    }

    /** Energy VAD over 20 ms frames; pushes complete utterances onto [queue]. */
    private fun segment() {
        val frame = ByteArray(FRAME_BYTES)
        val preroll = ArrayDeque<ByteArray>(PREROLL_FRAMES)
        val utterance = ByteArrayOutputStream(RATE * 2 * 4)

        var noiseFloor = MIN_ABS_RMS
        var loudRun = 0
        var quietRun = 0
        var inSpeech = false
        val maxBytes = MAX_UTTERANCE_MS / 1000.0 * RATE * 2

        while (!cancelled()) {
            if (!readFully(frame)) break          // EOF (or a short tail we discard)

            val rms = rms(frame)
            // Track the floor only while we believe we're in silence, so a long sentence
            // can't drag the threshold up and swallow the end of itself.
            if (!inSpeech) noiseFloor = 0.95 * noiseFloor + 0.05 * rms
            val threshold = maxOf(noiseFloor * SPEECH_FACTOR, MIN_ABS_RMS)
            val loud = rms > threshold

            if (!inSpeech) {
                preroll.addLast(frame.copyOf())
                if (preroll.size > PREROLL_FRAMES) preroll.removeFirst()
                loudRun = if (loud) loudRun + 1 else 0
                if (loudRun >= ONSET_FRAMES) {
                    inSpeech = true; quietRun = 0
                    preroll.forEach { utterance.write(it, 0, it.size) }
                    preroll.clear()
                }
            } else {
                utterance.write(frame, 0, frame.size)
                quietRun = if (loud) 0 else quietRun + 1
                if (quietRun >= RELEASE_FRAMES || utterance.size() >= maxBytes) {
                    flush(utterance)
                    inSpeech = false; loudRun = 0; quietRun = 0
                }
            }
        }
        // Whatever was still being spoken when the stream ended is worth transcribing.
        if (inSpeech) flush(utterance)
    }

    /** Hand a finished utterance to the transcriber, dropping the OLDEST if we're behind. */
    private fun flush(utterance: ByteArrayOutputStream) {
        val pcm = utterance.toByteArray()
        utterance.reset()
        if (pcm.size < MIN_UTTERANCE_MS / 1000.0 * RATE * 2) return

        val wav = wav(pcm)
        // Backpressure policy: when the model can't keep up we drop the OLDEST pending
        // utterance, not the newest. Live captions that lag further behind every second are
        // useless; captions with an occasional gap still track the conversation.
        while (!queue.offer(wav)) {
            if (queue.poll() != null) dropped++
            if (cancelled()) return
        }
    }

    /** Read exactly [buf].size bytes; false at EOF (a partial trailing frame is dropped). */
    private fun readFully(buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    /** Root-mean-square amplitude of one s16le frame. */
    private fun rms(frame: ByteArray): Double {
        var sum = 0.0
        var i = 0
        while (i + 1 < frame.size) {
            val s = ((frame[i + 1].toInt() shl 8) or (frame[i].toInt() and 0xFF)).toShort().toInt()
            sum += (s * s).toDouble()
            i += 2
        }
        return Math.sqrt(sum / (frame.size / 2))
    }

    /** Wrap raw PCM in a 44-byte RIFF header — mtmd identifies audio by magic bytes. */
    private fun wav(pcm: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(44 + pcm.size)
        fun i32(v: Int) = out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
        fun i16(v: Int) = out.write(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array())
        out.write("RIFF".toByteArray()); i32(36 + pcm.size); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray())
        i32(16); i16(1); i16(1)                   // PCM, mono
        i32(RATE); i32(RATE * 2); i16(2); i16(16) // rate, byte rate, block align, bits
        out.write("data".toByteArray()); i32(pcm.size); out.write(pcm)
        return out.toByteArray()
    }
}
