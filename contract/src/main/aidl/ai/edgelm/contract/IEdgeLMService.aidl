package ai.edgelm.contract;

import ai.edgelm.contract.ITokenCallback;

/**
 * The Phase 0 Binder contract for the shared EdgeLM runtime.
 *
 * Deliberately tiny: submit a prompt, stream tokens, cancel. No priorities,
 * no permissions, no model management yet — those arrive in Phase 1 once the
 * shared-memory thesis is proven (see docs/PHASE-0-BUILD-PLAN.md).
 */
interface IEdgeLMService {

    /**
     * Enqueue a generation request.
     * @param model  logical model id (Phase 0 ships exactly one; value is advisory)
     * @param sessionId conversation id for multi-turn KV reuse; "" = stateless one-shot.
     *                  Same id on a later call continues that conversation without
     *                  re-prefilling its history (see PHASE1-KV-POOLING.md).
     * @param prompt the user prompt (just the new turn)
     * @param priority scheduling class: 3=foreground, 2=interactive, 1=batch, 0=background.
     *                 The engine admits higher-priority requests first (with aging).
     * @param callback streaming sink
     * @return requestId used to cancel
     */
    long submit(String model, String sessionId, String prompt, int priority, ITokenCallback callback);

    /** Cancel an in-flight request; frees the decode loop and its KV. */
    void cancel(long requestId);

    /** Which models are currently loaded/warm in the shared runtime. */
    String[] warmModels();

    /** (Re)load model.gguf from the app's files dir (after it's been downloaded).
     *  Returns true if a model is now loaded. Appended at the end for ABI stability. */
    boolean reloadModel();

    /** Unload the model now to reclaim RAM (it lazily reloads on the next request).
     *  Returns true if the runtime is now idle (no model resident). Appended at the
     *  end for ABI stability — never reorder methods above this. */
    boolean unloadModel();

    /**
     * Ensure the active model is loaded and warm, running the one-time CPU-vs-GPU
     * backend probe on first load. Blocks until ready (call off the UI thread).
     * @return a short engine label for display, e.g. "CPU" or "GPU · Mali-G615 MC6",
     *         or "" if no model is available. Appended at the end for ABI stability.
     */
    String prepareEngine();

    /**
     * Phase 1 permission broker (arch doc Part 7). Non-mutating query: does the
     * CALLING app currently hold [capability]? The runtime resolves the capability
     * from the kernel-verified Binder UID, so an app can only ask about itself.
     * @param capability one of: "chat", "embed", "vision", "audio", "background_inference".
     * @return true iff the caller declares the matching permission AND it is granted.
     * Appended at the end for ABI stability — never reorder methods above this.
     */
    boolean hasCapability(String capability);

    /**
     * The Intent action an app uses to launch the consent screen for a high-risk
     * capability: startActivity(new Intent("ai.edgelm.REQUEST_CAPABILITY")
     *   .setPackage("ai.edgelm.runtime")
     *   .putExtra("ai.edgelm.extra.CAPABILITY", capability)). Low-risk capabilities
     * are grant-on-first-use and never need this. Returns true if [capability] needs
     * explicit consent (i.e. is high-risk), so the SDK knows whether to launch the UI.
     * Appended at the end for ABI stability.
     */
    boolean capabilityNeedsConsent(String capability);

    /**
     * Phase 2 multimodal: ask about an IMAGE, entirely on-device. VISION-gated.
     *
     * The image arrives as a ParcelFileDescriptor rather than a byte[] on purpose —
     * a Binder transaction is capped around 1 MB and photos routinely exceed that.
     * The runtime reads the fd to EOF (encoded jpg/png/webp/... bytes; llama.cpp's
     * mtmd decodes them) and always closes it, then streams the answer through
     * [callback] exactly like {@link #submit}.
     *
     * @param prompt   the question about the image; "" = describe it.
     * @param image    read end of a pipe (or an open file) carrying the encoded image.
     * @param callback streaming sink — onTokens then onDone, or onError.
     * @return requestId usable with {@link #cancel}.
     * Appended at the end for ABI stability — never reorder methods above this.
     */
    long describeImage(String prompt, in ParcelFileDescriptor image, ITokenCallback callback);

    /**
     * Phase 2 multimodal: transcribe or answer about AUDIO, entirely on-device. AUDIO-gated.
     *
     * Same fd contract as {@link #describeImage}; the bytes are wav/mp3/flac and mtmd
     * auto-detects the modality from the magic bytes, so this shares the vision path.
     *
     * @param prompt   "" = transcribe verbatim; otherwise a question about the audio.
     * @return requestId usable with {@link #cancel}.
     * Appended at the end for ABI stability.
     */
    long transcribeAudio(String prompt, in ParcelFileDescriptor audio, ITokenCallback callback);

    /**
     * Phase 2 multimodal: LIVE captions from a continuous microphone stream. AUDIO-gated.
     *
     * Write raw PCM into [pcm] for as long as you want to caption; the runtime segments it
     * on speech boundaries and streams one transcript per utterance through [callback].
     * Close your write end to finish; onDone then reports the utterance count.
     *
     * Format is fixed and UNWRAPPED — 16 kHz, mono, signed 16-bit little-endian, no WAV
     * header. The runtime does the framing, so a container would only be in the way.
     *
     * Latency is one utterance (~1–3 s), NOT one word: mtmd audio models have no streaming
     * encoder, so each spoken phrase is transcribed whole once the speaker pauses. If the
     * model falls behind real speech the runtime drops the oldest pending utterance rather
     * than lagging further and further behind.
     *
     * @param prompt "" = transcribe verbatim; otherwise applied to every utterance.
     * @return requestId usable with {@link #cancel} to stop captioning.
     * Appended at the end for ABI stability.
     */
    long startAudioStream(String prompt, in ParcelFileDescriptor pcm, ITokenCallback callback);
}
