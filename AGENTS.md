# Codex operating guide

## Goal
Maintain a native Kotlin Android accessibility application that captures a user-approved screen stream with MediaProjection and produces spoken OCR or scene descriptions.

## One path only
There is exactly one reading path and one describing path. An earlier parallel analysis stack
(`FrameAnalysisCoordinator`, `GeminiVisionRepository`, `RoutingVisionRepository`,
`PaddleOcrVisionRepository`, `AnalyzeFrameUseCase`, `VisionAiRepository`, `TextImageEnhancer`) was
deleted in build 65: 2,883 lines that nothing could reach, kept alive only by referring to each
other. It cost real debugging time — every audit of "does X run on the live path?" had to rule it
out first. Do not reintroduce a second engine. If a file is not reachable from
`MediaProjectionService`, `VerifiedSettingsScreen` or the manifest, delete it.

## Non-negotiable constraints
- Native Android only. No WebView, React Native, Flutter, or browser UI.
- Kotlin, Jetpack Compose, Coroutines, StateFlow, and the existing manual dependency container.
- Never commit an API key, signing key, captured frame, or user content.
- Do not replace Android Keystore encryption with plain preferences.
- Do not bind the whole process to cellular. Bind only Gemini HTTP sockets and DNS through the selected `Network`.
- MediaProjection consent is one session and one `createVirtualDisplay()` call. Preserve callback registration and cleanup.
- Keep all controls usable with TalkBack: meaningful labels, large targets, logical focus order, no color-only state.
- Scene output is assistive, not a safety guarantee. Keep the warning in the UI and README.

## Validation required before finishing any change
Run exactly:

```bash
./scripts/codex-check.sh
```

A change is not complete until `lintDebug`, `testDebugUnitTest`, and `assembleDebug` all pass.

There are no build flags and no native compilation step. The project is Kotlin only: the on-device
reader is PP-OCR driven through the prebuilt ONNX Runtime Android AAR, the language model runs through the prebuilt LiteRT-LM AAR, so a full build is minutes,
not the hour a llama.cpp compile used to take.

The four PP-OCR models are not committed. `scripts/fetch_ocr_models.py` fetches them into
`app/src/main/assets/ppocr/` against pinned SHA-256 digests, and Gradle's `preBuild` depends on it,
so the first build of a fresh clone needs network access. Never commit the fetched assets, and never
relax the checksum check — it is what stops a mirror serving a model that reads plausible nonsense.

The app is made for one phone and carries nothing it does not use (build 101: 53 MB, was 89). The AI-processor
(NNAPI) variants of the models were a second copy of the same weights, 21 MB, and the phone had measured its
processor as faster; they are gone, with their code. The candidate is shrunk by R8 without renaming anything and
with the app's own classes kept whole (`app/proguard-rules.pro`); CI runs the device tests against an app shrunk
the same way (`-Pvisionbridge.shrunk`), because a method R8 took out fails only when it is called. Do not store the
models' weights at half precision: 31 field-like lines of 396 came out differently. Any runtime set-up is used only
after it reproduces the CPU reference on drawn text (`BenchmarkInputs`).

Pure logic is covered by `testDebugUnitTest`, which runs on a workstation. Anything that depends on
ONNX Runtime actually executing — model loading, arm64, XNNPACK, memory, end-to-end accuracy — is
covered by `app/src/androidTest/.../PaddleOcrOnDeviceTest.kt`, which needs a real device. The
`Device test (Firebase Test Lab)` workflow runs it on demand; see `docs/DEVICE_TESTING.md`. Do not
assert on-device behaviour from unit tests alone.

## Important files
- `capture/MediaProjectionService.kt`: foreground capture lifecycle, frame throttling, and the one
  place that chooses a lane for each frame.
- `capture/FrameBoundCoordinator.kt`: the single analysis lane. One turn is active at a time and a
  superseding turn cancels it.
- `data/gemini/GeminiLiveTransport.kt` owns the persistent native-audio connection for reading and
  describing. Reading is cloud-first: the glasses crop goes to Gemini Live at full size and the model
  reads the print aloud itself, verbatim, in one continuous answer per view. There is no on-device
  scan feeding phrases to the voice any more — build 85 deleted that hybrid (`LiveReadingVoice`,
  `LiveReadingPage`, `LineConsensus`, `ReadbackTruncation`, the READBACK turn); do not bring it back.
  Keep image turns and speech ordered, reject retired generations, and never play output that
  arrives before the server's boundary after a turn superseded in place. Describing supersedes in
  place too (no drain-and-reopen), and "a turn is open" is forgotten whenever the socket goes: a
  stale flag on a fresh socket dropped the first seconds of every description in build 87. A phone
  screen with no camera picture (eSight menus, home screen) is never sent to the cloud.
- `data/gemini/CloudReading.kt`: the verbatim reading instructions and the continuation rule. Where a
  moved camera resumes is decided by text: the audio playhead says how much of the answer played, and
  the last heard words go to the next turn ("continue after these words if it is the same text").
  A page that was read to its end is not re-sent while the camera stays on it; print of it that no picture had shown is
  (build 102). `data/gemini/PageWatch.kt` looks on while the page is read and afterwards, `capture/vision/PageMemory.kt`
  knows which part of the page each picture showed, and only the missed lines are cut out and sent, from the top down. "Go on
  after the last words heard" never finds what is printed above them: a label's title was lost that way. When lines of a page
  run off the picture (`TextZoom.cutSides`) the reading begins with «الكتابة ناقصة من الأسفل، ابتعد قليلًا.» Say it of print, never of
  a label or a card: the user reads everything with this. A reply's audio waits
  for its first words: «نفس النص» is never played, «لا يوجد نص» and «قرّب» once until something is
  read again. A slow pan with the page still in frame never cuts a reading, and the model's
  `interrupted > turnComplete` pair after a superseded turn is consumed whole. A reply that loops
  ("200 200 200 200") stops being played. Continuation is never offered after an empty view.
  Session history is kept small (`LiveTurnPolicy.compressionTriggerTokens`): neither cloud mode reads
  from memory, history may be billed again every turn, and old pages in it invite recitation.
- `data/gemini/NumberCheck.kt`: the phone reads the same pixels in the background only to check the
  numbers the model reported through `report_visible_text`. It warns, with the system voice, after
  the reading, and only when it is sure (confident line, print ≥ 18 px). It never speaks the page.
- Native PCM streams as it arrives. The opt-in playback export uses the Android audio playhead to
  retain only the samples that actually played. Android TTS handles local OCR and system feedback.
- `companion/SightCompanion.kt`: a new view never mutes or reconnects the companion; video keeps
  streaming on the same session. Waiting for an `acknowledge_view` tool call before playing audio
  left it silent and reconnecting every few seconds while walking (build 87). Guidance (`guide_task`,
  `target_offset`) turns the model's offsets into a stereo beep (`GuidanceTone`) that never outlives a
  stale offset; it finds things and guides a fingertip onto a button. `CompanionRegistry` keeps the
  items, medicines and places the user dictates, as text only, sealed under Keystore, and is given to
  the model at setup. A long press on the mode button silences (`LiveTransport.silence`) or, in the
  companion, closes and reopens the microphone.
- `companion/CompanionAutopilot.kt`: the companion's self-management, pure and unit-tested. The model reports
  the activity, goal and quiet time through tools (`set_activity`, `track_task`, `quiet_time`); the phone picks
  picture size and pace, asks a question again when its connection was lost before the answer, reopens a session
  that owes an answer for 12 s (at most twice), and defers a `goAway` to the end of a sentence. Notes to the model
  ride on tool results (`deviceNote`): a `clientContent` message would cut off speech. It withholds sound only for
  unprompted remarks inside a quiet time the user asked for; never add muting by guesswork. Its state lives in
  process memory only. `CompanionEarcons`: five state tones, none of which may ever mean "safe". Both have a
  switch in settings. Companion speech is queued up to two minutes: at ten seconds long answers were thrown away.
- Gemini Live 1, found by trying it with the app's own code (build 99; `docs/LIVE_TRIAL.md`):
  - It stops the sound of a short answer at a whole second and says it has finished. Every reading ends with
    «هذا كل المكتوب، انتهى النص.» so that this is what is lost, and a reading without it is said again
    (`CloudReading.wasCut`, `askForTheEnd`). Do not shorten that sentence and do not trust the transcript: it runs ahead
    of the sound and is complete when the sound is not.
  - Each request that takes the place of an open one is answered by a closing of the old turn, sometimes a second late. Two
    requests in a second are owed two (`closingsOwed`); counting one played the wrong answer and dropped the right one.
  - It is given no tool for reading, no output limit (thinking counts against it) and no session handle.
  - A picture sent as live video is seen about 0.3 s later. A question right behind it is answered as if there
    were none, and for reading whole labels were invented: pictures for reading go inside the turn.
  - Rules are heeded beside the picture, much less in the long instruction (`BESIDE_THE_PICTURE`).
  - It sees every picture with the same detail whatever its size, so print goes enlarged (`TextZoom`), with the rest of
    the same thing (`partsWithSurroundings`), and the companion gets it with the question itself.
- Blur (build 100; measured in `docs/BLUR.md`). The glasses lose focus and find it again within seconds, so the frame in
  hand is often not the one to read. `capture/ClearView.kt` keeps the last 1.8 s, `capture/vision/RecentFrames.kt` ranks those
  frames by the sharpness of the print at full size, and `data/gemini/PrintLook.kt` sends the sharpest one *as the camera sent
  it*. The phone's reader is the judge: print it reads with certainty of .8 goes at once, anything else waits at most 0.6 s, and
  only while it is getting sharper. A page read from a blurred picture is read once more when it has become clear.
  - Do not average frames, sharpen, deconvolve, pick colour channels or upscale: each was tried on known print and read no
    better or worse. No model that draws missing letters: a made-up digit on a medicine looks as real as a true one.
  - Do not judge readability by a measure of blur: noise deceives them all. Certainty of the reader did it in 98 of 100.
  - A page is known again from further away only if it was also looked at smaller (`PageMemory.Sight`): its points are
    not the same at another size.
  - Frames are laid on each other after the light is taken out (`withoutLight`), or they follow a mirrored lamp.
- `capture/GlassesFrame.kt`: the eSight app stretches the 16:9 picture sideways by 19 %; it is put right here, once, for all modes.
- `capture/vision/SamePage.kt`: the phone decides whether a view is still the page being read. Never ask the model:
  it read the old text on over something else. `NumberCheck.unconfirmed` has long numbers of very small print called
  uncertain when the phone did not read them too, in the picture sent or in a second frame; the model fills in digits of a blur and says them like any other.
- The reader never tries the GPU: ONNX Runtime's WebGPU crashed in the Vulkan driver of two phones of three in Test Lab.
  `app/src/trialDevice` is the trial on real phones (`-PfieldTrial`, Firebase Test Lab); run it before a release.
- App notices are spoken in the chosen Gemini voice from kept clips (`NoticeVoice`, `SpokenNotices`); the phone's voice only
  until a clip exists, and never for content. The companion's microphone sends speech only (`VoiceGate`), and a question
  is kept until it is answered (`SpokenQuestion`).
- One model serves everything (`data/gemini/LatestLive.kt`, build 98): reading, describing, the companion
  and the voice samples. The app never moves to an older model by itself. A refused setup is sent again
  without the field the server named (`LiveSetupCorrections`); a model that goes on not answering is said
  aloud (`LatestModelHealth`), and only the user's switch (`AppSettings.previousModels`) brings back the
  models build 97 used, with their own fallback rules. Do not add a silent model fallback to the newest path.
  What the newest models do differently is handled, not assumed: `turnComplete` with `interactionStatus`
  IN_PROGRESS ends a sentence, not the answer (`LiveTurnEnd`); they decide for themselves whether to speak,
  so the instructions say when an answer is due (`CLOUD_RULES`, `COMPANION_RULES`) and `OwedAnswer` asks once
  for an answer that did not come; `historyConfig` and model-role turns do not exist, so the companion's
  recent conversation goes into the setup's instruction. `LiveProtocolAudit` records tokens per answer,
  status fields, the setup sent (never the instruction or the handle) and any field this build does not know.
  `EvidenceTally` (EVIDENCE_INTEGRITY) counts what the diagnostic writer was given, kept and lost.
- One Gemini voice (`AppSettings.liveVoice`, `LiveVoices`) serves reading, describing and the
  companion; it is part of the transport's socket profile, so a new choice opens a new session.
  `VoicePreview` plays each voice's real sample in settings. The speech-rate setting reaches Gemini's
  voice through `AudioTrack` playback params (pitch kept); before build 93 it reached only Android TTS.
- `data/diagnostics/DiagnosticProfile.kt`: the comprehensive profile, switched on by the user for a field
  test — 40 minutes, every sent JPEG byte for byte (`sent.jsonl`), every model voice in every mode as
  one WAV per utterance (`audio.jsonl`), transcripts and companion tool calls as text, the companion's
  screen; its microphone only with its own switch. Off, nothing of this is kept and the bundle stays
  within 30 MB. Sound is recorded as it arrives, before any decision to drop it (`reading-voice`,
  `description-voice`, `companion-voice`), and again as written to the speaker (`heard-*`);
  `WireLedger` (`LIVE_WIRE`, `COMPANION_WIRE`) gives every model message its disposition. Any new
  early return in `routeServerContent` must name one. Events are stamped when they happen, not when
  written. Also kept: `DeviceVitals` in heartbeats, earlier process exits, the app's own logcat.
  `SpeechGapMeter` (`SPEECH_GAP`) reports silences of 60 ms to 4 s inside speech, which joined files hide.
  `ComprehensiveBundleTest` exports a real bundle on a device and opens it; extend it with any new kind
  of evidence. Sound becomes AAC at export.
  `DiagnosticExportParts` splits a bundle over 28 MB into numbered parts that each open alone (part 1
  holds every text file), or makes one compact file under 28 MB: text, sent images, Gemini's voice,
  screen video, microphone last. Uploads to the assistant are capped at about 30 MB.
- `data/network/CellularNetworkManager.kt`: per-request cellular acquisition.
- `data/security/AndroidKeystoreApiKeyStore.kt`: AES-GCM key storage.
- `data/speech/BilingualTtsEngine.kt`: Arabic/English speech segmentation and the ordered, lossless
  reading queue. Blocks of one reading are never dropped for capacity; only a superseding reading
  discards them.
- `ui/MainScreen.kt`: minimal TalkBack-first surface — status, mode, start/stop.
- `ui/SettingsScreen.kt`: everything configured once — key, model, capture accuracy, speech,
  diagnostics.
- `data/phone/` (build 103): everything without the network, behind one switch (`AppSettings.onPhone`) for reading, describing and the
  companion. `LiveTransportRouting` sends nothing to the cloud while it is on. Never add a silent fallback either way: the
  switch is a choice about where the picture goes. Measured in `docs/LOCAL_MODELS.md`; try changes with the trial below before believing them.
  - `PhoneLane`: reads and describes. The small reader (PP-OCR) is asked first; every line certain (.93) and the language model is not
    asked at all. Otherwise Gemma 4 E4B (`PhoneVision`, LiteRT-LM, GPU then CPU) reads the page and `PageWitness` lets through what
    the small reader bears out in the same part of the picture. Do not take that witness away: on blurred print the model invents fluently, and the same thing each time it
    is asked, so a second look by it is no witness. A figure must be read the same by both, to the letter, or "رقم غير واضح" is said for it; never compare figures by likeness.
    Lists go through `ListTelling`, row by row in the order of the paper. `HeardPage` says each line once. `PageWatch` is shared with the cloud lane.
  - `Guard`: told never to, the model said "there are no obstacles" of a wall. Such sentences, and "you can walk now", are dropped in code, and figures that are not in the picture replaced. Keep it.
  - `PrintTable`: figures keep their column or row. An answer that gives one of several figures to something not written with it is replaced by all of them.
  - `PhoneCompanion`: a spoken question is written down first, then asked with the picture and the exact print. Asked from the sound
    alone the answer followed the question's wording. The picture is the one in view when the question ended, not when it had been written down. Half duplex: it does not listen while it speaks.
  - `TtsPhoneVoice`: the one queue for all speech without the network. `announce` (notices, the mode button) is heard to its end though the old
    mode ends a moment later.
  - `PhoneModel`: 3.5 GB, fetched once by Android's download service, revision and SHA-256 pinned. Never open an unchecked file. A graphics
    driver that kills the app is given up after one attempt (`GraphicsTrust`), which lasts until the first picture is answered: loading proves nothing.
  - Without the network only a voice that is on the phone may speak (`VoiceChoice`, `BilingualTtsEngine.offlineOnly`); rather none than one that sends the words away.
  - `AnalysisReadiness.error` is the one rule for what a start needs. A second check beside it kept the local companion from starting without a Gemini key.
- `data/paddleocr/`: the small reader — PP-OCRv6 detection (small), PP-OCRv5 recognition heads for Arabic and English (v6 knows no Arabic, and its
  English was no better), and the orientation classifier, through ONNX Runtime. The classifier is a suspicion, never a verdict: it turned
  clean lines upside down until build 103, and those were read as strewn letters. Reading detects at 1600, `locateText` at 960. Unclip is 1.12: at DB's 1.5 closely set
  lines were read two at a time. `LostNumbers` puts back the figures the Arabic head silently drops; a line with a hole it cannot fill is never certain.
- The trial without the network: `app/src/trial/.../LocalReadingBench.kt` (pictures with known print through the app's own reader) and `PhoneLaneTrial.kt` (a
  day of a blind user with the app's own lane and the real model), both free and on a workstation. `app/src/trialDevice/.../PhoneModelTrial.kt` is the run on a real phone, with drawn samples only;
  never put a user's picture or voice into it. Desktop ONNX Runtime cuts a model's character
  list short; the bench puts that right, the phone does not need it.
- `data/paddleocr/RecognizedLine.kt`: the rule that picks between the two recognizers' readings of
  the same crop. The two confidences are not comparable — read the comment there before changing it.
