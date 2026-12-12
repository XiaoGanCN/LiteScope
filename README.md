# LiteScope

Android playback-audio inspector that taps system audio via `AudioPlaybackCapture` (never the microphone) and renders five floating analysis instruments on top of any app.

## Instruments

| Tool | Description |
|---|---|
| **Spectrum** | Real-time FFT with peak hold, pink tilt, continuous linear↔log axis, pinch zoom, and draggable/lockable measurement cursors with musical note readout |
| **Waterfall** | Peak-preserving scrolling spectrogram (2–300 s history) with adaptive time gutter, live recolouring, and optional link to Spectrum zoom/cursors |
| **Wave** | Oscilloscope with auto/normal/free trigger, time-base zoom (0.02–200 ms/div), gain, AC/DC coupling, tap-to-freeze, and overlay / split / summed stereo modes |
| **Vector** | Lissajous and 45° M/S goniometer with frame-rate-independent phosphor persistence, correlation, stereo width, and balance |
| **Meters** | Peak / RMS / hold bars, per-channel latching clip indicators, unified dBFS value pills (under or on bars), dB scale, loudness block, and correlation meter (split L/R, combined L+R, or both) |

All five tools can be toggled independently from the **notification control panel**, the **app**, or the **Quick Settings tile** (which starts capture and shows floating panels directly over your current app). Each window is draggable, resizable, magnetically snappable on all four sides, click-through lockable, and includes its own floating quick-settings panel. Everything can also be previewed inside the app and tested offline with the built-in signal generator (`1 kHz`, sweep, dual tone, pink/white noise).

---

## First Run

1. Grant **Microphone** (platform requirement for `AudioPlaybackCapture`; the mic is never opened), **Display over other apps**, and **Notifications**.
2. Tap **Start capture** (or tap the **LiteScope Quick Settings tile** from any app) and accept the system screen-capture consent dialog.
3. Toggle tools from the app, the notification panel (blank areas are inert; use the gear icon to open settings), or the Quick Settings tile.

### Platform Limitations
- Apps opting out of capture (`ALLOW_CAPTURE_BY_NONE`), DRM-protected streams, and voice calls cannot be captured by design.
- Capture sample rate is negotiated with the device and falls back to the native output rate; the effective rate is always shown.
- Android requires fresh `MediaProjection` consent after each capture stop or reboot.

---

## Gestures

| Surface | Gesture | Action |
|---|---|---|
| **Spectrum** | Pinch / drag / double tap | Zoom / pan / reset frequency window |
| **Spectrum** | Tap / drag / long press | Add or remove cursor / move cursor / lock cursor (or clear peak hold on empty space) |
| **Waterfall** | Pinch / drag / double tap | Zoom / pan / reset (synced with Spectrum when linked) |
| **Waterfall** | Tap / long press | Freeze / clear history |
| **Wave** | Pinch / horiz drag / vert drag | Time base / pan / gain |
| **Wave** | Tap / double tap / long press | Freeze / reset / cycle overlay → split → sum |
| **Vector** | Pinch / double tap | Gain / reset & clear phosphor |
| **Window** | Drag title bar / edges | Move (magnetic snapping) / resize |
| **Window** | Title-bar icons | Lock (click-through), link Spectrum↔Waterfall, reset, per-tool quick settings, close (collapses to a pop-out button below 220 dp) |

Unlock click-through windows in **Overlay windows → Touch lock** or via **Reset layout** in the notification.

---

## Architecture

```
MediaProjection consent (MainActivity or translucent CaptureConsentActivity)
        │
        ▼
ScopeService (foreground, type=mediaProjection)
        │  AudioPlaybackCaptureConfiguration (USAGE_MEDIA | GAME | UNKNOWN)
        ▼
AudioCaptureEngine (~10 ms chunks) ──► AudioBus (6 s stereo ring)
        │                                  ├─► WaveformView & VectorScopeView
        │                                  └─► SpectrumAnalyzer thread
        │                                        down-mix → 63-tap symmetric FIR decimation → FFT → dBFS
        │                                        ├─► SpectrumView (AtomicReference<SpectrumFrame>)
        │                                        └─► WaterfallBuffer (immutable audio-time dB buckets)
        ├─► WavRecorder (pooled PCM16 → Music/LiteScope via MediaStore)
        └─► OverlayManager ──► ToolWindow × N (TYPE_APPLICATION_OVERLAY)
```

Key design details:
- **True dBFS & honest decimation**: FFT magnitudes are normalised by `N/2 × coherent gain`; reduced analysis sample rates use a 63-tap linear-phase windowed-sinc FIR filter before decimation.
- **Peak-preserving, bounded waterfall**: Raw unaveraged/untilted dB bins are stored in fixed audio-time buckets (capped at 4M floats). Palette and dB-range changes recolour the full retained history; unchanged frames skip GPU bitmap uploads.
- **8×8 theme system**: Eight accents × eight dark/light backgrounds applied consistently across scopes, Material 3 settings, floating chrome, and the notification panel. Window opacity fades only the scope backdrop while keeping traces and readouts crisp.

---

## Building & Testing

Requirements: JDK 17 or 21, Android SDK platform 35 / build-tools 35.

```bash
echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties

./gradlew :app:assembleDebug       # -> app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testDebugUnitTest   # 76 unit & Robolectric tests (DSP, AudioBus, Waterfall, Snapper, Views, Service)
./gradlew :app:lintDebug           # 0 errors
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

---

## Project Layout

```
app/src/main/java/com/litescope/
├── audio/      AudioCaptureEngine, SpectrumAnalyzer, LevelMeter, WavRecorder, SignalGenerator
├── core/       Prefs, AudioBus, ScopeHub, FreqAxis, WaterfallBuffer, CursorStore, Tool
├── dsp/        Fft, Windows, Decimator, Colormaps, Notes, Frames
├── overlay/    OverlayManager, ToolWindow, QuickSettingsPanel, WindowSnapper, SnapRect
├── service/    ScopeService, NotificationFactory, ScopeTileService
├── ui/         MainActivity, CaptureConsentActivity, SettingsScreen, RangeSlider, Ui
└── view/       ScopeView, ScopeTheme, SpectrumView, WaterfallView, WaveformView, VectorScopeView, MeterView
app/src/test/java/com/litescope/
└── audio/, core/, dsp/, overlay/, service/, view/
```
