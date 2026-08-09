# Phase 2 — On-device Speech (audio understanding)

Speech-to-text and spoken-audio Q&A, entirely on the phone, over the **same llama.cpp mtmd
path** the vision feature uses. mtmd's bitmap helper auto-detects audio (wav/mp3/flac) by magic
bytes, so an audio-capable multimodal model (LLM + an audio-encoder mmproj) plugs into the
existing pipeline — no new native decode path.

## What ships

- **Model** — `ultravox-1b` in the catalog (`kind = "audio"`): Ultravox 0.5, a Llama-3.2-1B
  paired with an Ultravox audio encoder (mmproj). 808 MB model + 1.37 GB audio projector,
  MIT-licensed, from `ggml-org/ultravox-v0_5-llama-3_2-1b-GGUF`. Needs ~3 GB RAM.
- **Capability** — a first-class `AUDIO` capability in the broker (`ai.edgelm.AUDIO`,
  grant-on-first-use like CHAT/EMBED/VISION), declared in the manifest. `/v1/edge/transcribe`
  is now gated on AUDIO (it previously borrowed VISION).
- **Loader** — `ensureAudioModelLoaded()` loads the audio model + its mmproj into a **separate**
  resident handle (`audioHandle`), independent of the vision model, through the shared
  `NativeBridge.loadVisionModel` (mtmd handles both modalities).
- **Endpoint** — `POST /v1/edge/transcribe {audio: <base64 wav/mp3/flac>, prompt?}` →
  `{text}`. Default prompt transcribes verbatim; pass a prompt to *ask about* the audio.
- **Desktop console** — a **Speech** mode in the Playground: choose an audio file, optionally
  add a prompt, get the transcript/answer. Also push-to-talk, drag-and-drop, and a readiness
  banner that offers to pull the model when the LLM or its projector is missing.
- **CLI** — `edgelm transcribe <file> ["prompt"]` (already present).
- **Android SDK** — `EdgeLM.transcribe(audioBytesOrUri, prompt)` over Binder, plus
  `EdgeLM.liveTranscribe()` for continuous captions (both below).

## Live captions (streaming input)

```kotlin
// RECORD_AUDIO + ai.edgelm.AUDIO
lifecycleScope.launch { EdgeLM.liveTranscribe().collect { caption.append(it) } }
```

**Latency is one utterance (~1–3 s), not one word — and that is a property of the model,
not of the plumbing.** Ultravox, like every mtmd audio model, has a non-causal encoder: it
consumes a complete clip in one pass. There is no partial decode to tap, so word-level
streaming would mean a different engine (whisper.cpp), not a different transport.

So the runtime segments instead. `AudioStreamSession` reads raw 16 kHz mono s16le PCM from
the caller's fd, runs an energy VAD (adaptive noise floor, 60 ms onset, 500 ms release,
200 ms pre-roll so the first consonant isn't clipped), and hands each finished utterance to
the existing one-shot mtmd path wrapped in a RIFF header. Cutting on silence — rather than
using fixed sliding windows — gives the model the input shape it was trained on (a whole
phrase) and avoids stitching and de-duplicating overlapping transcripts.

⚠️ **The known risk: Ultravox re-encodes from scratch per utterance** (1.37 GB audio
projector + a fresh LLM prefill), so on CPU a 2 s utterance may take longer than 2 s to
transcribe. Continuous speech can then outrun the model indefinitely. The policy is
**drop-oldest**: reading and transcription run on separate threads with a 3-deep queue, and
when it's full the oldest pending utterance is discarded. Captions with an occasional gap
still track a conversation; captions that lag further behind every second do not. The
per-utterance cost is **unmeasured** — measure it on device before promising this to anyone.

- **Contract** — `startAudioStream(prompt, ParcelFileDescriptor, ITokenCallback)`. Same pipe
  transport, but open-ended: the SDK pushes PCM until the collector is cancelled, and closing
  the write end is what ends the session. Format is deliberately *unwrapped* — the runtime
  does the framing, so a WAV container would only be in the way.
- **SDK** — `EdgeLM.liveTranscribe(prompt)` opens the mic itself (16 kHz mono, source
  `VOICE_RECOGNITION`), so every consumer feeds the VAD the parameters it was tuned against;
  an app quietly capturing at 44.1 kHz would break segmentation in ways that look like a bad
  model. `liveTranscribeFrom { yourStream }` covers non-mic sources.
- **Desktop Hub** — a **Live captions** button in Speech mode. The VAD is reimplemented in the
  renderer because the HTTP shim is request/response; it POSTs one finished utterance at a
  time to `/v1/edge/transcribe`, with the same drop-when-busy policy and a visible dropped
  count. No streaming-HTTP plumbing needed.
- **Demo** — `demo-app-a` has a Live captions toggle; it cancels the job in `onStop` so the
  app never holds the mic while backgrounded.

### A prompt on the live path applies PER UTTERANCE

This is the sharp edge of segmenting. `startAudioStream(prompt, …)` passes `prompt` to every
utterance independently, so:

| Prompt | Live captions | What you probably wanted |
|---|---|---|
| *(empty)* | verbatim transcript | ✅ correct |
| "What language is this?" | answered per utterance, repeatedly | ⚠️ noisy but usable |
| "What is the speaker asking for?" | answered per fragment, concatenated | ❌ incoherent |
| "Summarise what was said" | summarises each 1–3 s fragment | ❌ actively misleading |

A question about the recording *as a whole* belongs on a whole-clip path instead:

1. **Record then ask** — buffer the mic, send the entire clip through `transcribeAudio` with
   the question. One clip, one answer, and the model actually hears it. Also what
   `edgelm transcribe file.wav "question"` and `EdgeLM.transcribe(bytes, prompt)` do.
2. **Ask the transcript** — caption verbatim, then run the question against the accumulated
   text with the *chat* model. Coherent across a whole session and far cheaper (no audio
   re-encode); the trade is that it reads words, so tone and speaker identity are gone.

The runtime Playground offers both as explicit buttons in Speech mode, alongside live
captions on the composer, precisely so the three don't get confused for each other. Note that
a Q&A prompt on the live path also generates a full answer per utterance rather than a short
transcript, which fills the drop-oldest queue much faster.

## Why the speech-LLM is slow on mobile — root cause

`clip.cpp` allocates the projector with `ggml_backend_alloc_ctx_tensors_from_buft` and then
**reads every tensor into it** (clip.cpp ~2821). The mmproj is **not mmap'd**. So Ultravox's
1.37 GB lives in *anonymous* memory, unlike the LLM half, which is file-backed and cheaply
evictable.

Anonymous pages can't be dropped — under pressure Android compresses them into **zram**. Every
forward pass touches the whole projector, so it is decompressed and recompressed continuously.
That is the mechanism behind the measured **962 s for one short utterance** on an 8 GB phone,
and it's why CPU was *not* pegged: the process was waiting on memory, not computing.

Three consequences, all now reflected in the code:

1. **Threads, `n_batch`, `n_ubatch` are not the lever.** They were tuned anyway (and
   `n_ubatch` was reduced from 2048 back to 1024, since over-allocating compute buffers makes
   the pressure worse), but they cannot fix a memory-bound workload.
2. **The handles now auto-unload when idle.** They previously stayed resident until the
   process died — the single worst offender, since a one-off caption held gigabytes forever.
   Freed under the same locks the generate path takes, so a model can't vanish mid-encode.
3. **`minRamMb` raised 3072 → 8192.** The old figure was address space, not headroom.

### The better answer: a different architecture, not a smaller Ultravox

`mtmd` supports several audio projectors — `ULTRAVOX`, `QWEN2A`, `QWEN3A`, `GLMA`, `VOXTRAL`,
`MERALION`, `MUSIC_FLAMINGO`, `LFM2A`. Most are the same shape as Ultravox: a Whisper-large
encoder bolted to an LLM, so swapping between them changes the LLM size and not the part that
costs. **`LFM2A` is the exception**, and it's in the catalog now as `lfm2-audio-1.5b`.

| | Ultravox 1B | **LFM2-Audio 1.5B** | Granite 4.0 Speech 1B |
|---|---|---|---|
| Encoder | Whisper-large-v3 class, ~685M | Conformer | Q-former |
| `audio_chunk_len` | **30 s, fixed** | **1 s** | **0 — no padding** |
| Projector | 1.37 GB f16 | **317 MB, Q8_0** | 1.1 GB f16 |
| LLM | 808 MB | 1188 MB | 1086 MB |
| Cost of a 3 s question | full 30 s window | ~3 s | ~3 s |
| Languages | English | English | **en fr de es pt ja** |
| Licence | MIT | LFM Open | **Apache-2.0** |
| Measured | **962 s, DNF** | **25.1 s** | untested |

**LFM2 is the phone pick** — smallest projector by 3.5×, and the only one measured working.
Granite earns its place on languages and a permissive licence, not on speed. Ultravox is kept
only as the cautionary comparison.

The window is the real story. Ultravox pays for 30 seconds no matter how briefly you spoke;
LFM2 pays for what you said. Combined with a projector a quarter the size, that's roughly an
order of magnitude less work for the same job — and it's an edge-first model rather than a
server model squeezed onto a phone.

`ensureAudioModelLoaded` now picks the **smallest installed** audio model by projector size,
so having both installed doesn't silently hand a phone the expensive one.

⚠️ Unverified on device. The projector type is present in the pinned llama.cpp
(`PROJECTOR_TYPE_LFM2A` → `clip_graph_conformer`), but nothing here has been run yet.

### Why Ultravox is expensive: the encoder is whisper-large-v3-class

1.37 GB at f16 ÷ 2 bytes ≈ **685M parameters**. That is not a small adapter bolted onto a 1B
LLM — it is a large-v3-scale audio tower, ~9× the `whisper-base.en` doing transcription, run
over a padded 30-second window on every request regardless of how briefly you spoke.

Measured load is fast (1359 MB read and warmed in 2.9 s), so the earlier zram theory was
**wrong** — the memory is available. The encode is genuinely compute-bound. Minutes per
utterance is the expected cost of that arithmetic on a phone CPU, not a misconfiguration.

Two mitigations are in, and neither changes the order of magnitude:

- **Split thread counts.** Decode and encode were sharing one number. Decode is
  memory-bandwidth-bound (extra threads contend for the same bus, and little cores make the
  batch wait), so it stays on the performance cluster. Encode is compute-bound and
  cache-friendly, so it now gets **all** cores. On an 8-core phone that's 4 → 8 for the half
  that dominates the wall clock.
- **Quantized projector, auto-detected** (below).

### The remaining lever: quantize the projector

No quantized 1B mmproj exists publicly — `ggml-org` ships f16 only, and the community repos
are all for the 8B/32B/70B variants. Generating one locally is the highest-leverage change
available:

**No catalog edit or hosting needed.** `ModelStore.bestProjectorFile` checks for quantized
variants next to the f16 and loads the smallest one present, so a side-loaded file is picked
up automatically:

```powershell
# 1. build llama-quantize once on the host (the vendored tree already has the source)
cmake -B build-host runtime-service\src\main\cpp\llama.cpp -DLLAMA_CURL=OFF
cmake --build build-host --config Release --target llama-quantize

# 2. pull the f16 projector off the device and quantize it
adb shell run-as ai.edgelm.runtime cat files/models/ultravox-1b.mmproj.gguf > mmproj-f16.gguf
build-host\bin\Release\llama-quantize.exe mmproj-f16.gguf mmproj-q8_0.gguf Q8_0

# 3. push it back under the name the runtime looks for
adb push mmproj-q8_0.gguf /sdcard/
adb shell run-as ai.edgelm.runtime cp /sdcard/mmproj-q8_0.gguf files/models/ultravox-1b.mmproj.q8_0.gguf
```

Recognised suffixes, smallest first: `.mmproj.q4_1.gguf`, `.mmproj.q5_1.gguf`,
`.mmproj.q8_0.gguf`. f16 → Q8_0 halves it to ~700 MB; Q5_1 lands near ~460 MB. Confirm which
one loaded from the log line:

```
loading audio model ultravox-1b (llm=770MB mmproj=ultravox-1b.mmproj.q8_0.gguf 690MB)…
```

⚠️ Verify quality on device. clip loads quantized tensors, but audio projectors are far less
exercised than vision ones, and degradation in an *encoder* is harder to spot than in an LLM —
it mishears rather than producing obvious nonsense. Transcribe a known phrase before trusting
it. `Remove` deletes the quantized variants too, so a side-loaded file can't silently outlive
the model it belongs to.

Not worth pursuing: shrinking the 30 s window. `audio_chunk_len = 30` is hardcoded per
projector type (clip.cpp ~1555) because Whisper-family encoders have positional embeddings
sized for exactly 1500 frames. Cutting it means patching vendored llama.cpp *and* slicing
position embeddings — a lot of risk for a model that whisper already replaces for
transcription.

## Two speech engines, and why

Ultravox alone was not viable. Measured on a Motorola Edge 60 Pro (MediaTek, 8 GB):
**one short utterance took over 960 seconds** and never returned. That is not a tuning
problem — its audio projector is **1.37 GB of f16 weights, larger than the LLM it feeds**,
swept end to end on every encode over a fixed 30-second window. On a phone already holding
~2 GB of mmap'd weights, that thrashes.

So the runtime now carries two:

| | **whisper.cpp** (`kind="asr"`) | **Ultravox / mtmd** (`kind="audio"`) |
|---|---|---|
| Job | transcription, live captions | questions *about* audio |
| Size | 58 MB (base.en q5_1) | 808 MB + **1.37 GB** projector |
| Hears | words | words, tone, delivery |
| Build flag | `-DEDGELM_WHISPER=ON` | `-DEDGELM_VISION=ON` |

**Routing is on the prompt, not a heuristic.** A blank prompt or exactly
`"Transcribe the audio verbatim."` goes to whisper when an ASR model is installed;
anything else is a question and goes to the speech-LLM. If whisper hears nothing, the
request falls through to Ultravox rather than returning empty.

### Build step — whisper.cpp is not vendored

The source tree is not in this repo. Fetch it beside llama.cpp:

```
cd runtime-service/src/main/cpp
git clone --depth 1 https://github.com/ggml-org/whisper.cpp
```

CMake **auto-disables** `EDGELM_WHISPER` with a warning if the directory is missing, so a
fresh clone still builds; speech-to-text is simply absent.

⚠️ **We compile whisper's single core source into our own target rather than
`add_subdirectory(whisper.cpp)`.** whisper vendors its own ggml, and adding it as a
subproject would define `ggml_*` twice — duplicate symbols at link, or two ggml runtimes
disagreeing about backend registration. Building just `src/whisper.cpp` against
llama.cpp's already-linked ggml keeps exactly one. The cost is that whisper.cpp's pinned
revision must stay ggml-compatible with the pinned llama.cpp; if it drifts, that's where
it will break.

Models are ggml `.bin`, not GGUF — `ModelStore.FORMAT_EXTS` and
`LlamaCppEngine.artifactFor` were both taught about that, or the file downloads and is
then invisible to the loader.

## Spoken questions — two routes, deliberately both

Ultravox is a **speech-LLM, not an ASR**: `mtmd` hands it audio *and* a text instruction, and
it generates from both. So "transcribe this" and "answer this" differ only by the prompt — the
default `"Transcribe the audio verbatim."` is the only reason the plain path transcribes.

That gives two ways to answer a spoken question, and they are not interchangeable:

| | **Direct** (`askSpoken`) | **Two-stage** (`askByVoice`) |
|---|---|---|
| Path | audio → Ultravox → answer | audio → Ultravox → text → chat model → answer |
| Hears | delivery, tone, emphasis | words only |
| Answer quality | bound by the 1B speech model | bound by your chat model (up to 3.8B) |
| Diagnosability | none — a wrong answer could be a mishearing | transcript is shown, so the two are separable |
| Cost | one generation | two |

```kotlin
EdgeLM.askSpoken(wav)                                   // Ultravox answers
EdgeLM.askByVoice(wav, onTranscript = { show(it) })     // transcribe, then chat model answers
val rec = EdgeLM.recorder(); rec.start(); /* … */ val wav = rec.stop()
```

`EdgeLM.recorder()` is public rather than left to each app because the capture parameters
matter: 44.1 kHz, stereo, or an AAC container all produce failures that look like a bad model
rather than a bad config.

Both routes appear as separate buttons in the runtime Playground (Speech mode) and the desktop
Hub, so the difference is visible rather than hidden behind a heuristic.

## App-facing API (Binder + SDK)

```kotlin
// AndroidManifest.xml:  <uses-permission android:name="ai.edgelm.AUDIO" />
EdgeLM.transcribe(wavBytes).collect { chunk -> output.append(chunk) }
```

- **Contract** — `IEdgeLMService.transcribeAudio(prompt, ParcelFileDescriptor, ITokenCallback)`,
  appended at the end of the AIDL for ABI stability. Same pipe mechanics and 32 MB cap as
  `describeImage` (see PHASE2-VISION.md) — audio is bigger than a Binder parcel even sooner
  than images are.
- **Gate** — AUDIO, resolved from the calling UID. Grant-on-first-use; the app declares it.
- **Demo** — `demo-app-a` has a "Record & transcribe" button. It captures 16 kHz mono PCM via
  `AudioRecord` and writes the 44-byte RIFF header itself: mtmd decodes wav/mp3/flac by magic
  bytes, and `MediaRecorder` only produces AAC/AMR containers, so raw PCM + a hand-written
  header beats shipping an encoder. Needs Android's own `RECORD_AUDIO` alongside `ai.edgelm.AUDIO`.

## Try it

```
edgelm pull ultravox-1b                       # 808 MB + 1.37 GB projector
edgelm transcribe sample.wav                  # verbatim transcript
edgelm transcribe sample.wav "What is the speaker asking for?"
```

Or in the desktop Hub: Playground → Speech → choose audio → Send.

## Build requirement

The mtmd runtime is shared with vision, so this needs a **`-DEDGELM_VISION=ON`** build (the
flag enables mtmd; it covers audio too). That flag is now **on by default** in
`runtime-service/build.gradle.kts`. ⚠️ First compile of `tools/mtmd` is still unverified —
expect CMake/API fixes there before speech or vision runs on device.

## Prompt template — uses the model's own template

`vision_generate` (the shared mtmd generate loop) builds the prompt with the **model's own
chat template** via `llama_model_chat_template()` + `llama_chat_apply_template()`, wrapping the
`mtmd_default_marker()` + text as the user message. So Qwen vision models get ChatML and
Ultravox (Llama-3.2) gets the llama3 header format — automatically, from each GGUF's
`tokenizer.chat_template` metadata. If a GGUF carries no built-in template, it falls back to the
previous hardcoded ChatML wrapper, so template-less models behave exactly as before. This
applies to **both** vision and audio (one shared path). ⚠️ UNBUILT — verify on device that both
the Qwen VLM and Ultravox still format correctly after this change.

## Files

- `ModelCatalog.kt` — `ultravox-1b` spec (`kind="audio"`) + `audioModel()`.
- `CapabilityBroker.kt` — `AUDIO` capability; `AndroidManifest.xml` + `strings.xml` — permission.
- `EdgeLMService.kt` — `ensureAudioModelLoaded()` + `edgeTranscribe` (AUDIO-gated, audio handle),
  the shared `multimodalGenerate` used by both Binder and HTTP, `transcribeAudio` and
  `startAudioStream` on the stub.
- `AudioStreamSession.kt` — the VAD segmenter: PCM in, utterance-sized WAVs out, drop-oldest.
- `contract/…/IEdgeLMService.aidl` — `transcribeAudio` / `describeImage` / `startAudioStream`,
  all appended for ABI stability.
- `sdk/…/EdgeLM.kt` + `RuntimeConnection.kt` — `EdgeLM.transcribe(...)`, `liveTranscribe(...)`,
  the fd pipe pump, and the SDK-owned mic capture.
- `demo-app-a/…/MainActivity.kt` — live captions toggle; manifest declares AUDIO + RECORD_AUDIO.
- `hub-desktop/renderer/*` — Playground Speech mode + renderer-side live captions.
