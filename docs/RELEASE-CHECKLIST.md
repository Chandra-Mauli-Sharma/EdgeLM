# Release checklist — EdgeLM runtime (Phase D)

_Shipping the build that includes the LiteRT-LM GPU engine (live, gated to Adreno devices).
Run these on Windows; the build/size steps can't be validated in the agent sandbox._

## 1. Pre-build

- [ ] `versionCode` in `runtime-service/build.gradle.kts` is **(last value uploaded to Play) + 1**.
      Currently set to **15** — lower it to 14 if 14 was never actually uploaded, or raise it.
- [ ] `versionName` bumped (currently `0.1.15`).
- [ ] `keystore.properties` + `*.jks` present at repo root (gitignored) so the release is **signed**.
      If absent, the release builds **unsigned** and Play will reject it.

## 2. Build & verify

```
.\gradlew --stop
Remove-Item -Recurse -Force runtime-service\.cxx          # clean native (bakes in KleidiAI-off)
.\gradlew :runtime-service:assembleDebug                  # sanity: compiles with LiteRT live
.\gradlew :runtime-service:testDebugUnitTest              # routing / allowlist / capability tests
.\gradlew :runtime-service:bundleRelease                  # the .aab you upload
```

- [ ] `assembleDebug` succeeds (LiteRT active in debug).
- [ ] Unit tests pass.
- [ ] `bundleRelease` succeeds and is **signed** (`...outputs/bundle/release/*.aab`).

## 3. Size check — THE gate for this release

Adding the LiteRT-LM AAR pulls in native inference libs, so the arm64 download grows. You've hit
Play's APK-size / dropped-device warnings before, so verify **before** committing to this shape:

- [ ] In Play Console (or `bundletool build-apks --mode=default` + inspect), check the **arm64
      download + install size**. App Bundle already delivers LiteRT's arm64 libs only to arm64
      devices, and nothing to `armeabi-v7a`, so 32-bit users are unaffected.
- [ ] If the arm64 size trips Play's limits or re-triggers the device-support warning:
      **fall back to a dynamic feature module** for LiteRT (base APK stays small; LiteRT delivered
      on-demand only to Adreno devices). This is the pre-built escape hatch — see
      docs/ENGINE-ABSTRACTION.md. Otherwise, ship as-is.

## 4. Upload & roll out

- [ ] Upload the `.aab` to the Play Console.
- [ ] Confirm **no new dropped-device warnings** (compare to the last CPU-only release).
- [ ] Fill in the "What's new" notes (draft below).
- [ ] Start a **staged rollout** (e.g. 10–20%) rather than 100% — LiteRT is unmeasured (see §6),
      so watch crash-free rate / ANRs on GPU (Adreno) devices for a few days before widening.

## 5. "What's new" (draft)

**This release (speech + vision).** Play caps this field at 500 characters, so the short
version is what ships; the long one is for the store listing description.

> EdgeLM now hears and sees — all on your phone.
>
> • Live captions and transcription that keep up with normal speech
> • Ask a question out loud and get an answer back
> • Describe a photo or read a screenshot
> • New speech and vision models, from 58 MB
> • Faster, more reliable downloads that resume if interrupted
>
> Still no cloud, no account, no tracking.

Ultra-short fallback if the above runs long:

> Speech and vision arrive on-device: live captions, spoken questions, and image
> understanding — all without leaving your phone. Plus new models from 58 MB and
> downloads that resume if interrupted.

**Rules for this field** — keep it user-facing. Don't name engines, model architectures, or
SoCs (no "whisper", "conformer", "llama.cpp", "Adreno"). Say what the person gets.

⚠️ **Do not claim "fully offline" without qualification in this release.** Spoken replies use
the device's own text-to-speech engine, which may fetch voice data. It ships **off by default**
and privacy.html explains it — but the store copy shouldn't overstate it.

### Previous release (kept for reference)

> - Faster on-device AI, with GPU acceleration on supported devices.
> - More reliable model downloads — large downloads now resume automatically if interrupted.
> - New model options and a smoother first-run setup.
> - Stability and performance improvements.

## 5b. Data safety form — REQUIRED for this release

`RECORD_AUDIO` is a **new permission**. The Data safety declaration must be updated *before*
submitting, or review will reject it. Expect a slower review than usual — mic permission draws
extra scrutiny.

- [ ] **Audio → Voice or sound recordings**: declare as **collected? No.** Audio is captured to
      memory, transcribed by an on-device model, and discarded; it is never written to disk and
      never transmitted. Play's "collected" means *transmitted off-device* — this is not that.
- [ ] **Photos/videos**: also **No**. Images arrive one at a time through the system picker and
      are released after processing; the app has no photo-library permission.
- [ ] Confirm **"Data is not encrypted in transit"** is not triggered — the only network traffic
      is HTTPS model downloads the user initiates.
- [ ] Re-affirm **no data collected, no data shared** for everything else.
- [ ] Privacy policy URL still resolves and covers microphone + images + TTS.
      (`privacy.html` was updated for this release — check it's deployed, not just committed.)
- [ ] In the store listing, add the **microphone permission rationale** if prompted: speech
      features the user starts explicitly; no background listening, no wake word.

## 6. Known caveats going into this release

- **LiteRT-GPU is unmeasured.** No device has yet shown LiteRT beating llama.cpp; the SoC
  allowlist assumes Adreno works from Google's published numbers. The staged rollout + crash
  monitoring is the safety net. If Adreno devices show regressions or crashes, the allowlist can
  be tightened (or LiteRT disabled) in a fast follow-up.
- **llama.cpp is the floor everywhere.** Non-Adreno devices never see LiteRT (allowlist + picker
  filter), and any LiteRT load failure self-corrects to llama.cpp via the cached verdict.
- **Model gating.** Only ship **ungated** `.litertlm` models (the catalog uses Qwen2.5-1.5B,
  Apache-2.0) — gated models (e.g. Gemma) 401 on auto-download.

### New for the speech/vision release

- **Much of the UI is unverified on device.** whisper.cpp and LFM2-Audio have measurements
  behind them (0.28x realtime and 25.1s respectively). The Playground redesign, spoken replies,
  the level meter, markdown rendering, the icon set and the animated splash **compile and
  nothing more**. Install the *release* build and exercise every Speech button before
  submitting — a Play rollback costs another review cycle.
- **APK size gate is now tighter than §3 assumed.** That section was written when LiteRT was the
  only thing inflating arm64. The base APK now also carries mtmd (vision) and whisper.cpp.
  Re-check the arm64 download size; the dynamic-feature escape hatch for LiteRT is still the
  fallback.
- **Ultravox is a trap for low-RAM devices.** Measured >960s for one utterance on an 8 GB phone
  and never completed — its encoder pads every clip to a fixed 30-second window. It's gated at
  `minRamMb = 8192` and the loader prefers the smallest installed projector, but consider
  removing it from the shipped catalog entirely: LFM2-Audio does the same job ~38x faster.
- **Spoken replies ship OFF.** They use the device TTS engine, which may fetch voice data —
  the one path that can touch the network. Don't let store copy claim unqualified "fully
  offline" while it exists.
- **whisper.cpp is a submodule now.** CI/fresh clones need
  `git submodule update --init --recursive`, or CMake silently disables speech-to-text and the
  build still succeeds — a release APK with no transcription and no error.

## 7. Post-release

- [ ] Get the real **Adreno GPU tok/s measurement** (a Pixel/Snapdragon device) to confirm the
      LiteRT path is actually a win — the go/no-go that was deferred. If it isn't, plan to disable
      the LiteRT tier in the next release.
