# SI Camera

A phone video camera that records at the highest quality the phone it's installed on can produce. It reads what the camera hardware offers when it starts, picks the best combination, and lets you change any part of it.

Two apps, one look (the Streaming Idiot SI family style):

| | iPhone / iPad (`ios/`) | Android (`android/`) |
|---|---|---|
| Built on | AVFoundation, `AVCaptureMovieFileOutput` | CameraX 1.5 `Recorder` |
| Resolution | Every format the lens has, up to 4K, and open gate (4:3 full sensor) where offered | Up to 4K (CameraX's highest quality) |
| Codecs | ProRes RAW, ProRes 422 HQ, ProRes 422, HEVC, H.264 | HEVC/H.264 (chosen by the phone), at about 3× the usual bitrate |
| Colour | Apple Log 2, Apple Log, 10-bit HDR (HLG / Dolby Vision), P3, SDR | HDR HLG, HDR10+, HDR10, Dolby Vision (10-bit), SDR |
| Frame rate | 24 to 60 automatically, up to 240 when you pick it | 24 to 60 |
| Sound | 24-bit 48 kHz uncompressed PCM, stereo on iOS 18+, or AAC 320 | AAC |
| Saves to | Photos (moved, not copied), Files, or a USB-C SSD folder | Movies › SI Camera |

## On screen

- **Exposure slider** (vertical, right edge) and **zoom slider** (horizontal, above the lenses) are always there. Double-tap either to reset.
- **EXP** chooses what the exposure slider drives:
  - *Auto*: brightness (exposure compensation).
  - *Native ISO*: the sensor stays at its base ISO, its cleanest, and the slider sets the shutter.
  - *180° shutter*: the shutter is fixed at 1/(2 × frame rate) for natural motion blur, and the slider sets ISO.
- **WB**: Auto, Lock, Daylight, Cloudy, Shade, Tungsten, Fluorescent, and on iPhone a custom Kelvin.
- **GUIDES**: centre mark, rule of thirds, safe areas (93% action, 90% title) and a level that turns green when the horizon is straight. Thin, translucent lines.
- Live readout of ISO, shutter and (iPhone) colour temperature; minutes left on the storage; audio meter; heat warning.

## Clips: trim and looks

Tap the clips button to open a recent recording.

- **Save trim**: drag the two handles, then save. The original frames are copied, not re-encoded, so there is no quality loss. On Android, and for HEVC on iPhone, the cut starts at the keyframe at or before the start handle.
- **Looks**: pick one and it plays live on the clip:
  1. **Crisp**: clear, punchy and colourful.
  2. **Film**: soft highlight roll-off, gentle warm mids and teal shadows, in the spirit of ARRI's K1S1 look.
  3. **Polaroid '80s**: faded blacks, dull warm highlights, cool shadows, muted colour with reds that still pop.
  
  *Natural* turns Apple Log into clean HDR without a look. Export bakes the look in and keeps HDR: 10-bit HLG HEVC, or ProRes 422 HQ on iPhone for editing. Recording itself always stays clean, so a look is never locked in.
- The looks are also written as `.cube` files (Files › SI Camera › LUTs on iPhone), for HLG and Apple Log footage, to use in Resolve, Premiere, Final Cut or LumaFusion.

The look maths lives in `ios/SICamera/Looks.swift` and, identically, in the Android shader in `android/.../LookEffect.kt`.

## How "Best" chooses

Everything left on **Best** is decided in this order:

1. **Most pixels** the lens offers in 16:9 (or 4:3 with Open gate on).
2. **Best colour** at that size: 10-bit HDR first, or Apple Log 2 / Apple Log when *Prefer Log* is on.
3. **Highest frame rate up to 60** at that size and colour.
4. **Best codec** the phone allows there: ProRes 422 HQ on iPhones that have ProRes, otherwise HEVC 10-bit at 0.3 bits per pixel per frame (about 150 Mb/s for 4K60, against roughly 50 Mb/s from the built-in camera app). ProRes RAW when you turn on *Allow ProRes RAW*.

On Android, phones often accept 4K HDR or 4K60 but not both at once, so the app tries those combinations in that order and keeps the first one the camera accepts.

The HUD shows what's actually recording (for example `4K · 60 · PRORES HQ · HDR`), minutes left on the storage at that data rate, an audio meter, and warnings when the phone gets hot. Tap to focus and expose, hold to lock both (and white balance on iPhone).

## Good to know

- **ProRes is big**: 4K60 ProRes 422 HQ is about 1.7 Gb/s, roughly 13 GB a minute. Most iPhones only allow 4K60 ProRes to an external USB-C SSD: plug it in, open settings, and choose *Record to an external drive or folder*.
- **Log footage looks flat** on screen until you grade it or apply Apple's Log LUT in your editor. That's expected.
- **Android limits**: CameraX tops out at 4K, so phones that shoot 8K in their own camera app still record 4K here. HDR needs Android 13 and a phone whose camera reports 10-bit support.

## Install

**iPhone**: GitHub Actions builds an unsigned IPA. Download **SI-Camera-iOS-unsigned-ipa** from the latest *SI Camera (iOS)* run and sign it with Sideloadly or AltStore (free Apple ID, 7 days), your Apple Developer account, or build from source in Xcode:

```bash
brew install xcodegen
cd ios && xcodegen generate && open SICamera.xcodeproj
```

Needs iOS 17 or newer. Apple Log needs iPhone 15 Pro or newer; Apple Log 2 and ProRes RAW need iPhone 17 Pro.

**Android**: download **SI-Camera-Android** from the latest *SI Camera (Android)* run, copy `SI-Camera.apk` to the phone and open it. Needs Android 10 or newer.

## Icon

`icon/` holds the SI emblem generator with SI Camera's glyph (a video camera with a record dot) and accent (hot pink `#ff5edb` to violet `#7b4dff`). `python3 icon/build_icons.py` rewrites the iOS and Android icons.
