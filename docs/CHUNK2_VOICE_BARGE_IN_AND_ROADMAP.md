# Nova Android — Voice Barge-In Design & Future Production Requirements

> **Status:** Design & Requirements Preservation Only — **NOT implemented in Chunk 2.**
> Manual TTS interruption (`Interrupt / Stop`) is implemented in Chunk 2.

---

## 1. Voice Interruption / Barge-In Feasibility & Design

### Why Voice Barge-In Is NOT Enabled in Chunk 2
During Chunk 2, Moonshine's `MicTranscriber` is **completely stopped and released** before Android `TextToSpeech` starts speaking. This guarantees:
- Zero acoustic echo / self-hearing loops.
- Zero unnecessary microphone privacy-dot activation while Nova speaks.
- Predictable 4 GB RAM & CPU usage.

**Important:** Manual interruption via the `Interrupt / Stop` button does **NOT** constitute voice barge-in.

### Technical Design for Future Voice Barge-In
If voice barge-in is approved in a later phase, it should use a **separate, low-overhead monitoring pipeline** rather than keeping full Moonshine ASR active:

1. **Audio source & AEC:** `AudioRecord` with `MediaRecorder.AudioSource.VOICE_COMMUNICATION` + Android's hardware `android.media.audiofx.AcousticEchoCanceler` (checking `isAvailable()` per OEM device — never assumed universal!).
2. **Low-overhead detector:** Lightweight VAD (e.g., Silero VAD ONNX or tuned energy+ZCR gate with reference-level suppression) running *only* while `state == RESPONDING`.
3. **Two-stage trigger:** Require sustained user speech above echo-suppressed threshold (e.g., 250–400 ms) before aborting TTS to prevent speaker bleed or coughs from interrupting Nova.
4. **Handoff:**
   1. Immediately call `speechSynthesizer.stop()`.
   2. Optionally pass a short pre-roll ring buffer (300–500 ms) into Moonshine's lower-level `Transcriber.addAudio()` stream so the first word (*"Stop..."*) isn't clipped.
   3. Transition cleanly into normal `LISTENING` → `TRANSCRIBING` → `TRANSCRIPT_READY`.
5. **Privacy & lifecycle:**
   - Android's green microphone dot will stay visible while barge-in monitors during `RESPONDING`.
   - Must stop monitoring immediately on TTS completion, manual stop, audio-focus loss, `onPause()`, and `onDestroy()`.
   - Zero audio saved to disk or sent to the cloud.
   - Make barge-in an explicit opt-in setting (default off on devices without verified hardware AEC).

### Acceptance Criteria (Future Phase)
- User speaking *"Stop"* over loudspeaker TTS interrupts playback within ~400 ms.
- Nova's own TTS voice triggers **0 false interruptions** across 10 full spoken paragraphs at 50–80% speaker volume.
- Microphone privacy indicator turns off immediately when TTS finishes and barge-in stops.
- Works cleanly across 10 consecutive interrupt-and-relisten cycles without OOM or stuck audio focus.

---

## 2. Preserved Future Production Requirements (Do NOT Implement in Chunk 2)

### A. ChatGPT-Style Conversational UI
- Conversational history with user and assistant message bubbles.
- Streaming response display.
- Integrated voice interaction controls (Push-to-Talk, Stop, Interrupt).
- Inline task execution status, readable errors, and explicit safety confirmations.

### B. Voice-Driven Android Navigation
- Spoken command understanding → structured actions → Android app navigation (`OpenApp`, search, screen navigation, UI interaction, multi-step tasks, failure recovery, verbal result reporting).

### C. Longer Conversational Sessions
- Current 20-second `DEFAULT_MAX_DURATION_MS` is a Chunk 2 **testing safeguard**.
- Production Nova should support longer conversational turns via streaming transcription and multi-segment utterance stitching.

### D. Intelligence Layer
- **LiteRT-LM** for on-device offline reasoning.
- **NVIDIA NIM** (and OpenAI-compatible endpoints) for cloud planning.
- `AgentSession`, `ActionPlanner`, `ActionParser`, `SafetyGate`, and `AgentCoordinator` consuming verified transcripts cleanly through `VoiceTranscriptListener` without rewriting `voice/`.
