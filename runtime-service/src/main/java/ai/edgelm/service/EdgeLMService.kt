package ai.edgelm.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import ai.edgelm.contract.IEdgeLMService
import ai.edgelm.contract.ITokenCallback
import ai.edgelm.runtime.VectorStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import ai.edgelm.runtime.BuildConfig
import ai.edgelm.runtime.ModelCatalog
import ai.edgelm.runtime.ModelStore
import ai.edgelm.runtime.R
import ai.edgelm.runtime.RuntimeActivity
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The shared EdgeLM runtime.
 *
 * One instance, one process (:core), one model mmap'd once and shared across
 * every bound app. Two front doors sit on top of a single inference path:
 *   - Binder (AIDL) for the native SDK — carries the caller UID.
 *   - A localhost OpenAI-compatible HTTP shim (127.0.0.1:1408) for cURL / OpenAI
 *     SDKs / external tools (see docs/PHASE1-OPENAI-HTTP-SHIM.md).
 *
 * Both paths serialize on [inferenceLock] — one engine, one turn at a time. The
 * real priority scheduler (docs/PHASE1-SCHEDULER.md) replaces that later.
 */
class EdgeLMService : Service() {

    private companion object {
        const val TAG = "EdgeLMService"
        const val HTTP_PORT = 1408
        const val CHANNEL_ID = "edgelm_runtime"
        const val NOTIF_ID = 1408
        // Notification-action commands, delivered to onStartCommand.
        const val ACTION_UNLOAD = "ai.edgelm.action.UNLOAD"
        const val ACTION_LOAD = "ai.edgelm.action.LOAD"
        const val ACTION_STOP = "ai.edgelm.action.STOP"
        // Free the model after this long with zero requests (the service itself
        // stays up so apps can still reach it; the model lazily reloads on demand).
        const val IDLE_UNLOAD_MS = 5 * 60_000L
        // Hard cap on an image/audio payload streamed in over Binder (fd, not a
        // transaction — so the ~1 MB Binder limit doesn't apply, but our RAM does).
        const val MAX_MEDIA_BYTES = 32 * 1024 * 1024
        // How long a second multimodal request waits for the first to finish before giving
        // up. Generous enough to cover a normal generate, short enough that a wedged one
        // surfaces as an error instead of an eternity.
        const val LOCK_WAIT_MS = 45_000L
        // ADPF target per-token work duration. Set deliberately BELOW the observed pace (~59 ms/token
        // at 17 tok/s) so the hint asks the governor to boost clocks toward it. ~25 ms ≈ a 40 tok/s
        // aspiration; the system won't exceed hardware limits, it just stops under-clocking.
        const val TARGET_TOKEN_NANOS = 25_000_000L
    }

    // Fires the idle auto-unload; reset on every new request.
    private val idleExecutor = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var idleTask: ScheduledFuture<*>? = null

    // ---- Ongoing "EdgeLM running" notification state --------------------------
    private val notifManager by lazy { getSystemService(NotificationManager::class.java) }
    private val requestsServed = AtomicInteger(0)   // completed generations this run
    private val activeCount = AtomicInteger(0)       // generations executing right now
    @Volatile private var activeApp: String = ""     // who the current/last request is for
    @Volatile private var lastTps: Double = 0.0      // last decode speed (tok/s)

    // The active model is chosen in the picker UI; the engine loads whatever the
    // ModelStore pointer resolves to (or "" when nothing is installed yet).
    private fun currentModelPath(): String = ModelStore.activePath(this)

    /** Friendly name of the loaded model for the notification (falls back to id). */
    private fun activeModelName(): String {
        val id = ModelStore.activeId(this) ?: return "model"
        return ModelCatalog.byId(id)?.name ?: id
    }

    // The pluggable inference backend (docs/ENGINE-ABSTRACTION.md), re-resolved per load via
    // EngineRegistry (Phase C routing). llama.cpp CPU today; LiteRT-LM GPU/NPU is wired but
    // disabled until Phase B. The service never calls NativeBridge directly — all through this seam.
    @Volatile private var engine: InferenceEngine = EngineRegistry.fallback()
    // The one live model/session, or null when nothing is resident. Opaque to the service.
    @Volatile private var session: InferenceEngine.Session? = null
    private val requestIds = AtomicLong(1)
    private val cancelled = ConcurrentHashMap<Long, AtomicBoolean>()

    // Battery/thermal governor consulted by the scheduler to defer background work
    // under heat or low battery (Part 8 hard clamp).
    private val deviceGovernor by lazy { DeviceGovernor(applicationContext) }

    // Weighted-fair, governed admission to the single engine (Part 8). Provides the
    // mutual exclusion the shared context needs (one generation at a time), picks the
    // next waiter by priority + aging + per-app fair share, and lets the governor
    // defer/deny background jobs when the device is hot or low on battery.
    private val scheduler by lazy { AIScheduler(governor = { deviceGovernor.snapshot() }) }

    // Fine-grained capability gate on top of the coarse USE_RUNTIME bind permission
    // (Part 7). Maps the Binder UID -> package -> granted capabilities, grant-on-
    // first-use for low-risk, explicit consent for high-risk, per-app rate quota.
    private val broker by lazy { CapabilityBroker(applicationContext) }

    // OPT-IN continuous-batching engine (increment 2 integration). When non-null, requests
    // route to it (concurrent decode, one driver thread) instead of the serialized
    // scheduler path. Enabled via POST /v1/edge/batched-mode; needs a -DEDGELM_BATCHED
    // native build. Null = the default, proven single-context path.
    @Volatile private var batchedSession: BatchedRuntimeSession? = null

    // Pool so multiple Binder requests can be *waiting* in the scheduler at once;
    // the scheduler (not this pool) serializes actual execution in priority order.
    private val worker = Executors.newCachedThreadPool()

    @Volatile private var http: EdgeLMHttpServer? = null

    override fun onCreate() {
        super.onCreate()
        EngineRegistry.init(applicationContext)   // give the LiteRT engine a cache-dir Context
        ToolBroker.init(filesDir)                 // where the agent's `remember` tool writes
        createNotificationChannel()
        // Go foreground immediately so there's a visible "EdgeLM running" chip and
        // the OS treats the shared runtime as in-use (survives OEM freezers).
        startForegroundNow()
        // IMPORTANT: do NOT load the model on the main thread here — mmap + context
        // build takes seconds and would ANR. The model loads lazily on the first
        // request (runInference), which runs on a worker thread.
        if (BuildConfig.DEBUG) startHttpShim()
        else Log.i(TAG, "HTTP shim disabled in release build (Binder-only)")
        updateNotification()
    }

    /** Handles the keep-alive start and notification-action taps. A plain start
     *  (from the launcher screen) makes this a *started* foreground service so the
     *  "EdgeLM running" chip persists after the app is closed/swiped. STICKY so the
     *  OS revives the shared runtime if it's killed for memory. "Stop" tears it down. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            // Load/unload are heavy (native mmap/free) — never run on the main thread.
            ACTION_UNLOAD -> worker.execute { unloadModelLocked() }
            ACTION_LOAD -> worker.execute { loadModelLocked() }
            ACTION_STOP -> { stopRuntime(); return START_NOT_STICKY }
        }
        return START_STICKY
    }

    /** User asked to stop the runtime entirely — drop the notification and exit. */
    private fun stopRuntime() {
        Log.i(TAG, "stopRuntime -> user stopped the shared runtime")
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---- Model load / unload (serialized on the engine) -----------------------

    /** Choose the inference engine for the active model + this device (Phase C routing).
     *  Resolves to llama.cpp until the LiteRT-LM backend is enabled (see EngineRegistry). */
    private fun resolveEngine(): InferenceEngine {
        val spec = ModelStore.activeId(this)?.let { ModelCatalog.byId(it) }
        return EngineRegistry.select(spec, DeviceProfile.current())
    }

    /** (Re)load the active model; returns true if a model is resident afterward. */
    private fun loadModelLocked(): Boolean = scheduler.withEngine(AIScheduler.Priority.FOREGROUND) {
        session?.let { engine.unload(it); session = null }   // unload with the OLD engine first
        val path = currentModelPath()
        engine = resolveEngine()
        session = if (path.isNotEmpty()) engine.load(path) else null
        Log.i(TAG, "loadModelLocked($path) -> loaded=${session != null} [${engine.id}]")
        attachDraftLocked()
        requestsServed.set(0); lastTps = 0.0   // new model => fresh counters
        updateNotification()
        scheduleIdleUnload()   // a manually-loaded model still auto-retires when idle
        session != null
    }

    /** If the active model declares a same-tokenizer draft (see ModelSpec.draftId) and that
     *  draft is installed, attach it for speculative decoding. No-op otherwise → the runner
     *  simply falls back to single-model decode. Call right after a successful loadModel.
     *
     *  GPU-ONLY: speculative decoding only pays off when the target's batched verification of
     *  N draft tokens is ~free, which holds on a bandwidth-bound GPU but NOT on CPU — there a
     *  batch of N costs ~N× the matmul work, so draft overhead + non-free verify makes it a net
     *  LOSS (measured ~40-55% slower on a 3B+1B pair, Mali-class SoC, CPU decode). So we only
     *  attach the draft when the chosen backend is GPU; the CPU path stays plain single-model. */
    private fun attachDraftLocked() {
        val s = session ?: return
        if (!engine.label(s).startsWith("GPU")) {
            Log.i(TAG, "draft skipped — CPU backend (speculative decoding is a net loss on CPU)"); return
        }
        val id = ModelStore.activeId(this) ?: return
        val draftId = ModelCatalog.byId(id)?.draftId ?: return
        if (draftId == id) return
        if (!ModelStore.isInstalled(this, draftId)) {
            Log.i(TAG, "draft '$draftId' not installed — single-model decode"); return
        }
        val ok = engine.attachDraft(s, ModelStore.fileFor(this, draftId).absolutePath)
        Log.i(TAG, "attachDraft('$draftId') -> $ok (speculative decoding ${if (ok) "ON" else "off"})")
    }

    /** Ensure the active model is loaded WITHOUT forcing a reload (runs the one-time
     *  CPU-vs-GPU probe on first load). Returns the engine label, or "" if no model. */
    private fun ensureLoadedLocked(): String = scheduler.withEngine(AIScheduler.Priority.FOREGROUND) {
        if (session == null) {
            val path = currentModelPath()
            engine = resolveEngine()
            session = if (path.isNotEmpty()) engine.load(path) else null
            Log.i(TAG, "ensureLoadedLocked($path) -> loaded=${session != null} [${engine.id}]")
            if (session != null) {
                attachDraftLocked()
                requestsServed.set(0); lastTps = 0.0
                updateNotification(); scheduleIdleUnload()
            }
        }
        session?.let { engine.label(it) } ?: ""
    }

    /** Unload the model to reclaim RAM; returns true if the runtime is now idle. */
    private fun unloadModelLocked(): Boolean = scheduler.withEngine(AIScheduler.Priority.FOREGROUND) {
        cancelIdleUnload()
        session?.let {
            engine.unload(it); session = null
            requestsServed.set(0); lastTps = 0.0   // fresh slate for the next session
            Log.i(TAG, "unloadModelLocked -> freed model, runtime idle")
        }
        updateNotification()
        session == null
    }

    // ---- Notification ---------------------------------------------------------

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val ch = NotificationChannel(
            CHANNEL_ID, "EdgeLM Runtime", NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows when the shared on-device AI runtime is active."
            setShowBadge(false)
        }
        notifManager.createNotificationChannel(ch)
    }

    /** Human-readable line describing what the runtime is doing right now. */
    private fun statusLine(): String = when {
        activeCount.get() > 0 ->
            "Generating for ${activeApp.ifBlank { "an app" }}…"
        session != null -> buildString {
            append("Ready · ${activeModelName()}")
            val served = requestsServed.get()
            if (served > 0) append(" · $served served")
            if (lastTps > 0) append(" · ${"%.0f".format(lastTps)} tok/s")
        }
        currentModelPath().isNotEmpty() -> "Idle · ${activeModelName()} unloaded to save memory"
        else -> "Idle · no model installed yet"
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, RuntimeActivity::class.java)
                // launched from a service/notification (non-Activity context) => NEW_TASK required
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = statusLine()
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_edgelm)
            .setContentTitle("EdgeLM Runtime")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSubText("On-device AI")
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setColor(0xFF9BFF3C.toInt())
        // Toggle action: unload to free RAM while loaded; reload if a model is
        // installed but not resident. Plus an explicit Stop so the persistent chip is
        // always dismissible. Hidden mid-generation to avoid a mid-decode tap.
        if (activeCount.get() == 0) {
            when {
                session != null ->
                    b.addAction(serviceAction("Free memory", ACTION_UNLOAD))
                currentModelPath().isNotEmpty() ->
                    b.addAction(serviceAction("Load model", ACTION_LOAD))
            }
            b.addAction(serviceAction("Stop", ACTION_STOP))
        }
        return b.build()
    }

    private fun serviceAction(title: String, action: String): NotificationCompat.Action {
        val pi = PendingIntent.getService(
            this, action.hashCode(),
            Intent(this, EdgeLMService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Action.Builder(0, title, pi).build()
    }

    private fun startForegroundNow() {
        // If a *background* app is the one that spun us up, the OS may refuse a
        // foreground-service start (Android 12+). That's fine — we still run as a
        // normal bound service; the chip just appears next time a foreground app
        // touches the runtime. Never let this crash the shared service.
        runCatching {
            ServiceCompat.startForeground(
                this, NOTIF_ID, buildNotification(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            )
        }.onFailure { Log.w(TAG, "startForeground refused: ${it.message}") }
    }

    private fun updateNotification() {
        runCatching { notifManager.notify(NOTIF_ID, buildNotification()) }
    }

    /** Friendly label for the app behind a Binder call (uid resolved to app name). */
    private fun appLabel(uid: Int): String {
        val pkgs = packageManager.getPackagesForUid(uid) ?: return "an app"
        val pkg = pkgs.firstOrNull() ?: return "an app"
        if (pkg == packageName) return "EdgeLM"
        return runCatching {
            packageManager.getApplicationLabel(
                packageManager.getApplicationInfo(pkg, 0)
            ).toString()
        }.getOrDefault(pkg)
    }

    /** Route a request to the batched engine if enabled, else the default serialized path.
     *  Both front doors (Binder + HTTP) go through here. */
    private fun dispatchInference(
        sessionId: String,
        prompt: String,
        priority: AIScheduler.Priority,
        caller: String,
        uid: Int,
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean,
        system: String = "",
        grammar: String = "",
    ): EdgeLMHttpServer.GenStats {
        val b = batchedSession
            ?: return runInference(sessionId, prompt, priority, caller, onToken, isCancelled, system, grammar)
        // NOTE: the batched engine uses its own COW system template; per-request system
        // prompts aren't applied there yet (documented limitation).
        // Batched path: concurrent decode, no scheduler lock. Mirror the notification/idle
        // bookkeeping runInference does so the UI + auto-unload still behave.
        cancelIdleUnload()
        activeApp = caller; activeCount.incrementAndGet(); updateNotification()
        return try {
            b.generate(uid, sessionId, prompt, priority, onToken, isCancelled).also {
                if (it.elapsedMs > 0 && it.tokenCount > 0) lastTps = it.tokenCount * 1000.0 / it.elapsedMs
            }
        } finally {
            activeCount.decrementAndGet(); requestsServed.incrementAndGet(); updateNotification()
        }
    }

    /** Enable/disable the batched engine. Creation loads the model (backend probe), so it's
     *  done off-thread; requests transparently use the default path until it's ready. */
    private fun setBatchedMode(on: Boolean): String {
        if (on) {
            if (batchedSession != null) return org.json.JSONObject().put("batched", true).put("note", "already on").toString()
            val path = currentModelPath()
            if (path.isEmpty()) return org.json.JSONObject().put("error", "no model installed").toString()
            worker.execute {
                val s = BatchedRuntimeSession.create(path)
                if (s != null) { batchedSession = s; Log.i(TAG, "batched mode ON") }
                else Log.e(TAG, "batched mode failed — native lib built without -DEDGELM_BATCHED?")
            }
            return org.json.JSONObject().put("batched", "starting")
                .put("note", "loading model; needs a -DEDGELM_BATCHED build. watch logcat 'edgelm-batched-svc'").toString()
        } else {
            batchedSession?.let { worker.execute { it.shutdown() }; batchedSession = null }
            return org.json.JSONObject().put("batched", false).toString()
        }
    }

    /** The one place inference actually happens; both front doors call this. */
    private fun runInference(
        sessionId: String,
        prompt: String,
        priority: AIScheduler.Priority,
        caller: String,
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean,
        system: String = "",
        grammar: String = "",
    ): EdgeLMHttpServer.GenStats = scheduler.withEngine(priority, appId = caller) { _ ->
        // Single shared context => serialize; the scheduler admits the highest effective
        // score next (priority + aging + per-app fair share). One generation at a time.
        // The Preemption signal (unused arg) is available for a future engine that can
        // yield a background decode to a foreground request (continuous batching).
        cancelIdleUnload()     // busy again — don't free the model out from under us
        // Lazily (re)load if the model was auto-unloaded while idle, or never loaded.
        if (session == null) {
            val path = currentModelPath()
            if (path.isEmpty()) return@withEngine EdgeLMHttpServer.GenStats(0, 0)
            engine = resolveEngine()
            session = engine.load(path)
            Log.i(TAG, "lazy reload on request -> loaded=${session != null} [${engine.id}]")
            if (session == null) return@withEngine EdgeLMHttpServer.GenStats(0, 0)
            attachDraftLocked()
        }
        activeApp = caller
        activeCount.incrementAndGet()
        updateNotification()   // -> "Generating for <app>…"
        // Raise this worker's scheduler priority for the duration of the decode. The native
        // threadpool already runs its compute threads at high priority, but bumping the JNI-calling
        // thread too keeps the DVFS governor seeing a busy high-priority thread (helps hold clocks)
        // and reduces the chance of preemption stalling llama_decode. Restored in finally.
        val prevPrio = android.os.Process.getThreadPriority(android.os.Process.myTid())
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)  // -19
        // ADPF hint session (API 31+): tell the scheduler this thread has a tight per-token deadline
        // so it raises CPU **and memory-controller** clocks to meet it — the direct lever on
        // bandwidth-bound decode, and smarter than the blunt sustained-mode cap. We report the
        // actual time between streamed tokens; a target set below the current pace asks for a boost.
        // Best-effort: null on unsupported devices. The calling thread is ggml's main compute thread
        // (pinned to a big core), so hinting its TID hits a real decode core.
        val hint = runCatching {
            getSystemService(android.os.PerformanceHintManager::class.java)
                ?.createHintSession(intArrayOf(android.os.Process.myTid()), TARGET_TOKEN_NANOS)
        }.getOrNull()
        var lastTokenNs = System.nanoTime()
        // Time-to-first-token: wall time from admission-return to the first streamed chunk.
        // This is where broker + scheduler + prefill cost shows up (steady-state decode tok/s
        // is measured separately), so it's the number to watch for scheduler overhead.
        val startNs = System.nanoTime()
        var firstTokenNs = 0L
        try {
            val started = System.currentTimeMillis()
            val sink = object : InferenceEngine.TokenSink {
                override fun onChunk(text: String) {
                    if (firstTokenNs == 0L) firstTokenNs = System.nanoTime()
                    onToken(text)
                    // Report actual per-token work so the governor adapts its clock choice.
                    hint?.let {
                        val now = System.nanoTime()
                        runCatching { it.reportActualWorkDuration(now - lastTokenNs) }
                        lastTokenNs = now
                    }
                }
                override fun isCancelled(): Boolean = isCancelled()
            }
            engine.setSystemPrompt(session!!, system)   // apply the OpenAI system message (default "" = built-in)
            engine.setGrammar(session!!, grammar)        // constrain output if a grammar was set ("" = free)
            val n = engine.generate(session!!, sessionId, prompt, sink)
            val elapsed = System.currentTimeMillis() - started
            if (elapsed > 0 && n > 0) lastTps = n * 1000.0 / elapsed
            val ttft = if (firstTokenNs > 0L) (firstTokenNs - startNs) / 1_000_000L else 0L
            EdgeLMHttpServer.GenStats(n, elapsed, ttft)
        } finally {
            runCatching { hint?.close() }                                    // release the hint session
            runCatching { android.os.Process.setThreadPriority(prevPrio) }   // restore worker prio
            activeCount.decrementAndGet()
            requestsServed.incrementAndGet()
            updateNotification()   // -> back to "Ready · N served"
            if (activeCount.get() == 0) scheduleIdleUnload()
        }
    }

    // ---- Idle auto-unload -----------------------------------------------------

    private fun scheduleIdleUnload() {
        idleTask?.cancel(false)
        if (session == null && visionHandle == 0L && audioHandle == 0L && asrHandle == 0L) return
        idleTask = idleExecutor.schedule({
            if (activeCount.get() == 0) {
                if (session != null) {
                    Log.i(TAG, "idle ${IDLE_UNLOAD_MS / 60000}m -> auto-freeing model")
                    unloadModelLocked()
                }
                freeIdleMultimodal()
            }
        }, IDLE_UNLOAD_MS, TimeUnit.MILLISECONDS)
    }

    /**
     * Free the multimodal handles when idle.
     *
     * These were leaking residency: once loaded they stayed until the process died. That
     * matters far more than it does for the chat model, because clip.cpp does NOT mmap the
     * projector — it reads every tensor into a backend buffer, so Ultravox's 1.37 GB sits in
     * *anonymous* memory. Anonymous pages can't be dropped like file-backed ones; under
     * pressure Android pushes them into zram, and then every forward pass decompresses the
     * whole projector again. That is the mechanism behind the 960 s utterance.
     *
     * Held under the same locks the generate path uses, so this can never pull a model out
     * from under a request that's mid-encode.
     */
    private fun freeIdleMultimodal() {
        if (visionHandle != 0L && visionLock.tryLock()) {
            try {
                Log.i(TAG, "idle -> freeing vision model")
                NativeBridge.unloadVisionModel(visionHandle); visionHandle = 0
            } finally { visionLock.unlock() }
        }
        if (audioHandle != 0L && audioLock.tryLock()) {
            try {
                Log.i(TAG, "idle -> freeing speech-LLM (reclaims the projector)")
                NativeBridge.unloadVisionModel(audioHandle); audioHandle = 0
            } finally { audioLock.unlock() }
        }
        if (asrHandle != 0L && asrLock.tryLock()) {
            try {
                Log.i(TAG, "idle -> freeing speech-to-text model")
                NativeBridge.unloadAsrModel(asrHandle); asrHandle = 0
            } finally { asrLock.unlock() }
        }
    }

    private fun cancelIdleUnload() {
        idleTask?.cancel(false); idleTask = null
    }

    private fun warmModels(): List<String> =
        if (session != null) listOf(activeModelName()) else emptyList()

    private fun startHttpShim() {
        http = EdgeLMHttpServer(
            port = HTTP_PORT,
            // HTTP path is stateless (OpenAI clients resend full history) -> no session,
            // and defaults to BATCH priority (no UI foreground signal). Gated by the
            // same broker as Binder callers, via the loopback pseudo-identity (Part 7).
            infer = { _, system, prompt, grammar, onToken, isCancelled ->
                val d = broker.checkHttp(CapabilityBroker.Capability.CHAT)
                if (d is CapabilityBroker.Decision.Deny)
                    throw SecurityException("EdgeLM: ${d.reason}")
                dispatchInference("", prompt, AIScheduler.Priority.BATCH,
                    "OpenAI HTTP client", android.os.Process.myUid(), onToken, isCancelled, system, grammar)
            },
            warmModels = { warmModels() },
            edgeCatalog = { edgeCatalogJson() },
            edgePull = { model -> edgePull(model) },
            edgePin = { model, pinned -> edgePin(model, pinned) },
            edgeBatchedTest = {
                BatchedTest.run(applicationContext)
                org.json.JSONObject()
                    .put("status", "started")
                    .put("note", "watch logcat tag 'edgelm-batched-test'; needs a -DEDGELM_BATCHED build")
                    .toString()
            },
            edgeBatchedMode = { on -> setBatchedMode(on) },
            embeddings = { inputs -> edgeEmbeddings(inputs) },
            vectors = { op, body -> edgeVectors(op, body) },
            agent = { body -> edgeAgent(body) },
            rag = { body -> edgeRag(body) },
            caption = { body -> edgeCaption(body) },
            transcribe = { body -> edgeTranscribe(body) },
            appTools = { op, body -> edgeAppTools(op, body) },
            egress = { op, body -> edgeEgress(op, body) },
            permissions = { op, body -> edgePermissions(op, body) },
            activate = { model -> edgeActivate(model) },
            downloads = { edgeDownloads() },
            device = { edgeDevice() },
        ).also { server ->
            runCatching { server.start(fi.iki.elonen.NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
                .onSuccess { Log.i(TAG, "HTTP shim on http://127.0.0.1:$HTTP_PORT/v1") }
                .onFailure { e -> Log.e(TAG, "HTTP shim failed to start", e) }
        }
    }

    // ---- Hub control surface for the CLI (Part 10/13) -------------------------

    /** Total physical RAM in MB, or 0 if it can't be read (in which case gates stay open). */
    private fun deviceRamMb(): Int = runCatching {
        val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        (mi.totalMem / (1024 * 1024)).toInt()
    }.getOrDefault(0)

    /** Catalog JSON: every model + its installed/active/version/family/pinned state. */
    private fun edgeCatalogJson(): String {
        val active = ModelStore.activeId(this)
        val ram = deviceRamMb()
        val arr = org.json.JSONArray()
        ModelCatalog.models.forEach { spec ->
            val installed = ModelStore.isInstalled(this, spec.id)
            // A multimodal model is TWO artifacts (LLM + mmproj projector). "installed" only
            // tracks the LLM, so a half-downloaded vision/audio model looks ready but can't
            // load — surface the projector separately so UIs can say so instead of failing.
            val needsMmproj = spec.mmprojUrl != null
            val mmprojInstalled =
                !needsMmproj || ModelStore.projectorFile(this, spec.id).exists()
            arr.put(org.json.JSONObject()
                .put("id", spec.id)
                .put("name", spec.name)
                .put("params", spec.params)
                .put("size_mb", spec.sizeMb)
                .put("version", spec.version)
                .put("kind", spec.kind)
                .put("family", ai.edgelm.runtime.Hub.familyOf(spec))
                .put("installed", installed)
                .put("mmproj_installed", mmprojInstalled)
                .put("ready", installed && mmprojInstalled)
                // So the Hub can grey out what this device can't run, instead of offering a
                // Pull that the runtime will refuse.
                .put("min_ram_mb", spec.minRamMb)
                .put("fits_device", ModelCatalog.fitsDevice(spec, ram))
                .put("active", spec.id == active)
                .put("pinned_version", ai.edgelm.runtime.Hub.pinnedVersion(this, spec.id) ?: -1))
        }
        return org.json.JSONObject().put("models", arr).toString()
    }

    /** Resolve [model] (id / id@ver / family:…) via Hub, then enqueue a durable download. */
    private fun edgePull(model: String): String {
        val spec = ai.edgelm.runtime.Hub.resolve(this, model)
            ?: return org.json.JSONObject()
                .put("error", "could not resolve '$model' to a device-fit model").toString()
        // Same RAM gate the picker enforces. The CLI and the desktop Hub both reach this
        // endpoint directly, so a check that lived only in the Android UI would be trivially
        // bypassed — and the failure it prevents (a model that loads but is unusably slow)
        // looks like a broken app, not a too-small phone.
        if (!ModelCatalog.fitsDevice(spec, deviceRamMb())) {
            return org.json.JSONObject().put("error",
                "'${spec.id}' ${ModelCatalog.ramRequirement(spec)}; this device has " +
                    "~${deviceRamMb() / 1024} GB. It would load but run far too slowly to be usable.")
                .toString()
        }
        val req = androidx.work.OneTimeWorkRequestBuilder<ai.edgelm.runtime.DownloadWorker>()
            .setInputData(androidx.work.workDataOf(ai.edgelm.runtime.DownloadWorker.KEY_ID to spec.id))
            .addTag(ai.edgelm.runtime.DownloadWorker.TAG_PREFIX + spec.id)
            .build()
        androidx.work.WorkManager.getInstance(this)
            .enqueueUniqueWork(ai.edgelm.runtime.DownloadWorker.UNIQUE,
                androidx.work.ExistingWorkPolicy.KEEP, req)
        return org.json.JSONObject()
            .put("id", spec.id).put("name", spec.name)
            .put("size_mb", spec.sizeMb).put("status", "enqueued").toString()
    }

    /** Pin/unpin [model] to its installed version (Hub rollback support). */
    private fun edgePin(model: String, pinned: Boolean): String {
        if (ModelCatalog.byId(model) == null)
            return org.json.JSONObject().put("error", "unknown model '$model'").toString()
        if (pinned) ai.edgelm.runtime.Hub.pin(this, model) else ai.edgelm.runtime.Hub.unpin(this, model)
        return org.json.JSONObject()
            .put("id", model).put("pinned", pinned)
            .put("pinned_version", ai.edgelm.runtime.Hub.pinnedVersion(this, model) ?: -1).toString()
    }

    /** Make [model] the active one for subsequent inference (must be installed). */
    private fun edgeActivate(model: String): String {
        val spec = ModelCatalog.byId(model)
            ?: return org.json.JSONObject().put("error", "unknown model '$model'").toString()
        if (!ModelStore.isInstalled(this, spec.id))
            return org.json.JSONObject().put("error", "model '$model' is not installed").toString()
        // Only chat models are activated. A vision/audio/embed model becoming "active" would
        // make it the chat model — the CLI can reach this endpoint directly, so guard it here
        // and not only in the two UIs.
        if (!ModelCatalog.isActivatable(spec))
            return org.json.JSONObject().put("error",
                "'$model' is a ${spec.kind} model — it loads on demand and is never activated").toString()
        ModelStore.setActive(this, spec.id)
        return org.json.JSONObject().put("id", spec.id).put("active", true).toString()
    }

    /** Live model-download status from WorkManager (id, state, pct, bytes) for the Hub UI. */
    private fun edgeDownloads(): String = try {
        val infos = androidx.work.WorkManager.getInstance(this)
            .getWorkInfosForUniqueWork(ai.edgelm.runtime.DownloadWorker.UNIQUE).get()
        val arr = org.json.JSONArray()
        infos.forEach { wi ->
            val p = wi.progress; val out = wi.outputData
            val id = p.getString(ai.edgelm.runtime.DownloadWorker.KEY_ID)
                ?: out.getString(ai.edgelm.runtime.DownloadWorker.KEY_ID) ?: ""
            val o = org.json.JSONObject()
                .put("id", id)
                .put("state", wi.state.name)                                   // ENQUEUED/RUNNING/SUCCEEDED/FAILED
                .put("pct", p.getInt(ai.edgelm.runtime.DownloadWorker.KEY_PCT, -1))
                .put("phase", p.getString(ai.edgelm.runtime.DownloadWorker.KEY_PHASE)
                    ?: ai.edgelm.runtime.DownloadWorker.PHASE_MODEL)
                .put("read", p.getLong(ai.edgelm.runtime.DownloadWorker.KEY_READ, 0))
                .put("total", p.getLong(ai.edgelm.runtime.DownloadWorker.KEY_TOTAL, 0))
            out.getString(ai.edgelm.runtime.DownloadWorker.KEY_ERROR)?.let { o.put("error", it) }
            arr.put(o)
        }
        org.json.JSONObject().put("downloads", arr).toString()
    } catch (t: Throwable) { errJson(t.message ?: "downloads error") }

    /**
     * Device + accelerator snapshot for the Hub Monitor (Phase 3 groundwork). Reports the SoC,
     * RAM, cores, and which accelerators could plausibly run inference. CPU is always real; GPU
     * (LiteRT) and NPU (QNN/NNAPI) are reported as *candidates* with an honest availability note —
     * a true verdict needs the accelerated runtime to actually initialise on-device.
     */
    private fun edgeDevice(): String = try {
        val dp = DeviceProfile.current()
        val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val totalRamMb = (mi.totalMem / (1024 * 1024)).toInt()
        val availRamMb = (mi.availMem / (1024 * 1024)).toInt()

        val accel = JSONArray()
        accel.put(JSONObject().put("name", "CPU").put("backend", "llama.cpp (ggml)")
            .put("status", "active").put("note", "arm64 NEON/i8mm; the shipping inference path"))
        accel.put(JSONObject().put("name", "GPU").put("backend", "LiteRT (OpenCL)")
            .put("status", if (dp.likelyLiteRtGpuCapable) "candidate" else "unlikely")
            .put("note", if (dp.likelyLiteRtGpuCapable) "Adreno GPU — LiteRT-GPU tends to work; needs on-device verdict"
                         else "non-Adreno GPU — LiteRT-GPU commonly fails to build"))
        accel.put(JSONObject().put("name", "NPU").put("backend", "QNN / NNAPI (Hexagon)")
            .put("status", if (dp.likelyNpuCapable) "candidate" else "unlikely")
            .put("note", if (dp.likelyNpuCapable) "SoC likely has an NPU — QNN delegate integration pending (see PHASE3-NPU.md)"
                         else "no known NPU delegate path for this SoC"))

        JSONObject()
            .put("soc_manufacturer", dp.socManufacturer.ifBlank { "unknown" })
            .put("soc_model", dp.socModel.ifBlank { "unknown" })
            .put("cpu_cores", Runtime.getRuntime().availableProcessors())
            .put("abis", JSONArray(android.os.Build.SUPPORTED_ABIS?.toList() ?: emptyList<String>()))
            .put("total_ram_mb", totalRamMb)
            .put("avail_ram_mb", availRamMb)
            .put("low_ram", mi.lowMemory)
            .put("accelerators", accel)
            .toString()
    } catch (t: Throwable) { errJson(t.message ?: "device error") }

    // ---- Embeddings (Phase 2) -------------------------------------------------

    // A second resident model (the embedding encoder), independent of the chat model.
    @Volatile private var embedHandle: Long = 0
    private val embedLock = Any()   // the embedding context is single-threaded

    /** Lazily load the catalog's embedding model (if installed). Returns handle or 0. */
    @Synchronized private fun ensureEmbedModelLoaded(): Long {
        if (embedHandle != 0L) return embedHandle
        val spec = ModelCatalog.embeddingModel() ?: return 0
        val file = ModelStore.installedFile(this, spec.id) ?: return 0
        embedHandle = NativeBridge.loadEmbeddingModel(file.absolutePath)
        if (embedHandle != 0L) Log.i(TAG, "embedding model loaded: ${spec.id} (dim=${NativeBridge.embedDim(embedHandle)})")
        return embedHandle
    }

    /** OpenAI /v1/embeddings: gate EMBED, embed each input, return the response JSON. */
    private fun edgeEmbeddings(inputs: List<String>): String {
        val d = broker.checkHttp(CapabilityBroker.Capability.EMBED)
        if (d is CapabilityBroker.Decision.Deny)
            return org.json.JSONObject().put("error", "EdgeLM: ${d.reason}").toString()
        val h = ensureEmbedModelLoaded()
        if (h == 0L) return org.json.JSONObject()
            .put("error", "embedding model not installed — run: edgelm pull bge-small-en-v1.5").toString()

        val data = org.json.JSONArray()
        var approxTokens = 0
        synchronized(embedLock) {
            inputs.forEachIndexed { i, text ->
                val vec = NativeBridge.embed(h, text)
                    ?: return org.json.JSONObject().put("error", "embedding failed at index $i").toString()
                val arr = org.json.JSONArray()
                vec.forEach { arr.put(it.toDouble()) }
                data.put(org.json.JSONObject().put("object", "embedding").put("index", i).put("embedding", arr))
                approxTokens += text.length / 4
            }
        }
        return org.json.JSONObject()
            .put("object", "list")
            .put("data", data)
            .put("model", ModelCatalog.embeddingModel()?.id ?: "embedding")
            .put("usage", org.json.JSONObject().put("prompt_tokens", approxTokens).put("total_tokens", approxTokens))
            .toString()
    }

    // ---- Agent loop: in-runtime tool execution (Phase 2, MCP broker slice) ----

    /** Run one full generation synchronously and return the complete text. */
    private fun generateText(system: String, prompt: String, grammar: String = ""): String {
        val sb = StringBuilder()
        dispatchInference("", prompt, AIScheduler.Priority.BATCH, "agent",
            android.os.Process.myUid(), { sb.append(it) }, { false }, system, grammar)
        return sb.toString()
    }

    /** The agent loop: every step is a GRAMMAR-FORCED tool call (built-in tools + a
     *  `final_answer` pseudo-tool). Built-in tools are executed in-runtime and fed back;
     *  `final_answer` ends the loop. Grammar guarantees well-formed calls on any model. */
    private fun edgeAgent(body: String): String {
        val req = JSONObject(body)
        val userPrompt = req.optString("prompt")
        if (userPrompt.isBlank()) return errJson("missing 'prompt'")
        // Two distinct consents (data-flow firewall, Part 7/9):
        //  - allow_side_effects: a tool acts locally (e.g. `remember` writes to disk).
        //  - allow_egress:       a tool sends data OFF-DEVICE (an external webhook). Stricter,
        //    because it's the exfiltration surface — local data leaving the phone.
        val allowSideEffects = req.optBoolean("allow_side_effects", false)
        val allowEgress = req.optBoolean("allow_egress", false)
        //  - allow_tainted_egress: an egress call may carry LOCAL-origin data (a local tool
        //    result) off-device. Strictest — this is exfiltration of the user's own data,
        //    distinct from merely reaching the network. See taint-tracking below.
        val allowTaintedEgress = req.optBoolean("allow_tainted_egress", false)
        // Deterministic firewall self-test (no LLM): seed a tainted span and run the exact
        // egress gate against a synthetic egress call, so the mechanism is verifiable even
        // when a small model won't reliably chain read->egress tools.
        if (req.optBoolean("firewall_test", false)) return firewallSelfTest(req, allowEgress, allowTaintedEgress)
        val d = broker.checkHttp(CapabilityBroker.Capability.CHAT)
        if (d is CapabilityBroker.Decision.Deny) return errJson("EdgeLM: ${d.reason}")

        // Built-in tools + app-registered external tools + a final_answer tool.
        val tools = ToolBroker.openAiTools()
        AppToolRegistry.openAiTools().let { app -> for (i in 0 until app.length()) tools.put(app.getJSONObject(i)) }
        tools.put(JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", "final_answer")
            .put("description", "Give the final answer to the user once you have what you need")
            .put("parameters", JSONObject("""{"type":"object","properties":{"answer":{"type":"string"}},"required":["answer"]}"""))))
        val system = ToolCalls.preamble(tools)
        val grammar = ToolCalls.grammarForTools(ToolCalls.toolNames(tools))   // forces a valid tool_call

        val steps = JSONArray()
        val scratch = StringBuilder()               // running transcript of tool results, so the
        var convo = userPrompt                      // model can chain tools (read -> act) not just one
        var answer: String? = null
        // TAINT SET: results of local (non-pure) tools are local-origin data. If a later
        // egress call's arguments carry any of it, the firewall blocks the exfiltration
        // unless allow_tainted_egress. Pure/public tools (calculator, current_time) don't taint.
        val tainted = ArrayList<String>()
        val pureTools = setOf("calculator", "current_time")
        for (step in 0 until 5) {                       // bounded tool loop
            val out = generateText(system, convo, grammar)
            val calls = ToolCalls.parse(out) ?: break
            val fn = calls.getJSONObject(0).getJSONObject("function")
            val name = fn.getString("name")
            val argsStr = fn.getString("arguments")
            val args = runCatching { JSONObject(argsStr) }.getOrDefault(JSONObject())
            if (name == "final_answer") { answer = args.optString("answer").ifBlank { convo }; break }
            // Route to a built-in tool or an app-registered webhook, under the firewall:
            // egress (webhook) tools need allow_egress; local side-effects need allow_side_effects.
            val builtin = ToolBroker.byName(name)
            val appTool = AppToolRegistry.byName(name)
            // Taint check: does this outgoing call carry local-origin data off-device?
            val flowed = if (appTool != null) taintSpansIn(argsStr, tainted) else emptyList()
            val egressRefusal = if (appTool != null)
                egressRefusal(name, appTool.url, allowEgress, flowed, allowTaintedEgress) else null
            val result = when {
                egressRefusal != null -> egressRefusal
                builtin?.sideEffecting == true && !allowSideEffects ->
                    "refused: '$name' has side effects — needs consent (allow_side_effects=true)"
                builtin != null -> ToolBroker.execute(name, args)          // in-runtime
                appTool != null -> AppToolRegistry.execute(name, args)     // app webhook (egress)
                else -> "error: unknown tool '$name'"
            }
            // A local (non-pure) tool result is local-origin data — taint it for later egress checks.
            if (builtin != null && name !in pureTools &&
                !result.startsWith("refused") && !result.startsWith("error")) {
                tainted.add(result)
            }
            // Legibility: record exactly what data left the device for each egress call
            // (whether permitted by the per-call flag or a remembered ALLOW policy).
            if (appTool != null && !result.startsWith("refused")) {
                Log.i(TAG, "EGRESS: '$name' -> ${appTool.url} sent=$args")
                if (flowed.isNotEmpty()) Log.w(TAG, "TAINTED EGRESS: '$name' carried ${flowed.size} local span(s) off-device")
            }
            val stepObj = JSONObject().put("tool", name).put("arguments", args).put("result", result)
            if (appTool != null) stepObj.put("egress", appTool.url)   // where the data went off-device
            if (flowed.isNotEmpty()) stepObj.put("tainted_egress", true)  // carried local-origin data
            steps.put(stepObj)
            Log.i(TAG, "agent step $step: $name($args) -> $result")
            scratch.append("[$name returned: $result]\n")
            // Let the model decide: chain another tool (e.g. read -> then act on it) or finish.
            convo = "$userPrompt\n\nTool results so far:\n$scratch\n" +
                    "If you now have everything needed, call final_answer with the answer for the user " +
                    "(include the relevant result). Otherwise call the next tool you need."
        }
        return JSONObject()
            .put("answer", answer ?: "(no final answer after tool steps)")
            .put("steps", steps)
            .toString()
    }

    /**
     * Taint detector (data-flow firewall v2, heuristic). Returns the tainted spans that flow
     * into [outgoing] (an egress tool's argument JSON). A span flows if it appears verbatim, or
     * if a distinctive word (>= 5 chars) from it appears — catching the model paraphrasing local
     * data into a webhook call. Substring/token heuristic, not full IFC; conservative by design.
     */
    private fun taintSpansIn(outgoing: String, tainted: List<String>): List<String> {
        if (tainted.isEmpty()) return emptyList()
        val hay = outgoing.lowercase()
        return tainted.filter { span ->
            val s = span.trim().lowercase()
            if (s.length >= 4 && hay.contains(s)) return@filter true
            s.split(Regex("\\W+")).any { it.length >= 5 && hay.contains(it) }
        }
    }

    /**
     * The egress firewall decision for one webhook call. Returns a refusal string, or null if
     * the call is permitted. [flowed] = tainted spans the call would carry (from [taintSpansIn]).
     * Shared by the agent loop and [firewallSelfTest] so both enforce identical rules.
     */
    private fun egressRefusal(
        name: String, url: String, allowEgress: Boolean, flowed: List<String>, allowTaintedEgress: Boolean,
    ): String? {
        val host = broker.hostOf(url)
        // Remembered per-destination policy takes precedence over the one-shot flags:
        //   DENY  -> hard block (overrides the flag);  ALLOW -> permitted without the flag.
        when (broker.egressPolicy(host)) {
            CapabilityBroker.EgressState.DENY ->
                return "refused: egress to '$host' is blocked by policy (run: edgelm egress allow $host to permit)"
            CapabilityBroker.EgressState.ALLOW -> {}    // reachability granted; fall through to taint check
            CapabilityBroker.EgressState.UNSET ->
                if (!allowEgress) return "refused: '$name' sends data off-device to '$host' (network egress) — needs consent (allow_egress=true, or: edgelm egress allow $host)"
        }
        if (flowed.isNotEmpty()) {
            when (broker.egressTaintPolicy(host)) {
                CapabilityBroker.EgressState.DENY ->
                    return "refused: local data to '$host' is blocked by policy (${flowed.size} tainted span(s))"
                CapabilityBroker.EgressState.ALLOW -> {}
                CapabilityBroker.EgressState.UNSET ->
                    if (!allowTaintedEgress) return "refused: '$name' would send LOCAL data off-device to '$host' (${flowed.size} tainted span(s) from a prior local tool) — needs consent (allow_tainted_egress=true, or: edgelm egress allow-tainted $host)"
            }
        }
        return null
    }

    /**
     * Deterministic verification of the data-flow firewall — no model in the loop. Treats
     * [req].data as a span read from a local tool (tainted), builds a synthetic egress call
     * carrying it, and runs the real [egressRefusal] gate. If permitted and the named tool is a
     * registered webhook, it actually POSTs (showing the round trip). Proves BLOCK/ALLOW behavior
     * independent of whether a small model chooses to chain read->egress tools.
     */
    private fun firewallSelfTest(req: JSONObject, allowEgress: Boolean, allowTaintedEgress: Boolean): String {
        val data = req.optString("data", "banana")           // pretend a local read returned this
        val name = req.optString("tool", "echo")
        val appTool = AppToolRegistry.byName(name)
        val url = appTool?.url ?: req.optString("url", "http://unregistered.local/$name")
        val argsStr = JSONObject().put("value", data).toString()   // egress args carrying local data
        val flowed = taintSpansIn(argsStr, listOf(data))
        val refusal = egressRefusal(name, url, allowEgress, flowed, allowTaintedEgress)
        val out = JSONObject()
            .put("scenario", "local read '$data' -> egress '$name'(args=$argsStr)")
            .put("tainted_spans", JSONArray(flowed))
            .put("allow_egress", allowEgress)
            .put("allow_tainted_egress", allowTaintedEgress)
        if (refusal != null) return out.put("decision", "BLOCKED").put("reason", refusal).toString()
        out.put("decision", "ALLOWED")
        if (appTool != null) {
            val result = AppToolRegistry.execute(name, JSONObject(argsStr))
            out.put("egress", appTool.url).put("result", result).put("tainted_egress", flowed.isNotEmpty())
            if (flowed.isNotEmpty()) Log.w(TAG, "TAINTED EGRESS (self-test): '$name' carried ${flowed.size} span(s) -> ${appTool.url}")
        } else out.put("note", "tool '$name' not registered — decision only, no round trip")
        return out.toString()
    }

    /** Register/unregister/list app-provided external tools (webhooks) for the agent. */
    private fun edgeAppTools(op: String, body: String): String = try {
        when (op) {
            "register" -> {
                val o = JSONObject(body)
                val name = o.optString("name"); val url = o.optString("url")
                if (name.isBlank() || url.isBlank()) errJson("missing 'name' or 'url'")
                else {
                    val params = o.optJSONObject("parameters") ?: JSONObject("""{"type":"object","properties":{}}""")
                    AppToolRegistry.register(name, o.optString("description"), params, url)
                    JSONObject().put("registered", name).toString()
                }
            }
            "unregister" -> {
                val name = JSONObject(body).optString("name")
                if (name.isBlank()) errJson("missing 'name'") else { AppToolRegistry.unregister(name); JSONObject().put("unregistered", name).toString() }
            }
            "list" -> {
                val arr = JSONArray()
                AppToolRegistry.all().forEach { arr.put(JSONObject().put("name", it.name).put("description", it.description).put("url", it.url)) }
                JSONObject().put("tools", arr).toString()
            }
            else -> errJson("unknown tools op '$op'")
        }
    } catch (t: Throwable) { errJson(t.message ?: "tools error") }

    /**
     * Egress firewall policy surface (data-flow firewall v3). Persists per-destination
     * consent so egress isn't re-decided every call: list | allow | deny | allow-tainted |
     * deny-tainted | forget, each keyed by destination host.
     */
    private fun edgeEgress(op: String, body: String): String = try {
        fun host() = broker.hostOf(JSONObject(body).optString("host"))
        when (op) {
            "list" -> {
                val arr = JSONArray()
                broker.allEgressPolicies().toSortedMap().forEach { (h, p) ->
                    arr.put(JSONObject().put("host", h)
                        .put("egress", p.first.name.lowercase())
                        .put("tainted", p.second.name.lowercase()))
                }
                JSONObject().put("policies", arr).toString()
            }
            "allow" -> { val h = host(); broker.setEgressPolicy(h, CapabilityBroker.EgressState.ALLOW); JSONObject().put("host", h).put("egress", "allow").toString() }
            "deny" -> { val h = host(); broker.setEgressPolicy(h, CapabilityBroker.EgressState.DENY); JSONObject().put("host", h).put("egress", "deny").toString() }
            "allow-tainted" -> { val h = host(); broker.setEgressTaintPolicy(h, CapabilityBroker.EgressState.ALLOW); JSONObject().put("host", h).put("tainted", "allow").toString() }
            "deny-tainted" -> { val h = host(); broker.setEgressTaintPolicy(h, CapabilityBroker.EgressState.DENY); JSONObject().put("host", h).put("tainted", "deny").toString() }
            "forget" -> { val h = host(); broker.forgetEgress(h); JSONObject().put("forgot", h).toString() }
            else -> errJson("unknown egress op '$op'")
        }
    } catch (t: Throwable) { errJson(t.message ?: "egress error") }

    /**
     * Capability-grant surface for the desktop firewall/permissions view: list every recorded
     * (package, capability, granted) grant, or grant/deny/revoke one. Reads the same broker
     * store the runtime enforces (arch doc Part 7 — "revocable per app").
     */
    private fun edgePermissions(op: String, body: String): String {
        return try {
            when (op) {
                "list" -> {
                    val arr = JSONArray()
                    broker.allGrants().forEach { (pkg, cap, granted) ->
                        arr.put(JSONObject().put("package", pkg).put("label", broker.labelFor(pkg))
                            .put("capability", cap.id).put("permission", cap.permission)
                            .put("risk", cap.risk.name.lowercase()).put("granted", granted))
                    }
                    JSONObject().put("grants", arr).toString()
                }
                "grant", "deny", "revoke" -> {
                    val o = JSONObject(body)
                    val pkg = o.optString("package")
                    val cap = CapabilityBroker.Capability.byId(o.optString("capability"))
                        ?: return errJson("unknown capability '${o.optString("capability")}'")
                    if (pkg.isBlank()) return errJson("missing 'package'")
                    when (op) {
                        "revoke" -> broker.revoke(pkg, cap)
                        else -> broker.setGrant(pkg, cap, op == "grant")
                    }
                    JSONObject().put("package", pkg).put("capability", cap.id).put("op", op).toString()
                }
                else -> errJson("unknown permissions op '$op'")
            }
        } catch (t: Throwable) { errJson(t.message ?: "permissions error") }
    }

    // ---- Vision / multimodal (Phase 2) ----------------------------------------

    @Volatile private var visionHandle: Long = 0
    // ReentrantLock rather than synchronized{} so we can REFUSE rather than queue. An mtmd
    // context is single-threaded, so a second request has to wait — but waiting forever
    // behind a slow generate is indistinguishable from a hang to the caller, and one wedged
    // call would silently swallow every future request until the process is killed.
    private val visionLock = java.util.concurrent.locks.ReentrantLock()

    /** Lazily load the catalog's vision model (LLM + mmproj), if both are installed. */
    @Synchronized private fun ensureVisionModelLoaded(): Long {
        if (visionHandle != 0L) return visionHandle
        // Pick whichever vision model is actually installed (LLM + mmproj both present), so
        // pulling a bigger VLM uses it instead of always the first catalog entry.
        val spec = ModelCatalog.models.firstOrNull {
            it.kind == "vision" && ModelStore.isInstalled(this, it.id) &&
                ModelStore.projectorFile(this, it.id).exists()
        } ?: return 0
        val llm = ModelStore.installedFile(this, spec.id) ?: return 0
        val mmproj = ModelStore.bestProjectorFile(this, spec.id)
        visionHandle = NativeBridge.loadVisionModel(llm.absolutePath, mmproj.absolutePath)
        if (visionHandle != 0L) Log.i(TAG, "vision model loaded: ${spec.id}")
        return visionHandle
    }

    // A separate resident multimodal model for AUDIO (speech), independent of the vision one.
    @Volatile private var audioHandle: Long = 0
    private val audioLock = java.util.concurrent.locks.ReentrantLock()

    /** Lazily load the catalog's audio model (LLM + audio mmproj) via the same mtmd loader
     *  (mtmd auto-detects audio bytes), if both artifacts are installed. */
    @Synchronized private fun ensureAudioModelLoaded(): Long {
        if (audioHandle != 0L) return audioHandle
        // Prefer the SMALLEST installed audio model. With two very different architectures in
        // the catalog — a 1-second-chunk conformer and a 30-second Whisper tower — picking by
        // catalog order would silently hand a phone the expensive one.
        val spec = ModelCatalog.models
            .filter {
                it.kind == "audio" && ModelStore.isInstalled(this, it.id) &&
                    ModelStore.bestProjectorFile(this, it.id).exists()
            }
            .minByOrNull { ModelStore.bestProjectorFile(this, it.id).length() }
            ?: return 0
        val llm = ModelStore.installedFile(this, spec.id) ?: return 0
        // Prefers a side-loaded quantized projector over the catalog's f16 — see
        // ModelStore.bestProjectorFile. Halving the projector halves the encoder's memory
        // traffic, which is the only lever that materially changes this model on a phone.
        val mmproj = ModelStore.bestProjectorFile(this, spec.id)
        // Timed: the FIRST request pays a multi-second load of the LLM plus the projector,
        // with no output until it's done. Without this number in the log there's no way to
        // tell a slow first load from a hang.
        val t0 = System.currentTimeMillis()
        Log.i(TAG, "loading audio model ${spec.id} (llm=${llm.length() / 1_048_576}MB " +
            "mmproj=${mmproj.name} ${mmproj.length() / 1_048_576}MB)…")
        audioHandle = NativeBridge.loadVisionModel(llm.absolutePath, mmproj.absolutePath)
        Log.i(TAG, "audio model ${if (audioHandle != 0L) "loaded" else "FAILED"}: ${spec.id} in ${System.currentTimeMillis() - t0}ms")
        return audioHandle
    }

    // ---- Speech-to-text (whisper.cpp) -----------------------------------------
    //
    // A second speech engine, because mtmd/Ultravox is the wrong tool for transcription on
    // a phone: its 1.37 GB f16 projector is swept per encode and measured >960 s for one
    // short utterance on a mid-range device. whisper base.en q5_1 is ~57 MB.
    //
    // Division of labour: whisper transcribes, Ultravox answers questions ABOUT audio (it
    // hears delivery, which whisper discards). Routing is on the prompt — see asrCanServe.

    @Volatile private var asrHandle: Long = 0
    private val asrLock = java.util.concurrent.locks.ReentrantLock()

    /** The exact prompt that means "just write down the words". */
    private val TRANSCRIBE_PROMPT = "Transcribe the audio verbatim."

    @Synchronized private fun ensureAsrModelLoaded(): Long {
        if (asrHandle != 0L) return asrHandle
        val spec = ModelCatalog.models.firstOrNull { it.kind == "asr" && ModelStore.isInstalled(this, it.id) }
            ?: return 0
        val file = ModelStore.installedFile(this, spec.id) ?: return 0
        val t0 = System.currentTimeMillis()
        asrHandle = NativeBridge.loadAsrModel(file.absolutePath)
        Log.i(TAG, "asr model ${if (asrHandle != 0L) "loaded" else "FAILED"}: ${spec.id} " +
            "(${file.length() / 1_048_576}MB) in ${System.currentTimeMillis() - t0}ms")
        return asrHandle
    }

    /**
     * Should whisper handle this request? Only for plain transcription — a caller asking a
     * *question* about the audio wants the speech-LLM, which hears tone and can reason about
     * what it heard. Deciding on the prompt keeps the choice explicit rather than magical.
     */
    private fun asrCanServe(prompt: String): Boolean =
        (prompt.isBlank() || prompt == TRANSCRIBE_PROMPT) && ensureAsrModelLoaded() != 0L

    /**
     * Strip a RIFF/WAVE header, returning the raw PCM payload.
     *
     * Callers hand us WAV because that's what mtmd sniffs; whisper wants bare samples. We
     * walk the chunk list rather than assuming 44 bytes — recorders emit LIST/fact chunks
     * and a fixed offset would slice the first fraction of a second off every utterance.
     */
    private fun pcmFromWav(bytes: ByteArray): ByteArray {
        if (bytes.size < 12 ||
            bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() ||
            bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte()) return bytes
        var i = 12
        while (i + 8 <= bytes.size) {
            val id = String(bytes, i, 4, Charsets.US_ASCII)
            val size = (bytes[i + 4].toInt() and 0xFF) or ((bytes[i + 5].toInt() and 0xFF) shl 8) or
                ((bytes[i + 6].toInt() and 0xFF) shl 16) or ((bytes[i + 7].toInt() and 0xFF) shl 24)
            val body = i + 8
            if (id == "data") {
                val end = if (size > 0 && body + size <= bytes.size) body + size else bytes.size
                return bytes.copyOfRange(body, end)
            }
            if (size <= 0) break
            i = body + size + (size and 1)     // chunks are word-aligned
        }
        return bytes
    }

    /** Transcribe with whisper. Returns null if it isn't available or produced nothing. */
    private fun transcribeWithAsr(bytes: ByteArray): String? {
        val h = ensureAsrModelLoaded()
        if (h == 0L) return null
        val pcm = pcmFromWav(bytes)
        if (pcm.size < 2) return null
        if (!asrLock.tryLock(LOCK_WAIT_MS, TimeUnit.MILLISECONDS))
            error("the speech-to-text model is busy with another request — try again in a moment")
        return try {
            NativeBridge.asrTranscribe(h, pcm, "en").ifBlank { null }
        } finally {
            asrLock.unlock()
        }
    }

    /**
     * The single multimodal generate path, shared by the Binder API and the HTTP shim.
     *
     * Picks the resident handle for [cap] (VISION → the vision model, AUDIO → the audio
     * model — mtmd auto-detects the modality from the bytes, so one native entry point
     * serves both), serializes on that model's lock (an mtmd context is single-threaded),
     * and streams chunks out through [emit]. Returns the token count.
     *
     * Throws [IllegalStateException] with a user-facing message when the model isn't
     * installed — or when the lib was built without -DEDGELM_VISION, in which case the
     * JNI stub leaves the handle at 0. Callers turn that into an error for their transport.
     */
    private fun multimodalGenerate(
        cap: CapabilityBroker.Capability,
        prompt: String,
        bytes: ByteArray,
        emit: (String) -> Unit,
        cancelled: () -> Boolean = { false },
    ): Int {
        val isVision = cap == CapabilityBroker.Capability.VISION
        // Plain transcription goes to whisper when it's installed — 24x smaller than the
        // speech-LLM's projector and purpose-built for exactly this. Questions about the
        // audio still go to Ultravox below.
        if (!isVision && asrCanServe(prompt)) {
            transcribeWithAsr(bytes)?.let { text -> emit(text); return 1 }
            // Whisper heard nothing (silence, or it failed). Fall through to the speech-LLM
            // rather than returning empty — it may still find something.
            Log.i(TAG, "asr produced nothing; falling back to the speech model")
        }
        val handle = if (isVision) ensureVisionModelLoaded() else ensureAudioModelLoaded()
        check(handle != 0L) {
            if (isVision)
                "vision model unavailable — install one (edgelm pull smolvlm-500m) on a -DEDGELM_VISION build"
            else
                "no speech model installed — for transcription install whisper-base-en " +
                "(58 MB, needs a -DEDGELM_WHISPER build); for spoken Q&A install ultravox-1b"
        }
        val sink = object : NativeBridge.TokenSink {
            override fun onChunk(text: String) = emit(text)
            override fun isCancelled(): Boolean = cancelled()
        }
        val lock = if (isVision) visionLock else audioLock
        // Refuse rather than queue behind a generate that may be minutes long (or wedged).
        // "Busy" is an answer the caller can act on; an unbounded wait is not.
        if (!lock.tryLock(LOCK_WAIT_MS, TimeUnit.MILLISECONDS)) {
            error("the ${if (isVision) "vision" else "speech"} model is busy with another " +
                "request — it processes one at a time; try again in a moment")
        }
        val t0 = System.currentTimeMillis()
        Log.i(TAG, "multimodal generate start: cap=${cap.id} bytes=${bytes.size}")
        try {
            cancelIdleUnload()          // don't free the model we're about to use
            val n = NativeBridge.visionGenerate(handle, prompt, bytes, sink)
            // Timed, so a "hang" report can be checked against a number. The encode happens
            // before the first token, so wall-clock here is the user-visible latency.
            Log.i(TAG, "multimodal generate done: cap=${cap.id} tokens=$n in ${System.currentTimeMillis() - t0}ms")
            return n
        } catch (t: Throwable) {
            Log.e(TAG, "multimodal generate threw after ${System.currentTimeMillis() - t0}ms", t)
            throw t
        } finally {
            lock.unlock()
            // Start the clock again so a one-off caption doesn't hold gigabytes indefinitely.
            if (activeCount.get() == 0) scheduleIdleUnload()
        }
    }

    /**
     * Read [input] fully but refuse to grow past [max] bytes. The fd comes from another
     * app, so an unbounded read is an OOM handed to us by the caller; a hard cap turns a
     * hostile or buggy client into an error instead of a dead :core process.
     */
    private fun readCapped(input: java.io.InputStream, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(64 * 1024)
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > max)
                throw IllegalStateException("media too large (> ${max / (1024 * 1024)} MB)")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** Decode a data-URL-or-bare base64 payload; null if it isn't valid base64. */
    private fun decodeB64(v: String): ByteArray? {
        val b64 = v.substringAfterLast("base64,")
        if (b64.isBlank()) return null
        return runCatching { android.util.Base64.decode(b64, android.util.Base64.DEFAULT) }.getOrNull()
    }

    /** /v1/edge/caption: describe a base64 image. VISION-gated. Needs a -DEDGELM_VISION build. */
    private fun edgeCaption(body: String): String {
        val d = broker.checkHttp(CapabilityBroker.Capability.VISION)
        if (d is CapabilityBroker.Decision.Deny) return errJson("EdgeLM: ${d.reason}")
        val o = JSONObject(body)
        val raw = o.optString("image")
        if (raw.isBlank()) return errJson("missing 'image' (base64)")
        val bytes = decodeB64(raw) ?: return errJson("invalid base64 image")
        val sb = StringBuilder()
        return try {
            multimodalGenerate(CapabilityBroker.Capability.VISION,
                o.optString("prompt", "Describe this image in detail."), bytes, { sb.append(it) })
            JSONObject().put("caption", sb.toString().trim()).toString()
        } catch (t: Throwable) { errJson(t.message ?: "caption failed") }
    }

    /** /v1/edge/transcribe: speech-to-text + spoken-audio Q&A. AUDIO-gated. Uses the audio
     *  multimodal model (e.g. Ultravox) through the mtmd path, which auto-detects wav/mp3/flac.
     *  Needs a -DEDGELM_VISION build (the mtmd runtime is shared with vision). */
    private fun edgeTranscribe(body: String): String {
        val d = broker.checkHttp(CapabilityBroker.Capability.AUDIO)
        if (d is CapabilityBroker.Decision.Deny) return errJson("EdgeLM: ${d.reason}")
        val o = JSONObject(body)
        val raw = o.optString("audio")
        if (raw.isBlank()) return errJson("missing 'audio' (base64 wav/mp3/flac)")
        val bytes = decodeB64(raw) ?: return errJson("invalid base64 audio")
        val sb = StringBuilder()
        return try {
            multimodalGenerate(CapabilityBroker.Capability.AUDIO,
                o.optString("prompt", "Transcribe the audio verbatim."), bytes, { sb.append(it) })
            JSONObject().put("text", sb.toString().trim()).toString()
        } catch (t: Throwable) { errJson(t.message ?: "transcription failed") }
    }

    // ---- Retrieval-augmented chat (Phase 2) -----------------------------------

    /** /v1/edge/rag: retrieve top-K from a collection, answer grounded in that context. */
    private fun edgeRag(body: String): String {
        val dc = broker.checkHttp(CapabilityBroker.Capability.CHAT)
        if (dc is CapabilityBroker.Decision.Deny) return errJson("EdgeLM: ${dc.reason}")
        val de = broker.checkHttp(CapabilityBroker.Capability.EMBED)
        if (de is CapabilityBroker.Decision.Deny) return errJson("EdgeLM: ${de.reason}")
        if (ensureEmbedModelLoaded() == 0L)
            return errJson("embedding model not installed — run: edgelm pull bge-small-en-v1.5")

        val o = JSONObject(body)
        val collection = o.optString("collection", "default")
        val query = o.optString("query")
        if (query.isBlank()) return errJson("missing 'query'")
        val topK = o.optInt("top_k", 4)

        val ns = CapabilityBroker.HTTP_PSEUDO_PACKAGE
        val qv = embedOne(query) ?: return errJson("embedding failed")
        val hits = vectorStore.query(ns, collection, qv, topK)
        if (hits.isEmpty())
            return JSONObject().put("answer", "(no documents in collection '$collection' — add some with 'vectors add')")
                .put("sources", JSONArray()).toString()

        // Ground the answer in the retrieved context via the system prompt.
        val context = hits.joinToString("\n") { "- ${it.text}" }
        val system = "Answer the user's question using ONLY the context below. " +
                "If the answer isn't in the context, say you don't know.\n\nContext:\n$context"
        val answer = generateText(system, query).trim()

        val sources = JSONArray()
        hits.forEach { sources.put(JSONObject().put("id", it.id).put("score", it.score.toDouble()).put("text", it.text)) }
        return JSONObject().put("answer", answer).put("sources", sources).toString()
    }

    // ---- On-device vector index + RAG (Phase 2) -------------------------------

    private val vectorStore by lazy { VectorStore(File(filesDir, "vectors")) }

    private fun errJson(msg: String) = JSONObject().put("error", msg).toString()

    /** Embed one string via the resident embed model (single-threaded), or null. */
    private fun embedOne(text: String): FloatArray? {
        if (ensureEmbedModelLoaded() == 0L) return null
        return synchronized(embedLock) { NativeBridge.embed(embedHandle, text) }
    }

    /** /v1/edge/vectors/<op>: local semantic store + search, namespaced + EMBED-gated. */
    private fun edgeVectors(op: String, body: String): String {
        val d = broker.checkHttp(CapabilityBroker.Capability.EMBED)
        if (d is CapabilityBroker.Decision.Deny) return errJson("EdgeLM: ${d.reason}")
        val ns = CapabilityBroker.HTTP_PSEUDO_PACKAGE   // per-app isolation (loopback identity here)
        return try {
            when (op) {
                "upsert" -> {
                    val o = JSONObject(body)
                    val col = o.optString("collection", "default")
                    val items = o.optJSONArray("items") ?: JSONArray()
                    if (ensureEmbedModelLoaded() == 0L)
                        return errJson("embedding model not installed — run: edgelm pull bge-small-en-v1.5")
                    var n = 0
                    for (i in 0 until items.length()) {
                        val it = items.getJSONObject(i)
                        val text = it.optString("text"); if (text.isBlank()) continue
                        val id = it.optString("id").ifBlank { "doc-${System.nanoTime()}-$i" }
                        val meta = it.optJSONObject("metadata")?.toString() ?: ""
                        val vec = embedOne(text) ?: return errJson("embedding failed")
                        vectorStore.upsert(ns, col, id, text, meta, vec); n++
                    }
                    JSONObject().put("collection", col).put("upserted", n).toString()
                }
                "query" -> {
                    val o = JSONObject(body)
                    val col = o.optString("collection", "default")
                    val q = o.optString("query"); if (q.isBlank()) return errJson("missing 'query'")
                    if (ensureEmbedModelLoaded() == 0L)
                        return errJson("embedding model not installed — run: edgelm pull bge-small-en-v1.5")
                    val qv = embedOne(q) ?: return errJson("embedding failed")
                    val hits = vectorStore.query(ns, col, qv, o.optInt("top_k", 5))
                    val arr = JSONArray()
                    hits.forEach { arr.put(JSONObject().put("id", it.id).put("score", it.score.toDouble())
                        .put("text", it.text).put("metadata", it.meta)) }
                    JSONObject().put("collection", col).put("matches", arr).toString()
                }
                "delete" -> {
                    val o = JSONObject(body)
                    val col = o.optString("collection", "default")
                    val idsArr = o.optJSONArray("ids") ?: JSONArray()
                    val ids = (0 until idsArr.length()).map { idsArr.getString(it) }.toSet()
                    vectorStore.delete(ns, col, ids)
                    JSONObject().put("collection", col).put("deleted", ids.size).toString()
                }
                "collections" -> {
                    val arr = JSONArray()
                    vectorStore.collections(ns).forEach {
                        arr.put(JSONObject().put("name", it.first).put("count", it.second))
                    }
                    JSONObject().put("collections", arr).toString()
                }
                else -> errJson("unknown vectors op '$op'")
            }
        } catch (t: Throwable) { errJson(t.message ?: "vectors error") }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private val binder = object : IEdgeLMService.Stub() {

        override fun submit(model: String, sessionId: String, prompt: String,
                            priority: Int, callback: ITokenCallback): Long {
            val id = requestIds.getAndIncrement()
            val cancelFlag = AtomicBoolean(false)
            cancelled[id] = cancelFlag
            // Must read the caller's uid on the Binder thread, not the worker.
            val uid = Binder.getCallingUid()
            val caller = appLabel(uid)

            // ---- Permission gate (Part 7) -------------------------------------
            // Every request needs CHAT. Requests submitted at a non-foreground
            // priority additionally need BACKGROUND_INFERENCE — running inference
            // while not the foreground app is the battery-abuse vector we consent-gate.
            val prio = AIScheduler.Priority.of(priority)
            when (val d = broker.check(uid, CapabilityBroker.Capability.CHAT)) {
                is CapabilityBroker.Decision.Deny -> {
                    callback.onError("EdgeLM: ${d.reason}"); cancelled.remove(id); return id
                }
                is CapabilityBroker.Decision.NeedsConsent -> {
                    callback.onError("EdgeLM: consent required for '${d.capability.id}' — " +
                        "call EdgeLM.permissions().request(...)"); cancelled.remove(id); return id
                }
                CapabilityBroker.Decision.Allow -> { /* proceed */ }
            }
            if (prio == AIScheduler.Priority.BATCH || prio == AIScheduler.Priority.BACKGROUND) {
                val d = broker.check(uid, CapabilityBroker.Capability.BACKGROUND_INFERENCE)
                if (d !is CapabilityBroker.Decision.Allow) {
                    val msg = when (d) {
                        is CapabilityBroker.Decision.Deny -> d.reason
                        is CapabilityBroker.Decision.NeedsConsent ->
                            "consent required for 'background_inference' — call EdgeLM.permissions().request(...)"
                        else -> "background inference not permitted"
                    }
                    callback.onError("EdgeLM: $msg"); cancelled.remove(id); return id
                }
            }

            worker.execute {
                if (session == null && currentModelPath().isEmpty()) {
                    callback.onError("no model installed — open the EdgeLM Runtime app to download one")
                    cancelled.remove(id); return@execute
                }
                try {
                    val stats = dispatchInference(
                        sessionId,
                        prompt,
                        AIScheduler.Priority.of(priority),
                        caller,
                        uid,
                        onToken = { runCatching { callback.onTokens(it) } },
                        isCancelled = { cancelFlag.get() },
                    )
                    callback.onDone(stats.tokenCount, stats.elapsedMs)
                } catch (t: Throwable) {
                    runCatching { callback.onError(t.message ?: "generation failed") }
                } finally {
                    cancelled.remove(id)
                }
            }
            return id
        }

        override fun cancel(requestId: Long) {
            cancelled[requestId]?.set(true)
            session?.let { engine.cancel(it) }
        }

        override fun warmModels(): Array<String> = this@EdgeLMService.warmModels().toTypedArray()

        override fun reloadModel(): Boolean = loadModelLocked()

        override fun unloadModel(): Boolean = unloadModelLocked()

        override fun prepareEngine(): String = this@EdgeLMService.ensureLoadedLocked()

        override fun hasCapability(capability: String?): Boolean {
            val cap = CapabilityBroker.Capability.byId(capability) ?: return false
            // UID resolved on the Binder thread — the caller can only ask about itself.
            return broker.isGranted(Binder.getCallingUid(), cap)
        }

        override fun capabilityNeedsConsent(capability: String?): Boolean =
            CapabilityBroker.Capability.byId(capability)?.risk == CapabilityBroker.Risk.HIGH

        // ---- Phase 2 multimodal over Binder (SDK: EdgeLM.caption / EdgeLM.transcribe) ----

        override fun describeImage(prompt: String?, image: ParcelFileDescriptor?,
                                   callback: ITokenCallback): Long =
            multimodalSubmit(CapabilityBroker.Capability.VISION,
                prompt?.takeIf { it.isNotBlank() } ?: "Describe this image in detail.",
                image, callback)

        override fun transcribeAudio(prompt: String?, audio: ParcelFileDescriptor?,
                                     callback: ITokenCallback): Long =
            multimodalSubmit(CapabilityBroker.Capability.AUDIO,
                prompt?.takeIf { it.isNotBlank() } ?: "Transcribe the audio verbatim.",
                audio, callback)

        /**
         * Live captions: segment a continuous PCM stream and transcribe each utterance.
         * Long-lived — it holds a worker thread for the whole capture, which is fine because
         * [worker] is a cached (unbounded) pool, so a running caption session never starves
         * ordinary chat requests.
         */
        override fun startAudioStream(prompt: String?, pcm: ParcelFileDescriptor?,
                                      callback: ITokenCallback): Long {
            val id = requestIds.getAndIncrement()
            val cancelFlag = AtomicBoolean(false)
            cancelled[id] = cancelFlag
            val uid = Binder.getCallingUid()
            val text = prompt?.takeIf { it.isNotBlank() } ?: "Transcribe the audio verbatim."

            fun fail(msg: String): Long {
                runCatching { pcm?.close() }
                runCatching { callback.onError(msg) }
                cancelled.remove(id)
                return id
            }
            if (pcm == null) return fail("EdgeLM: no audio stream supplied")
            when (val d = broker.check(uid, CapabilityBroker.Capability.AUDIO)) {
                is CapabilityBroker.Decision.Deny -> return fail("EdgeLM: ${d.reason}")
                is CapabilityBroker.Decision.NeedsConsent ->
                    return fail("EdgeLM: consent required for '${d.capability.id}' — " +
                        "call EdgeLM.permissions().request(...)")
                CapabilityBroker.Decision.Allow -> { /* proceed */ }
            }

            worker.execute {
                val started = System.currentTimeMillis()
                try {
                    // Fail fast: without a loaded audio model we'd otherwise happily consume
                    // the caller's microphone for minutes and emit nothing.
                    check(ensureAudioModelLoaded() != 0L) {
                        "audio model unavailable — install one (edgelm pull ultravox-1b) on a -DEDGELM_VISION build"
                    }
                    val utterances = ParcelFileDescriptor.AutoCloseInputStream(pcm).use { stream ->
                        AudioStreamSession(
                            input = stream,
                            transcribe = { wav ->
                                val sb = StringBuilder()
                                multimodalGenerate(CapabilityBroker.Capability.AUDIO, text, wav,
                                    emit = { sb.append(it) }, cancelled = { cancelFlag.get() })
                                sb.toString()
                            },
                            emit = { runCatching { callback.onTokens(it) } },
                            cancelled = { cancelFlag.get() },
                        ).run()
                    }
                    callback.onDone(utterances, System.currentTimeMillis() - started)
                } catch (t: Throwable) {
                    runCatching { callback.onError(t.message ?: "live captioning failed") }
                } finally {
                    runCatching { pcm.close() }
                    cancelled.remove(id)
                }
            }
            return id
        }

        /**
         * Shared body of [describeImage] / [transcribeAudio]. Mirrors [submit]: resolve and
         * gate the caller on the Binder thread (that's the only place the real UID is
         * available), then do all the work — fd read, model load, decode — on the worker so
         * we never block a Binder thread on a multi-second generate.
         */
        private fun multimodalSubmit(cap: CapabilityBroker.Capability, prompt: String,
                                     fd: ParcelFileDescriptor?, callback: ITokenCallback): Long {
            val id = requestIds.getAndIncrement()
            val cancelFlag = AtomicBoolean(false)
            cancelled[id] = cancelFlag
            val uid = Binder.getCallingUid()

            fun fail(msg: String): Long {
                runCatching { fd?.close() }
                runCatching { callback.onError(msg) }
                cancelled.remove(id)
                return id
            }
            if (fd == null) return fail("EdgeLM: no ${if (cap == CapabilityBroker.Capability.VISION) "image" else "audio"} supplied")
            when (val d = broker.check(uid, cap)) {
                is CapabilityBroker.Decision.Deny -> return fail("EdgeLM: ${d.reason}")
                is CapabilityBroker.Decision.NeedsConsent ->
                    return fail("EdgeLM: consent required for '${d.capability.id}' — " +
                        "call EdgeLM.permissions().request(...)")
                CapabilityBroker.Decision.Allow -> { /* proceed */ }
            }

            worker.execute {
                val started = System.currentTimeMillis()
                try {
                    val bytes = ParcelFileDescriptor.AutoCloseInputStream(fd).use { readCapped(it, MAX_MEDIA_BYTES) }
                    if (bytes.isEmpty()) { callback.onError("EdgeLM: empty media"); return@execute }
                    val tokens = multimodalGenerate(cap, prompt, bytes,
                        emit = { runCatching { callback.onTokens(it) } },
                        cancelled = { cancelFlag.get() })
                    callback.onDone(tokens, System.currentTimeMillis() - started)
                } catch (t: Throwable) {
                    runCatching { callback.onError(t.message ?: "multimodal generation failed") }
                } finally {
                    runCatching { fd.close() }
                    cancelled.remove(id)
                }
            }
            return id
        }
    }

    override fun onDestroy() {
        runCatching { http?.stop() }
        runCatching { batchedSession?.shutdown() }; batchedSession = null
        if (embedHandle != 0L) { runCatching { NativeBridge.unloadModel(embedHandle) }; embedHandle = 0 }
        if (visionHandle != 0L) { runCatching { NativeBridge.unloadVisionModel(visionHandle) }; visionHandle = 0 }
        if (audioHandle != 0L) { runCatching { NativeBridge.unloadVisionModel(audioHandle) }; audioHandle = 0 }
        if (asrHandle != 0L) { runCatching { NativeBridge.unloadAsrModel(asrHandle) }; asrHandle = 0 }
        cancelIdleUnload(); idleExecutor.shutdownNow()
        worker.shutdownNow()
        session?.let { engine.unload(it) }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
