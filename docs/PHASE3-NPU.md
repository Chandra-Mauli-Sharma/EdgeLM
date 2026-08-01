# Phase 3 (groundwork) — NPU / QNN acceleration

The shipping inference path is CPU (llama.cpp/ggml, arm64 NEON + i8mm). Phase C added a second
engine (LiteRT-LM) for GPU on Adreno. The NPU is the third accelerator: on Qualcomm Snapdragon,
the **Hexagon** tensor/vector units, reached via the **QNN** SDK (or NNAPI's NPU path). This
document is honest groundwork — detection and a plan — not a working QNN backend yet.

## What's shipped now (detection + surfacing)

- `DeviceProfile` gained `socModel` and `likelyNpuCapable` (Qualcomm / MediaTek SoCs advertise an
  NPU/APU). These are **pre-probe hints**, not verdicts.
- `GET /v1/edge/device` reports the SoC, RAM, cores, ABIs, and an **accelerators** list —
  `CPU` (active), `GPU` (LiteRT/OpenCL — candidate on Adreno), `NPU` (QNN/NNAPI — candidate on
  Snapdragon), each with a status (`active` / `candidate` / `unlikely`) and an honest note.
- The Hub desktop **Monitor** tab renders this as a Device & accelerators card.

This mirrors the existing engine-routing philosophy (docs/ENGINE-ABSTRACTION.md): a hint gates
*whether to attempt* an accelerator; a real on-device probe produces the learned verdict that
then wins (see `EngineProfile`).

## Why the NPU is hard (and why we don't fake it)

An NPU can't run an arbitrary GGUF. The realistic paths, in rough order of effort:

1. **NNAPI delegate** — broadest reach, but NNAPI is deprecated (Android 15) and its LLM op
   coverage is weak; most transformer ops fall back to CPU. Low value for decode.
2. **QNN via LiteRT** — LiteRT (the Phase C engine) can dispatch a `.litertlm`/`.tflite` graph to
   the QNN delegate. This is the most promising route because the engine abstraction already
   exists: add a `QnnEngine` alongside `LiteRtEngine`, gated on `likelyNpuCapable` + an on-device
   init probe, and route NPU-friendly models to it. Needs the **QNN runtime `.so`s** (Qualcomm
   AI Engine Direct SDK) bundled per-ABI, and models **converted + quantized** (typically
   per-channel INT8/INT4) and **compiled to a QNN context binary** for the target Hexagon arch.
3. **Qualcomm Genie / QAIRT LLM** — Qualcomm's own on-device LLM runtime; highest performance,
   but a separate SDK, model zoo, and licensing surface.

The blockers are real and can't be validated blind: the QNN SDK is gated, context binaries are
Hexagon-arch-specific (v73/v75…), and quantization needs calibration. Writing "QNN inference"
native code without the SDK and a device would be fiction — hence detection + plan only.

## Concrete next steps (when a Snapdragon device + QNN SDK are in hand)

1. Bundle QNN runtime libs (`libQnnHtp.so`, skel libs) under `jniLibs/arm64-v8a`.
2. Add `QnnEngine : InferenceEngine` (mirrors `LiteRtEngine`): init the QNN backend, load a
   compiled context binary, expose `generate`. Register it in `EngineRegistry` above LiteRT.
3. Extend `EngineProfile` with an NPU verdict (probe once, cache); `edgeDevice` then flips NPU
   `status` from `candidate` to `active`/`unavailable` from the learned result.
4. Add NPU-targeted model specs to the catalog (`kind="npu"`, a QNN context-binary artifact).
5. Bench decode tok/s NPU vs CPU vs GPU; route per `EngineProfile` verdict + battery/thermal.

## Files

- `DeviceProfile.kt` — `socModel`, `likelyNpuCapable`.
- `EdgeLMService.kt` — `edgeDevice()`; `EdgeLMHttpServer.kt` — `GET /v1/edge/device`.
- `hub-desktop/renderer/*` — Monitor "Device & accelerators" card.
