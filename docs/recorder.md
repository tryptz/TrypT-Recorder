# Tryptify Recorder (`:recorder`)

A screen recorder and video editor — `applicationId tf.monotrypt.recorder`,
label "Tryptify Recorder". It grew out of the debug screen recorder in the
Tryptify music app (`DebugScreenRecorder`, a native-resolution capture of the
app's own audio for A/B tests) and was first built as a module of the Tryptify
repository; this repository is its standalone home.

## Build and test

```
./gradlew :recorder:testDebugUnitTest    # 450 JVM tests, no device
./gradlew :recorder:lintDebug            # clean: 0 errors, 0 warnings
./gradlew :recorder:assembleDebug        # signed with the committed recorder/debug.keystore
./gradlew :recorder:assembleRelease      # R8-minified, ~12 MB (whisper.cpp is ~4.7 MB of it)
```

The app is in English only, and the build keeps only English resources
(`androidResources.localeFilters`): AndroidX libraries carry their strings in
89 locales, which made up 280 KB of `resources.arsc`.

The audio mixer builds with Android NDK 28.2.13676358 and CMake 3.22.1.
The pinned DSP source is included, so a checkout needs no submodule setup.

### Release signing

The recorder has **its own release key**, separate from the Tryptify music app's:
`tryptify-recorder-release.jks` (PKCS12, alias `tryptify-recorder`, RSA 4096,
valid until 2054). It is never committed; the owner keeps it with its password
note. Its certificate SHA-256 is

```
80:11:86:31:D0:FF:C4:2B:2B:F1:FF:3C:BE:EC:E5:98:D0:37:1F:E1:2F:1F:C9:3B:C2:2E:E3:72:34:EB:3D:2B
```

To sign a release, copy the `.jks` outside the repository and write
`recorder/keystore.properties` (gitignored — `keystore.properties.example`
beside it shows the fields). It lives in the module rather than the repository
root so the module can never pick up another app's key: Android will not
install an update signed with a different key than the installed build.
Without the file the release APK comes out unsigned. Check the result before
handing it over:

```
$ANDROID_HOME/build-tools/36.0.0/apksigner verify --print-certs \
    recorder/build/outputs/apk/release/recorder-release.apk
```

The signer's SHA-256 must start `80:11:86:31`.

## What it does

**Recording**
- Screen capture at a chosen resolution (native, 1440p … 480p), frame rate
  (24–165, default 165, capped by the panel's *fastest* refresh rate) and
  quality, oriented the way the phone is held
  when recording starts. The device's encoder is asked what it supports, and the
  recorder steps down rather than failing (`EncoderFit`).
- Video in **H.264, H.265 or AV1** (default H.264). Settings offers the codecs
  the phone can record in; one it cannot is recorded in the next one down
  (AV1 → H.265 → H.264), and the "Recording saved" notification names the
  codec used — "H.264 (this phone cannot record AV1)" when it fell back.
- Audio: 48 kHz **stereo AAC at 320 kbps** — none, device audio (other apps'
  playback, captured digitally — media, game and unknown usages), microphone
  (stereo where the phone has the microphones for it, mono otherwise), or both
  mixed into one stereo track.
- Pause and resume, with the gap cut out of the file (`PauseClock`).
- Countdown (off, 3, 5 or 10 s).
- Started and stopped from the app, the **floating record button** (an overlay
  over every app: tap to record, tap for pause/stop, long-press for "open app" /
  "hide", drag to move), the **Quick Settings tile**, or the notification.
- Optional: take the floating button off screen while recording, so it is not in
  the video.
- Saved to `Movies/TryptifyRecorder` through MediaStore (pending until finished,
  so galleries never show half a file). A "saved" notification offers Edit and
  Share. A recording stops and saves itself when free storage falls below
  200 MB ("Storage almost full"), and does not start below that.

**File details** — read back from the file itself, not from the settings
(once per file: see `KeyedOnce` below):
container, duration, size and overall bitrate; video codec with its profile
and level (H.264, H.265 and AV1), resolution, frame rate, video bitrate and
frame count; audio codec
(AAC object type), sample rate, channels and audio bitrate. *Details* in the
library and for editor clips, with *Copy* for the whole sheet; a one-line
summary under "Last recording" and in "Export finished". Bitrates are measured
from the samples in the file. A screen recording has a variable frame rate —
the screen only sends frames while something changes — so the frame rate shows
the rate while moving (`FrameTiming`) beside the file's average.

**Editing** — preview with Media3 `CompositionPlayer`, export with Media3
`Transformer`, both fed the same `Composition`, so the preview is the export.
- Timeline with the playhead fixed in the middle; scroll to seek, zoom in/out.
- Clips: add (any video), split at playhead, trim (range slider or "start/end
  at playhead"), speed 0.25×–4× (pitch kept), volume 0–200 %, mute, duplicate,
  reorder, delete.
- **Separate video and sound**: *Detach audio* turns a clip's sound into its
  own piece on an audio lane, lined up where it was. It can then be moved,
  trimmed, split, faded, turned up or down, or deleted independently of the
  picture; *Restore audio* puts it back. Export as *Video, no sound* (silent
  MP4) or *Sound only* (M4A in `Music/TryptifyRecorder`); the library also has a
  one-tap *Extract audio*.
- **GIF export**: the edited picture as a looping animated GIF in
  `Pictures/TryptifyRecorder` — 320p, 480p or 640p on the short side (never
  above the source's), 10, 15, 20 or 25 fps. Every edit is in it: cuts, speed,
  canvas, look, titles, fades.
- **Song + picture**: *Add clip* takes pictures as well as videos. A picture
  lasts as long as the sound already on the timeline (10 s without any), and
  adding a song to a project that ends on a picture stretches the picture to
  the song's end — never shorter. It is drawn at the export's frame rate
  (60 by default, the GIF's own for a GIF), so a visualizer over it moves
  smoothly; the preview draws it at 30.
- **Music visualizer** (*Audio → Visualizer*): the music drawn over the
  picture on the GPU, the same in the preview and the export. Presets
  *Nightcore* (a thin glowing line above the title, comets, a soft dream
  glow and colour fringe), *Halo* (a filled ring that swells, particles, a
  strong bounce), *Bars* and *Pulse* (no spectrum, only movement). Then
  everything by hand: shape (line, bars, ring, none), filled, mirrored,
  size, reach, weight, glow, colour fringe, colour, position — or drag it
  on the preview and pinch to resize; sensitivity, smoothing and frequency
  range; the picture's bounce and shake on the beat, dream glow and
  vignette; particles and comets.
- **Lyrics** (*Text → Lyrics*): a song's lyrics on the video, with an
  editor made for a phone in place of the timeline, the picture above it.
  Reads LRC (with several stamps on a line, `[offset:]`, tags, break
  stamps and enhanced word stamps), SRT, WebVTT (with karaoke stamps),
  TTML (Apple Music's too), ASS/SSA (with `\k` karaoke), Vizzy's JSON and
  plain text, in UTF-8, UTF-16 or Windows-1252; writes LRC, enhanced LRC,
  SRT, WebVTT, JSON and text. *Lines*: tap a line to play from it; edit
  its words; set its start or end from the playhead; nudge either by a
  tenth of a second; split at the cursor, join, add, delete; shift every
  line, retime for a sped-up (nightcore) edit, close gaps. *Sync*: tap the
  pad as each line starts, or hold it while a line is sung, with undo,
  breaks and a reaction allowance. *Style*: position, size, bold, italic,
  capitals, colour, karaoke (word by word, from the file's word times or
  spread evenly), glow, shadow or box, an animation (fade, slide, pop,
  typewriter) and the next line shown dimmed.
- **Lyrics by AI, on the phone** (*Lyrics → Lines → AI*, or *Sync → Sync
  with AI*): Whisper listens to the song and either **syncs the lyrics you
  have** — your words kept exactly, every line and every word timed to where
  it is sung — or writes them itself, a time on every word, through
  whisper.cpp built into the app. Models — Tiny (32 MB), Base (60 MB, the
  default), Small (190 MB), Large v3 Turbo (574 MB), all multilingual —
  download once in the app and are checked against their SHA-256; or any
  whisper.cpp model on the phone can be picked. The song's language is
  detected or chosen. Nothing but the model download leaves the phone.
- Music and other audio files on lanes. Assign clips to Dialogue, Device,
  Music or SFX, then open **Mixer** to set faders, pan, mute, solo and FX.
  Each role and Master has a reorderable chain with per-effect parameters,
  bypass and wet mix. Projects save these controls with their undo history.
- Titles: text, position, size, colour, background box, start/end on the
  timeline.
- **Crop by touch**: while the Crop tool is open the preview shows the whole
  picture with a box over it — drag a corner or edge to resize, the inside to
  move. Any size down to 5 % of either side and any shape, or held to
  original, 1:1, 4:5, 9:16, 16:9, 4:3 or 3:4. With the canvas shape on
  *Original* the export takes the crop's own shape.
- Canvas: shape (original, 16:9, 9:16, 1:1, 4:5, 4:3), fit or fill, rotate,
  flip.
- Look: filters (mono, sepia, vivid, cool, warm, invert), brightness, contrast,
  saturation, fade in from / out to black.
- **Film grain**: presets (Fine, 35 mm, 16 mm, Super 8, Mono), then amount;
  character (size, sharpness, texture); tone (how much shows in shadows,
  midtones and highlights); colour (monochrome to per-channel grain, and
  red, green and blue strength); motion (every frame, 24 or 12 fps, still);
  and *Show grain only* to judge it on grey in the preview. The same in
  preview and export.
- Undo/redo (a slider drag is one step), drafts autosaved as JSON.
- Export resolution (original, 1080p, 720p, 480p) and quality.
- **Export codec**: H.264, H.265 or AV1, whichever the phone can export in;
  it starts as the codec recordings are made in. A GIF's intermediate video
  is always H.264.
- **Export frame rate**: *Source* keeps every recorded frame at its own
  time; or 24, 25, 29.97, 30, 60, 120 or 165 frames a second, exactly. With
  *Optical flow* on, the frames a higher rate or a slowed clip needs are made
  from the motion between the recorded ones; off, frames are repeated or
  dropped. Video exports only — a GIF has its own rate. (The Markers tool's
  *Timeline frame rate* is only the step of the frame-by-frame buttons and
  the rate written into a project hand-off; it does not change an export.)

## How it is put together

```
recorder/src/main/java/tf/monochrome/recorder/
  capture/   ScreenRecorder (the engine), RecorderService (foreground service,
             owns capture + floating button), FloatingButton(+Content),
             CaptureConsentActivity, RecordTileService, RecorderState,
             CapturePlanner / EncoderFit / VideoCodecPicker / PauseClock / Pcm
             (pure helpers)
  editor/    model/  Project, Timeline ops, History      — pure, JVM-tested
             export/ ExportPlanner (pure) → CompositionFactory (Media3),
                     Effects, ExportManager
                     Spectrum, Visualizers (pure) → MusicVisualizer (GL)
                     LyricsPlanner / LyricsTiming / LyricsLayout (pure)
                     → LyricsOverlay
             model/  Lyrics (edits, LyricSyncSession), LyricFormats
                     gif/ FrameSampler, YuvFrame, GifPalette, GifEncoder
                          (pure) ← GifTranscoder (MediaCodec)
             ui/     EditorViewModel, EditorScreen, TimelineView, ToolPanels
             store/  ProjectStore (drafts)
  media/     MediaStoreFile, MediaProbe, Thumbnails, RecordingsRepository,
             VideoCodec (pure)
  settings/  RecorderSettings, SettingsStore
  ui/        Record, Library and Settings screens, theme
```

The rule that keeps it testable without a phone: decisions live in pure Kotlin
(`CapturePlanner`, `VideoCodec`, `VideoCodecPicker`, `PauseClock`, `Pcm`,
`AudioTimeline`, `SessionKeys`,
`ButtonVisibility`, `StorageGuard`, `CleanupRules`, `BundleValidation`,
`Timeline`, `History`, `ExportPlanner`, `FrameRetimer`, `CropBox`, `Grain`,
`ClipTiming`, `CubeLut`, `CoverTracking` / `FramePicker` / `LumaGrid`,
`PublishGate`, `MixerSnapshot`, `KeyedOnce`, `rulerTicks`, `labelRoom`, for the
visualizer `Spectrum` / `SpectrumReader`, `Visualizers` and `Comets`, for
lyrics `Lyrics` (its edits and `LyricSyncSession`), `LyricFormats`,
`LyricsPlanner`, `LyricsTiming` and `LyricsLayout`, and for GIFs
`FrameSampler`, `YuvFrame`, `GifPalette`, `GifEncoder`), and the
Android/Media3 layers only carry them out.

### Why things are the way they are

- **One service, two foreground types.** While only the floating button is up
  the service is `specialUse`; consent adds `mediaProjection`, which Android 10+
  requires *before* `getMediaProjection()`. The type is never dropped while a
  capture is running. Consent is asked for every recording: on Android 14+ a
  token is good for one projection.
- **165 fps, and what decides whether a file gets it.** The cap is the panel's
  fastest mode at its current resolution, not its current mode: adaptive
  120/144/165 Hz panels idle at 60 Hz whenever nothing moves (the consent dialog
  included), and capping by that would turn a 165 setting into 60. The encoder
  is asked for real-time priority and a 165 operating rate (retried without
  them if it refuses). Whether a size/rate is supported is read from the
  encoder's size/rate table *or* its declared performance points — the table
  under-reports on encoders that do 240 fps slow motion. If it is not supported,
  resolution gives way first, down to 720p, and only then the rate (144, 120,
  90, 60, 30). And the screen only sends frames while something changes, so a
  165 fps recording of a still screen has very few: the file is variable frame
  rate, which every player handles.
- **Export bitrates follow the source's frame rate.** `MediaProbe` reads the
  first 600 frame timestamps and takes the typical gap between frames
  (`FrameTiming`) — the average would understate a variable-rate recording that
  sat still for a while. A 165 fps clip exports with 165/60 of the bits a 60 fps
  one gets. Exported audio is 320 kbps too; Media3's default is 128.
- **320 kbps is chosen, not just asked for.** Creating "the" AAC encoder by
  type takes whichever the phone lists first, often a vendor hardware encoder,
  and some of those top out below 320 kbps — asking for 320 then quietly gives
  less. `AacPicker` takes only an encoder that accepts 48 kHz stereo *and* whose
  range includes 320 kbps, Android's own FDK-AAC encoder first, and sets
  constant bitrate where the encoder declares it. Exports use the same rule
  through `AacEncoderFactory`, since Media3's factory has no way to choose the
  audio encoder. The "Recording saved" notification states the bitrate the
  encoder was configured with, so a phone that genuinely cannot reach 320 says
  so instead of hiding it.
- **Muxer gate.** The debug recorder blocked a drain thread up to a second per
  sample waiting for the other track's format. Samples now queue until the muxer
  can start, and if audio never produces a format the file is written without it
  rather than not at all.
- **The drain threads wait; they do not poll.** Each asks its encoder for
  output with a quarter-second wait and does nothing between waits: the call
  returns the moment there is a sample, a format or the end of the stream.
  With the 10 ms wait it had, both threads woke a hundred times a second for
  nothing whenever the screen was still or the recording paused, each a round
  trip through the codec's own thread. Not endless, so a thread that never
  got its end of stream still comes back to find the codec gone.
- **Pausing never drops video frames** (a P-frame needs its predecessor); a frame
  already in flight is clamped to the pause's start. No
  `KEY_REPEAT_PREVIOUS_FRAME_AFTER`: a repeating encoder would invent frames
  inside the pause.
- **Mic + device audio** run off different clocks. The mic is the master; device
  audio goes through a bounded FIFO that pads underruns with silence and drops
  the oldest samples on overrun, so latency cannot creep.
- **Audio is stamped by counting samples, and checked against the clock**
  (`AudioTimeline`). Counting is exact until samples go missing (the pump held
  up past the capture buffer) or the audio clock drifts from the monotonic one
  (tens of ppm: hundreds of ms over hours); either shifts all later sound. A
  block cannot be read before it was captured, so a stamp more than 30 ms
  after `now − block length` is impossible: frames are dropped from the block
  until it fits. A stamp more than 30 ms *before* it for every block of a
  window longer than the capture buffer means samples were lost: that much
  silence is encoded first. The window is what keeps a backlog read after a
  short stall (late, nothing lost) from counting. The stream stays
  continuous rather than jumping, since players that clock from the audio
  smooth over jumps. Capture buffers are half a second (were ~80 ms), falling
  back to the old size if a device refuses.
- **Setup and saving are off the main thread.** The service takes the
  projection and registers its callback on main, in that order (Android 14);
  encoder queries, the MediaStore row, codecs, AudioRecord and the
  VirtualDisplay are set up on IO, and a start that is cancelled meanwhile is
  torn down when it lands. Stopping (up to 3 s per worker join) and publishing
  run in `RecorderApp.appScope`, so a save started by `onDestroy` still
  finishes. A worker that outlives its join cannot write any more: the muxer
  gate is closed under its lock, and a failure after stop() is not reported.
- **The encoder whose limits were checked is the one used.** `EncoderFit`
  returns each size/rate with the codec name that supports it, and the
  recorder creates it by name; creating by type could pick another codec. If
  configure() still refuses, the next size is tried (up to six per codec, so
  a codec that refuses them all still leaves the next codec its turn).
- **A codec is asked for, not promised.** `VideoCodecPicker` (pure) decides,
  from the phone's encoder list, which encoder writes each codec: none if
  the MP4 muxer cannot carry it — MediaMuxer takes AV1 only from Android 14,
  and Media3's default muxer is the same MediaMuxer — or no encoder takes a
  720p frame; hardware first, then the phone's order, which is what
  `findEncoderForFormat` did before codecs could be chosen. A recording never
  uses a software H.265 or AV1 encoder: they run several times slower than
  the screen sends frames, and a recording that drops most of its frames is
  worse than one in the next codec down. H.264 keeps the platform's pick,
  software included, as the last resort. An export is not live, so it may
  use a software encoder; it is only slower. A codec keeps its own
  size/rate step-downs before the next codec is tried, since it was chosen;
  only the last codec is tried as asked when its encoder lists no size at
  all. Exports hand the codec to Media3, which falls back the same way —
  requested, H.265, H.264 — checking both the encoder and the muxer
  (checked in the 1.10.1 sources: `SampleExporter.findSupportedMimeTypeForEncoderAndMuxer`).
  The phone's encoders are listed once, off main, when the app starts, so
  Settings and the export sheet show only what the phone has without waiting.
- **The same Quality is a smaller file in H.265 and AV1.** Each codec gets a
  share of H.264's bits for the same setting (`VideoCodec.bitrateFactor`:
  0.75 and 0.65), recordings and exports alike — they need that much less
  for the same picture, which is why anyone picks them. Deliberately
  modest: phone hardware encoders, working in real time, get less out of
  each codec than the best encoders do. The 1 Mbps floor and the 60 Mbps
  (50 for exports) ceiling hold whatever the codec.
- **Edit-ready stems are written on their own thread**, from a bounded queue
  (~2.7 s). The pump only copies into it, so a slow disk never holds up the
  AAC encoder; if it overflows, that stem is dropped and the recording keeps
  its mixed track. A stem that reaches the WAV limit (4 GiB, ~6 h 13 min)
  ends there as a valid file, flagged `truncated`, and the editor then uses
  the mixed track. Session folders are named after the MediaStore row id
  (`capture-sessions/m<id>`): the recorder's `external_primary` URI and the
  library's `external` one name the same row. Older folders (a hash of the
  URI) are still found. Deleting a recording deletes its folder.
- **Leftovers are swept at start** (`StorageSweep`, off main): this app's own
  pending rows from a process that died mid-write (unplayable — MediaMuxer
  writes the index last) unless an export queued for a retry still writes
  into one, and session folders whose recording is gone. Nothing is deleted
  if a query fails.
- **The floating button changes the screen as little as it can**: the screen
  sends a frame only when something changes, so a pulse redrawn every vsync
  turned a still screen into a full-rate recording. The ring pulses only
  while recording, ten steps a second, read in the draw phase (no
  recomposition); the timer ticks on the second; hidden, nothing runs.
- **Volume above 100 %** uses `VolumeEnvelope`, not Media3's `GainProcessor`,
  which is specified for [0, 1] and wraps 16-bit samples above that.
- **A tracked cover holds the boxes it is sure of.** Between two samples
  the tracker matched (or the user corrected) the box moves from one to the
  other; before the first and after the last it stays put; a sample it lost
  is passed over. Only a track with no sure sample covers the whole frame —
  it used to black out the picture wherever a single match failed.
- **Tracking decodes the clip once, front to back** (`TrackAnalysis`):
  MediaCodec, not MediaMetadataRetriever, which decoded each of up to 600
  samples from the keyframe before it into a new bitmap. Each decoded frame
  is held until the next arrives, since the frame on screen at a time is the
  latest at or before it (`FramePicker`), and only the frames a sample needs
  are shrunk — upright, cropped, four taps a pixel, video levels widened to
  full range (`LumaGrid`) — into one reused buffer. The times before the
  seed are read in chunks of 48 and matched backwards, so a chunk is all
  that is held (`CoverTracking`). Progress is published as
  `EditorViewModel.trackProgress`. If no decoder can be had, the retriever
  is used as before.
- **A speed ramp is sixteen steady steps** between two keys (`ClipTiming`),
  so the audio sees a bounded number of speed changes. The first step plays
  at the first key's rate and the last at the second key's: a key on the
  trim's end starts nothing, and with evenly spaced steps a 0.5×→2× ramp
  to the end of a clip used to stop at 1.91×. The *Ramp up* / *Ramp down*
  buttons go from half the clip's speed to twice it, within 0.25×–4×.
- **The crop is stored in the source's orientation, dragged in the
  picture's.** `CropInsets` are cut from the source before it is turned or
  mirrored, because that is where Media3's Crop runs. The box the user drags
  is over the picture as it comes out, so `CropBox` maps between the two:
  mirror first, then turn — the order Media3's ScaleAndRotateTransformation
  uses (post-scale, then post-rotate). While the tool is open the preview is
  planned without the crop and in the picture's own shape, so the box sits
  exactly over the frame and dragging it never rebuilds the player. Drags are
  measured from where they began, so a handle held at the picture's edge
  stays under the finger when it comes back; each drag is one undo step.
- **Film grain is a shader of its own** (`FilmGrain`, a Media3 `GlEffect`),
  since Media3 has none. What makes it look like film rather than noise:
  luminance only by default, so no colour speckle; close to Gaussian (four
  hashes summed); strongest in the midtones and a fifth as strong at black
  and white (`Grain.response`); two layers, the finer one at half size, for
  clumps with texture. The detail controls (`GrainDetail`, `GrainPreset`)
  default to exactly that first grain — checked pixel for pixel against the
  1.4.0 shader on Mesa — so older drafts look the same. Tone is the same
  quarter-circle curve through three points (black, grey, white). Colour
  blends a field per channel into the shared one, scaled to keep its
  strength. **Sharpness** raises each noise value to a power below 1
  (keeping its sign, normalised by the exact E|n|^2p so strength holds):
  edges between light and dark grains steepen while grains stay round.
  Sharpening the grid's interpolation was tried first and turned coarse
  grains into squares. Motion seeds from the time rounded to 1/24 or 1/12 s,
  or from nothing. The texture and colour layers cost nothing at zero. The noise grid is read with smooth interpolation and rescaled
  to the same strength everywhere, because plain interpolation is weaker
  between grid points and shows as a mesh. The hash avoids `sin`, which loses
  precision on mobile GPUs. Grain is added to gamma-encoded values: that is
  what Media3 hands SDR effects (its builder starts at
  `WORKING_COLOR_SPACE_DEFAULT`, whatever the javadoc says); HDR frames come
  linear and are encoded around the grain. It sits after colour and before
  fades and titles, so a fade ends on clean black and titles stay crisp.
  Size is relative to the frame, so the 720p preview matches the export, and
  grains smaller than a pixel fade in proportion — a pixel averages them — so
  a small GIF is not grainier than its video. Each frame's grain is seeded
  from its composition time: fresh every frame, identical in preview and
  export. The shader source was run on Mesa (llvmpipe) to check its strength,
  midtone response, evenness and frame-to-frame independence.
- **Titles share overlays.** Media3 draws every overlay of an effect on
  every frame — a texture read and a blend per pixel each, showing or not —
  and refuses more than 15 in one effect (`OverlayShaderProgram`,
  `MAX_OVERLAY_SAMPLERS`, checked in the 1.10.1 sources). With an overlay
  per title, a subtitle file of sixteen lines runs into that check and can
  be neither played nor exported (read from the sources; not reproduced on
  a phone). Titles that never share a moment now share one overlay
  (`ExportPlanner.textSlots`, pure): `TimedTexts` hands Media3 whichever is
  due, and Media3 lays a text out again only when it is a different one, so
  a run of captions is one overlay and a layout per caption. Titles that do
  share a moment get an overlay each and keep their order — listed later,
  drawn over. More than 15 at once go into a second effect drawn over the
  first. Between two titles the overlay holds the one just over, fully
  transparent: never empty text, which Media3 cannot lay out. And a clip
  carries only the titles that can show over it (its stretch of the
  timeline and a second either side), so a clip with none has no overlay
  pass at all. Not seen on a phone.
- **Time-based effects** (fades, titles) use composition time. Both
  `CompositionPlayer` and `Transformer` hand per-item effects composition-time
  timestamps (checked in the 1.10.1 sources: `VideoEncoderGraphInput` adds each
  item's offset), so a title lands at the same moment in preview and export.
- **A chosen frame rate is a fixed grid, filled by rule.** `FrameRetimer`
  (pure, tested) lays the source's frames on a grid of k / rate seconds
  counted from the start of the timeline, so every clip shares one cadence
  and a cut does not disturb it. A grid time that is a source frame (to
  within an eighth of a frame, so rounding never turns 60-from-60 into sixty
  blends a second) is that frame, untouched. One between two source frames is
  made between them — unless they are more than 125 ms apart at normal speed,
  when the earlier is held: a screen recording has a frame only when the
  screen changed, so two frames a second apart are a still picture and then a
  change, not one slow movement to invent frames for. The limit stretches
  with a clip's slowest speed, because a 30 fps clip at quarter speed has
  frames 133 ms apart that are exactly the ones worth filling in.
- **The frames between are made by optical flow, on the GPU**
  (`FrameInterpolation`). Motion is measured on small greyscale copies, coarse
  to fine (a pyramid from 640 px on the long side down, a few rounds of
  Lucas–Kanade at each size), and *symmetrically*: for a point of the frame
  halfway between, where it was in the earlier frame and where it will be in
  the later. That puts the motion field on the frame being made, so it has
  no holes where something moved away. Motion is stored as two 16-bit
  numbers packed into an ordinary 8-bit texture; float render targets, which
  not every phone can draw to, are not needed. Where the two frames still
  disagree after being moved — measured against how much the picture varies
  there, since a difference that is nothing across an edge is everything on
  a plain wall — the motion is not believed and the nearer source frame is
  shown as it is; if they disagree nearly everywhere it is a cut and the
  whole frame is the nearer one. A repeated frame is a smaller fault than a
  smeared one. It is the only effect that gives out more frames than it
  takes in, so it implements Media3's `GlShaderProgram` directly: it copies
  each source frame (handing the upstream's texture straight back), draws as
  many output frames as it has free textures for, and asks for the next
  source frame only when the current pair is finished.
  If the seven OpenGL ES 3 flow programs will not compile on a phone, the
  export repeats frames instead of failing, and the ones that did compile
  are deleted. Compiled programs (and the flow's textures) are handed from
  one clip's effect to the next within a video frame processor, since Media3
  releases one before it makes the next on the same context; they used to
  be compiled again at every cut. After a seek (`flush`) the grid starts
  again from the first frame that arrives (`FrameRetimer.flush`). An exact
  frame is still copied in and out rather than handed on: an output stays
  the downstream's until released and a held frame goes out many times, so
  handing out the slot it lives in would stall the next source frame.
  It sits after a clip's own picture is graded and before grain, fades and
  titles, which are then drawn fresh on every frame instead of being pushed
  about with the motion; with picture-in-picture layers it runs once on the
  joined picture. The preview never runs it. The encoder is told the chosen
  rate (`AacEncoderFactory`), since Media3 would tell it the source's.
  The shader source was run in headless Chromium (WebGL 2, the same shading
  language as OpenGL ES 3) on synthetic pictures with known motion: pans,
  scrolls, a zoom and a moving object up to an eighth of the frame per frame
  are followed to about a tenth of a pixel and the made frame is 8–23 dB
  closer to the true one than a cross-fade; beyond that, and across a cut,
  the fallback takes over and the output is the nearer frame exactly. The
  doubt thresholds were set on those pictures, not on camera footage.
- **A GIF is made in two steps.** Transformer renders the project as a silent
  MP4 at the GIF's size and high quality — the same Composition as every
  other export, so every edit is in it — and `GifTranscoder` decodes that
  with MediaCodec and writes the GIF in Kotlin (`GifEncoder`, no library).
  Three things in the decoded video are not what they seem: Transformer
  encodes a portrait picture lying on its side with a rotation flag, which
  a GIF cannot carry, so frames are turned upright while converting; the
  decoder's crop may include padding, so the track's size wins; and colours
  are BT.709 limited range unless the file says otherwise.
- **GIF frames follow the video's own timing.** A GIF has a fixed frame rate,
  a screen recording does not. GIF frame k shows the latest video frame at or
  before k / fps — never the nearest, which would show a change early — and
  frames are held until the next one's time is known, so only the ones that
  are shown get converted (`FrameSampler`). Delays are rounded on the running
  total, so 15 fps comes out 7, 7, 6 hundredths and the GIF lasts exactly as
  long as the video. Media3's `FrameDropEffect` would have saved rendering
  work, but it drops each clip's last frame — on a still screen that frame
  can be on screen for seconds.
- **One palette for the whole GIF**, from a first decoding pass over up to 120
  frames: median cut over a 32-level-per-channel histogram that also keeps
  each cell's exact mean, so a flat colour (an app bar, a dark background)
  comes back exact. Per-frame palettes would flicker.
- **Dither only where needed, and by position.** A pixel within a few levels
  of a palette colour takes it plainly, so flat UI stays clean; the rest get
  an 8×8 Bayer dither. Ordered rather than error diffusion because its
  pattern depends only on the pixel's position: an unchanged area comes out
  the same every frame, so it neither shimmers nor costs bytes.
- **A GIF pixel that came in unchanged is not looked up again.** A pixel's
  palette colour depends only on its own colour and position, so one that
  is the same as in the frame before comes out as what is already shown:
  the encoder keeps the last frame as it came in and leaves such a pixel
  transparent without the palette. On a screen recording that is most
  pixels: 40 % less encoding time on a test scene, the file byte for byte
  the same. Where every pixel changes on every frame (heavy grain) it is
  about 7 % more. The YUV conversion works out a chroma sample's part once
  for the two pixels that share it and steps its output index instead of
  working it out per pixel: 11–17 % less, the same pixels. Both measured on
  a JVM, not a phone, and held to the plain pixel-by-pixel rule by tests.
- **Each GIF frame sends only what changed**: pixels that would come out as
  the colour already shown are transparent, the frame is cut to the box
  around the rest, and a frame with no change just lengthens the one before.
  Only an exact match counts: letting near matches stand saved 12 % on a test
  clip, but drew contours across a slowly changing gradient. The encoder was
  checked against Pillow, ImageMagick and ffmpeg, which decode its files
  identically.
- **Media3 1.10.1** (catalog key `media3Editor`): the editor needs track-typed
  sequences, gaps and `CompositionPlayer`, none of which older releases have.
  Not 1.11.x: it pulls kotlin-stdlib 2.2.10, newer than this build's Kotlin
  2.1.0 can read. `CompositionPlayer` is `@ExperimentalApi`.

### The music visualizer

Vizzy (vizzy.io) is the model: a song and a picture made into a music
video, the picture moving with the beat under a spectrum, particles and
light. Vizzy runs in a desktop browser only; this is the same idea built for
a phone, inside the editor rather than beside it.

- **It is one more effect in the chain, not a second renderer.**
  `MusicVisualizer` is a Media3 `GlEffect` like `FilmGrain`, so the preview
  and the export are the same Composition and look the same. It sits after
  the picture is graded and before grain, fades and titles: grain lies over
  the spectrum as over everything, a fade ends on black, and the bounce
  never moves a title.
- **The song is measured once, with the music links.** `MusicLinkAnalysis`
  already renders the mixed Master through Media3's analyzer mode for the
  links; with a visualizer on, the same pass also feeds `SpectrumAnalyzer`.
  Its key holds only *whether* a spectrum is wanted, so every change of look
  reuses the measurement, and the preview plays at once and is rebuilt when
  the measurement arrives, as it is for links. The grade the links drive is
  added only when there is a link, as before.
- **What is measured is what the sound decides; the rest is applied when a
  frame is read.** 64 bands evenly in pitch from 30 Hz to 16 kHz, 60 times a
  second, one byte each (a third of a dB a step; about 14 MB an hour).
  Sensitivity, smoothing and frequency range are applied by `SpectrumReader`
  as each frame is drawn, so no slider measures the song again.
- **Each measurement is centred on its time.** A Hann-windowed 2048-point FFT
  of the mono mix around the moment, so a drum hit lands on the frame it is
  heard on rather than 21 ms late. Levels are mean squares scaled so a
  full-scale sine reads 0 dB in its band; the few bands narrower than an FFT
  bin read the spectrum at their centre, so a 45 Hz note still shows.
- **Smoothing looks back; it does not carry over.** A band jumps up at once
  and falls back over the release: worked out from the measurements before
  the time read, each counted down by exactly how long ago it was taken —
  never from the frame drawn before. A seek, a 30 fps and a 165 fps export
  and the preview therefore show the same value at the same moment. (Vizzy
  ties smoothing to 60 "updates" a second, which is why its FAQ warns that
  frame rates change the look.) A blend of neighbouring measurements was
  counted down first and fell 30 % short of the release asked for.
- **Higher bands are tilted up 3 dB an octave** from 1 kHz: music carries
  less energy up there, and a flat reading left the right half of a line
  still.
- **The beat is the bass**, below 150 Hz with its own 120 ms release, eased
  so quiet bass does nothing: it drives the bounce (up to 8 % larger) and
  the shake. A shaken picture is drawn just large enough that its edge never
  shows (`Visualizers.coverZoom`, measured in the picture's own share past
  each edge — first written in the frame's and 1.5 px short).
- **Particles and comets move with time, not with frames.** Specks rise by
  time plus how loud the music has been (`SpectrumTimeline.travel`, summed
  at measurement); comets are placed from the time alone (`Comets`). Both
  are the same in preview, export and after a seek.
- **One pass, GLSL ES 1.00, and the spectrum only where it is.** Every phone
  that runs Media3 runs it. The spectrum (a 64-texel texture updated each
  frame, read as a Catmull-Rom curve) is only evaluated inside the box its
  shape and glow can reach; its distance is measured along the curve's slope
  so a steep flank is as thick as a flat top. Media3's `GlProgram` sets one
  value per uniform, so the comets are six `vec4`s rather than an array, and
  every value goes through `setFloatsUniformIfPresent`: a driver that drops
  an unused uniform cannot fail an export.
- **Checked off the phone.** The shader source, taken from the Kotlin file,
  was compiled and drawn with WebGL 1 (the same GLSL ES 1.00) in headless
  Chromium over a nightcore picture with a music-shaped spectrum, for every
  preset; the dream glow and the spectrum's glow were toned down from what
  that showed. Not run on a phone's GPU yet.
- **A picture is a Media3 image item.** Its type is given, not guessed (that
  is how Media3 tells an image from a video); it is shown for the clip's
  length at `PlannedMedia.stillFps`. Media3 turns it upright by its EXIF
  orientation, so `MediaProbe` reports it that way too, and the timeline's
  thumbnail comes from `ImageDecoder`, which does the same. It has no sound;
  with the mixer on, its place is routed as silence like a muted clip.

### Lyrics

- **Lyrics are their own kind of thing, not titles.** A title is text over a
  stretch of time; a lyric has a song's line order, may have no time yet
  (pasted, still to be synced), and may carry a time for every word. So
  `Lyrics` sits beside the titles in the project, and Captions (SRT titles)
  are left as they were.
- **One overlay draws every line** (`LyricsOverlay`, a Media3
  `TextOverlay`), the way the titles share overlays: Media3 lays text out
  again only when it is handed a different one, so a line is built once for
  each change in how it looks — a karaoke word lighting, a typewriter
  letter appearing — and handed over as the same object until then. Fades,
  slides and pops are overlay settings, free on every frame. Between lines
  the last one is held unseen, because Media3 cannot lay out no text. A
  second overlay draws the next line, dimmed, when asked.
- **Long lines are broken to fit**, measured with the size and style Media3
  lays them out in: as few lines as fit 90 % of the frame, as even as they
  can be, breaking at spaces so every character keeps its place (karaoke
  counts characters); what still does not fit is shrunk.
- **Glow is a shadow with no offset, in an opaque colour**, so it fades with
  its letters — a typewriter's hidden letters leave no glow. The text is
  padded on every side so neither glow nor shadow is cut at its edge.
- **It sits after the fade and before the titles**, so a lyric stays crisp
  while the picture goes to black, and the visualizer's bounce never moves it.
- **Reading files is forgiving, but a file with no lyrics is an error**, so
  an import never quietly does nothing. LRC gives starts only: a line runs
  until the next begins, an empty stamp ends one early (a break), and the
  last runs four seconds. TTML is read by a small reader of its own, not an
  XML parser, so nothing in a file is fetched or expanded whatever its
  DOCTYPE says; its times nest as TTML says, except in Apple Music's files
  (they declare Apple's namespace), which write every time as absolute. A
  file's encoding is found from its byte-order mark, or tried as UTF-8 and
  else read as Windows-1252, as old LRC files are.
- **Syncing does not touch the project until playback pauses.** Writing
  each tap would rebuild the player mid-song; the taps are kept in a
  `LyricSyncSession` (with its own undo) and written when the song pauses or
  the tab is left, and the preview leaves the lyrics out meanwhile, since it
  would show the old times. Taps are timed from the player's own position,
  not the 30-a-second playhead, and moved earlier by a reaction allowance
  (0.1 s by default): a finger comes after the ear.

### Lyrics by AI (whisper.cpp)

- **whisper.cpp, vendored and built with the app.** `recorder/src/main/cpp/
  whisper.cpp` is upstream v1.9.6, files unchanged, only what a CPU build
  needs (`PROVENANCE.md` there says what and how to update). It is static
  inside `librecorder_whisper.so`, a library of its own loaded the first
  time a song is transcribed, so the app starts as before. CPU only, not
  tuned to the build machine (`GGML_NATIVE` off: it must run on every
  phone), no OpenMP runtime to ship. About 1.6 MB per ABI; the release APK
  went from 7.5 to 12.2 MB. Letting the linker drop unused sections saved
  under 1 % and was left out.
- **The bridge keeps whisper.cpp's threads away from the JVM.**
  `whisper_bridge.cpp` runs a transcription; progress and cancelling are
  atomics the app polls and sets, never callbacks into Kotlin from a
  worker thread. The transcript comes back as bytes, not a Java string: a
  model may split a character across tokens, and JNI's string conversion
  would choke on half of one; Kotlin decodes it leniently. Words are tokens
  grouped at the byte level (a token with a leading space starts a word).
- **Tuned for songs.** Each stretch is heard on its own, not prompted with
  the text before it (OpenAI's `condition_on_previous_text` off): a song
  repeats itself, and a model fed the lines before loops on them through a
  part it cannot hear. In whisper.cpp that is `n_max_text_ctx = 0`;
  `no_context` alone only keeps out an earlier run's text, which the first
  version took for the same thing. Non-speech tokens are suppressed.
  `TranscriptLyrics` then drops what is not lyrics — sound
  labels, ♪, the sign-offs models invent over music ("Thank you for
  watching") — cuts a line repeated more than four times in a row (a
  loop), splits long lines near their middle by word time, and keeps the
  word times for karaoke.
- **One pass writes the words and times each one** — the usual way, and
  what the AI button does first. whisper.cpp's alignment heads (its DTW
  token timestamps) read, in the same pass, where in the sound the model's
  attention was as it wrote each token; its own timestamp guesses are only
  the fallback. Measured on the JFK sample, the guesses put a word after a
  pause up to 1.3 s early on Base; with the heads every word lands within
  about half a second, 0.3 s on average.
  - *The heads are the model's own.* Each Whisper size listens with
    different heads, so whisper.cpp has a preset per size; the app tells the
    size from the model file's header (vocabulary, layers, mel bands:
    `WhisperRules.alignmentHeads`), so a model picked from the phone gets
    them too. Large v1 and v2 share a shape but not their heads, and
    distilled models have none: those fall back to the guesses.
  - *Flash attention is off when the heads are on*: whisper.cpp cannot read
    attention through it, and silently drops the heads if both are asked
    for. It makes a transcription somewhat slower; how much on a phone is
    for the device checklist.
  - *What the time means.* whisper.cpp gives each token the moment the
    heads moved on from it — where it ends — so the bridge starts a word
    where the one before ended, as OpenAI's Whisper reads the same
    alignment (the host test showed it: taken as starts, every word came out
    0.2–0.7 s late). Punctuation stays with its word but not in its time: a
    comma before a pause would stretch the word over it.
  - *A pause goes to the word after it*, which would light up early.
    `WordTiming` trims it as OpenAI's Whisper does — a word is at most twice
    a typical word long (the median, at most 0.7 s), measured back from its
    end — but for every word, not only where a sentence or segment starts:
    songs come with little punctuation. A line's last word is left alone,
    as that is where a note is held. Lines start on their first word and end
    with their last. A long held note in the middle of a line starts late by
    what is over twice a typical word — the trade made for not lighting
    words during pauses.
  - *Karaoke is switched on* when the model times the words it writes.
- **Syncing lyrics the owner has keeps their words, not the model's**
  (the second choice in the AI dialog, and Sync with AI in the Sync tab;
  `LyricAligner`). Whisper mishears singing; the owner's text is right but
  untimed. So the model's words are only a timeline: the lyrics' words are
  matched to them in order (Needleman–Wunsch), loosely — lowercase letters
  and digits, alike if half their letters agree in order (difflib's ratio,
  so "nite" is "night"; edit distance made it 0.4 and missed it), a word of
  one or two letters only to itself, so a stray "a" or "I" never pins a
  line. Chinese and Japanese go a character at a time. A matched word takes
  its time; one the model missed is timed between its neighbours by letters
  — and where the model stretched the word before over the missed one's
  time, that word shares it. A line starts on its first word and ends with
  its last, or as the next begins. The share of words matched is reported;
  under 30 % the result is flagged, as the song or its language is likely
  wrong. The lyrics are not given to the model as a prompt: whisper.cpp
  keeps only a prompt's last ~220 tokens, and a model writes prompt text
  into silence — which would pin a line to an intro. The result lands only
  on lines unchanged while the model listened. Tested on synthetic cases and
  on the Tiny model's real output for whisper.cpp's JFK sample.
- **It hears what the export would.** The project's mixed Master is rendered
  through the same analyzer pass the music links use
  (`MusicLinkAnalysis.renderMix`: nothing encoded, no file written) and made
  16 kHz mono (`Downsampler48to16`, a 7.2 kHz low-pass so nothing folds
  back). Up to half an hour.
- **Models are pinned.** `WhisperModel` lists whisper.cpp's own quantised
  builds from huggingface.co/ggerganov/whisper.cpp with their size and
  SHA-256 as that repository gives them. A download is HTTPS only (redirects
  followed by hand, any but HTTPS refused), hashed as it arrives, needs room
  for itself and 200 MB more, and is kept only if it matches; a cancelled or
  failed one leaves nothing. A model picked from the phone must start with
  whisper.cpp's magic number. Models live in `whisper-models/`, left out of
  backups. Threads: half the cores, two to four (the fast cores).
- **Checked off the phone**: `recorder_whisper_test` (host, below) builds the
  same bridge against the vendored source and transcribes whisper.cpp's JFK
  sample, with and without the alignment heads — the same 22 words in order
  both ways, each word before one of the sample's four pauses ending within
  half a second of where the pause starts (0.3 s on average), and a
  cancelled run that stops at once. Run with Tiny and with Base. Base's real
  output is also a JVM test of `WordTiming` (WordTimingTest), scored against
  where the sample's pauses end. Not run on a phone, and not measured on
  singing: songs are harder than speech, and how well each model hears
  them is for the device checklist.
- **Retiming for a nightcore edit divides every time by the speed**: lyrics
  timed to a song at its own speed, on an edit played 1.25× faster, sing
  every line sooner and quicker by that much.

### Editor audio routing

The editor resamples decoded clips to 48 kHz. Each source carries its stereo
signal in the pair of channels reserved for its role. Media3 aligns the sources
and sums them in floating point. Native inserts process each summed role before
its fader and pan. The role outputs sum into Master, which has its own inserts,
pan and fader. Stereo peak meters read the actual post-fader samples. The mixer
hands the final stereo PCM to both preview and export.

Nothing that allocates runs on Media3's audio thread. The mixer's settings
are worked out once, by whoever sets them (`MixerSnapshot`: per-bus effect
values, gain and pan). A change of value is sent to the running effect in
place. A change to a chain's make-up — an effect added, removed, moved or
re-oversampled — is built as a new native chain on a worker thread
(`prepareChain`) the moment the settings change; the audio thread swaps it
in (`installChain`, a pointer swap) and hands the old effects back to the
worker to free. A chain the worker has not delivered within 200 callbacks
is built in place, as before, so a change can never be lost. `RouteAudio`
reads its mixing coefficients once per format, moves samples in bulk with
the other roles' channels left as zeros, and does not read a gap's silence
file (or an item whose sound is removed) at all.

Media3 1.10.1 gap items cannot carry audio processors, so routed audio uses a
seekable sparse PCM file for silence. The same stereo pair mapping works when
audio begins after a gap, when a video clip is muted and when a video overlay
generates silence during preview.

The native build links `tac_dsp` from `tryptify-audio-core` revision
`09b3956d699b41125fd213562459477f9d8b6ce9`: the snap-ins and their factory
(`snapin_factory.cpp`, split out of `dsp_engine.cpp` here) and nothing else.
The core's `DspEngine` (`TAC_BUILD_ENGINE`) and USB driver (`TAC_BUILD_USB`,
whose sources this copy does not carry) are off, so the core also configures
and tests on its own (`cmake -S recorder/src/main/cpp/tryptify-audio-core`).
`dsp/oxford/oxford_dsp.h` and `dsp/wsola*.h` are vendored but not compiled.
The upstream license is in
`recorder/src/main/cpp/tryptify-audio-core/LICENSE`. The JNI adapter calls the
upstream snap-in factory directly because the original player's engine feeds one
shared stereo input to every bus. Effects run within the project duration.
Preview seeks start each chain with fresh effect state.

Fixes made here to the vendored DSP (each reproduced on the host first, then
re-run after the fix; an AddressSanitizer + UBSan fuzz of all 36 snap-ins is
clean):

- **Resonator** fed its comb output back *plus* a low-passed copy of it, a
  loop gain of about 1.4 at the default settings: full-scale noise within a
  second, then NaN. The feedback is now a blend of the two, never above 1.
- **Shaper (Mirror) and Nonlinear Filter (fold)** folded with a loop that took
  |x|/2 steps per sample and never ended for infinite input — the audio
  thread hung and the export never finished. Now a closed-form fold.
- **Ladder Filter** with Sat off ran away to NaN at high cutoff with resonance
  up. The feedback goes through tanh, transparent at normal levels.
- **An effect that outputs NaN or infinity is reset** (`FxChain`), instead of
  staying silent until the chain is rebuilt.
- **Denormals are flushed to zero** on every render (`MixerGraph`): silent
  reverb and filter tails were measured 25–140× slower than the sound itself.
- **Pitch Shifter** dropped the sign of its read offset, so every upward shift
  came out lower; **Reverser** read the same sample for a whole segment;
  **Tape Stop** never slowed down; and the delay line's cubic read
  interpolated towards the wrong neighbour (zipper noise in Chorus, Flanger,
  Delay, Reverb and the combs). All four corrected and measured.
- **The JNI bridge checks every index and buffer size** from Kotlin, so a
  mistake there is ignored instead of corrupting memory.
- **Limiter** wrote a raised-cosine attack into a buffer and then applied the
  deeper of it and an envelope that had already jumped to the full
  reduction, so the gain fell in one sample (measured: a 0.50 gain step on a
  quiet-to-loud step). It now takes the smallest gain any sample in the
  lookahead window needs and smooths that with two moving averages that
  together span the window exactly: provably never over the threshold, and
  the gain comes down along an S-curve across the whole lookahead (largest
  step 0.004). Its window was found from a signed `int` sample count that
  went negative after 2³¹ samples (12 h at 48 kHz) and indexed before its
  buffer; positions are now an unsigned counter compared only by difference.
- **Wet/dry is latency-aligned.** Each effect reports its latency — Limiter,
  Compressor and Gate lookahead, Compactor attack, and the oversampling
  filters' phase delay (3 samples at 2×, 5 at 4×, at 48 kHz) — and `FxChain`
  delays that effect's dry signal by it before blending, from buffers sized
  when the effect is added. Before, a limiter at 50 % wet summed two copies 5
  ms apart (a comb with notches every 200 Hz), and any effect at 2×/4× and
  50 % lost up to 80 % of the level near 6 kHz. Not compensated: a bus with
  lookahead effects still runs that much behind the other buses (at most a
  few tens of milliseconds with every lookahead at its longest). Pitch
  Shifter's grains have no fixed delay to report.
- **Knobs that did nothing** — the Gate, Compactor and Transient Shaper "SC"
  (no sidechain input exists), Bitcrush "DAC" and Reverser "Sync" — are no
  longer shown. Their slots stay, hidden (`ParamDef.reserved`, native
  `RESERVED_…`), because projects save effect values by index: removing them
  would have moved Bitcrush's Dither and Mix and Reverser's X-Fade and Mix
  onto the wrong knobs in saved projects. `FxParametersNativeTest` reads the
  native headers and fails if a Kotlin list and its native enum disagree.
- **Trance Gate** ran at a fixed 120 BPM and its patterns filled 16 of the
  32 steps Length allows. It has a BPM knob (40–240, default 120; the last
  parameter, so older projects keep their indices and their old tempo), and
  each pattern's bar repeats over steps 16–31.
- **Flanger Stereo** was shown as 0–100 % but read as 0–360°. It is a
  percentage now, 100 % = 180°; presets written in degrees were converted
  (90° → 50 %). A project saved before plays its Stereo value as a
  percentage, so 50 % becomes 90° instead of 50°.
- **Stereo** panned with an equal-power law, 3 dB down on both sides at the
  centre, so adding it at its defaults made a track quieter. It is now a
  balance with unity at the centre, the same law as the mixer's pan.
- **Chorus** sized its delay lines for 80 ms + 64 samples; eight voices at
  40 ms and full depth read 82 ms plus the cubic read's margin, past the end
  (at 48 kHz, 3,938 samples into a 3,908-sample line), which wrapped round to
  the newest audio. Sized from the real maximum now.
- **No `rand()` on the audio thread**: Bitcrush dither and Pitch Shifter
  jitter called it, and bionic's takes a lock. Each effect has its own
  xorshift generator (`FastRandom`). Compactor no longer reallocates its
  delay when Attack moves.

Host tests: `recorder_whisper_test` transcribes a real recording when given
a model and a 16 kHz WAV (it passes with a note otherwise):
`WHISPER_TEST_MODEL=ggml-tiny-q5_1.bin WHISPER_TEST_WAV=jfk.wav ctest --test-dir /tmp/dsp`
(the model from huggingface.co/ggerganov/whisper.cpp, the WAV from
whisper.cpp's `samples/`; with Base add `WHISPER_TEST_HEADS=4`, the model's
alignment-heads code from `whisper_bridge.h`). And `recorder_mixer_test` and `recorder_dsp_test`, which covers each
fix above (its limiter attack, wet/dry and Stereo checks were run against the
code before the fix and failed). Run them with
`cmake -S recorder/src/main/cpp -B /tmp/dsp -G Ninja && cmake --build /tmp/dsp && ctest --test-dir /tmp/dsp`.

### Creative assets and Music Links

Choose **LUT Library** in a clip's grade panel to use a bundled look or open a
local 3D .cube. The eight looks come from Striped Purple and FilmSim and are
17-point cubes. Their .cube sources, with the upstream notices, are in
`tools/luts`; the app ships them as compact `.lut` files (`assets/creative/luts`,
15 KB each instead of 130 KB of text) written by `tools/lut_to_binary.py`:
the colours already rounded to 8 bits exactly as `CubeLut.parse` rounds them,
plus the title and the licence line. `CubeLutAssetsTest` checks every bundled
look reads the same either way; after changing a source, run
`python3 tools/lut_to_binary.py tools/luts recorder/src/main/assets/creative/luts`.
A user's own .cube is parsed as before. Colours are kept packed
(`LutColors`, an IntArray with a cached hash, saved as the same JSON list as
before), and the blended cube for a look and mix is cached, so preview
rebuilds and plan comparisons do not redo or deep-compare 4913 boxed numbers. **Add audio** opens the Music Library, where six CC0
loops and downloaded tracks are available alongside the document picker.
Settings accepts direct HTTPS audio-file links and keeps successfully imported
audio in app storage for offline use and draft reopening. Provenance, source
revisions and license texts ship under `assets/creative/licenses`.

The FX chain uses the Tryptify rotary controls, graph math, graph handles and
preset values from revision `67a7f67c160de2e6b5fc1b9b41bb8c20b4a30eaa`.
Recorder retains its own bus routing and draft format. Oversampling runs inside
each native effect at the selected 1×, 2× or 4× factor.

**Settings → Music Links** provides the Tryptify band follower, feel, direction,
curve, smoothing and optional formula for four Recorder grading controls.
A version-1 Tryptify Music Links preset opens a mapping dialog so a source link
can be assigned to a Recorder control and edited before saving. Settings links
are copied into new projects. Use **Adjust → Apply Settings links** to copy them
into a draft. Preview and picture exports analyze the processed Master signal
and use the resulting values by timeline timestamp. That first pass adds time
when the audio or links change, and the app reuses recent analyses in memory.

- **The Adjust slider is the base a link moves around.** A linked brightness,
  contrast or saturation is the look's own slider value plus the link's
  movement, held to the control's -1..1 range (`MusicLinkTimeline.linked`);
  exposure, which has no slider in the look, moves around 0. The static
  effect leaves a linked control out, and `MusicGrade` applies it once, the
  same in preview and export.
- **Pause when silent** (on by default): once the followed band has been
  below -70 dB for 2 s the link goes to rest — lowest for Up, highest for
  Down, the middle for Both — instead of drifting on the follower's tail;
  the first sound after that wakes it.
- **The analysis encodes nothing.** It runs through Media3's analyzer mode
  (`ExperimentalAnalyzerModeFactory`): the whole audio pipeline and mixer
  run and are measured, but the encoder drops its input and the muxer writes
  no file.
- **One analysis per sound.** It is keyed by the audio-only plan (with the
  mixer, since the links follow the mixed Master — only switched-off effects
  and effect ids are left out) and the links. The preview and an export
  asking for the same key share one run; it keeps running for 3 s after its
  last waiter gives up, because starting an export stops the preview's wait
  just before the export asks. A failed analysis is remembered, and the
  preview plays without it rather than starting it again on every rebuild
  (an export still tries). A change to the mix alone keeps the player: the
  live mixer plays it at once, the links are measured again in the
  background, and the player is rebuilt once when that is done.

## Not verified on a device yet

Everything above compiles, lints clean and passes its JVM tests, and the release
build shrinks without missing rules — but it was written in a container with no
emulator, so none of it has run on a phone. Before a release, check at least:

- [ ] Record with each audio source; play back; A/V sync after a long recording
      and across pause/resume. Mic recordings are really stereo on a phone
      with two microphones.
- [ ] The saved notification reads "320 kbps stereo audio", and a media-info
      app agrees about the file (device audio: a game or music playing).
- [ ] Library → Details on a fresh recording: H.264 profile/level, 165 fps
      while moving, ~320 kbps AAC-LC stereo — and the same figures as a
      media-info app.
- [ ] Codecs: Settings lists only what the phone records in (AV1 only on
      Android 14+ with an AV1 hardware encoder). Record in each: the file
      plays in the gallery and the editor; Details shows H.265 Main / AV1
      Main with a level, matching a media-info app; the saved notification
      names the codec; at the same Quality an H.265 file is about three
      quarters and an AV1 file about two thirds the size of an H.264 one,
      and looks no worse; 165 fps holds (logcat `EncoderFit` for any
      step-down). Set AV1 on a phone without it (restore a backup from one
      that has it): the recording comes out H.265 and the notification
      says so. Export in each codec, a GIF with H.265 chosen (still made),
      and an AV1 export on a phone with only Android's software AV1 encoder
      (slow, but finishes).
- [ ] On a 165 Hz phone, a game recorded at 165 fps: check the file's frame
      rate in a media-info app, and logcat `EncoderFit` for any step-down.
- [ ] Floating button: drag, snap, tap to record, pause/stop, long-press menu,
      "hide while recording"; survives leaving the app.
- [ ] Quick Settings tile start/stop; notification actions.
- [ ] Android 14+ consent dialog, including "share one app".
- [ ] Editor preview plays, seeks and updates for every tool; export in all
      four modes; detached audio lines up after export.
- [ ] Titles and fades appear at the same times in preview and export.
- [ ] Titles sharing overlays: import a subtitle file of 30+ lines — the
      preview plays and the export finishes, each caption on and off at
      its time, also across a cut and after seeking back; two titles on
      screen together stack as listed; a title that ends exactly as a clip
      does shows to its last frame; a clip with no title over it looks as
      before.
- [ ] Film grain: fine and natural at 1:1 on the phone, the same in preview
      and export, moving every frame; no mesh or banding at coarse size.
      Each preset and control changes the preview; *Show grain only* never
      reaches an export; 24 fps motion holds the grain across frames of a
      60 fps recording; a long 1080p export with colour grain still runs.
- [ ] Export frame rate: a 30 fps clip at 60 and at 165, a 165 fps recording
      at 60 and at 24, and a clip slowed to 0.25×, each with *Optical flow*
      on and off — the file reports exactly the chosen rate, lasts as long
      as the timeline, sound stays in step, motion is smooth with flow on;
      a cut between clips is clean (no frame mixing both); a screen recording
      that sat still and then changed does not morph; fast scrolling falls
      back to repeated frames rather than smearing; titles, grain and fades
      are crisp on made frames; with a picture-in-picture layer; a 4K export
      at 60 completes; an HDR source. Nothing of this has run on a phone.
- [ ] Crop tool: the box sits exactly over the picture; corners, edges and
      the inside each grab and follow the finger; a held shape stays held;
      the export matches the box — also after Rotate and Flip.
- [ ] GIF export of a portrait recording comes out upright, in
      `Pictures/TryptifyRecorder`, loops, and plays at the chosen rate in a
      browser and a chat app; cancel mid-way leaves no file; a still stretch
      stays a single long frame.
- [ ] Drafts reopen after the app is killed (persisted document permissions).
- [ ] Coming back: switch between Record, Library and Settings quickly
      after a long recording — "Last recording" shows its details at once
      the second time; the Library never shows
      "No recordings" when there are some; rename or delete a recording
      and its details and thumbnail follow; grant the read permission and
      older recordings appear without leaving the page.
- [ ] Editor drags: with the mixer open, turn a knob of the 10-band EQ and
      drag a fader — smooth, and the other knobs and strips still follow
      presets, reset and undo; drag brightness with a long timeline on
      screen; trim a clip and its thumbnails follow.
- [ ] Trim: drag both ends of a video clip, an audio piece and a picture-in-
      picture layer, quickly and slowly, while playing and paused, with and
      without mixer effects — the app stays up; the preview catches up when
      the finger pauses or lifts.
- [ ] Mixer effects: Resonator, Shaper (Mirror), Ladder (Sat off, high cutoff,
      resonance 100) never silence a bus or hang an export; Pitch Shifter up
      sounds higher; Reverser plays backwards; Tape Stop slows to a stop.
      Limiter on a loud master: no click as it clamps, level never over its
      ceiling; a limiter, and any effect at 2×/4×, at 50 % wet sounds like
      the effect, not hollow or phasey; Trance Gate's BPM knob changes the
      speed and Length 32 keeps gating; Stereo at its defaults does not
      change the level; a project saved before this (Bitcrush, Reverser,
      Flanger, Trance Gate in its chain) opens and sounds as it did, apart
      from Flanger's Stereo now meaning a percentage.
- [ ] Look: the accent follows the wallpaper (Android 12+); the top bar,
      export sheet, segmented control and dock are glass that bends and
      frosts what is under it (Android 13+), a plain surface on 10–12;
      every export setting still reachable (More); Save exports. The app's
      dock, the Library switch and the cards on all three pages are glass;
      lists scroll smoothly with many glass cards on screen.
- [ ] Crash report: after a crash (or a freeze), Settings shows *Last crash*
      and *Share report* sends it.
- [ ] Setup off the main thread: start from the app, the floating button
      (countdown 0 and 3, "hide while recording" on and off), the tile and
      the notification on Android 10, 13 and 14+; cancel during the countdown
      and right after it — no stray recording, button back on screen.
- [ ] Storage: fill the phone to ~250 MB free and record — it stops and saves
      with "Storage almost full", and the file plays.
- [ ] Audio clock: an hour-long recording with a game, and one with the CPU
      busy (exporting meanwhile): A/V sync at the end; logcat
      `ScreenRecorder` "audio behind the clock" only after a real stall.
- [ ] Edit-ready: record with it on, open the recording *from the Library* —
      stems and markers are there; delete the recording — its
      `capture-sessions/m<id>` folder goes; kill the app mid-recording,
      reopen — no pending file left in `Movies/TryptifyRecorder`.
- [ ] Floating button while recording a still screen: the file's frame rate
      stays low (a media-info app), and the ring pulses.
- [ ] Android 10: delete and rename a recording from a previous install
      (consent dialog, then it happens).
- [ ] Bundle: export and cancel mid-way — no partial `.zip` left; import a
      bundle zipped with a `media/` folder entry.
- [ ] Backup: `adb shell bmgr backupnow` then restore — settings and drafts
      come back; stems, bundles, music and the crash report do not.
- [ ] Song + picture: add a portrait phone photo (taken sideways, with an
      EXIF rotation) — upright in the timeline, preview and export; add a
      song — the picture stretches to the song's end; export at Source, 30
      and 60 fps — the file lasts as long as the song at that rate; a PNG
      and a WebP; a picture between two videos with the mixer on (sound
      stays in step after it); a GIF of a picture with a visualizer.
- [ ] Visualizer: each preset over a song — the spectrum moves in time with
      the music in the preview and the export alike (compare one frame);
      bass bounces, highs do not; a seek or a scrub shows the right shape at
      once; smoothing changes how fast bands fall; frequency range narrows
      what the line shows; drag and pinch on the preview move and size it,
      each one undo step; a 30 fps and a 120 fps export of the same song look
      the same at the same moment; a 4K 60 fps export of a long song keeps up
      (logcat for dropped frames); with grain on, grain lies over the line;
      a title stays still while the picture bounces; the preview plays at
      once and the spectrum appears when the song has been measured; an HDR
      video under a visualizer.
- [ ] Lyrics: import an LRC (with a [offset:] and a break stamp), an
      enhanced LRC, an SRT, a VTT with karaoke stamps, an Apple Music TTML,
      an ASS with \k karaoke, a Vizzy JSON and a UTF-16 file — each reads;
      a video file picked by mistake is refused. Lines: tap a line while
      playing — it plays from there; type, split at the cursor, join, nudge
      — each one undo step; long lines wrap and stay inside the frame in
      portrait and landscape. Sync: tap along a whole song without looking
      at the screen (the haptic tick), undo a tap, a break, hold mode; pause —
      the lyrics show at the new times. Style: every animation, karaoke
      with and without word times, glow at full reach not cut off, the next
      line under a two-line lyric; preview and export alike; export each
      format and read it in another app.
- [ ] Lyrics by AI: download Base (progress, cancel half-way — nothing left
      in `whisper-models/`), then transcribe a song in English and one in
      Japanese with the language on Detect: lines land with word times,
      karaoke is switched on and each word lights as it is sung — after an
      instrumental break too, and on a held note (late by how much?); no
      "Thank you for watching" or [Music];
      cancel while listening stops within a second or two; the time it takes
      for a 3-minute song on Tiny, Base and Small (logcat), and the memory
      (the alignment heads turn flash attention off);
      Large v3 Turbo on a phone with 8 GB or more; a model file picked from
      the phone, and a wrong file refused; airplane mode — a downloaded
      model still works; a release build (R8) transcribes as the debug does.
      Sync with AI: paste a song's lyrics (from its booklet or a lyrics
      site), sync — every line and word lands on the singing, karaoke follows
      it, the text stays exactly as pasted (punctuation, capitals); with a
      Japanese song; with the wrong language chosen — the doubtful warning;
      tap-sync a few lines, then Sync with AI from the Sync tab — the taps are
      saved first and then retimed.
- [ ] TalkBack: the export sheet's stepped sliders (Resolution, Frame rate,
      Quality) read their value and move a step with a swipe up or down;
      a timeline clip reads its name and length and "double tap to select";
      the Record screen's share button reads "Share".

**Look.** Material You: on Android 12+ the accent and its tones come from the
wallpaper (`dynamicDarkColorScheme`), on a near-black ground kept for video;
below 12 a fixed amber. Floating surfaces are Tryptify's liquid glass,
ported as `ui/glass` (see its header for which files and what was left out):
on Android 13+ an AGSL slab that builds bevel, refraction and rim from the
pane's shape over a live lens or Haze frost of what is behind it, and a
Material surface below 13 or wherever the shader will not compile. The
editor follows the owner's reference layout: Cancel / format / Save across
the top, the export sheet as a glass pane (stepped Resolution, Frame rate and
Quality sliders with the estimated file size), the transport, a tool row, and
a glass dock whose tabs (Edit, Audio, Text, Adjust, Filter, Frame) pick the
tools. The rest of the app is the same material: the
three pages sit under a floating glass dock (Record, Library, Settings), the
Library's Recordings/Drafts switch is the glass segmented control, and the
cards in every page — the Record screen's, each recording and draft, each
Settings section — are glass laid in the page (`GlassCard`: the slab alone,
no backdrop, as Tryptify's cards in its lists are). The editor's preview draws into a TextureView, not a SurfaceView: a
SurfaceView shows video through a hole cut in the window, and the glass, which
copies what is behind it, copied the hole — the video came through the export
sheet sharp. The export sheet is also *frosted* (Tryptify's option: the full
backdrop blur and a dark tint instead of the clear live lens), because it sits
over moving video. Glass panes are drawn *beside* the content they frost, never inside
it; a pane inside its own backdrop paints a flat slab. Tool sheets sit in the
page and are Material surfaces for that reason. Nothing of the glass has been
seen on a phone yet; the shaders are byte-for-byte Tryptify's.

**Crash reports.** `CrashLog` keeps the last crash in the app's private
storage: a Kotlin crash with its stack trace as it happens, and a native crash
or a freeze ("not responding", with every thread's stack) read back from
Android's exit history on the next start (Android 11+). Settings shows it under
*Last crash* with *Share report*. Nothing is sent anywhere unless the user
shares it.

**Preview rebuilds.** A slider drag changes the project many times a second;
the preview is rebuilt only once the drag pauses (450 ms) or ends, not on
every step, since each rebuild replaces decoders, video graph and mixer. A
rebuild that fails drops the player instead of leaving it half set up, and
every call into the player from the screen is guarded.

**What playback redraws.** The playhead changes 30 times a second while
playing, and the mixer's meters as often. Neither is read where the editor is
composed: the playhead goes down as a function, read only by the time, the
step buttons' enabled state (derived, so they change only at the ends), the
timeline's scroll effect, the mixer's seek row and the few tool panels that
show it (each in a scope of its own); buttons that act at the playhead read
it when tapped. The meters are read in their own drawing. The timeline ruler
draws only the marks on screen, measured against a fixed width so the text
measurer's cache serves them; a long project used to measure ~850 labels per
redraw. Nothing here has been profiled on a phone.

**What a drag redraws.** A slider or knob drag makes a new project many
times a second, and whatever is handed the project, or something made from
it, is redone each time. So: the timeline takes the lists it draws, not the
project — a look, grain, canvas or mixer drag leaves those lists the very
same objects (`TimelineTest` holds the model to that) and the timeline is
skipped; clips are keyed, and each thumbnail is a composable of its own,
loaded per quarter second as `Thumbnails.frame` rounds, so it is left alone
unless its own picture changes. An effect card's colour scheme is one
object for good: Material hands a scheme down as a static value, and one
made afresh on each recomposition redid everything in the card — all 51
knobs of the 10-band EQ for a turn of one. Its callbacks hold the effect's
id, not the effect, which is a new object on every step. Parameter lists
are built once per effect type. The mixer's strips are each given a mix
that stays the same object while its values do, and each meter redraws in a
layer of its own. Trim, Text and Position read the playhead when a button
is tapped; they used to be handed it, and were redone 30 times a second
while playing. Reasoned from the code, not profiled.

**Read once, kept.** File details walk every sample of each track — seconds
of disk on a long recording. They were read again each time the Record page
or a Details sheet came back on screen, and a read left half-way ran to its
end and was thrown away. `KeyedOnce` (pure) loads once per key however many
ask, in the app's scope rather than the asking screen's, and keeps the last
32; the key is the file's address, size and time of last write, so a file
written again is read again. The Library's list is likewise kept
(`RecordingsRepository.recordings`): the screen leaves on every tab switch,
and used to come back to an empty list — "No recordings" for a frame or
two — with a new observer and a new query. It comes back to the list it
left; the observer goes five seconds after the last watcher. Library
thumbnails already in memory show from the first frame, and at most four
load at a time, so a fling no longer starts a load per row passed. The
Record page's timer ticks on the second and not at all while the app is
behind another, as it is for most of a recording.

**Cancelling an export** stops it and discards the file up to the moment the
finished file starts being published to the gallery (`PublishGate`). From
then on the file is there to stay, so a cancel is ignored and the export
reports done; it used to report nothing while the file stayed. The export's
composition is built off the main thread, like the preview's.

Known limits: exports run in-app (the screen is kept on while one runs) rather
than in a background service; preview of a very long project at high zoom is
capped to keep the timeline under Compose's layout size limit; "show touches"
cannot be enabled by a regular app.
