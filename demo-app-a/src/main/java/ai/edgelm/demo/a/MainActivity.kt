package ai.edgelm.demo.a

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import ai.edgelm.EdgeLM
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Demo A — the simplest possible EdgeLM consumer, across all three modalities.
 * It never sees Binder, mmap, mtmd, or llama.cpp: it calls EdgeLM.chat() /
 * EdgeLM.caption() / EdgeLM.liveTranscribe() and streams the answer.
 *
 * Run BOTH demo A and demo B against the running runtime-service, then measure
 * with tools/measure_memory.sh to confirm the weights are shared (Phase 0 gate).
 *
 * Vision/speech need a runtime built with -DEDGELM_VISION=ON *and* the matching model
 * installed (`edgelm pull smolvlm-500m` / `edgelm pull ultravox-1b`). Without those the
 * Flow fails with a readable "model unavailable" message rather than hanging — which is
 * exactly the degradation path a real consumer app should show its user.
 */
class MainActivity : ComponentActivity() {

    private lateinit var out: TextView
    private lateinit var status: TextView
    private var micButton: Button? = null
    private var voiceButton: Button? = null

    /** Non-null while live captions are running; cancelling it stops the mic. */
    private var liveJob: Job? = null

    /** Push-to-talk recorder for voice Q&A. The SDK owns the capture parameters. */
    private val recorder = EdgeLM.recorder()

    /** Photo picker. GetContent (not PickVisualMedia) so it works on every API 26+ device. */
    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) { status.text = "no image chosen"; return@registerForActivityResult }
        stream("caption", EdgeLM.caption(this, uri, "Describe this image in one short paragraph."))
    }

    /** Set just before prompting for the mic; run if the user grants it. */
    private var pendingMicAction: (() -> Unit)? = null
    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pendingMicAction
        pendingMicAction = null
        if (granted) action?.invoke() else status.text = "microphone permission denied"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EdgeLM.initialize(this)

        out = TextView(this).apply { textSize = 15f; setPadding(24, 24, 24, 24) }
        status = TextView(this).apply { textSize = 13f; setPadding(24, 8, 24, 8) }

        val chatBtn = Button(this).apply { text = "Generate (Demo A)" }
        val imageBtn = Button(this).apply { text = "Describe an image" }
        val micBtn = Button(this).apply { text = "Live captions" }
        val voiceBtn = Button(this).apply { text = "Ask by voice" }
        micButton = micBtn
        voiceButton = voiceBtn

        // Multi-turn demo: same sessionId across taps => KV is reused, so the model
        // remembers earlier turns WITHOUT us resending them (see PHASE1-KV-POOLING).
        val session = "demo-a-chat"
        var turn = 0
        chatBtn.setOnClickListener {
            turn++
            // Turn 1 states a fact; turn 2 asks the model to recall it. If session
            // KV reuse works, turn 2 answers correctly though we never resend turn 1.
            val prompt = if (turn == 1)
                "Remember: my favorite color is green. Reply with just 'ok'."
            else
                "What is my favorite color? Answer in one short sentence."
            stream("turn $turn", EdgeLM.chat("default", prompt, session, EdgeLM.FOREGROUND))
        }

        imageBtn.setOnClickListener { pickImage.launch("image/*") }

        micBtn.setOnClickListener { withMic { toggleLiveCaptions() } }
        voiceBtn.setOnClickListener { withMic { toggleVoiceQuestion() } }

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            addView(chatBtn)
            addView(imageBtn)
            addView(micBtn)
            addView(voiceBtn)
            addView(status)
            addView(ScrollView(this@MainActivity).apply { addView(out) })
        })
    }

    /** Run [action] holding RECORD_AUDIO, prompting for it first if necessary. */
    private fun withMic(action: () -> Unit) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED) action()
        else { pendingMicAction = action; askMic.launch(Manifest.permission.RECORD_AUDIO) }
    }

    /**
     * Push to talk: record, then let EdgeLM transcribe the question and the chat model answer
     * it. The SDK does both stages — the app only starts and stops the recorder.
     */
    private fun toggleVoiceQuestion() {
        if (recorder.isRecording) {
            val wav = recorder.stop()
            voiceButton?.text = "Ask by voice"
            if (wav == null) { status.text = "nothing recorded"; return }
            out.text = ""
            status.text = "hearing your question…"
            lifecycleScope.launch {
                try {
                    EdgeLM.askByVoice(wav, sessionId = "demo-a-voice",
                        onTranscript = { heard -> out.append("“$heard”\n\n") })
                        .collect { out.append(it) }
                    status.text = "answered"
                } catch (t: Throwable) {
                    if (t !is CancellationException) status.text = "error: ${t.message}"
                }
            }
            return
        }
        if (!recorder.start()) { status.text = "microphone unavailable"; return }
        voiceButton?.text = "Stop & ask"
        status.text = "listening — ask your question, then tap again"
        out.text = ""
    }

    /**
     * Start/stop live captions. The SDK owns the microphone here — we just collect a Flow,
     * and cancelling the job is what stops recording, so there's no recorder state to manage.
     * Text arrives one utterance at a time, on each pause in speech.
     */
    private fun toggleLiveCaptions() {
        liveJob?.let { job ->
            job.cancel()
            liveJob = null
            micButton?.text = "Live captions"
            status.text = "captions stopped"
            return
        }
        out.text = ""
        status.text = "listening… captions appear when you pause"
        micButton?.text = "Stop captions"
        liveJob = lifecycleScope.launch {
            try {
                EdgeLM.liveTranscribe().collect { out.append(it) }
                status.text = "stream ended"
            } catch (t: Throwable) {
                if (t !is CancellationException) status.text = "error: ${t.message}"
            } finally {
                liveJob = null
                micButton?.text = "Live captions"
            }
        }
    }

    /** Collect any EdgeLM Flow into the output view, with timing and readable errors. */
    private fun stream(label: String, flow: Flow<String>) {
        out.text = ""
        status.text = "$label…"
        var chunks = 0
        var firstNs = 0L
        lifecycleScope.launch {
            try {
                flow.collect { chunk ->
                    if (firstNs == 0L) firstNs = System.nanoTime()
                    out.append(chunk); chunks++
                }
                val decodeS = if (firstNs > 0L) (System.nanoTime() - firstNs) / 1e9 else 0.0
                val tps = if (chunks > 1 && decodeS > 0) (chunks - 1) / decodeS else 0.0
                status.text = "%s · %d chunks · %.1f tok/s".format(label, chunks, tps)
            } catch (t: Throwable) {
                if (t !is CancellationException) status.text = "error: ${t.message}"
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // Never hold the mic while backgrounded — that's the battery/privacy complaint every
        // voice app eventually gets. lifecycleScope would outlive onStop, so cancel explicitly.
        liveJob?.cancel()
        liveJob = null
        micButton?.text = "Live captions"
        if (recorder.isRecording) { recorder.stop(); voiceButton?.text = "Ask by voice" }
    }
}
