package ai.edgelm.runtime

import android.content.Context
import java.io.File

/**
 * A single downloadable model in the EdgeLM catalog.
 *
 * All entries are 4-bit **Q4_0** GGUFs — chosen because recent llama.cpp repacks Q4_0
 * at load into an i8mm/dotprod-optimized layout on ARM, which is materially faster on
 * phone CPUs than Q4_K_M. Hosted on repos that download WITHOUT a Hugging Face token,
 * with licenses clean enough to ship (Apache-2.0 / MIT / Llama Community). Sizes are the
 * actual on-disk download sizes.
 */
data class ModelSpec(
    val id: String,        // stable file stem, e.g. "qwen2.5-0.5b-instruct"
    val name: String,      // display name
    val params: String,    // "0.5B"
    val quant: String,     // "Q4_K_M"
    val sizeMb: Int,       // download size, MB
    val ctx: String,       // advertised context window
    val minRamMb: Int,     // rough RAM needed to actually run it
    val license: String,
    val blurb: String,
    val useCase: String,   // recommended "best for" one-liner (Advanced view)
    val simpleName: String,    // friendly, jargon-free name (Simple view)
    val simpleTagline: String, // plain-language one-liner (Simple view)
    val url: String,
    val draftId: String? = null, // optional SAME-TOKENIZER draft model id → speculative decoding
    // artifact type → engine routing: "gguf" (llama.cpp) | "litertlm" (LiteRT-LM) | "bin" (whisper.cpp ggml)
    val format: String = "gguf",
    val litertUrl: String? = null, // optional .litertlm artifact for the LiteRT-LM engine (Phase B+)
    val litertSizeMb: Int? = null, // download size of the .litertlm artifact, if different from sizeMb
    // --- Hub v1 (content-addressing + versioning; see Hub.kt / docs/PHASE1-HUB.md) ---
    // Expected SHA-256 of the downloaded artifact. When set, DownloadWorker refuses to
    // install a file whose hash doesn't match (tamper/corruption guard). Null = legacy
    // (unverified) entry; fill in when publishing through Hub. Per-format because the
    // gguf and .litertlm artifacts are different bytes.
    val sha256: String? = null,        // for the gguf artifact
    val litertSha256: String? = null,  // for the .litertlm artifact
    val version: Int = 1,              // model version → pin/rollback (Hub)
    val family: String? = null,        // logical family for Hub.resolve(), e.g. "llm.small"
    val kind: String = "chat",         // "chat" (generation) | "embed" (embedding encoder)
    // --- Delta updates (Hub, Part 10). When updating from [deltaFromVersion] to this
    // version, fetch [deltaUrl] (an EDLT1 delta) and patch the resident file instead of
    // a full re-download; [deltaSha256] is the hash of the RECONSTRUCTED file. ---
    val deltaUrl: String? = null,
    val deltaFromVersion: Int = 0,
    val deltaSha256: String? = null,
    // --- Vision (Phase 2, kind="vision"): a vision model is the LLM GGUF plus a separate
    // multimodal projector (mmproj) GGUF — the CLIP/SigLIP encoder + projector that maps
    // image features into the LLM's token space (llama.cpp mtmd). See docs/PHASE2-VISION.md. ---
    val mmprojUrl: String? = null,
    val mmprojSizeMb: Int? = null,
)

/**
 * The curated model list shown in the runtime app. Small → mid, so it spans
 * "runs on anything" to "flagship only". Keep ids stable — they're filenames.
 */
object ModelCatalog {
    val models: List<ModelSpec> = listOf(
        ModelSpec(
            id = "smollm2-360m-instruct",
            name = "SmolLM2 360M Instruct",
            params = "360M", quant = "Q4_0", sizeMb = 219, ctx = "8K",
            minRamMb = 768, license = "Apache-2.0",
            blurb = "The lightest, fastest model in the catalog — clears 30+ tok/s on most " +
                    "phones. Great for instant replies, autocomplete and simple tasks; not " +
                    "meant for deep reasoning or long-form writing.",
            useCase = "Ultra-low-latency autocomplete, quick replies, and simple text tasks on any device.",
            simpleName = "Instant Assistant",
            simpleTagline = "The fastest option — instant replies for short, simple questions.",
            url = "https://huggingface.co/bartowski/SmolLM2-360M-Instruct-GGUF/resolve/main/SmolLM2-360M-Instruct-Q4_0.gguf?download=true",
        ),
        ModelSpec(
            id = "qwen2.5-0.5b-instruct",
            name = "Qwen2.5 0.5B Instruct",
            params = "0.5B", quant = "Q4_0", sizeMb = 337, ctx = "32K",
            minRamMb = 1024, license = "Apache-2.0",
            blurb = "Tiny and fast — runs on virtually any phone. Great default for chat, " +
                    "summarization and simple tools. Lowest memory footprint in the catalog.",
            useCase = "Autocomplete, quick replies, text classification, and low-latency tasks on any device.",
            simpleName = "Quick Assistant",
            simpleTagline = "Fast and light. Great for quick questions and short replies — works on any phone.",
            url = "https://huggingface.co/bartowski/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/Qwen2.5-0.5B-Instruct-Q4_0.gguf?download=true",
        ),
        ModelSpec(
            id = "llama-3.2-1b-instruct",
            name = "Llama 3.2 1B Instruct",
            params = "1B", quant = "Q4_0", sizeMb = 771, ctx = "128K",
            minRamMb = 1536, license = "Llama 3.2 Community",
            blurb = "Meta's compact model with a large context window. Strong instruction " +
                    "following for its size; a good everyday balance of speed and quality.",
            useCase = "Everyday chat, summarizing long documents, and note/email drafting (128K context).",
            simpleName = "Everyday Assistant",
            simpleTagline = "A well-rounded helper for chatting, writing, and summarizing.",
            url = "https://huggingface.co/bartowski/Llama-3.2-1B-Instruct-GGUF/resolve/main/Llama-3.2-1B-Instruct-Q4_0.gguf?download=true",
        ),
        ModelSpec(
            id = "qwen2.5-1.5b-instruct",
            name = "Qwen2.5 1.5B Instruct",
            params = "1.5B", quant = "Q4_0", sizeMb = 935, ctx = "32K",
            minRamMb = 2048, license = "Apache-2.0",
            blurb = "Noticeably sharper reasoning and multilingual ability than the 0.5B, " +
                    "still light enough for most mid-range devices. Apache-2.0.",
            useCase = "Multilingual chat, structured/JSON output, and light reasoning where 0.5B falls short.",
            simpleName = "Smart Assistant",
            simpleTagline = "Sharper answers and better with other languages.",
            url = "https://huggingface.co/bartowski/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/Qwen2.5-1.5B-Instruct-Q4_0.gguf?download=true",
        ),
        ModelSpec(
            id = "llama-3.2-3b-instruct",
            name = "Llama 3.2 3B Instruct",
            params = "3B", quant = "Q4_0", sizeMb = 1920, ctx = "128K",
            minRamMb = 4096, license = "Llama 3.2 Community",
            blurb = "A capable mid-size model for higher-quality writing and reasoning. " +
                    "Best on phones with 6 GB+ RAM.",
            useCase = "High-quality writing and rewriting, RAG answers, and multi-step reasoning on 6 GB+ phones.",
            simpleName = "Pro Assistant",
            simpleTagline = "Higher-quality writing and thinking. Best on newer phones.",
            url = "https://huggingface.co/bartowski/Llama-3.2-3B-Instruct-GGUF/resolve/main/Llama-3.2-3B-Instruct-Q4_0.gguf?download=true",
            // Same Llama-3.2 tokenizer as the 1B → the 1B can draft for speculative decoding,
            // ~1.5-2× decode speed when the 1B is also installed. Falls back to plain single-
            // model decode when the draft isn't present.
            draftId = "llama-3.2-1b-instruct",
        ),
        ModelSpec(
            id = "phi-3.5-mini-instruct",
            name = "Phi-3.5 mini Instruct",
            params = "3.8B", quant = "Q4_0", sizeMb = 2180, ctx = "128K",
            minRamMb = 5120, license = "MIT",
            blurb = "Microsoft's strong small model — excellent at reasoning, code and math. " +
                    "The heaviest here; flagship phones only.",
            useCase = "Coding assistance, math, and complex reasoning where quality matters most (flagship devices).",
            simpleName = "Expert Assistant",
            simpleTagline = "Best for tricky questions, math, and coding help. Powerful phones only.",
            url = "https://huggingface.co/bartowski/Phi-3.5-mini-instruct-GGUF/resolve/main/Phi-3.5-mini-instruct-Q4_0.gguf?download=true",
        ),
        // --- Phase B (LiteRT-LM) — ACTIVE. An UNGATED, GPU-portable .litertlm from the LiteRT
        // community hub. We use **Gemma 4 E2B** rather than the older Qwen2.5-1.5B q8 build for two
        // reasons that together fix the GPU story:
        //   1) MTP — Gemma 4 ships multi-token-prediction heads, so LiteRtEngine's
        //      `enableSpeculativeDecoding = true` flag ACTUALLY engages here (it was inert on Qwen,
        //      which has no MTP). MTP accelerates GPU decode with ~zero quality loss (LiteRT-LM
        //      v0.11+). This is the real per-token speedup on top of the raw GPU backend.
        //   2) Ungated — the `litert-community/gemma-4-E2B-it-litert-lm` mirror is tagged apache-2.0
        //      and needs NO Hugging Face login, so DownloadWorker (which sends no auth token) can
        //      fetch it (the google/* Gemma repos are gated → 401). ✅ LICENSE (confirmed Jul 2026):
        //      Gemma 4 shipped under Apache-2.0 (Google Open Source Blog, "Gemma 4: Expanding the
        //      Gemmaverse with Apache 2.0", Mar 2026) — the OLD custom "Gemma Terms of Use" no longer
        //      applies to Gemma 4. So redistribution is unrestricted (standard Apache attribution).
        //      (Still good practice to spot-check the specific artifact's LICENSE file on HF.)
        // Use the GENERIC `gemma-4-E2B-it.litertlm` (portable CPU/GPU OpenCL). The SoC-suffixed
        // builds (_qualcomm_sm8750, _Google_Tensor_G5, _intel_*) target the NPU/QNN path, which our
        // engine (Backend.GPU) does not use. Must be a real .litertlm (NOT a .task, which LiteRT-LM's
        // Engine rejects with "Invalid magic number"). Routes to LiteRtEngine on 64-bit devices; if
        // the GPU backend can't initialize the model won't load (no GGUF fallback). Bigger download
        // than the Qwen build (2.59 GB vs 1.6 GB) and needs more RAM — but far stronger + multimodal,
        // and MTP keeps decode competitive. See docs/PHASE-B-LITERT-INTEGRATION.md.
        ModelSpec(
            id = "gemma-4-e2b-litert",
            name = "Gemma 4 E2B (LiteRT)",
            params = "E2B (~2B)", quant = "INT4", sizeMb = 2590, ctx = "4K",
            minRamMb = 6144, license = "Apache-2.0",
            blurb = "Google's Gemma 4 E2B, LiteRT-LM GPU build with multi-token prediction (MTP) " +
                    "speculative decoding — the fast path on Adreno-class GPUs. Stronger and newer " +
                    "than the Qwen build it replaces. Ungated download, no Hugging Face login.",
            useCase = "High-quality, hardware-accelerated on-device chat on GPU hardware with MTP decode (LiteRT-LM engine).",
            simpleName = "Turbo Assistant",
            simpleTagline = "Hardware-accelerated with multi-token prediction — fast, high-quality replies on supported phones.",
            url = "",  // no GGUF: this model runs only on the LiteRT-LM engine
            format = "litertlm",
            litertUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm?download=true",
            litertSizeMb = 2590,
        ),
        // --- Phase 2: on-device embeddings (kind="embed") ---------------------------------
        // BGE-small-en-v1.5: a tiny (33M) BERT-style encoder → 384-dim sentence embeddings,
        // strong for its size on retrieval. Runs on CPU in llama.cpp embedding mode (mean
        // pooling). Loaded in a SEPARATE handle from the chat model, so on-device RAG can
        // embed + chat without swapping models. ⚠️ VERIFY the URL resolves without a HF token
        // before shipping (mirrors the chat-model download policy). No instruction prefix is
        // applied — fine for symmetric similarity; add "Represent this sentence:" for asymmetric
        // retrieval if quality needs it.
        ModelSpec(
            id = "bge-small-en-v1.5",
            name = "BGE-small EN v1.5 (embeddings)",
            params = "33M", quant = "Q8_0", sizeMb = 34, ctx = "512",
            minRamMb = 256, license = "MIT",
            blurb = "Tiny on-device text-embedding model (384-dim). Powers local search, " +
                    "similarity, and retrieval-augmented generation — your text never leaves the device.",
            useCase = "On-device embeddings for semantic search and RAG (OpenAI /v1/embeddings compatible).",
            simpleName = "Search Brain",
            simpleTagline = "Understands meaning for on-device search — text stays private.",
            url = "https://huggingface.co/CompendiumLabs/bge-small-en-v1.5-gguf/resolve/main/bge-small-en-v1.5-q8_0.gguf?download=true",
            family = "embed.small",
            kind = "embed",
        ),
        // --- Phase 2: vision (kind="vision") — LLM + mmproj projector, llama.cpp mtmd. Only
        // usable in a -DEDGELM_VISION build. ⚠️ VERIFY both HF URLs resolve without a token. ---
        ModelSpec(
            id = "smolvlm-500m",
            name = "SmolVLM 500M (vision)",
            params = "500M", quant = "Q8_0", sizeMb = 520, ctx = "8K",
            minRamMb = 2048, license = "Apache-2.0",
            blurb = "Tiny on-device vision-language model — caption images, answer visual questions, " +
                    "light OCR, entirely locally. Requires a vision-enabled (-DEDGELM_VISION) runtime.",
            useCase = "On-device image captioning / visual Q&A via llama.cpp mtmd.",
            simpleName = "Vision Assistant",
            simpleTagline = "Understands images on your phone — captions and answers about photos.",
            url = "https://huggingface.co/ggml-org/SmolVLM-500M-Instruct-GGUF/resolve/main/SmolVLM-500M-Instruct-Q8_0.gguf?download=true",
            kind = "vision",
            family = "vlm.small",
            mmprojUrl = "https://huggingface.co/ggml-org/SmolVLM-500M-Instruct-GGUF/resolve/main/mmproj-SmolVLM-500M-Instruct-Q8_0.gguf?download=true",
            mmprojSizeMb = 190,
        ),
        // A genuinely capable VLM (Qwen2.5-VL 3B) — actually reads screenshots / documents /
        // scenes, unlike the 500M. Bigger download + needs ~6 GB RAM. ⚠️ VERIFY both HF URLs.
        ModelSpec(
            id = "qwen2.5-vl-3b",
            name = "Qwen2.5-VL 3B (vision)",
            params = "3B", quant = "Q4_K_M", sizeMb = 2200, ctx = "32K",
            minRamMb = 6144, license = "Apache-2.0",
            blurb = "A capable on-device vision-language model — accurately describes images, reads " +
                    "text/screenshots (OCR), and answers detailed visual questions. Flagship phones.",
            useCase = "Accurate on-device image understanding, OCR, and visual Q&A (llama.cpp mtmd).",
            simpleName = "Sharp Vision",
            simpleTagline = "Actually reads your images — screenshots, documents, photos. Powerful phones only.",
            url = "https://huggingface.co/ggml-org/Qwen2.5-VL-3B-Instruct-GGUF/resolve/main/Qwen2.5-VL-3B-Instruct-Q4_K_M.gguf?download=true",
            kind = "vision",
            family = "vlm.medium",
            mmprojUrl = "https://huggingface.co/ggml-org/Qwen2.5-VL-3B-Instruct-GGUF/resolve/main/mmproj-Qwen2.5-VL-3B-Instruct-f16.gguf?download=true",
            mmprojSizeMb = 1350,
        ),
        // --- Phase 2: speech / audio (kind="audio") — an audio-capable multimodal model:
        // the LLM GGUF plus an AUDIO mmproj projector (a whisper-style encoder), run through
        // the SAME llama.cpp mtmd path as vision (mtmd auto-detects wav/mp3/flac by magic
        // bytes). Only usable in a -DEDGELM_VISION build. ⚠️ VERIFY both HF URLs (ggml-org).
        ModelSpec(
            id = "ultravox-1b",
            name = "Ultravox 0.5 1B (speech)",
            params = "1B", quant = "Q4_K_M", sizeMb = 808, ctx = "8K",
            // 3072 was far too optimistic. The projector is NOT mmap'd — clip.cpp reads all
            // 1.37 GB into anonymous memory — so this needs real headroom, not just enough
            // address space. Below ~8 GB total it gets pushed into zram and one utterance
            // measured >960 s. Gate it honestly rather than let people discover that.
            minRamMb = 8192, license = "MIT",
            blurb = "Answers questions ABOUT audio — tone, delivery, and what was said. Heavy: " +
                    "the audio encoder is 1.37 GB and is held in RAM uncompressed, so this needs " +
                    "a flagship phone. For plain transcription use a Speech model instead — it is " +
                    "24x smaller and far faster.",
            useCase = "Spoken-audio Q&A on high-RAM devices via llama.cpp mtmd.",
            simpleName = "Audio Thinker",
            simpleTagline = "Answers questions about recordings — powerful phones only.",
            url = "https://huggingface.co/ggml-org/ultravox-v0_5-llama-3_2-1b-GGUF/resolve/main/Llama-3.2-1B-Instruct-Q4_K_M.gguf?download=true",
            kind = "audio",
            family = "audio.small",
            mmprojUrl = "https://huggingface.co/ggml-org/ultravox-v0_5-llama-3_2-1b-GGUF/resolve/main/mmproj-ultravox-v0_5-llama-3_2-1b-f16.gguf?download=true",
            mmprojSizeMb = 1370,
        ),
        // ================================================================================
        // AUDIO Q&A (kind="audio") — models that answer questions ABOUT sound.
        //
        // ⚠️ BEFORE ADDING ONE: look up its projector in llama.cpp/tools/mtmd/clip.cpp and
        // check `audio_chunk_len`. It predicts phone viability better than parameter count.
        //
        //   audio_chunk_len = 30  → FIXED 30-second window. A one-second question costs the
        //                           same as a thirty-second one. ULTRAVOX, QWEN2A, QWEN3A,
        //                           GLMA, VOXTRAL, MERALION, MUSIC_FLAMINGO all do this.
        //                           Measured: 962 s for one short utterance, never finished.
        //   audio_chunk_len = 1   → LFM2A (conformer). Cost scales with speech.
        //   audio_chunk_len = 0   → no padding at all. GEMMA4A, GRANITE_SPEECH.
        //                           Measured LFM2: 25 s for the same job. ~38x.
        //
        // Projector size is the second check — it's held in RAM uncompressed (clip.cpp does
        // not mmap it), and the encoder dominates ~97% of the wall clock.
        // ================================================================================
        // --- Audio Q&A, the mobile-appropriate one (kind="audio") -----------------------
        // LFM2-Audio uses a CONFORMER encoder with audio_chunk_len = 1 SECOND
        // (clip.cpp, PROJECTOR_TYPE_LFM2A) instead of Whisper's fixed 30-second window. That
        // is the difference that matters on a phone: cost scales with how long you actually
        // spoke, so a 3-second question costs ~3 units of work rather than 30. Its projector
        // also ships already quantized at 317 MB, against Ultravox's 1.37 GB f16 — a
        // ~685M-parameter whisper-large-v3-class tower. Same job, roughly an order of
        // magnitude less work. ⚠️ UNVERIFIED on device.
        ModelSpec(
            id = "lfm2-audio-1.5b",
            name = "LFM2-Audio 1.5B (audio Q&A)",
            params = "1.5B", quant = "Q8_0", sizeMb = 1188, ctx = "128K",
            minRamMb = 4096, license = "LFM Open License",
            blurb = "Answers questions about audio — built for edge devices, not adapted from " +
                    "a server model. Its encoder works in one-second chunks, so short questions " +
                    "cost proportionally little; the projector is a quarter the size of " +
                    "Ultravox's and already quantized.",
            useCase = "Spoken-audio Q&A on phones via llama.cpp mtmd (conformer encoder).",
            simpleName = "Audio Companion",
            simpleTagline = "Listens and answers — designed for phones, not squeezed onto one.",
            url = "https://huggingface.co/ggml-org/LFM2-Audio-1.5B-GGUF/resolve/main/LFM2-Audio-1.5B-Q8_0.gguf?download=true",
            kind = "audio",
            family = "audio.edge",
            mmprojUrl = "https://huggingface.co/ggml-org/LFM2-Audio-1.5B-GGUF/resolve/main/mmproj-LFM2-Audio-1.5B-Q8_0.gguf?download=true",
            mmprojSizeMb = 317,
        ),
        // IBM Granite Speech. Also variable-length (PROJECTOR_TYPE_GRANITE_SPEECH sets
        // audio_chunk_len = 0), multilingual, and Apache-2.0 — the permissive licence and the
        // six languages are why it's here alongside LFM2 rather than instead of it. Its
        // projector is f16 at 1.1 GB though: 3.5x LFM2's, so it's the heavier choice.
        ModelSpec(
            id = "granite-speech-1b",
            name = "Granite 4.0 Speech 1B (audio Q&A)",
            params = "1B", quant = "Q4_K_M", sizeMb = 1086, ctx = "32K",
            minRamMb = 6144, license = "Apache-2.0",
            blurb = "Multilingual speech understanding — English, French, German, Spanish, " +
                    "Portuguese and Japanese. Encodes only the audio you gave it, so short " +
                    "questions stay cheap. Heavier projector than LFM2; pick this for other " +
                    "languages or a permissive licence.",
            useCase = "Multilingual spoken Q&A and transcription via llama.cpp mtmd.",
            simpleName = "Multilingual Listener",
            simpleTagline = "Understands speech in six languages, entirely on your phone.",
            url = "https://huggingface.co/ibm-granite/granite-4.0-1b-speech-GGUF/resolve/main/granite-4.0-1b-speech-Q4_K_M.gguf?download=true",
            kind = "audio",
            family = "audio.multilingual",
            mmprojUrl = "https://huggingface.co/ibm-granite/granite-4.0-1b-speech-GGUF/resolve/main/mmproj-model-f16.gguf?download=true",
            mmprojSizeMb = 1105,
        ),
        // --- Speech-to-text (kind="asr") — whisper.cpp, a SINGLE ggml .bin, no projector.
        // This exists because Ultravox is the wrong tool for transcription on a phone: its
        // 1.37 GB f16 projector is swept per encode and measured >960 s for one short
        // utterance on a mid-range device. base.en is 24x smaller and does one job.
        // Needs a -DEDGELM_WHISPER build. ⚠️ VERIFY on device.
        ModelSpec(
            id = "whisper-base-en",
            name = "Whisper base.en (speech-to-text)",
            params = "74M", quant = "Q5_1", sizeMb = 58, ctx = "30s",
            minRamMb = 512, license = "MIT",
            blurb = "Fast, purpose-built English speech-to-text. Small enough to transcribe " +
                    "faster than people speak, which is what makes live captions usable.",
            useCase = "Live captions and verbatim transcription, entirely on-device.",
            simpleName = "Quick Listener",
            simpleTagline = "Turns speech into text as you talk — small, fast, and private.",
            url = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base.en-q5_1.bin?download=true",
            kind = "asr",
            family = "asr.small",
            format = "bin",
        ),
        // Bigger sibling: noticeably better on accents and noise, still a fraction of
        // Ultravox. Offer it for people whose phone can afford the extra work.
        ModelSpec(
            id = "whisper-small-en",
            name = "Whisper small.en (speech-to-text)",
            params = "244M", quant = "Q5_1", sizeMb = 190, ctx = "30s",
            minRamMb = 1024, license = "MIT",
            blurb = "More accurate English speech-to-text — better with accents, noise and " +
                    "proper nouns. Slower than base, still far lighter than a speech-LLM.",
            useCase = "Accurate on-device transcription where quality beats latency.",
            simpleName = "Careful Listener",
            simpleTagline = "More accurate speech-to-text, still entirely on your phone.",
            url = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-small.en-q5_1.bin?download=true",
            kind = "asr",
            family = "asr.medium",
            format = "bin",
        ),
    )

    /** The default audio (speech) model (kind="audio"), or null if none in the catalog. */
    fun audioModel(): ModelSpec? = models.firstOrNull { it.kind == "audio" }

    /** The default speech-to-text model (kind="asr"), or null. */
    fun asrModel(): ModelSpec? = models.firstOrNull { it.kind == "asr" }

    /** The default embedding model (kind="embed"), or null if none in the catalog. */
    fun embeddingModel(): ModelSpec? = models.firstOrNull { it.kind == "embed" }

    fun byId(id: String?): ModelSpec? = models.firstOrNull { it.id == id }

    /**
     * The model to suggest by default. We recommend the **1B** — the best balance of
     * speed (snappy on-device tok/s) and quality for most phones — rather than the
     * largest that fits, because a fast first experience matters more than raw quality
     * for a default. Bigger models (3B, Phi) are one tap away in Advanced. On low-RAM
     * devices where the 1B won't fit, fall back to the largest that does (the 0.5B).
     */
    fun recommendedFor(ramMb: Int): ModelSpec {
        val oneB = byId("llama-3.2-1b-instruct") ?: models.first()
        if (ramMb <= 0) return oneB
        val budget = (ramMb * 0.5).toInt()
        return if (oneB.minRamMb <= budget) oneB
               else models.filter { it.minRamMb <= budget }.maxByOrNull { it.minRamMb }
                    ?: models.minByOrNull { it.minRamMb }!!
    }

    /** A plain-language one-word speed/capability hint for the simple UI. */
    fun hintFor(spec: ModelSpec): String = when {
        spec.sizeMb < 300 -> "Instant"
        spec.sizeMb < 600 -> "Fastest"
        spec.sizeMb < 1000 -> "Fast"
        spec.sizeMb < 1500 -> "Balanced"
        spec.sizeMb < 2200 -> "Smarter"
        else -> "Most capable"
    }

    // ---- Categories (picker filter) -------------------------------------------
    //
    // `kind` is the runtime's routing key; these are the same thing said out loud. Vision and
    // speech models are downloadable features in their own right, not implementation details,
    // so the picker offers them as categories rather than hiding everything that isn't chat.

    /** Catalog kinds in the order the picker should offer them. */
    val kinds: List<String> = listOf("chat", "vision", "asr", "audio", "embed")

    /** Consumer-facing category name (simple mode) — no jargon. */
    fun categoryLabel(kind: String): String = when (kind) {
        "chat" -> "Chat"
        "vision" -> "Images"
        "asr" -> "Speech"          // what most people mean by "speech" — words from audio
        "audio" -> "Audio Q&A"     // the speech-LLM: asking questions about a recording
        "embed" -> "Search"
        else -> kind.replaceFirstChar { it.uppercase() }
    }

    /** Developer-facing category name (advanced mode). */
    fun kindLabel(kind: String): String = when (kind) {
        "chat" -> "Chat"
        "vision" -> "Vision"
        "asr" -> "Speech-to-text"
        "audio" -> "Speech-LLM"
        "embed" -> "Embeddings"
        else -> kind.replaceFirstChar { it.uppercase() }
    }

    /**
     * How a model of this kind actually gets used, for the card. Only chat models are
     * "activated" — the rest are loaded on demand by whichever app holds the matching
     * capability, so offering "Use this model" for them would be a lie (and, for chat,
     * actively harmful: it would swap the chat model out for one that can't chat).
     */
    fun usageHint(kind: String): String? = when (kind) {
        "vision" -> "Used automatically by apps with the Vision permission. Downloads a projector alongside the model."
        "asr" -> "Used automatically for transcription and live captions. Small and fast — install this one for speech."
        "audio" -> "Only needed to ask QUESTIONS about audio. Heavy (downloads a large projector); for plain transcription install a Speech model instead."
        "embed" -> "Used automatically for on-device search and retrieval."
        else -> null
    }

    /** True if this model is a chat pick — the only kind the user activates. */
    fun isActivatable(spec: ModelSpec): Boolean = spec.kind == "chat"

    /**
     * Can this device actually run [spec]? A HARD gate, not a warning.
     *
     * `minRamMb` used to only print "may be too big" while leaving Download enabled, which is
     * the wrong shape for a failure that isn't graceful: Ultravox on an 8 GB phone took over
     * 960 seconds for one utterance and never finished. A user who taps through a soft warning
     * doesn't conclude "my phone is small", they conclude the app is broken.
     *
     * [ramMb] of 0 means we couldn't read it — allow, rather than block everything on a device
     * we failed to measure.
     */
    fun fitsDevice(spec: ModelSpec, ramMb: Int): Boolean =
        ramMb <= 0 || ramMb >= spec.minRamMb

    /** "needs 8 GB" — for the disabled button and the refusal message. */
    fun ramRequirement(spec: ModelSpec): String {
        val gb = spec.minRamMb / 1024.0
        return if (gb >= 1) "needs ${if (gb % 1.0 == 0.0) gb.toInt().toString() else "%.1f".format(gb)} GB RAM"
        else "needs ${spec.minRamMb} MB RAM"
    }

    /** Multimodal models ship two artifacts; the projector is the second half. */
    fun needsProjector(spec: ModelSpec): Boolean = spec.mmprojUrl != null

    /** Total bytes a model costs to install, including its projector. */
    fun totalSizeMb(spec: ModelSpec): Int = spec.sizeMb + (spec.mmprojSizeMb ?: 0)

    /**
     * Models to show in the picker, optionally narrowed to one [kind] (null = all kinds).
     *
     * Hides LiteRT-only models (a .litertlm with no GGUF) on devices that can't run them —
     * mirroring LiteRtEngine.canRunOn so we never offer (or let the user download) a model
     * that would only fail. A LiteRT-only model is shown iff the GPU is proven-good, or
     * not-yet-probed AND on an allowlisted (Adreno) GPU family. This is the pre-download
     * gate: on Mali/Exynos/MediaTek the LiteRT models simply never appear.
     */
    fun visibleModels(ctx: Context, kind: String? = null): List<ModelSpec> {
        val device = ai.edgelm.service.DeviceProfile.current()
        // A LiteRT-only model is runnable iff this device can run it: GPU proven-good, or
        // not-yet-probed AND on an allowlisted (Adreno) GPU family. Otherwise hide it.
        val litertRunnable = when (ai.edgelm.service.EngineProfile.litertGpuUsable(ctx)) {
            true  -> true
            false -> false
            null  -> device.has64BitAbi && device.likelyLiteRtGpuCapable
        }
        return models.filter { spec ->
            if (kind != null && spec.kind != kind) return@filter false
            val litertOnly = spec.format == "litertlm" && spec.url.isEmpty()
            !litertOnly || litertRunnable
        }
    }

    /** Kinds that actually have at least one showable model on this device. */
    fun availableKinds(ctx: Context): List<String> =
        kinds.filter { k -> visibleModels(ctx, k).isNotEmpty() }
}

/** First-run + interface preferences. */
object Prefs {
    private const val FILE = "edgelm_prefs"
    private fun sp(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    fun isOnboarded(ctx: Context) = sp(ctx).getBoolean("onboarded", false)
    fun setOnboarded(ctx: Context) = sp(ctx).edit().putBoolean("onboarded", true).apply()
    fun isSimpleMode(ctx: Context) = sp(ctx).getBoolean("simple_mode", true)
    fun setSimpleMode(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("simple_mode", v).apply()
}

/**
 * Multi-model on-disk storage. Downloaded models live at files/models/<id>.gguf;
 * files/active_model holds the id the engine should load. Both the app process
 * (picker UI) and the :core service process share filesDir (same app UID), so the
 * service just re-reads the pointer on reloadModel().
 */
object ModelStore {
    // On-disk artifact formats, one file extension each. A model is stored as <id>.<format>;
    // the format is chosen per device by the engine router (see InferenceEngine.artifactFor).
    // "bin" is whisper.cpp's ggml format — not gguf. Without it here, an ASR model would
    // download fine and then be invisible to isInstalled()/installedFile().
    private val FORMAT_EXTS = listOf("gguf", "litertlm", "bin")

    private fun modelsDir(ctx: Context) = File(ctx.filesDir, "models").apply { mkdirs() }
    private fun pointer(ctx: Context) = File(ctx.filesDir, "active_model")

    /** Path for [id] in a specific [format] (used when downloading the routed artifact). */
    fun fileFor(ctx: Context, id: String, format: String = "gguf") =
        File(modelsDir(ctx), "$id.$format")

    /** The installed artifact for [id] in whichever engine format is present, or null. */
    fun installedFile(ctx: Context, id: String): File? =
        FORMAT_EXTS.map { File(modelsDir(ctx), "$id.$it") }.firstOrNull { it.exists() }

    fun isInstalled(ctx: Context, id: String) = installedFile(ctx, id) != null

    fun installedIds(ctx: Context): Set<String> =
        modelsDir(ctx).listFiles()?.filter { it.extension in FORMAT_EXTS }
            ?.map { it.nameWithoutExtension }?.toSet() ?: emptySet()

    fun activeId(ctx: Context): String? =
        pointer(ctx).takeIf { it.exists() }?.readText()?.trim()?.ifBlank { null }

    fun setActive(ctx: Context, id: String) = pointer(ctx).writeText(id)
    fun clearActive(ctx: Context) { pointer(ctx).delete() }

    /**
     * Absolute path the engine should load, or "" if nothing is installed. Falls
     * back to the legacy single-slot files/model.gguf from before the catalog.
     */
    fun activePath(ctx: Context): String {
        activeId(ctx)?.let { id ->
            installedFile(ctx, id)?.let { return it.absolutePath }
        }
        val legacy = File(ctx.filesDir, "model.gguf")
        return if (legacy.exists()) legacy.absolutePath else ""
    }

    /** The mmproj projector path for a multimodal model id (the f16 the catalog fetches). */
    fun projectorFile(ctx: Context, id: String): File = fileFor(ctx, "$id.mmproj", "gguf")

    /**
     * Quantized projector variants, smallest first. Checked before the catalog's f16.
     *
     * The published Ultravox projector is f16 — 1.37 GB, ~685M parameters, a
     * whisper-large-v3-class encoder — and no quantized build exists publicly. Quantizing
     * it locally is the single biggest lever on a phone, so the runtime looks for one
     * rather than requiring a catalog edit and a hosted file:
     *
     *   llama-quantize <id>.mmproj.gguf <id>.mmproj.q8_0.gguf Q8_0
     *   adb push <id>.mmproj.q8_0.gguf /sdcard/ && \
     *     adb shell run-as ai.edgelm.runtime cp /sdcard/<file> files/models/
     *
     * Ordered smallest-first so a Q5_1 wins over a Q8_0 if both are present — whoever went
     * to the trouble of making the smaller one meant to use it.
     */
    private val PROJECTOR_VARIANTS = listOf("q4_1", "q5_1", "q8_0")

    /** The projector actually loaded: the smallest quantized variant present, else the f16. */
    fun bestProjectorFile(ctx: Context, id: String): File {
        PROJECTOR_VARIANTS.forEach { q ->
            val f = fileFor(ctx, "$id.mmproj.$q", "gguf")
            if (f.exists()) return f
        }
        return projectorFile(ctx, id)
    }

    /**
     * Is this model *usable*, not merely present? A multimodal model is two artifacts, and
     * [isInstalled] only sees the LLM — so a half-finished vision download reports installed
     * while the runtime can't load it. Anything user-facing should ask this instead.
     */
    fun isReady(ctx: Context, spec: ModelSpec): Boolean =
        isInstalled(ctx, spec.id) &&
            (spec.mmprojUrl == null || projectorFile(ctx, spec.id).exists())

    /** Remove an installed model (any format variant); if it was active, clear the pointer. */
    fun remove(ctx: Context, id: String) {
        FORMAT_EXTS.forEach { File(modelsDir(ctx), "$id.$it").delete() }
        // The projector is a separate file and was previously left behind — over a gigabyte
        // of orphaned data per removed vision/audio model, invisible to the user. Take the
        // quantized variants too, or a side-loaded one survives "Remove" and silently
        // reappears the next time the model is installed.
        projectorFile(ctx, id).delete()
        PROJECTOR_VARIANTS.forEach { q -> fileFor(ctx, "$id.mmproj.$q", "gguf").delete() }
        if (activeId(ctx) == id) clearActive(ctx)
    }
}
