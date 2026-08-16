# Sigma Call

> **PHASE 1B — microphone capture, built on the Phase 1A frozen baseline.**
> Phase 1A's WebSocket/setup/auth code is untouched. This adds AudioRecord
> capture only, gated strictly behind `setupComplete`. Nothing is sent to
> Gemini yet — that's Phase 1C.

A new, isolated Android project — separate from Sigma Bridge — for talking to
Gemini Live by voice. Package: `com.sigmabridge.call`. Installable side by
side with Sigma Bridge.

## Confirmed device verification (Phase 1A milestone — unchanged, still the baseline)

```
CALL_START
CALL_WS_OPEN
CALL_SETUP_SENT: enqueued=true
CALL_WS_CALLBACK_ON_MESSAGE_BINARY: bytes=26
CALL_WS_MESSAGE_KEYS: setupComplete
CALL_WS_SETUP_COMPLETE
CALL_CONNECTED
```

## Playback backpressure fix — the 400ms cap was actively dropping normal audio (new)

**Real device Logcat from the architecture-audit build** (the very next
test after that pass) showed the actual, concrete cause of "Gemini speeds
up / words go missing": `CALL_AUDIO_PLAYBACK_DROP: reason=overflow` firing
repeatedly — hundreds of times per response. A single real Gemini frame
was observed at `approxBytes=46080` (≈960ms of 24kHz PCM) arriving in one
WebSocket burst; the 400ms queue from Phase 1E.1 physically **could not
even hold one such frame**, so the oldest-eviction logic was discarding
large swaths of legitimate, never-interrupted response audio as if it were
overflow. This was never an interruption-correctness bug — it was treating
ordinary bursty network delivery as an error condition.

**File changed: `AudioPlayback.kt` only.** `GeminiLiveClient.kt`,
`CallViewModel.kt`, `MicCapture.kt` — confirmed untouched by timestamp.
Protocol, VAD, generation-id semantics, mic capture, setup/auth all
unchanged.

- **Removed entirely:** the 400ms `TARGET_MAX_QUEUED_MS` /
  `MAX_QUEUED_BYTES` cap and its oldest-first eviction loop. Normal
  response audio is no longer dropped for capacity reasons, full stop.
- **The only two things that still discard audio:** `interrupt()` (fired
  solely by a real, server-confirmed `serverContent.interrupted=true` —
  unchanged from the architecture audit) and `stop()` (call end / connection
  loss). `stale_generation` rejection in `enqueue()` — for a chunk decoded
  before a real interruption — is also unchanged; that's correctness, not
  capacity management, and the task explicitly said not to touch it.
- **Queue is now unbounded during normal operation** — a deliberate choice
  per instruction ("if safe backpressure cannot be achieved, increase the
  buffer rather than reintroducing aggressive dropping"). True blocking
  backpressure at the `enqueue()` call site would block the **main
  thread** (chunks arrive there via `GeminiLiveClient`'s `mainHandler.post`),
  which is worse than not having backpressure at all — so instead:
  `AudioTrack.write()` now explicitly uses `AudioTrack.WRITE_BLOCKING`
  inside the single dedicated playback-writer thread, which is the correct
  and safe place for backpressure to actually live (this thread blocking
  doesn't freeze anything else). The network callback chain never calls
  `AudioTrack.write()` directly — confirmed unchanged from Phase 1D.
- **Diagnostics renamed/reworked:** `CALL_AUDIO_PLAYBACK_QUEUE` →
  `CALL_AUDIO_PLAYBACK_BUFFER: queuedBytes=... queuedMs=...`, same
  every-10th-chunk throttling. A `BUFFER_MONITOR_THRESHOLD_MS = 5000.0`
  constant adds a purely informational log line if the buffer depth
  exceeds 5s — explicitly **not** a drop trigger, just visibility if
  playback is ever genuinely falling behind for some other reason. The
  buffer rising during a normal burst-then-drain cycle is expected, not a
  failure, per the task's explicit framing.
- `CALL_AUDIO_CHUNK_PLAYED` — unchanged, already existed.

**Honest limitation — not device-tested.** This fix is a direct, mechanical
response to the specific Logcat evidence quoted in the task (the overflow
drops, the 46080-byte frame), so I'm fairly confident it addresses that
exact failure mode — but I have no way to confirm playback now sounds
correct, or that removing the cap doesn't introduce some other issue
(e.g., latency building up across a very long response) without a real
device. Please re-run Tests 1–4 from the task and check the specific
metric that matters: `CALL_AUDIO_PLAYBACK_DROP` should no longer appear
during any normal (non-interrupted) response.

**Logcat filters:**
```
# Should show ZERO occurrences during a normal, non-interrupted response:
adb logcat -s SigmaCall | grep "CALL_AUDIO_PLAYBACK_DROP: reason=overflow"

# Buffer rising and falling with bursty delivery — expected, not a failure:
adb logcat -s SigmaCall | grep "CALL_AUDIO_PLAYBACK_BUFFER"

# Interruption still working (should be unaffected by this change):
adb logcat -s SigmaCall | grep -E "CALL_WS_SERVER_INTERRUPTED|CALL_BARGE_IN|CALL_PLAYBACK_(INTERRUPTED|QUEUE_CLEARED)|CALL_AUDIO_PLAYBACK_DROP: reason=stale_generation"
```

## Architecture audit — local interruption heuristics removed (previous pass)

A full audit against Google's *current* official Live API docs (fetched
this pass: `ai.google.dev/api/live`, `.../live-api/best-practices` — not
memory, not the user's summary alone) found that Phase 1E/1E.1 had built a
second, local authority for deciding when to interrupt Gemini
(`SpeechActivityDetector` + RMS threshold), running in parallel with and
uncoordinated against Gemini's own server-side automatic activity
detection — which is **enabled by default** and **already** auto-interrupts
itself and reports it via `serverContent.interrupted=true`
(`ActivityHandling.START_OF_ACTIVITY_INTERRUPTS` is the documented
default). Two authorities disagreeing explains the reported symptoms
directly: a local false-positive would clear/reject genuinely valid,
still-in-flight audio for a response the server never actually stopped
generating — sounding like truncation or a "second answer."

**Files changed:** `GeminiLiveClient.kt`, `CallViewModel.kt`,
`AudioPlayback.kt`, `MicCapture.kt` (one constant). **File deleted:**
`SpeechActivityDetector.kt`. `CallScreen.kt`, `MainActivity.kt`,
`AndroidManifest.xml` untouched — confirmed by grep, no leftover
references to any removed symbol anywhere in the tree.

**What changed, mapped to the audit:**
- **Removed entirely:** `SpeechActivityDetector.kt`, local RMS-based
  interruption, the `isGeminiPlaying` tracking that existed solely to gate
  it, and `AudioPlayback.onPlaybackStateChanged` (its only consumer).
- **`GeminiLiveClient.sendAudioChunk()`** now sends `realtimeInput.audio`
  (a `Blob`: `mimeType` + `data`) instead of `realtimeInput.mediaChunks[]`
  — the fetched API reference literally says the latter is
  `"DEPRECATED: Use one of audio, video, or text instead."` This had been
  wrong since Phase 1C and was never revisited until this audit.
  Setup JSON, auth, URL, timeout — untouched.
  All of Phase 1A's frozen protocol pieces confirmed byte-identical.
- **`MicCapture.TARGET_CHUNK_BYTES`**: `3200` (100ms) → `640` (20ms).
  Google: *"Send audio in chunks of 20ms to 40ms."* The old value was 5x
  too large — calculation: `3200 bytes / (16000 samples/sec × 2 bytes) =
  0.1s`. New: `640 / 32000 = 0.02s`.
- **`GeminiLiveClient.Listener`**: `onServerGenerationBoundary(reason)`
  (fired for both `interrupted` and `turnComplete`/`generationComplete`)
  replaced with a single honest `onServerInterrupted()`, fired only for
  `serverContent.interrupted=true`. `turnComplete`/`generationComplete`
  are still detected and logged (`CALL_WS_TURN_COMPLETE`) — per Google's
  own best-practices doc recommending apps observe `generationComplete`
  for UI purposes — but no longer bump the generation id or touch
  playback. Per the reference: *"When model is interrupted while
  generating there will be no `generation_complete` message in
  interrupted turn, it will go through `interrupted > turn_complete`"* —
  confirming `interrupted` always covers the case that matters first, and
  a plain `turnComplete` has no stale audio to guard against.
- **`CallViewModel`**: the entire local speech-detection branch inside the
  mic chunk callback is gone — that callback now does exactly two things
  again (update `MicState`, forward to `sendAudioChunk`), same as Phase
  1C/1D. `onServerInterrupted()` is the single place `generationId` is
  bumped and `audioPlayback.interrupt()` is called — both now strictly
  server-driven.
- **`AudioPlayback`**: `setGeneration()` (the "soft," non-clearing update
  used only by the removed `turnComplete`-invalidation path) deleted as
  dead code. `interrupt(newGenerationId)` mechanism itself — `pause() →
  flush() → play()`, queue clear — is unchanged; only its trigger source
  changed. The duration-bounded queue with oldest-first eviction (Phase
  1E.1 Part A) is **fully retained** — it addresses arrival-jitter
  backpressure, a problem orthogonal to who decides interruption, and
  nothing in the audit implicated it.

**What was deliberately left unchanged:** the setup JSON — Google's
documented defaults (`automaticActivityDetection` enabled,
`activityHandling = START_OF_ACTIVITY_INTERRUPTS`) already give the
desired behavior with zero new fields, so touching the frozen Phase 1A
setup message would have been unnecessary risk for no gain. Mic streaming
continuing regardless of playback state was already correct — confirmed,
not changed. No `activityStart`/`activityEnd` sent — correct, since those
are only valid when automatic detection is disabled (it isn't, and this
pass doesn't disable it).

**Honest limitation, stated plainly — nothing below was device-tested:**
this is a large, multi-file architectural change based on documentation
review, not empirical confirmation. I have no Android SDK/emulator/device
in this environment, same constraint as every prior phase. In particular I
cannot confirm from here: whether Gemini's actual server behavior matches
the documented defaults precisely for this model
(`gemini-2.5-flash-native-audio-preview-12-2025`, a preview model — preview
APIs can behave inconsistently with general docs), whether 20ms chunks
introduce any new overhead (more frequent `send()`/`read()` calls, 5x the
previous rate) that offsets the latency win, and — most importantly —
whether removing the local interruption trigger actually fixes the
reported symptoms rather than just changing their shape. Treat every claim
above as "consistent with current official documentation," not as
"verified working."

**Logcat filters to verify this architecture on-device:**

```
# Full picture, chronological:
adb logcat -s SigmaCall

# Interruption-specific — confirms server-driven-only barge-in:
adb logcat -s SigmaCall | grep -E "CALL_WS_SERVER_INTERRUPTED|CALL_BARGE_IN|CALL_AUDIO_GENERATION|CALL_PLAYBACK_(INTERRUPTED|QUEUE_CLEARED)|CALL_AUDIO_PLAYBACK_DROP"

# Confirm chunk cadence is now ~20ms (Test A/B/C/D from the task):
adb logcat -s SigmaCall | grep "CALL_AUDIO_CHUNK_SENT"
# every 10th chunk is logged; timestamps between consecutive lines should
# be ~200ms apart (10 × 20ms) — previously ~1000ms (10 × 100ms).

# Confirm no local speech-detection tags exist anymore (should be empty —
# these tags no longer exist in the code at all):
adb logcat -s SigmaCall | grep -E "CALL_USER_SPEECH_(STARTED|ENDED)"

# Full conversation session (Test E — 10+ turns, watch for degradation):
adb logcat -s SigmaCall | grep -E "CALL_CONNECTED|CALL_WS_TURN_COMPLETE|CALL_WS_SERVER_INTERRUPTED|CALL_ERROR|CALL_WS_FAILURE"
```

`CALL_USER_SPEECH_STARTED`/`CALL_USER_SPEECH_ENDED` will never appear
again — that's expected and correct, not a regression; those tags belonged
to the removed local detector.

## Phase 1E.1 — playback backpressure + generation isolation (previous pass)

**Files changed: `AudioPlayback.kt`, `GeminiLiveClient.kt`, `CallViewModel.kt`.**
No new files. `MicCapture.kt`, `SpeechActivityDetector.kt` (VAD
architecture, explicitly untouched per instruction), `CallScreen.kt`,
`MainActivity.kt`, `AndroidManifest.xml` — confirmed untouched by
timestamp. Setup JSON, auth header, `Content-Type`, WebSocket URL, timeout,
model, mic format — grepped and confirmed identical.

**Part A — `AudioPlayback.kt`, duration-bounded queue with oldest-first
eviction:** the old queue was bounded by *chunk count* (50 chunks), which
at the observed ~1920-byte chunk size worked out to ~2 seconds of audio —
exactly the multi-second-stale-backlog problem, and the `queue full →
error + drop` behavior was dropping the *newest* chunk (via
`ArrayBlockingQueue.offer()` failing), which is backwards — the newest
audio is what's temporally relevant. Replaced with:
- A synchronized `ArrayDeque<ByteArray>` tracking cumulative `queuedBytes`,
  capped at `MAX_QUEUED_BYTES` — derived from one tunable constant,
  `TARGET_MAX_QUEUED_MS = 400.0` (within your requested 300–500ms band;
  ≈19200 bytes ≈ 10 chunks at the observed size).
- `enqueue()` now evicts from the **front** (oldest) before adding the new
  chunk, in a loop, until there's room — never drops the incoming chunk.
  Each eviction logs `CALL_AUDIO_PLAYBACK_DROP: reason=overflow bytes=...`.
- Format (24kHz/mono/PCM16, `MODE_STREAM`) is untouched — only the queue
  changed, not `AudioTrack`'s configuration.
- The old `BlockingQueue.poll(200ms)` consumer became a lock-guarded
  `removeFirstOrNull()` + a 20ms sleep-poll when empty — simpler than
  building real wait/notify machinery for this scope, and the drained
  →`onPlaybackStateChanged(false)` transition from Phase 1E still fires.
- Periodic `CALL_AUDIO_PLAYBACK_QUEUE: queuedBytes=... queuedMs=...` every
  10th accepted chunk (matching the codebase's existing throttle cadence).
- During an actual barge-in, the queue is still cleared **immediately and
  entirely** via `interrupt()` — that behavior from Phase 1E is unchanged,
  just now also resets `queuedBytes` and folds in the generation bump
  (below) atomically.

**Part B — generation isolation.** The core insight this needed: a chunk
must be tagged with the generation id that was active at its **true
arrival instant**, not at whatever point our app code eventually gets
around to processing it — otherwise a late chunk, by definition processed
*after* a barge-in already bumped the id, would get mis-stamped with the
*new* id and sail through. So the stamp happens as early as possible:
- **`GeminiLiveClient.kt`:** `Listener` gained
  `currentGenerationId(): Int` (queried synchronously, on the OkHttp
  callback thread, right after base64-decoding — before the
  `mainHandler.post` hop to the main thread) and
  `onAudioChunk(pcm, generationId)` (signature changed to carry that
  stamp). Also now detects `serverContent.interrupted == true` — an
  existing protocol field, not invented — logging
  `CALL_WS_SERVER_INTERRUPTED` and forwarding
  `onServerGenerationBoundary("server_interrupted")`. `turnComplete` (and
  `generationComplete`, the other existing field Gemini can use for the
  same purpose) now also forwards `onServerGenerationBoundary("turn_complete")`
  alongside the existing `CALL_WS_TURN_COMPLETE` log, which is unchanged.
- **`CallViewModel.kt`:** owns the actual `generationId` counter
  (`@Volatile`, starts at 0, reset per call session). New
  `invalidateGeneration(reason, clearQueue)` is the single place it's
  bumped — logs `CALL_AUDIO_GENERATION_INVALIDATED: id=<old> reason=...`
  then `CALL_AUDIO_GENERATION_STARTED: id=<new>` — called from three
  places: the existing barge-in branch (`reason=barge_in, clearQueue=true`,
  replacing the old direct `audioPlayback?.interrupt()` call),
  `onServerGenerationBoundary("server_interrupted")`
  (`clearQueue=true`), and `onServerGenerationBoundary("turn_complete")`
  (`clearQueue=false` — the already-queued audio for a *normally finished*
  response is legitimate and should keep playing; only *future* chunks
  need the new id).
- **`AudioPlayback.kt`:** `enqueue()` now takes a `generationId` and
  rejects outright (`CALL_AUDIO_PLAYBACK_DROP: reason=stale_generation
  bytes=...`) anything that doesn't match `acceptedGenerationId`. New
  `setGeneration(id)` updates that filter without touching the queue (the
  `turn_complete`/`clearQueue=false` case); `interrupt(newGenerationId)`
  now does both the queue-clear and the filter-update together (the
  `barge_in`/`server_interrupted` case).

**Part C:** confirmed nothing here resends `realtimeInput`, reconnects, or
generates a second response locally — `invalidateGeneration` only ever
calls into `AudioPlayback`; it never touches `GeminiLiveClient` at all.

**Not verifiable in this sandbox** (as always): whether `400ms`/`~10
chunks` is actually the right queue depth for smooth playback on real
hardware without introducing audible gaps of its own, whether the
decode-time-stamp actually wins the race against a barge-in in practice
(the design closes the *window*, not necessarily to zero — cross-thread
`@Volatile` visibility has no hard latency bound), and whether Gemini
actually sends `interrupted=true` / `generationComplete` in the exact
shape assumed here — I inferred the field name and boolean semantics from
your task description, not from a fetched schema, since this is a detail
beyond what I confirmed from the official docs in earlier phases.

**Device verification plan:**
1. Reproduce the original queue-overflow scenario (long Gemini response) —
   confirm `CALL_AUDIO_PLAYBACK_DROP: reason=overflow` (if it fires at all
   now) is rare/absent, and confirm audio sounds continuous, not gappy.
2. Watch `CALL_AUDIO_PLAYBACK_QUEUE: queuedMs=...` stay in the 0–500ms
   band during normal playback, never climbing into multi-second territory.
3. Repeat the Phase 1E barge-in test (Test A/B) — confirm the same clean
   sequence as before, plus now `CALL_AUDIO_GENERATION_INVALIDATED` /
   `CALL_AUDIO_GENERATION_STARTED` around it.
4. Specifically hunt for `CALL_AUDIO_PLAYBACK_DROP: reason=stale_generation`
   appearing shortly after a barge-in — that's the fix actually catching a
   late chunk, direct evidence Problem 2 is addressed. Its total absence
   isn't itself a failure (it only fires if a late chunk actually arrives).
5. Let a response finish naturally (no barge-in) — confirm
   `CALL_WS_TURN_COMPLETE` and `CALL_AUDIO_GENERATION_INVALIDATED:
   reason=turn_complete` both appear, and confirm the tail of that
   response's audio still played out (not cut off) before it happened.

## Phase 1E — barge-in / audio interruption (previous pass)

**Files changed: `AudioPlayback.kt`, `CallViewModel.kt`. New file:
`SpeechActivityDetector.kt`.** `MicCapture.kt` and `GeminiLiveClient.kt` —
confirmed untouched by direct inspection; barge-in only needed the `rms`
value `MicCapture` already exposed, and never touches the WebSocket/protocol
at all.

**`AudioPlayback.kt` — Step 1, `interrupt()`:**
```kotlin
fun interrupt() {
    queue.clear()                                        // drop all queued/unplayed audio
    if (track.playState == PLAYING) track.pause()         // stop output immediately
    track.flush()                                         // discard AudioTrack's own internal buffer too
    if (track.playState != PLAYING) track.play()          // leave it usable for the next response
    ...
}
```
Deliberately not `stop()`/`release()` — that stays the permanent-teardown
path for call STOP. `pause() → flush() → play()` is Android's documented
mechanism for discarding in-flight `MODE_STREAM` audio without
reconstructing the `AudioTrack`; calling it from a different thread than
the writer (exactly what happens here — barge-in fires from the mic
capture thread, writes happen on the playback thread) is the same
mechanism apps use to interrupt a blocked `write()`. Logs
`CALL_PLAYBACK_QUEUE_CLEARED` and `CALL_PLAYBACK_INTERRUPTED` from inside
`interrupt()` itself, so they only fire for what actually happened.

**`AudioPlayback.kt` — Step 4, real playback-state tracking:** added
`Listener.onPlaybackStateChanged(playing: Boolean)`. `enqueue()` reports
`true` on the idle→playing transition (a chunk was actually queued — not
merely "a chunk was received"); the playback loop reports `false` once
`queue.poll()` times out with nothing queued for 200ms (a concrete proxy
for "queue empty" / "fully drained", not a guess). This is genuinely new
state — Phase 1D never tracked whether playback was *active*, only whether
it had ever been *started*.

**`SpeechActivityDetector.kt` (new) — Step 2:** explicitly not a VAD
library — a ~25-line threshold + hysteresis state machine over the `rms`
value `MicCapture.Listener.onChunk` already provides every ~100ms.
Requires `CONSECUTIVE_CHUNKS_TO_START = 3` chunks above
`RMS_SPEECH_THRESHOLD = 500.0` before declaring `STARTED` (avoids one noise
spike), and `CONSECUTIVE_CHUNKS_TO_END = 5` below before declaring `ENDED`
(avoids flapping on a natural mid-sentence pause). **All three values are
named constants in one `companion object`, exactly so they're the one
place to retune from real-device Logcat** — per the explicit "do not
assume the threshold is correct" instruction. `500.0` is a starting guess,
not a measured figure; I have no device to calibrate it against.

**`CallViewModel.kt` — Steps 3/5/6, the actual decision logic:** inside the
existing `MicCapture.Listener.onChunk` (same place `sendAudioChunk` is
already called from), each chunk's `rms` feeds `speechDetector.onChunk()`.
On the edge-triggered `STARTED` transition only (never per-chunk while
already speaking): logs `CALL_USER_SPEECH_STARTED`, and **only if
`isGeminiPlaying`** logs `CALL_BARGE_IN` and calls
`audioPlayback?.interrupt()`. On `ENDED`: logs `CALL_USER_SPEECH_ENDED`.
`isGeminiPlaying` is written from `onPlaybackStateChanged` (both the main
thread and `AudioPlayback`'s own thread, per its docstring) and read from
the mic capture thread, so it's `@Volatile`. The WebSocket itself is never
touched by any of this — `interrupt()` only calls into `AudioPlayback`;
`CALL_WS_TURN_COMPLETE` diagnostics from Phase 1D are untouched and still
fire independently. `speechDetector` is recreated fresh at the start of
each call session so stale hysteresis state from a previous call can't
leak in.

**Not verifiable in this sandbox** (as always — no device/emulator here):
whether `500.0` is remotely the right RMS threshold for a real phone mic
and real ambient noise, whether `pause()/flush()/play()` from a different
thread than the writer behaves as documented on your specific device/OS
version, and — most importantly — whether this actually eliminates the
overlapping-voices problem you described rather than just reducing it.
This is source ready for tuning against real Logcat, exactly as the task
anticipated ("we will tune it from Logcat rather than redesigning the
audio pipeline").

**Device verification plan** (mirrors Test A / Test B):
1. Test A — speak a complete phrase, let Gemini answer fully uninterrupted.
   Confirm a clean single response with no `CALL_BARGE_IN`.
2. Test B — while Gemini is mid-response, speak again. Confirm the exact
   sequence: `CALL_USER_SPEECH_STARTED` → `CALL_BARGE_IN` →
   `CALL_PLAYBACK_INTERRUPTED` → `CALL_PLAYBACK_QUEUE_CLEARED`, then no
   further `CALL_AUDIO_CHUNK_PLAYED` from the interrupted response, then a
   new Gemini response begins for the new turn.
3. Confirm no `CALL_WS_*` reconnect/close events happen during a barge-in
   — same session throughout.
4. If `CALL_USER_SPEECH_STARTED` fires on background noise, raise
   `RMS_SPEECH_THRESHOLD`; if it misses actual speech, lower it — that's
   the one constant to change, per the design goal above.
5. If barge-in feels laggy, `CONSECUTIVE_CHUNKS_TO_START` (currently 3,
   ~300ms) is the second constant to try lowering.

## Phase 1D — audio playback (previous pass)

**`AudioPlayback.kt`** (new file — not a scope deviation this time, the
task's whole goal was adding playback): AudioTrack in `MODE_STREAM` at
24kHz/mono/PCM16, matching the sample rate Gemini actually sent
(`inlineData.mimeType=audio/pcm;rate=24000`, confirmed on your device).
Validates `AudioTrack.getMinBufferSize()` before constructing anything,
same pattern as `MicCapture`. A small bounded queue (`ArrayBlockingQueue`,
50 chunks / ~100KB ceiling) sits between "chunk arrives" and "chunk gets
written" — a single dedicated playback thread drains it strictly in order
and calls `AudioTrack.write()`. If the queue fills (playback falling
behind), new chunks are **dropped**, never buffered without bound — this
is what "no memory growth from accumulating audio" actually means in code,
not just a comment. `enqueue()` itself never blocks the caller.

One assumption I couldn't verify without a device: `AudioAttributes.USAGE_VOICE_COMMUNICATION`
+ `CONTENT_TYPE_SPEECH` for routing, which is the standard recommendation
for VoIP-style PCM playback and thematically fits this app, but I can't
confirm it actually comes out the speaker vs. earpiece on your specific
device/OS version without testing. If it plays through the wrong output,
that's the one line to change (`AudioAttributes.Builder()` in
`AudioPlayback.start()`).

**`GeminiLiveClient.kt`:**
- `Listener.onAudioChunk(pcm: ByteArray)` added (default no-op body,
  matching the existing `onServerMessage` convention).
- `logServerContentDiagnostics()`'s `inlineData` branch now also
  base64-decodes audio parts (`mimeType` starting with `"audio/"`) and
  forwards the raw PCM via `onAudioChunk()` — decode only, no resampling,
  no re-encoding, exact bytes passed through. Text parts are unchanged
  (still logged as length only, no transcript UI, per instruction).
- New `decodeAndForwardAudioChunk()` logs `CALL_AUDIO_CHUNK_RECEIVED:
  bytes=... sampleRate=...` (sample rate parsed from the mimeType, not
  hardcoded) — throttled to every 10th chunk, matching the cadence used
  everywhere else in this codebase, since the task's "periodically" reads
  as the same intent as every other throttled log here. Never logs
  base64/raw audio.
- **Untouched:** WebSocket URL, both headers, model, setup JSON, timeout,
  microphone/`sendAudioChunk()` (16kHz outbound path), `setupComplete`
  handling — confirmed identical to the Phase 1C baseline by direct
  inspection.

**`CallViewModel.kt`:**
- `startAudioPlayback()` mirrors `startMicCapture()`'s pattern — started
  at `onSetupComplete()`, independent of mic permission (`AudioTrack`
  needs none).
- `onAudioChunk()` calls `audioPlayback?.enqueue(pcm)` — the entire
  forwarding logic.
- **Lifecycle, exactly as specified:**
  - `stop()`: mic stop → playback stop/release → `client.disconnect()`.
  - Connection loss (`onError`/`onClosed`): the existing Phase 1B.1
    helper (renamed in spirit, not in name — `stopMicCaptureDueToConnectionLoss`)
    now also stops and releases playback, using the same
    already-null-is-a-no-op guard so a normal user-initiated STOP doesn't
    get double-processed.
  - `onCleared()`: mic stop → playback stop → disconnect, for symmetry.
- No new mic-related code touched — `sendAudioChunk` wiring from Phase 1C
  is untouched.

**Not verifiable in this sandbox** (as always — no device/emulator here):
whether audio is actually audible, whether the `AudioAttributes` choice
routes correctly, real behavior under the actual ~1920-byte chunk cadence
observed on your device, and whether the bounded-queue drop behavior is
ever actually exercised in practice (i.e. does playback keep up in
real-world conditions). This is source ready for a device test, not
already proven.

**Device verification plan** (mirrors the stated success criteria):
1. START → Connected → speak → confirm Gemini responds (Phase 1C behavior,
   unchanged).
2. Watch for `CALL_AUDIO_PLAYBACK_STARTING` → `CALL_AUDIO_PLAYBACK_STARTED`
   right after `CALL_CONNECTED`.
3. After Gemini responds, confirm periodic `CALL_AUDIO_CHUNK_RECEIVED:
   bytes=... sampleRate=24000` and `CALL_AUDIO_CHUNK_PLAYED: bytes=...`.
4. **Listen** — confirm Gemini's response is actually audible through the
   speaker.
5. STOP mid-playback — confirm no further `CALL_AUDIO_CHUNK_PLAYED` lines
   and no audio continues after the button press.
6. Trigger/observe a WebSocket failure mid-playback — confirm playback
   stops immediately, no crash, UI shows Error/Disconnected (Phase 1B.1's
   guarantee, now also covering `AudioTrack`).
7. Repeated START/STOP — confirm no leaked `AudioTrack`, no crash, memory
   stays flat (bounded queue, not accumulation).

## Phase 1C — send microphone audio to Gemini (previous pass)

**Scope deviation, flagged upfront:** the task listed only `GeminiLiveClient.kt`
and `CallViewModel.kt` as allowed files. That's not quite sufficient —
`CallViewModel` can't "forward captured PCM chunks" unless `MicCapture`
actually hands it the raw bytes, and by the original Phase 1B design its
`Listener.onChunk()` only passed a byte *count*, not the audio itself (a
deliberate choice at the time, since nothing consumed it). Making
Phase 1C's stated goal possible required also touching `MicCapture.kt` —
one minimal, necessary change: `onChunk()` now passes the actual
`ByteArray`, and the capture loop reads directly into a `ByteArray` instead
of a `ShortArray` (cleaner than converting back, and guarantees the bytes
handed out are exactly what `AudioRecord` produced, never reconstructed).
Diagnostics (peak/RMS) are computed by reading — not altering — little-
endian PCM16 pairs from that same buffer.

**`GeminiLiveClient.kt`:**
- New `sendAudioChunk(index, pcm)` — builds the exact requested
  `realtimeInput.mediaChunks[0]` frame with `mimeType: "audio/pcm;rate=16000"`
  and base64 data, sends via the existing `WebSocket.send()`. One chunk in,
  one `send()` call out — no additional queue or buffering layer on top of
  what OkHttp already does internally.
  - If not yet connected/`setupComplete`'d: silent drop, **not** reported
    as an error (a normal race at start/stop boundaries).
  - If `send()` actually fails or returns `false` (socket closing/closed):
    surfaces via the existing `listener.onError()` path — Phase 1B.1's
    mic-stop-on-connection-loss logic in `CallViewModel` handles it with
    zero new code.
  - Logs `CALL_AUDIO_STREAMING_STARTED` once, then `CALL_AUDIO_CHUNK_SENT:
    index=... bytes=...` every 10th chunk — never raw PCM/base64.
- `webSocket`, `setupAcknowledged`, `audioStreamingStarted` marked
  `@Volatile` — `sendAudioChunk()` is now called from the mic capture
  thread, a third thread beyond the existing OkHttp-callback and main
  threads, so cross-thread visibility needed guaranteeing.
- `serverContent` handling extended with `logServerContentDiagnostics()`:
  logs each `modelTurn` part's type and a safe size figure only — text
  *length*, or an *approximate* byte count for `inlineData` (from the
  base64 character count, not the data itself) — never the actual text or
  audio content. Also logs `CALL_WS_TURN_COMPLETE` when present.
- **Untouched:** WebSocket URL, both headers, model, the setup JSON body,
  the 10s timeout, `setupComplete` handling, binary-frame routing — all
  confirmed identical to the Phase 1B.1 baseline by direct inspection.

**`CallViewModel.kt`:** `onChunk()` now calls `client?.sendAudioChunk(index,
pcm)` — the entire wiring. Runs on the mic capture thread, same as before;
no new thread/queue introduced. `client` marked `@Volatile` for the same
cross-thread-visibility reason as above. No changes to the connect/start/stop
lifecycle logic itself — Phase 1B.1's mic-stop behavior is reused as-is.

**Not verifiable in this sandbox** (as always — no device/emulator here):
whether audio actually reaches Gemini, what Gemini sends back in response
to real speech, actual behavior under real network conditions, and whether
the volatile-field approach is sufficient under real GC/thread-scheduling
pressure on an actual device. This is source ready for a device test.

**Device verification plan** (mirrors the stated success criteria):
1. START → Gemini reaches `CALL_CONNECTED` → mic starts (unchanged from
   Phase 1B).
2. Speak — confirm `CALL_AUDIO_STREAMING_STARTED` appears once, then
   periodic `CALL_AUDIO_CHUNK_SENT: index=... bytes=3200 enqueued=true`.
3. Watch for any `CALL_WS_SERVER_CONTENT` / `CALL_WS_MODEL_TURN_PART` /
   `CALL_WS_TURN_COMPLETE` lines after speaking — confirms Gemini is
   actually responding to the audio, not just acknowledging setup.
4. STOP — confirm `CALL_AUDIO_CHUNK_SENT` lines stop immediately.
5. Kill the connection (or wait for a natural drop) mid-stream — confirm
   no further `CALL_AUDIO_CHUNK_SENT`/`CALL_AUDIO_CHUNK` lines and no
   crash (this is Phase 1B.1's existing guarantee, now exercised with
   real traffic flowing).
6. Repeated START/STOP — confirm no leaked `AudioRecord`, no crash, and
   memory stays flat (no growing queue — there isn't one to grow).

## Phase 1B.1 — mic/WebSocket lifecycle coupling (previous pass)

Device testing found that after a WebSocket failure (`SocketException:
Connection reset`), microphone capture kept running and producing
`CALL_AUDIO_CHUNK` lines indefinitely. Fixed — **`CallViewModel.kt` only**,
`GeminiLiveClient.kt` untouched:

- `onError()` (WebSocket failure) now calls a new
  `stopMicCaptureDueToConnectionLoss()` helper before setting
  `CallState.Error` — stops and releases `AudioRecord`, sets
  `MicState.Error(message)`.
- `onClosed()` now does the same for an unexpected close that isn't routed
  through `onError` — but only if the mic is still running
  (`micCapture != null`). If STOP already stopped it first, this is a
  no-op and the normal STOP path's `MicState.Idle` is left alone rather
  than being overwritten with a spurious "Connection closed" error.
- The normal STOP path itself is unchanged: mic stop/release still happens
  before `client.disconnect()`.
- No reconnect logic added, no protocol change, no mic configuration
  change — this is purely the missing coupling between connection failure
  and capture lifecycle.

**Not verifiable in this sandbox** (same constraint as always — no device
here): whether this actually stops `CALL_AUDIO_CHUNK` output immediately
on a real connection drop, and whether starting again after a failure
works cleanly. Device test plan: reproduce the failure (or just pull the
network mid-session), confirm no further `CALL_AUDIO_CHUNK` lines appear,
confirm UI shows Error/Disconnected, then press START again and confirm a
clean reconnect + mic restart.

## Phase 1B — microphone capture (previous pass)

**New files:**
- `audio/MicCapture.kt` — AudioRecord at 16kHz/mono/PCM16, ~3200-byte
  (~100ms) chunks. Validates `AudioRecord.getMinBufferSize()` before
  constructing anything. Computes only non-content diagnostics (byte
  count, peak absolute sample, RMS) — never logs raw PCM, never sends
  audio anywhere (that's Phase 1C). Every failure path (permission denied,
  unsupported config, construction failure, `startRecording()` failure,
  `read()` returning an `ERROR_*` value, an unexpected exception in the
  capture loop) is caught, logged safely, and reported via `onError()` —
  never a crash.
- `audio/MicState.kt` — `Idle / PermissionRequired / Active / Error`,
  mirrors the existing `CallState` pattern.

**Changed files:**
- `AndroidManifest.xml` — added `RECORD_AUDIO`. `INTERNET` and everything
  else unchanged.
- `CallViewModel.kt` — capture is started **only** inside
  `GeminiLiveClient.Listener.onSetupComplete()`, never before. `stop()`
  stops and releases the mic **first**, then disconnects the WebSocket
  second, per the required lifecycle order. If mic permission isn't yet
  granted when `setupComplete` arrives, state becomes
  `MicState.PermissionRequired` and the Gemini connection is left exactly
  as it was — a missing/denied mic permission never tears down or blocks
  the Phase 1A connection.
- `CallScreen.kt` — the START button now also triggers a mic-permission
  request (harmless no-op if already granted) alongside `viewModel.start()`
  — the Gemini connection call itself is unmodified. Added one minimal
  status line: "Microphone: Active" / "permission required" / an error
  message. No live numeric level shown in the UI (kept minimal per spec) —
  peak/RMS are logged to Logcat instead.
- `MainActivity.kt` — registers an `ActivityResultContracts.RequestPermission()`
  launcher, silently primes the ViewModel with any pre-existing grant on
  launch (no logging/UI change for that silent check — only an actual
  runtime prompt result logs `CALL_MIC_PERMISSION_GRANTED` /
  `CALL_MIC_PERMISSION_DENIED`).
- `app/build.gradle.kts` — only `versionName` bumped to `0.2-phase1b`
  (documentation, not a protocol field).

**Unchanged, confirmed by direct inspection:** `GeminiLiveClient.kt`
(WebSocket URL, both headers, model, setup JSON, timeout, binary/text
message handling, `setupComplete` handling) — byte-for-byte identical to
the frozen Phase 1A baseline. `CallState.kt`, `ApiKeyStore.kt`,
`SettingsScreen.kt` untouched.

**Not verifiable in this sandbox:** everything requiring a real device —
whether `RECORD_AUDIO` is actually granted/denied correctly through the
system dialog, whether `AudioRecord` actually opens and captures at
16kHz/mono/PCM16 on real hardware, actual chunk timing/size in practice,
and whether STOP truly releases the mic cleanly enough to allow an
immediate restart. This project was not compiled in this environment
(no Android SDK/emulator here) — treat this as source ready for a device
test, not as already-proven.

**Device verification plan (mirrors the success criteria you gave):**
1. Grant mic permission when prompted after pressing START.
2. Confirm Phase 1A still reaches `CALL_CONNECTED` unchanged.
3. Watch for `CALL_AUDIO_CAPTURE_STARTING` → `CALL_AUDIO_CAPTURE_STARTED`.
4. Speak near the mic; confirm periodic `CALL_AUDIO_CHUNK: index=... bytes=3200 max=... rms=...` with `max`/`rms` rising when you make noise and falling in silence.
5. Press STOP; confirm no error, then press START again and confirm mic capture restarts cleanly (proves no leaked/locked `AudioRecord`).
6. Deny the permission on a fresh install/reset and confirm: Gemini still connects normally, UI shows "Microphone: permission required", no crash, no `AudioRecord` attempted.

## Known limitations (Phase 1A, still true)

- **No reconnect logic.** A dropped connection requires the user to press
  START again.
- **No foreground service.**
- **Binary-frame JSON handling is specific to this endpoint's current
  behavior** — confirmed via hex dump, not documented behavior.
- **Single hardcoded model and single API key.**
- Not translation, not two-way, not Telegram-integrated.

## Known limitations (Phase 1B, new)

- Microphone audio is now sent to Gemini as of Phase 1C — see that section
  above. Phase 1B's original "capture-only" limitation no longer applies.
- No `AudioTrack`/playback exists yet (Phase 1E).
- Capture uses a single dedicated thread with a fixed buffer — fine for a
  diagnostic proof, not yet hardened for continuous/production streaming.
- If permission is denied, the user must retry via STOP → START to be
  re-prompted (no in-app "open settings" deep link yet — out of scope for
  this minimal pass).

## ⚠️ Important note on the reference release

The task asked me to inspect `v0.2-phase9.8` (commit `5429c6c`) of
`sigma-bridge-android1` before writing any code, and reuse proven pieces
(Gradle config, minSdk/targetSdk, Hilt setup if useful, Compose setup, key
storage patterns, etc).

I was not able to actually browse or download that repository's source in
this environment:
- GitHub's file browser (`/tree/...`, `/blob/...`) blocks automated fetching.
- The GitHub API and the release/tag zip download aren't reachable either —
  this environment can only fetch URLs that already appeared in a search or
  prior fetch result, and I have no general network access otherwise.
- I could only load the plain release metadata page, which doesn't contain
  source.

So **nothing here was copied from your actual reference commit** — I
genuinely could not read it. What I built instead is a standard, minimal
Compose + OkHttp Android scaffold using current best practices (Gradle 8.7,
AGP 8.5.2, Kotlin 1.9.24, minSdk 26 / target 34, no Hilt since a single
screen and one client class don't need DI yet). If your reference project
has specific version pins, signing config, or proguard rules you want
carried over, paste them or give me a way to fetch the repo (e.g. attach the
files) and I'll reconcile.

## What's implemented — Phase 1A only

- WebSocket connection to the Gemini Live `BidiGenerateContent` endpoint.
- Sends the `BidiGenerateContentSetup` message (audio response modality).
- Waits for `BidiGenerateContentSetupComplete`.
- One main screen: status text (`Disconnected / Connecting / Connected /
  Error`), a Start/Stop button, and a gear icon leading to Settings.
- One Settings screen: single masked "API key" field + Save, nothing else.
- Setup timeout (10s), safe error surfacing, `SigmaCall`-tagged lifecycle
  logging per the spec (`CALL_START`, `CALL_WS_OPEN`, `CALL_SETUP_JSON`,
  `CALL_SETUP_SENT`, `CALL_SETUP_COMPLETE`, `CALL_STOP`, `CALL_ERROR`). No
  API key is ever logged; the setup JSON itself contains none, so it's
  logged in full for diagnosis.
- The entire `onOpen` callback (JSON construction, serialization, and
  `webSocket.send()`) is wrapped in try/catch, so a malformed frame or a
  send failure surfaces as `CALL_ERROR` + an `onError()` callback instead
  of crashing the process ("keeps stopping"). `armSetupTimeout()` only
  fires after a confirmed successful `send()`.

**Not implemented yet (by design — later phases):** microphone capture,
sending realtime audio, receiving/playing Gemini's audio response,
translation, Telegram, two-way calling, Bluetooth routing, foreground
service.

## API key entry (new)

There's now a gear icon on the main screen → Settings screen with a single
password-masked "API key" field and a Save button. Saving returns you to the
main screen, which shows "API key configured" (never the key itself).

Storage: `storage/ApiKeyStore.kt` encrypts the key with an AES-256-GCM key
that lives in the Android Keystore (hardware-backed on most devices) and
never leaves it; only the ciphertext + IV go into SharedPreferences. This
deliberately avoids `androidx.security:security-crypto`
(EncryptedSharedPreferences), which Google has deprecated — using the
platform Keystore APIs directly needs no extra dependency and is simpler for
this scope.

The key persists across restarts, is never logged, never written to
`BuildConfig`, never required in `local.properties`, and is never displayed
back in the UI (the Settings field is always blank on open — it doesn't
pre-fill with the saved value). Pressing START with no key saved shows
"Please configure a Gemini API key in Settings." instead of attempting to
connect.

## Setup-frame diagnostic history

Phase 1A previously reached `CALL_WS_OPEN` and `CALL_SETUP_SENT: enqueued=true`
but then timed out with no `setupComplete`. Since `google-genai` isn't
installed in the environment I build in (and it has no network access to
install it or open a live socket), I couldn't literally intercept a live SDK
handshake — instead I read the actual `google-genai` 2.18.1 source
(`live.py`, `_api_client.py` on GitHub) and cross-checked it against Google's
authoritative `BidiGenerateContentSetup` field reference. Findings:

- **URI, API version/path, setup JSON structure:** identical to Android's
  implementation already — not the cause.
- **Headers:** the SDK's default header set is `Content-Type: application/json`,
  `x-goog-api-key`, `user-agent`, `x-goog-api-client`. Android was only
  sending `x-goog-api-key`. `Content-Type: application/json` is present in
  every known-working example (the SDK and Google's own `curl` docs) and was
  missing — that's the one change made. `x-goog-api-client` is SDK-only
  telemetry, absent from Google's `curl` examples too, so it wasn't added.

This is source-code-level comparison, not a packet capture — please treat the
next device run as the actual confirmation, not this write-up.

**Update:** the `Content-Type` header change did not fix it — repeated
device runs show `CALL_SETUP_SENT: enqueued=true` followed by silence and a
10s timeout, no inbound frame observed. Per instruction, the protocol itself
(model, setup JSON, auth header, URL, timeout, architecture) is now frozen.
`GeminiLiveClient.kt` was updated with diagnostics-only logging so the next
run tells us what, if anything, actually comes back:
- `CALL_WS_MESSAGE: length=<N> keys=<top-level keys>` for every inbound
  TEXT frame (never logs values, audio, or the key).
- Explicit detection/logging for `setupComplete` (`CALL_WS_SETUP_COMPLETE`),
  `error` (`CALL_WS_SERVER_ERROR: code=... status=... message=...`),
  `goAway` (`CALL_WS_GO_AWAY`), and `serverContent`/`toolCall`/
  `toolCallCancellation`/`usageMetadata`/unknown (`CALL_WS_MESSAGE_TYPE: ...`).
- Inbound JSON parsing is fully try/catch-wrapped —
  `CALL_WS_MESSAGE_PARSE_ERROR: <class>: <message>` on malformed frames,
  never a crash.
- Close/failure logging standardized to `CALL_WS_CLOSING`, `CALL_WS_CLOSED`,
  `CALL_WS_FAILURE` (previously `CALL_STOP`/`CALL_ERROR` with the same
  meaning — just renamed for consistency with the new diagnostic tags).
- Setup timeout behavior itself is unchanged; if a frame arrives it's always
  logged before any timeout action fires.

Only `GeminiLiveClient.kt` changed for this pass.

## API key persistence fix (later pass)

A device test showed the Settings field appearing empty on reopen and it
was reported as a persistence bug. `GeminiLiveClient.kt`, the protocol, and
the call flow were **not** touched for this fix — scope was `ApiKeyStore.kt`
plus the minimal wiring needed in `CallViewModel.kt`, `SettingsScreen.kt`,
and `MainActivity.kt`.

**What I found on review, stated plainly:** I could not find a decryption-
defeating logic bug in the original `ApiKeyStore` — the encrypt/decrypt
round trip looked correct on inspection. I can't compile or run this
project in my environment, so I can't empirically reproduce or rule out a
real bug on your specific device. What I *did* find were three real gaps
against what was asked:
- No read-after-write verification — Save just wrote and trusted it worked.
- `.apply()` is an async disk write; an immediate read-back after Save
  isn't a trustworthy check with `.apply()`, and a process death right
  after Save could lose the write. Switched to `.commit()`.
- `get()` collapsed "never saved" and "saved but undecryptable" (e.g. a
  Keystore key invalidated by the OS) into the same blank string. A real
  storage failure would have silently looked identical to "no key was ever
  entered."

**Changes:**
- `ApiKeyStore.kt`: added `ApiKeyReadResult` (`Success` / `NotConfigured` /
  `Error`) so those two cases can never be conflated. `save()` now writes
  with `commit()`, immediately reads back through the real decrypt path,
  and returns `false` if the round trip doesn't verify — it no longer just
  assumes success. Added the exact diagnostic log lines requested
  (`API_KEY_SAVE_START`, `API_KEY_SAVE_SUCCESS length=<N>`,
  `API_KEY_READ_SUCCESS length=<N>`, `API_KEY_READ_EMPTY`,
  `API_KEY_READ_ERROR <class>: <message>`) — never the key value itself.
- `CallViewModel.kt`: `start()` now branches on `readResult()` instead of a
  blank-string check, so a genuine storage `Error` surfaces as "Secure
  storage unavailable" instead of being mistaken for "no key configured".
  `GeminiLiveClient` is still called exactly as before once a key is
  obtained — no protocol change.
- `SettingsScreen.kt`: label changed to exactly "Gemini API key: Configured"
  / "Gemini API key: Not configured"; the field still never pre-fills with
  the saved value (by design — never display the secret). `onSave` now
  returns success/failure; on failure the screen stays open and shows
  "Couldn't save the API key securely. Please try again." instead of
  silently navigating back as if it worked.
- `MainActivity.kt`: only navigates back to the main screen when `save()`
  actually verified; otherwise stays on Settings.

**What this means for the reported symptom:** the Settings field being
blank when you reopen it is expected — it was built that way on purpose
last pass, precisely so the saved secret is never displayed back. That part
was not a bug. What the above actually changes is whether *persistence
itself* is trustworthy and whether a real failure would ever be visible —
watch Logcat for `API_KEY_SAVE_SUCCESS` / `API_KEY_READ_SUCCESS` /
`API_KEY_READ_ERROR` on the next run; if you see `API_KEY_READ_ERROR` after
a restart, that's a genuine Keystore-level issue on the device and worth
reporting back with the exact exception class.

**Latest pass:** persistence is confirmed working (`API_KEY_SAVE_SUCCESS` /
`API_KEY_READ_SUCCESS` both observed), and the setup timeout is now
reproducing reliably with zero inbound frames logged. `GeminiLiveClient.kt`
diagnostics were tightened further — only that file changed:
- `CALL_WS_MESSAGE_RECEIVED: length=<N>` is now the literal first line of
  `onMessage()`, logged before any parsing, so it fires even if JSON parsing
  itself is what's silently failing.
- Message-type logs renamed to the exact requested tags:
  `CALL_WS_MESSAGE_KEYS: <comma-separated>`, `CALL_WS_SERVER_CONTENT`,
  `CALL_WS_UNKNOWN_MESSAGE: keys=<...>` (in addition to the existing
  `CALL_WS_SETUP_COMPLETE`, `CALL_WS_SERVER_ERROR`, `CALL_WS_GO_AWAY`).
- No outbound protocol touched: URL, headers, model, setup JSON, and the
  10s timeout are byte-for-byte the same as before this pass.

**Latest pass — lowest-level callback diagnostics:** still no inbound frame
observed after setup send. `GeminiLiveClient.kt` only, again:
- Every WebSocket callback (`onOpen`, `onMessage(String)`,
  `onMessage(ByteString)`, `onClosing`, `onClosed`, `onFailure`) now logs a
  `CALL_WS_CALLBACK_ON_*` line as its literal first executable statement —
  before any of our own logic, parsing, or branching.
- Added the binary `onMessage(ByteString)` override, which didn't exist
  before — if the server ever responds with a BINARY frame instead of
  TEXT, the previous code would never have logged anything at all, since
  only the TEXT overload was implemented. This makes that case visible.
- Explicit top-level recognition extended to `toolCall`
  (`CALL_WS_TOOL_CALL`), `toolCallCancellation`
  (`CALL_WS_TOOL_CALL_CANCELLATION`), and `usageMetadata`
  (`CALL_WS_USAGE_METADATA`), alongside the existing `setupComplete`,
  `error`, `serverContent`, `goAway`, and unknown-key handling.
- URL, headers, model, setup JSON, and the 10s timeout are unchanged —
  confirmed by diff against the previous pass.

**Binary-frame breakthrough:** the previous pass's `onMessage(ByteString)`
override confirmed Gemini IS replying — as a 26-byte BINARY frame, not
TEXT. `GeminiLiveClient.kt` was updated with one addition only: a raw hex
dump of that frame (`CALL_WS_BINARY_FRAME: bytes=<N> hex=<...>`), logged
alongside the existing callback-confirmation line. Nothing decodes or acts
on the bytes yet — diagnostics only, as instructed.

Cross-checking against the real `google-genai` 2.18.1 source (again: not a
live run — not installed here, no network to install or run it — but
`live.py`'s actual receive code, corroborated by five independent GitHub
issue stack traces all hitting the identical line) turned up something
decisive:

```python
raw_response = await self._ws.recv(decode=False)
...
response = json.loads(raw_response)
```

`decode=False` is a parameter of the underlying `websockets` library's
`recv()`: with it, `recv()` always returns raw `bytes`, regardless of
whether the frame arrived as WebSocket TEXT or BINARY opcode. The SDK
never branches on frame type — it just calls `json.loads()` on whatever
bytes come back. That only makes sense if Gemini's Live server can (and,
per the Android evidence, does) send its JSON server messages as **binary**
frames — and the SDK was written to not care either way, while our
original Android code only implemented `onMessage(String)` and had no
`onMessage(ByteString)` handling at all until a few passes ago. That gap —
not the outbound setup, not auth, not headers — is the strongest explanation
so far for every earlier "sent fine, nothing ever comes back" symptom.

This is a hypothesis to confirm against the actual hex dump from the next
device run, not a certainty — the 26 bytes could still turn out to be
something else (e.g. a framing/length-prefix header rather than the JSON
body itself). No binary-frame parsing has been wired into Android yet, per
instruction.

**Root cause confirmed and fixed.** The hex dump decoded exactly to
`{"setupComplete": {}}` — Gemini was responding correctly the entire time;
this endpoint sends its JSON protocol messages over BINARY WebSocket
frames, and `GeminiLiveClient` only ever routed the TEXT `onMessage`
overload through the JSON handler. Fix, `GeminiLiveClient.kt` only:
- `onMessage(bytes: ByteString)` now decodes via `bytes.utf8()` and calls
  the exact same `handleServerMessage()` the TEXT path uses — no separate
  binary parser, no assumption that binary means audio (that assumption
  would break Phase 1B+, where binary frames will carry real audio).
- Hex logging kept but capped at 256 bytes so a future large audio frame
  won't get dumped to Logcat.
- `handleServerMessage()`'s existing `setupComplete` handling already
  cancelled the timeout and invoked `listener.onSetupComplete()` without
  closing the socket — unchanged. Added one `CALL_CONNECTED` log line for
  parity with the expected verification sequence.
- Model, setup JSON, auth, headers, URL, timeout duration, architecture —
  all unchanged.

## Protocol reference used

Verified against Google's current docs (not the old raw-WebSocket code from
Sigma Bridge Calls, per your instruction):
- Endpoint: `wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent`
- Auth: `x-goog-api-key` request header (matches the working google-genai
  2.18.1 control experiment) — not a `?key=` query param.
- First message must be `{"setup": {...}}`; server replies `{"setupComplete": {}}`.
- Setup body is minimal, exactly:
  ```json
  {"setup": {"model": "models/gemini-2.5-flash-native-audio-preview-12-2025",
              "generationConfig": {"responseModalities": ["AUDIO"]}}}
  ```
  No `translationConfig`, no transcription fields — smart-speaker only.

## Setup

1. Copy `local.properties.example` → `local.properties`, fill in your real
   `sdk.dir` (Android Studio usually does this automatically on first
   sync). This file is git-ignored. It no longer contains an API key.
2. **Gradle wrapper:** `gradlew` / `gradlew.bat` (the launcher scripts) are
   included, unmodified. `gradle/wrapper/gradle-wrapper.jar` is **not** —
   it's a compiled binary Gradle normally fetches over the network, and
   this sandbox has no network access and no local Gradle to derive it
   from. See `gradle/wrapper/MISSING_JAR_README.txt`. Fix is one-time and
   automatic: open in Android Studio and let it regenerate the jar, or run
   `gradle wrapper --gradle-version 8.7` locally if you have Gradle
   installed. After that `./gradlew` works normally every time.
3. Run on a device/emulator. Tap the gear icon → enter your Gemini API key
   → Save. Back on the main screen it should read "API key configured".
   Tap START and watch Logcat for the `SigmaCall` tag — you should see
   `CALL_START → CALL_WS_OPEN → CALL_SETUP_SENT → CALL_SETUP_COMPLETE`,
   and the UI should flip to "Connected".

## What was tested

Nothing — this was written but not compiled or run in this environment
(no Android SDK / emulator / network access here to pull Gradle
dependencies). Please build it locally and report back what Logcat and the
UI show; I'll fix anything that breaks.

## Next phases (not started)

1B microphone capture → 1C send audio → 1D receive audio → 1E playback,
each gated on the previous one working, per the spec.
