# TrypT-Recorder

**Tryptify Recorder** — an Android screen recorder with a floating record
button, and a video editor that can separate sound from picture.

Android 10 or newer.

## Recording

- **Floating record button** over every app: tap to record, tap again for
  pause and stop, long-press to open the app or hide it, drag it anywhere.
  It can hide itself while recording so it stays out of the video.
- Also from the app, a Quick Settings tile, or the notification.
- **Up to 165 fps**, capped by the screen's fastest refresh rate; resolution
  from native down to 480p; three quality levels. If a phone's encoder cannot
  manage a setting, the recorder lowers resolution first (to 720p), then frame
  rate, instead of failing.
- **H.264, H.265 or AV1**. H.265 and AV1 make a smaller file at the same
  quality. Settings offers the ones the phone has a hardware encoder for (AV1
  also needs Android 14); a recording the phone cannot make in its codec is
  made in the next one down, and the "saved" notification says so.
- **48 kHz stereo AAC at 320 kbps**: device audio (captured digitally, no room
  noise), microphone (stereo where the phone has the microphones), both mixed,
  or none.
- Pause and resume, countdown. Saved to `Movies/TryptifyRecorder`.
- **File details** read back from each video: codec, profile and level,
  resolution, frame rate, video and audio bitrate, sample rate, channels.

## Editing

- Split, trim, speed (0.25×–4×, pitch kept), volume up to 200 %, mute,
  duplicate, reorder.
- **Detach audio**: a clip's sound becomes its own piece on an audio track, to
  move, trim, split, fade or delete independently; *Restore audio* puts it back.
- Export as video, **video without sound**, **sound only** (M4A), or a
  looping **GIF** (320–640p, 10–25 fps, with every edit in it) — plus a
  one-tap *Extract audio* in the library. Videos export in H.264, H.265 or
  AV1, starting in the codec recordings are made in.
- **Crop by touch**: drag the corners, edges or the whole box on the picture,
  any size and shape, or held to 1:1, 4:5, 9:16, 16:9, 4:3 or 3:4.
- **Film grain** with professional controls: film-format presets, amount,
  size, sharpness, texture, shadow/midtone/highlight response, colour grain
  and per-channel strength, grain motion (every frame, 24/12 fps, still), and
  a grain-only view.
- Music tracks, titles, aspect ratio, rotate, flip, filters, brightness,
  contrast, saturation, fades. Undo/redo; drafts save themselves.
- **Mixer** with Dialogue, Device, Music, SFX and Master buses, live peak
  meters and 36 native Tryptify effects with editable FX chains. Mixer settings
  apply to preview and export.

## Build

```
./gradlew :recorder:testDebugUnitTest :recorder:lintDebug :recorder:assembleDebug
./gradlew :recorder:assembleRelease
```

Needs the Android SDK (platform 36, build-tools 36.0.0), NDK 28.2.13676358,
CMake 3.22.1 and JDK 17+.
Release signing reads `recorder/keystore.properties`, which is never committed;
see `recorder/keystore.properties.example`.

## More

[`docs/recorder.md`](docs/recorder.md) — how it works and why, and what still
needs checking on a real device. [`AGENTS.md`](AGENTS.md) — rules for anyone,
human or tool, committing here.
