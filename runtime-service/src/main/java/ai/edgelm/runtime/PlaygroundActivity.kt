package ai.edgelm.runtime

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import ai.edgelm.contract.IEdgeLMService
import ai.edgelm.contract.ITokenCallback

/**
 * A minimal chat playground to verify the runtime + active model actually work.
 *
 * Binds the shared runtime directly (the runtime app holds USE_RUNTIME) and streams
 * tokens back via [ITokenCallback], showing throughput and any error verbatim — so a
 * user (or you) can confirm end-to-end inference without needing a separate app.
 */
class PlaygroundActivity : ComponentActivity() {

    private val bg = Color.parseColor("#0B0E10")
    private val carbon = Color.parseColor("#14181B")
    private val mist = Color.parseColor("#EEF2F0")
    private val fog = Color.parseColor("#B4C0C5")
    private val green = Color.parseColor("#9BFF3C")
    private val steel = Color.parseColor("#84939B")
    private val amber = Color.parseColor("#FFD166")
    private val red = Color.parseColor("#FF6B7A")

    private val PRIORITY_FOREGROUND = 3
    /** Capture rate for every audio path here — matches what the runtime's VAD expects. */
    private val RATE = 16_000
    private var sessionId = "playground-${System.currentTimeMillis()}"

    private var service: IEdgeLMService? = null
    @Volatile private var generating = false
    @Volatile private var currentRequestId = 0L
    @Volatile private var cancelledByUser = false

    private lateinit var transcript: LinearLayout
    private lateinit var scroller: ScrollView
    private lateinit var input: EditText
    private lateinit var sendBtn: Button
    private lateinit var statusLine: TextView
    private lateinit var modeRow: LinearLayout
    private lateinit var chipScroller: HorizontalScrollView

    // The assistant bubble currently being streamed into.
    private var streamingView: TextView? = null
    private val streamBuffer = StringBuilder()

    // ---- Modality ------------------------------------------------------------
    // The Playground exists to prove the runtime works end to end without a second app
    // installed. Once vision and speech shipped, a chat-only Playground could only
    // demonstrate a third of what the runtime does.
    private enum class Mode { CHAT, IMAGE, SPEECH }
    private var mode = Mode.CHAT

    /** True while the mic is open for live captions. */
    @Volatile private var capturing = false

    /** True while buffering a whole clip for record-then-ask. */
    @Volatile private var recordingClip = false

    /**
     * Everything live captions have produced this session. A prompt on the *live* path is
     * applied per utterance — fine for "what language is this", useless for "summarise what
     * was said" — so questions about the conversation as a whole run against this instead.
     */
    private val captionLog = StringBuilder()

    private lateinit var wave: WaveformView
    private lateinit var speechActions: HorizontalScrollView
    private lateinit var speechHint: TextView
    private lateinit var recordBtn: Button
    private lateinit var askVoiceBtn: Button
    private lateinit var askDirectBtn: Button
    private lateinit var askTranscriptBtn: Button

    /**
     * What to do with the clip once recording stops. One recorder, three destinations —
     * transcribe it, have the CHAT model answer it, or have the speech model answer it.
     */
    private enum class RecAction { TRANSCRIBE, ASK_CHAT, ASK_DIRECT }
    private var recAction = RecAction.TRANSCRIBE

    /**
     * Turns the speech-LLM from a transcriber into an answerer.
     *
     * Deliberately plain. The first version explained the situation — "The audio contains a
     * question from the user… do not transcribe it" — and small models answered things like
     * "please provide the transcription", because a meta-instruction ABOUT the audio reads as
     * a task about text they haven't been given. Speak to it as if it can hear, because it can.
     */
    private val ANSWER_PROMPT = "Answer the question."

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) captionImage(uri)
    }
    /** Set just before launching the permission prompt; run if the user grants. */
    private var pendingMicAction: (() -> Unit)? = null
    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pendingMicAction
        pendingMicAction = null
        if (granted) action?.invoke() else toastLine("Microphone permission denied.")
    }

    /** Run [action] with RECORD_AUDIO held, prompting for it first if necessary. */
    private fun withMic(action: () -> Unit) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED) action()
        else { pendingMicAction = action; askMic.launch(Manifest.permission.RECORD_AUDIO) }
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = IEdgeLMService.Stub.asInterface(binder); updateStatus()
        }
        override fun onServiceDisconnected(name: ComponentName?) { service = null; updateStatus() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            SystemBarStyle.dark(Color.TRANSPARENT),
            SystemBarStyle.dark(Color.TRANSPARENT),
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(bg)
            setPadding(dp(18), dp(44), dp(18), dp(14))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Playground"; textSize = 22f; setTextColor(mist); setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        })
        // Mute: spoken replies are welcome in a car and unwelcome in an office, and that
        // changes minute to minute — so it's a one-tap toggle, not a settings screen.
        val muteBtn = Button(this).apply {
            isAllCaps = false; textSize = 13.5f
            background = ghostBg(); stateListAnimator = null
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        fun paintMute() {
            val on = speakReplies
            muteBtn.text = if (on) "Voice" else "Muted"
            muteBtn.setTextColor(if (on) green else steel)
            muteBtn.setIcon(if (on) R.drawable.ic_volume_on else R.drawable.ic_volume_off,
                if (on) green else steel)
        }
        paintMute()
        muteBtn.setOnClickListener {
            speakReplies = !speakReplies
            if (!speakReplies) { speaker.stop(); hideWaveUnlessSpeaking() }
            paintMute()
        }
        header.addView(muteBtn)
        header.addView(Button(this).apply {
            text = "Clear"; isAllCaps = false; textSize = 13.5f
            setTextColor(steel); background = ghostBg(); stateListAnimator = null
            setPadding(dp(16), dp(8), dp(16), dp(8))
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
                .apply { marginStart = dp(8) }
            setOnClickListener { clearChat() }
        })
        root.addView(header)
        statusLine = TextView(this).apply {
            textSize = 12.5f; setTextColor(steel); setPadding(0, dp(3), 0, dp(10))
        }
        root.addView(statusLine)

        // Modality switcher. Image/Speech need a -DEDGELM_VISION runtime and their model
        // installed; rather than hide them when that isn't true, we let the attempt fail with
        // the runtime's own message, which tells the user exactly what's missing.
        modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                .apply { bottomMargin = dp(8) }
        }
        root.addView(modeRow)

        // Transcript
        transcript = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroller = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
            isFillViewport = true
            addView(transcript)
        }
        root.addView(scroller)
        addBubble("Send a prompt to check the runtime is answering. Uses the active model.",
            assistant = true, color = fog)

        // One-tap example prompts for quick testing.
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(
            "Say hello 👋",
            "Write a haiku about phones",
            "Explain on-device AI simply",
            "List 3 uses for a local LLM",
            "What's 17 × 23?",
            "Reply using 3 emoji 🎉",
            "Say 'thank you' in French, Japanese & Hindi",
        ).forEach { prompt -> chipRow.addView(chip(prompt)) }
        chipScroller = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) }
            addView(chipRow)
        }
        root.addView(chipScroller)

        // Speech has three distinct jobs and they are NOT interchangeable: caption live,
        // ask about a whole recording, or ask about what's been captioned so far. Only the
        // composer's primary button does live captions; these two do the whole-clip work.
        // Labelled by INTENT, not by which model runs. The old names ("Record & ask",
        // "Ask by voice", "Ask the speech model") differed only in routing — three of them
        // began with "Ask" and the distinction was invisible unless you'd read the code.
        // Tooltips carry the detail so the labels can stay short on a phone.
        recordBtn = smallBtn("Transcribe", R.drawable.ic_record) { toggleRecording(RecAction.TRANSCRIBE) }
            .tip("Record, then write down exactly what was said.")
        askVoiceBtn = smallBtn("Ask a question", R.drawable.ic_mic) { toggleRecording(RecAction.ASK_CHAT) }
            .tip("Speak a question and get an answer. Shows what it heard first.")
        askDirectBtn = smallBtn("Describe the audio", R.drawable.ic_waveform) { toggleRecording(RecAction.ASK_DIRECT) }
            .tip("Ask about the sound itself — tone, delivery, how something was said.")
        askTranscriptBtn = smallBtn("Ask about captions", R.drawable.ic_transcript) { askTranscript() }
            .tip("Answer a question about everything captioned so far.")
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(recordBtn); addView(askVoiceBtn); addView(askDirectBtn); addView(askTranscriptBtn)
        }
        // Scrollable: four actions don't fit a phone width, and shrinking them to fit would
        // make the labels meaningless — which of these you press changes the answer entirely.
        speechActions = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                .apply { topMargin = dp(8) }
            addView(actionRow)
        }
        root.addView(speechActions)

        // One line that names the difference the buttons can't. Without it the row is four
        // verbs with no stated relationship; with it, the split is obvious at a glance.
        speechHint = TextView(this).apply {
            textSize = 12f
            setTextColor(steel)
            visibility = View.GONE
            setPadding(dp(2), dp(8), dp(2), 0)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
        root.addView(speechHint)

        // Input row
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) }
        }
        input = EditText(this).apply {
            hint = "Type a message…"; setHintTextColor(steel); setTextColor(mist); textSize = 15f
            setBackgroundColor(Color.TRANSPARENT)
            background = fieldBg(); setPadding(dp(14), dp(12), dp(14), dp(12))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 4
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        }
        sendBtn = Button(this).apply {
            text = "Send"; isAllCaps = false; setTypeface(typeface, Typeface.BOLD); textSize = 15f
            setTextColor(Color.parseColor("#0B0E10")); background = pillBg(); stateListAnimator = null
            setPadding(dp(20), dp(12), dp(20), dp(12))
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(10) }
            setOnClickListener { onPrimaryAction() }
        }
        // The meter sits directly above the composer — where you're already looking when you
        // press a mic button, and where a reply's speech is happening from.
        wave = WaveformView(this).apply {
            accent = green
            accent2 = Color.parseColor("#2DE3FF")
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(44))
                .apply { topMargin = dp(6); bottomMargin = dp(2) }
        }
        root.addView(wave)

        inputRow.addView(input); inputRow.addView(sendBtn)
        root.addView(inputRow)

        renderModes()
        updateModeUi()

        setContentView(root)
        // Pad by system bars, and by the IME so the input rises above the keyboard.
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(dp(18) + b.left, dp(16) + b.top, dp(18) + b.right, dp(14) + b.bottom)
            insets
        }
    }

    override fun onStart() {
        super.onStart()
        val i = Intent().setComponent(ComponentName(packageName, "ai.edgelm.service.EdgeLMService"))
        runCatching { startForegroundService(i) }
        runCatching { bindService(i, conn, Context.BIND_AUTO_CREATE) }
        updateStatus()
    }
    override fun onDestroy() {
        super.onDestroy()
        speaker.shutdown()      // release the TTS engine's connection
    }

    override fun onStop() {
        super.onStop()
        stopElapsed()
        // Release the mic before we lose the foreground — a backgrounded app holding the
        // microphone is the complaint every voice feature eventually gets.
        if (capturing || recordingClip) {
            capturing = false
            recordingClip = false
            runCatching { service?.cancel(currentRequestId) }
        }
        // Never keep talking once the screen is gone — a backgrounded app narrating to
        // itself is the other half of the "app that won't shut up" complaint.
        speaker.stop()
        wave.visibility = View.GONE; wave.reset()
        runCatching { unbindService(conn) }
    }

    private fun updateStatus() {
        val svc = service
        val warm = runCatching { svc?.warmModels()?.firstOrNull() }.getOrNull()
        val active = ModelStore.activeId(this)?.let { ModelCatalog.byId(it)?.name ?: it }
        statusLine.text = when {
            svc == null -> "○ Connecting to runtime…"
            active == null -> "● Connected · no model installed — download one first"
            warm != null -> "● Connected · $warm (warm)"
            else -> "● Connected · $active (loads on first message)"
        }
        statusLine.setTextColor(if (svc != null && active != null) green else if (svc == null) steel else red)
    }

    // ---- Modality switching ---------------------------------------------------

    private fun renderModes() {
        modeRow.removeAllViews()
        Mode.entries.forEach { m ->
            val selected = m == mode
            modeRow.addView(TextView(this).apply {
                text = when (m) { Mode.CHAT -> "Chat"; Mode.IMAGE -> "Image"; Mode.SPEECH -> "Speech" }
                // Icon on the chip as well, so the modality is readable at a glance rather
                // than only by reading three similar-length words.
                val ic = when (m) {
                    Mode.CHAT -> R.drawable.ic_transcript
                    Mode.IMAGE -> R.drawable.ic_image
                    Mode.SPEECH -> R.drawable.ic_waveform
                }
                val tint = if (selected) Color.parseColor("#0B0E10") else fog
                setCompoundDrawablesRelativeWithIntrinsicBounds(ic, 0, 0, 0)
                compoundDrawablePadding = dp(7)
                compoundDrawableTintList = android.content.res.ColorStateList.valueOf(tint)
                textSize = 13f
                setTypeface(typeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (selected) Color.parseColor("#0B0E10") else fog)
                setPadding(dp(15), dp(8), dp(15), dp(8))
                background = if (selected) pillBg() else ghostBg()
                layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
                    .apply { marginEnd = dp(8) }
                setOnClickListener { switchMode(m) }
            })
        }
    }

    private fun switchMode(m: Mode) {
        if (m == mode) return
        // Never carry an in-flight request (or an open mic) across a mode change.
        if (capturing) stopCaptions()
        if (recordingClip) recordingClip = false
        if (generating) stopGeneration()
        mode = m
        renderModes()
        updateModeUi()
    }

    private fun updateModeUi() {
        chipScroller.visibility = if (mode == Mode.CHAT) View.VISIBLE else View.GONE
        speechActions.visibility = if (mode == Mode.SPEECH) View.VISIBLE else View.GONE
        speechHint.visibility = if (mode == Mode.SPEECH) View.VISIBLE else View.GONE
        // The hint narrates the CURRENT state rather than sitting static — while recording,
        // "what happens when I stop" is the only question that matters.
        speechHint.text = when {
            recordingClip -> when (recAction) {
                RecAction.TRANSCRIBE -> "Recording — press Stop and it will write down what you said."
                RecAction.ASK_CHAT -> "Recording your question — press Stop and it will answer."
                RecAction.ASK_DIRECT -> "Recording — press Stop and it will describe how this sounds."
            }
            capturing -> "Listening. Text appears each time you pause."
            else -> "Send captions live as you speak. The buttons above record first, then act."
        }
        input.hint = when (mode) {
            Mode.CHAT -> "Type a message…"
            Mode.IMAGE -> "Ask about the image (optional)…"
            // Deliberately not "prompt for each utterance": that phrasing invited people to
            // type "summarise this", which the live path answers per fragment. The whole-clip
            // buttons below are where a real question belongs.
            // "Ask a question" and "Describe the audio" take the question from your VOICE, so
            // this field is only read by Transcribe and Ask about captions.
            Mode.SPEECH -> "Optional — only used by Transcribe and Ask about captions"
        }
        // While recording, only the button that started it stays live (as Stop); the rest go
        // dim, so it's never ambiguous which destination the clip is headed for.
        val recBtns = listOf(
            recordBtn to RecAction.TRANSCRIBE,
            askVoiceBtn to RecAction.ASK_CHAT,
            askDirectBtn to RecAction.ASK_DIRECT,
        )
        recBtns.forEach { (btn, act) ->
            val isThisOne = recordingClip && recAction == act
            btn.text = if (isThisOne) "Stop" else when (act) {
                RecAction.TRANSCRIBE -> "Transcribe"
                RecAction.ASK_CHAT -> "Ask a question"
                RecAction.ASK_DIRECT -> "Describe the audio"
            }
            // The armed button turns red and swaps to a stop glyph — colour alone is not
            // enough of a signal for "you are being recorded".
            val icon = if (isThisOne) R.drawable.ic_stop else when (act) {
                RecAction.TRANSCRIBE -> R.drawable.ic_record
                RecAction.ASK_CHAT -> R.drawable.ic_mic
                RecAction.ASK_DIRECT -> R.drawable.ic_waveform
            }
            btn.setIcon(icon, if (isThisOne) red else fog)
            btn.setTextColor(if (isThisOne) red else fog)
            btn.isEnabled = isThisOne || (!capturing && !generating && !recordingClip)
            btn.alpha = if (btn.isEnabled) 1f else 0.45f
        }
        // Only meaningful once captions exist — dim rather than hide, so its presence
        // explains what live captions are FOR before you've run them.
        askTranscriptBtn.isEnabled = captionLog.isNotBlank() && !generating && !recordingClip
        askTranscriptBtn.alpha = if (askTranscriptBtn.isEnabled) 1f else 0.45f
        askTranscriptBtn.tooltipText = if (captionLog.isBlank())
            "Run live captions first, then ask a question about what was said."
        else "Answer a question about everything captioned so far."

        sendBtn.text = primaryLabel()
        val stopStyle = generating || capturing
        sendBtn.background = if (stopStyle) stopBg() else pillBg()
        sendBtn.setTextColor(if (stopStyle) red else Color.parseColor("#0B0E10"))
    }

    private fun primaryLabel(): String = when {
        capturing -> "Stop"
        generating -> "Stop"
        mode == Mode.IMAGE -> "Choose image"
        mode == Mode.SPEECH -> "Live captions"
        else -> "Send"
    }

    private fun onPrimaryAction() {
        if (mode == Mode.SPEECH) { toggleCaptions(); return }
        if (generating) { stopGeneration(); return }
        when (mode) {
            Mode.CHAT -> onSend()
            Mode.IMAGE -> pickImage.launch("image/*")
            Mode.SPEECH -> {}   // handled above
        }
    }

    // ---- Image captioning -----------------------------------------------------

    private fun captionImage(uri: Uri) {
        val svc = service ?: run { toastLine("Runtime not connected yet."); return }
        val prompt = input.text.toString().trim()
        addBubble(if (prompt.isEmpty()) "Describe this image" else prompt, assistant = false, color = mist)
        beginStream("encoding image")
        runCatching {
            currentRequestId = pipeTo(
                pump = { out, _ ->
                    contentResolver.openInputStream(uri)?.use { it.copyTo(out) }
                        ?: throw IllegalStateException("could not open the selected image")
                },
                call = { fd -> svc.describeImage(prompt, fd, streamCallback("tokens")) },
            )
        }.onFailure { failStream(it.message) }
    }

    // ---- Live captions --------------------------------------------------------

    private fun toggleCaptions() {
        if (capturing) { stopCaptions(); return }
        withMic {
            val svc = service ?: run { toastLine("Runtime not connected yet."); return@withMic }
            val prompt = input.text.toString().trim()
            addBubble("Live captions", assistant = false, color = mist)
            capturing = true
            replyShouldSpeak = false        // captions are text, never read aloud
            showWave()
            beginStream("listening")
            runCatching {
                currentRequestId = pipeTo(
                    stopped = { !capturing },
                    pump = { out, stopped -> captureMic(out, stopped) },
                    call = { fd ->
                        svc.startAudioStream(prompt, fd, streamCallback("utterances", collect = true))
                    },
                )
            }.onFailure { capturing = false; failStream(it.message) }
            updateModeUi()
        }
    }

    private fun stopCaptions() {
        capturing = false          // ends the mic loop → pipe closes → runtime finishes up
        statusLine.text = "Finishing the last utterance…"; statusLine.setTextColor(steel)
        updateModeUi()
    }

    // ---- Record then ask (whole clip) -----------------------------------------

    /**
     * Buffer the microphone until stopped, then send the **entire recording** with the typed
     * question through `transcribeAudio` — one clip, one answer.
     *
     * This is the path for "what is the speaker asking for?" or "summarise this". The live
     * caption path applies its prompt to each utterance separately, so a question there gets
     * answered per fragment and concatenated into nonsense.
     */
    private fun toggleRecording(action: RecAction) {
        if (recordingClip) {                 // stop → the capture thread sends what it has
            recordingClip = false
            statusLine.text = "Working on the recording…"; statusLine.setTextColor(steel)
            updateModeUi()
            return
        }
        withMic {
            val svc = service ?: run { toastLine("Runtime not connected yet."); return@withMic }
            recAction = action
            val typed = input.text.toString().trim()
            // Plain words instead of emoji: these render differently on every OEM skin, and
            // the brand voice ("precise, calm") isn't a pictogram voice.
            addBubble(when (action) {
                RecAction.ASK_CHAT -> "Spoken question"
                RecAction.ASK_DIRECT -> "Describe this audio"
                RecAction.TRANSCRIBE -> if (typed.isEmpty()) "Transcribe this" else typed
            }, assistant = false, color = mist)
            recordingClip = true
            // Voice in, voice out — but only for the two "ask" actions. A spoken answer to
            // a transcription request would be reading your own words back at you.
            replyShouldSpeak = speakReplies && action != RecAction.TRANSCRIBE
            speaker.reset()
            showWave()
            updateModeUi()
            Thread({
                val clip = runCatching { recordClip { !recordingClip } }
                runOnUiThread {
                    recordingClip = false
                    val wav = clip.getOrNull()
                    // No assistant bubble exists yet, so report these through the status line —
                    // failStream() would overwrite whatever the *previous* stream left on screen.
                    if (clip.isFailure) {
                        toastLine(clip.exceptionOrNull()?.message ?: "recording failed")
                        updateModeUi(); return@runOnUiThread
                    }
                    if (wav == null) {
                        toastLine("Nothing recorded — hold the mic closer and speak.")
                        updateModeUi(); return@runOnUiThread
                    }
                    when (action) {
                        RecAction.ASK_CHAT -> askByVoice(svc, wav)
                        // A typed prompt wins, so the field doubles as a way to experiment
                        // with instructions — which matters, because different speech models
                        // respond to very different phrasings.
                        RecAction.ASK_DIRECT ->
                            sendClip(svc, wav, typed.ifEmpty { ANSWER_PROMPT }, "listening to the audio")
                        RecAction.TRANSCRIBE -> {
                            val secs = (wav.size - 44) / (RATE * 2.0)
                            sendClip(svc, wav, typed, "transcribing %.1fs of audio".format(secs))
                        }
                    }
                }
            }, "playground-clip").apply { isDaemon = true }.start()
        }
    }

    /** One clip + one prompt straight to the speech model, streaming the reply. */
    private fun sendClip(svc: IEdgeLMService, wav: ByteArray, prompt: String, label: String) {
        beginStream(label)
        runCatching {
            currentRequestId = pipeTo(
                pump = { out, _ -> out.write(wav) },
                call = { fd -> svc.transcribeAudio(prompt, fd, streamCallback("tokens")) },
            )
        }.onFailure { failStream(it.message) }
    }

    /**
     * Two-stage voice Q&A: the speech model writes down what you said, then the **chat**
     * model answers it.
     *
     * Worth the extra generation because the chat model can be several times larger than the
     * 1B speech model, and showing the transcript makes a misheard question distinguishable
     * from a bad answer — which the direct route can never do.
     */
    private fun askByVoice(svc: IEdgeLMService, wav: ByteArray) {
        beginStream("hearing your question")
        val heard = StringBuilder()
        val transcriptCb = object : ITokenCallback.Stub() {
            override fun onTokens(chunk: String?) { if (chunk != null) heard.append(chunk) }
            override fun onDone(tokenCount: Int, elapsedMs: Long) = runOnUiThread {
                val question = heard.toString().trim()
                if (question.isEmpty()) { failStream("nothing was heard in the recording"); return@runOnUiThread }
                // Show what it heard, then stream the answer in beneath it in the same bubble.
                streamBuffer.setLength(0)
                streamBuffer.append("“").append(question).append("”\n\n")
                streamingView?.text = streamBuffer.toString()
                startElapsed("answering")
                runCatching {
                    currentRequestId = svc.submit("default", sessionId, question,
                        PRIORITY_FOREGROUND, streamCallback("tokens"))
                }.onFailure { failStream(it.message) }
            }
            override fun onError(message: String?) = runOnUiThread { failStream(message) }
        }
        runCatching {
            currentRequestId = pipeTo(
                pump = { out, _ -> out.write(wav) },
                call = { fd -> svc.transcribeAudio("Transcribe the audio verbatim.", fd, transcriptCb) },
            )
        }.onFailure { failStream(it.message) }
    }

    /** Capture until [stopped], returning a complete WAV, or null if nothing was spoken. */
    private fun recordClip(stopped: () -> Boolean): ByteArray? {
        val pcm = java.io.ByteArrayOutputStream()
        // The whole clip is held in memory and then copied through the pipe, so cap it.
        // 2 minutes of 16 kHz mono 16-bit is ~3.8 MB — comfortable; unbounded is not.
        val maxBytes = 120 * RATE * 2
        captureMic(object : java.io.OutputStream() {
            override fun write(b: Int) { pcm.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (pcm.size() < maxBytes) pcm.write(b, off, len)
            }
        }, { stopped() || pcm.size() >= maxBytes })
        val data = pcm.toByteArray()
        return if (data.size < RATE) null else wavOf(data)   // < 0.5 s = nothing useful
    }

    /** Raw PCM → a WAV file. mtmd identifies audio by magic bytes, so the header matters. */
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

    // ---- Ask the accumulated transcript ---------------------------------------

    /**
     * Answer a question about everything captioned so far, using the **chat** model over the
     * transcript text. Coherent across the whole session and far cheaper than re-running the
     * audio encoder — the trade is that it reads words, so tone and speaker identity are gone.
     */
    private fun askTranscript() {
        val svc = service ?: run { toastLine("Runtime not connected yet."); return }
        val transcript = captionLog.toString().trim()
        if (transcript.isEmpty()) { toastLine("No captions yet — run live captions first."); return }
        val question = input.text.toString().trim().ifEmpty { "Summarise what was said." }
        addBubble(question, assistant = false, color = mist)
        beginStream()
        runCatching {
            currentRequestId = svc.submit("default", sessionId,
                "$question\n\nTranscript:\n$transcript", PRIORITY_FOREGROUND, streamCallback("tokens"))
        }.onFailure { failStream(it.message) }
    }

    /**
     * Mic → the pipe, in exactly the format startAudioStream documents: 16 kHz mono s16le,
     * no container. VOICE_RECOGNITION is the speech-tuned capture path, and matching the
     * SDK's parameters matters — the runtime's VAD thresholds were tuned against them.
     */
    private fun captureMic(out: java.io.OutputStream, stopped: () -> Boolean) {
        val min = AudioRecord.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        require(min > 0) { "microphone unavailable on this device" }
        val record = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE))
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release(); throw IllegalStateException("could not open the microphone")
        }
        try {
            record.startRecording()
            val buf = ByteArray(4 * 1024)
            while (!stopped()) {
                val n = record.read(buf, 0, buf.size)
                if (n > 0) { out.write(buf, 0, n); wave.push(rms(buf, n)) } else if (n < 0) break
            }
        } finally {
            runCatching { record.stop() }
            record.release()
        }
    }

    /**
     * RMS of one s16le buffer, scaled for display.
     *
     * The sqrt curve matters: raw RMS on speech sits low and barely moves, so a linear meter
     * looks dead even when the mic is working — which is exactly when a user needs to see it
     * responding. ×3.2 puts normal speaking voice near the top of the range.
     */
    private fun rms(buf: ByteArray, len: Int): Float {
        var sum = 0.0
        var i = 0
        while (i + 1 < len) {
            val s = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort().toInt()
            sum += (s * s).toDouble()
            i += 2
        }
        val n = (len / 2).coerceAtLeast(1)
        val r = Math.sqrt(sum / n) / 32768.0
        return (Math.sqrt(r) * 3.2).toFloat().coerceIn(0f, 1f)
    }

    // ---- Shared streaming plumbing --------------------------------------------

    /**
     * Hand the runtime the read end of a pipe and feed it from a daemon thread.
     *
     * A ParcelFileDescriptor rather than a byte[] because a Binder transaction caps around
     * 1 MB; a daemon thread rather than this one because the runtime reads the fd on its own
     * worker, so writing inline would deadlock past the 64 KB pipe buffer.
     */
    private fun pipeTo(
        pump: (java.io.OutputStream, () -> Boolean) -> Unit,
        call: (ParcelFileDescriptor) -> Long,
        stopped: () -> Boolean = { false },
    ): Long {
        val pipe = ParcelFileDescriptor.createPipe()
        val read = pipe[0]
        val write = pipe[1]
        val id = try {
            call(read)
        } catch (t: Throwable) {
            runCatching { read.close() }; runCatching { write.close() }; throw t
        }
        runCatching { read.close() }   // the runtime holds its own dup now
        Thread({
            val out = ParcelFileDescriptor.AutoCloseOutputStream(write)
            try {
                pump(out, stopped)
                out.close()
            } catch (t: Throwable) {
                // closeWithError, not a plain close: the runtime should see a broken pipe
                // rather than silently captioning a truncated payload.
                runCatching { write.closeWithError(t.message ?: "media failed") }
                runCatching { out.close() }
                runOnUiThread { failStream(t.message) }
            }
        }, "playground-media").apply { isDaemon = true }.start()
        return id
    }

    /** Open a fresh assistant bubble and switch the button to Stop. */
    private fun beginStream(waitingFor: String = "thinking") {
        input.setText("")
        streamBuffer.setLength(0)
        cancelledByUser = false
        abandonedRequestId = -1L        // a fresh request is not abandoned
        streamingView = addBubble("…", assistant = true, color = mist)
        setGenerating(true)
        startElapsed(waitingFor)
    }

    // A bare "…" can't be told apart from a hang, and the multimodal paths genuinely take
    // seconds before the first token: the whole clip is encoded before anything is decoded.
    // A ticking counter is the difference between "working" and "broken".
    private val ticker = android.os.Handler(android.os.Looper.getMainLooper())
    private var elapsedRunnable: Runnable? = null

    private fun startElapsed(label: String) {
        stopElapsed()
        val t0 = System.currentTimeMillis()
        val r = object : Runnable {
            override fun run() {
                val s = (System.currentTimeMillis() - t0) / 1000
                statusLine.text = when {
                    streamBuffer.isNotEmpty() -> "streaming… ${s}s"
                    // Past a minute this is no longer "be patient" — say so plainly rather
                    // than let the counter imply it's about to finish.
                    s >= 60 -> "$label… ${s}s   (very slow on this device — Stop is safe)"
                    else -> "$label… ${s}s   (encoding before the first token)"
                }
                statusLine.setTextColor(if (s >= 60) amber else steel)
                ticker.postDelayed(this, 500)
            }
        }
        elapsedRunnable = r
        ticker.post(r)
    }

    private fun stopElapsed() {
        elapsedRunnable?.let { ticker.removeCallbacks(it) }
        elapsedRunnable = null
    }

    private fun failStream(message: String?) {
        streamingView?.text = "⚠ ${message ?: "failed"}"
        streamingView?.setTextColor(red)
        statusLine.text = "✗ Error"; statusLine.setTextColor(red)
        capturing = false
        speaker.stop()
        wave.visibility = View.GONE; wave.reset()
        setGenerating(false)
    }

    /**
     * The one streaming sink, shared by chat, captioning, record-and-ask and live captions.
     * [collect] accumulates the text into [captionLog] so it can be questioned later — only
     * the live-caption path sets it; chat output questioning its own output would be circular.
     */
    private fun streamCallback(unit: String, collect: Boolean = false) = object : ITokenCallback.Stub() {
        /** True once the user has given up on this request; late results are dropped. */
        private val abandoned get() = abandonedRequestId == currentRequestId
        override fun onTokens(chunk: String?) {
            if (chunk == null || abandoned) return
            runOnUiThread {
                if (streamBuffer.isEmpty()) streamingView?.text = ""
                streamBuffer.append(chunk)
                streamingView?.text = markdown(streamBuffer.toString())
                // Speak complete sentences as they land, so the reply starts within a second
                // or two of the first token rather than after the last one.
                if (replyShouldSpeak) speaker.speakIncremental(streamBuffer.toString())
                if (collect) { captionLog.append(chunk); updateModeUi() }
                scrollToBottom()
            }
        }
        override fun onDone(tokenCount: Int, elapsedMs: Long) = runOnUiThread {
            if (streamBuffer.isEmpty()) streamingView?.text = "(no output)"
            else streamingView?.text = markdown(streamBuffer.toString())   // final, settled pass
            statusLine.text = if (unit == "utterances") {
                "✓ $tokenCount ${if (tokenCount == 1) "utterance" else "utterances"}"
            } else {
                val tps = if (elapsedMs > 0) tokenCount * 1000.0 / elapsedMs else 0.0
                val prefix = if (cancelledByUser) "■ Stopped" else "✓"
                "$prefix $tokenCount $unit · ${"%.1f".format(tps)} tok/s"
            }
            statusLine.setTextColor(green)
            capturing = false
            // Say the trailing partial sentence that speakIncremental held back.
            if (replyShouldSpeak) speaker.flush(streamBuffer.toString())
            hideWaveUnlessSpeaking()
            setGenerating(false)
        }
        override fun onError(message: String?) = runOnUiThread {
            failStream(message ?: "generation failed")
        }
    }

    private fun onSend() {
        if (generating) return
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        val svc = service
        if (svc == null) { toastLine("Runtime not connected yet."); return }

        addBubble(text, assistant = false, color = mist)
        beginStream()
        runCatching {
            currentRequestId =
                svc.submit("default", sessionId, text, PRIORITY_FOREGROUND, streamCallback("tokens"))
        }.onFailure { failStream(it.message) }
    }

    /**
     * Stop generating — and, crucially, stop *waiting*.
     *
     * cancel() only sets a flag that the native decode loop checks between tokens. During
     * the encode/prefill phase — which for audio is the majority of the wall clock — nothing
     * checks it, so the model finishes that phase regardless. Rather than leave the user
     * staring at a dead button, we abandon the request on our side: detach the callback, free
     * the UI, and let the native work finish into the void. The lock is released when it
     * completes, so the next request still works.
     */
    private fun stopGeneration() {
        cancelledByUser = true
        abandonedRequestId = currentRequestId
        runCatching { service?.cancel(currentRequestId) }
        speaker.stop()                      // Stop must silence the voice too, not just the text
        wave.visibility = View.GONE; wave.reset()
        stopElapsed()
        if (streamBuffer.isEmpty()) {
            streamingView?.text = "(stopped before the model produced anything — " +
                "the encode can't be interrupted, so it finishes in the background)"
            streamingView?.setTextColor(steel)
        }
        statusLine.text = "Stopped"; statusLine.setTextColor(steel)
        capturing = false
        setGenerating(false)
    }

    /** Requests the user gave up on; their callbacks are ignored if they arrive late. */
    @Volatile private var abandonedRequestId = -1L

    // ---- Voice output ---------------------------------------------------------
    private val speaker by lazy {
        Speaker(this).also { s ->
            s.onStateChange = { speaking ->
                // While the device talks we drive the meter synthetically — the TTS engine
                // gives no amplitude — and hide it again once the queue drains.
                if (!capturing && !recordingClip) {
                    wave.setSynthetic(speaking)
                    wave.visibility = if (speaking) View.VISIBLE else View.GONE
                }
            }
        }
    }
    /**
     * Spoken replies are **opt-in**, and that is a privacy commitment, not a preference.
     *
     * TTS is the device's own engine, and some engines fetch or stream voice data — the one
     * part of EdgeLM that may touch the network. privacy.html states plainly that spoken
     * replies are off unless you turn them on; defaulting this to true would make that
     * statement false, and quietly break the offline promise for anyone who never looked.
     *
     * Even when enabled, only questions ASKED by voice are spoken: a typed message getting
     * read aloud is startling, and in a shared space, unwelcome.
     */
    private var speakReplies = false
    private var replyShouldSpeak = false

    private fun clearChat() {
        if (capturing) stopCaptions()
        if (recordingClip) recordingClip = false
        if (generating) stopGeneration()
        speaker.stop()
        captionLog.setLength(0)
        transcript.removeAllViews()
        // Fresh session id => runtime starts a new conversation (no carried-over KV).
        sessionId = "playground-${System.currentTimeMillis()}"
        streamingView = null; streamBuffer.setLength(0)
        addBubble("New chat. Send a prompt to test the active model.", assistant = true, color = fog)
        updateStatus()
    }

    private fun setGenerating(on: Boolean) {
        generating = on
        if (!on) stopElapsed()
        updateModeUi()
    }

    // ---- Bubbles / helpers ----------------------------------------------------

    private fun addBubble(text: String, assistant: Boolean, color: Int): TextView {
        val bubble = TextView(this).apply {
            this.text = text; textSize = 15f; setTextColor(color)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = bubbleBg(assistant)
        }
        val lp = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            topMargin = dp(8)
            gravity = if (assistant) Gravity.START else Gravity.END
            marginStart = if (assistant) 0 else dp(48)
            marginEnd = if (assistant) dp(48) else 0
        }
        val wrap = LinearLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            gravity = if (assistant) Gravity.START else Gravity.END
            addView(bubble, lp)
        }
        transcript.addView(wrap)
        scrollToBottom()
        return bubble
    }

    /** A compact secondary action button (the Speech-mode row), with a leading line icon. */
    private fun smallBtn(label: String, iconRes: Int, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 13.5f; maxLines = 1
        setTextColor(fog); background = ghostBg(); stateListAnimator = null
        setPadding(dp(13), dp(10), dp(14), dp(10))
        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) }
        setIcon(iconRes, fog)
        setOnClickListener { onClick() }
    }

    /** Long-press tooltip. Lets the visible label stay short without losing the explanation. */
    private fun Button.tip(text: String): Button = apply { tooltipText = text }

    /**
     * Vector icon on the leading edge, tinted to match the label.
     *
     * Tinting rather than shipping coloured assets: these buttons change colour with state
     * (fog → red while recording, green when active), and one white vector recoloured at
     * runtime beats a drawable per state per colour.
     */
    private fun Button.setIcon(res: Int, color: Int) {
        setCompoundDrawablesRelativeWithIntrinsicBounds(res, 0, 0, 0)
        compoundDrawablePadding = dp(8)
        compoundDrawableTintList = android.content.res.ColorStateList.valueOf(color)
    }

    /** A tappable example-prompt chip; sends immediately (ignored while generating). */
    private fun chip(prompt: String) = TextView(this).apply {
        text = prompt; textSize = 13f; setTextColor(fog); maxLines = 1
        setPadding(dp(14), dp(9), dp(14), dp(9))
        background = GradientDrawable().apply {
            cornerRadius = dp(999).toFloat(); setColor(carbon); setStroke(dp(1), Color.parseColor("#2E3941"))
        }
        val lp = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) }
        layoutParams = lp
        setOnClickListener {
            if (generating) return@setOnClickListener
            input.setText(prompt); onSend()
        }
    }

    /** Show the level meter for live microphone input. */
    private fun showWave() {
        wave.setSynthetic(false)
        wave.reset()
        wave.visibility = View.VISIBLE
    }

    /** Hide it, unless the device is currently speaking (that drives it synthetically). */
    private fun hideWaveUnlessSpeaking() {
        if (!speaker.isSpeaking) { wave.visibility = View.GONE; wave.reset() }
    }

    /** Model output is Markdown by convention; render it rather than showing the syntax. */
    private fun markdown(s: String): CharSequence = Markdown.render(
        s, Markdown.Opts(
            codeBg = Color.parseColor("#0E1214"),
            codeFg = Color.parseColor("#D6E2E8"),
            accent = green,
            muted = steel,
        )
    )

    private fun scrollToBottom() = scroller.post { scroller.fullScroll(View.FOCUS_DOWN) }
    private fun toastLine(msg: String) { statusLine.text = msg; statusLine.setTextColor(red) }

    private fun bubbleBg(assistant: Boolean) = GradientDrawable().apply {
        cornerRadius = dp(14).toFloat()
        setColor(if (assistant) carbon else Color.parseColor("#17240D"))
        setStroke(dp(1), Color.parseColor(if (assistant) "#242D33" else "#2C4715"))
    }
    private fun fieldBg() = GradientDrawable().apply {
        cornerRadius = dp(12).toFloat(); setColor(carbon); setStroke(dp(1), Color.parseColor("#2E3941"))
    }
    private fun pillBg(): StateListDrawable {
        fun d(c: String) = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.parseColor(c)) }
        return StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), d("#5A7A2E"))
            addState(intArrayOf(android.R.attr.state_pressed), d("#7CEB1E"))
            addState(intArrayOf(), d("#9BFF3C"))
        }
    }
    // Stop = neutral dark pill with a red-ish outline (green pill means "go").
    private fun stopBg(): StateListDrawable {
        fun d(fill: String) = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat(); setColor(Color.parseColor(fill)); setStroke(dp(1), red)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), d("#2A1418"))
            addState(intArrayOf(), d("#1A1013"))
        }
    }
    private fun ghostBg(): StateListDrawable {
        fun d(fill: Int) = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat(); setColor(fill); setStroke(dp(1), Color.parseColor("#2E3941"))
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), d(Color.parseColor("#1A2024")))
            addState(intArrayOf(), d(Color.TRANSPARENT))
        }
    }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
