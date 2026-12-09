# RMX

A native Xbox **Remote Play** client for Android TV, tuned for the NVIDIA SHIELD.

RMX streams from your own Xbox console. It does not do Xbox Cloud Gaming (xCloud).

## Why native

Web-based players (xbox.com in a WebView, Better xCloud's Android app) decode the WebRTC
stream inside Chromium, so you can't control which decoder is used, and the rendering goes
through the web compositor. RMX uses a WebView only to sign in on Microsoft's own pages.
Everything after that is native:

- **Video:** libwebrtc with a hardware-first decoder factory. On SHIELD the stream decodes on
  `OMX.Nvidia.h264.decode`, and RMX advertises H.264 High and Main profiles. Stock libwebrtc
  offers only Constrained Baseline on Tegra.
- **Rendering:** MediaCodec decodes straight onto the `SurfaceView` (as Moonlight does), and
  each frame is released for the next display refresh. When newer frames are already decoded,
  or the display is holding the decoder's buffers after a stall, older frames are skipped so a
  backlog can't build up. libwebrtc's own path (decode into a texture, then a GL thread draws
  it) is kept as the "WebRTC renderer" setting, for comparison.
- **TV output:** by default the SHIELD switches to 1080p 60 Hz while streaming ("TV mode"). Its
  UI already runs at 1080p, so the 1440p stream is scaled down, never up, and NVIDIA's AI
  upscaler (which on the 2019 SHIELD handles video up to 63 fps) never runs; the TV scales to its
  panel. With AI upscaling on, a frame took a median 35.8 ms from release to screen at 4K 60 Hz
  and 26.8 ms at 1080p. NVIDIA's own "no upscaling while streaming" option only applies to its
  GeForce NOW app (the check is hard-coded to its package). "60 Hz while streaming" keeps the
  current resolution instead.
- **Input:** read straight from Android's gamepad events (or RMX's own Xbox Wireless Adapter
  driver, below) without the usual per-refresh batching
  of stick and trigger motion, and without the keyboard app (IME) in the path. Every button
  change is sent the moment it happens from a dedicated thread, together with the per-frame
  telemetry the console expects; stick-only updates at most every 2 ms.
- **Latency:** decoders are configured real-time (`KEY_LOW_LATENCY` where supported,
  `KEY_PRIORITY` 0).
- **TV game mode:** RMX declares `android:appCategory="game"`. On SHIELD, NVIDIA's system adds
  newly installed games to its game-mode list (`settings get system allm_enable_apps`) and
  switches the TV to game mode (HDMI ALLM) while they're in front. Android's own API reports
  ALLM as unsupported there, so this list is the only way in. It happens on a fresh install
  only; for an existing install, append `io.github.guitar24t.rmx` to that setting with
  `adb shell settings put system allm_enable_apps "<current list>,io.github.guitar24t.rmx"`.

### Buffering

libwebrtc normally holds each video frame behind its jitter estimate, a decode-time margin and
a fixed 10 ms render delay, and also delays video to line up with audio. RMX forces its playout
delay to zero (`WebRTC-ForcePlayoutDelay`) and gives video its own sync group, so frames are
decoded as soon as they're complete.

Any smoothing buffer is RMX's own, sized from measurements (`stream/PlayoutBuffer.kt`). For
every frame it measures how late it arrived compared with the fastest frame of the last ~4 s.
That lateness is measured against the console's capture timestamp, so it includes the console's
encode time and packet pacing as well as any network jitter.

- **Buffer: auto** holds frames to the 95th percentile of that lateness (capped at
  20 ms; longer holds starved Tegra's decoder of output buffers), so frame pacing stays even.
- **Buffer: none** (default) always shows frames immediately: lowest latency, occasional uneven
  frames.

Both modes show the measured jitter in the stats overlay. Over wired Ethernet with a 1 ms
round trip and no loss, arrival jitter still measured 12–17 ms p95. It comes from the console,
not the network, so Auto settles around 12–17 ms there.

Measured on a SHIELD TV (2019) over Ethernet: Remote Play sends 2560×1440 at 59.94 fps in
H.264 Main profile at about 26 Mb/s. A frame is decoded about 3 ms after it's complete
(MediaCodec hands it back after ~1.5 ms; the buffer is ready ~3 ms after release), frame
assembly in libwebrtc takes about 5 ms, and the network round trip is 1–4 ms. Controller stick
events reach RMX about 2–3 ms after the kernel sees them, and buttons about 6 ms. Accessibility
services that filter key events (button remappers) add about 2 ms to each button press, with
occasional presses of 10–17 ms.

The largest remaining delay is the SHIELD's display path. Android hands the video to the display
hardware as an overlay, but NVIDIA's driver composites it through the GPU into a scratch buffer
when the output is HDR (it offers only HDR10 modes on this TV), so most frames reach the screen
two refreshes after release (median 26.8 ms at 1080p, per `dumpsys SurfaceFlinger --latency`).

## Xbox Wireless Adapter

RMX has its own driver for Microsoft's USB Xbox Wireless Adapter (`045e:02e6`, `02fe`, `02f9`,
`091e`), which Android on the SHIELD doesn't support. It's a Kotlin port of the parts of
[xone](https://github.com/dlundqvist/xone) a gamepad needs, running on Android's USB host API
(`app/src/main/java/io/github/guitar24t/rmx/xbox/`):

- **Firmware:** on first use RMX downloads Microsoft's driver package from the Windows Update
  catalog, unpacks the adapter firmware itself (CAB with LZX, `xbox/firmware/`), checks its
  SHA-256 and caches it. The firmware is never part of RMX.
- **Adapter:** loads the firmware onto the adapter's MediaTek MT76 chip, starts the radio, picks
  a channel, and handles pairing and controller association (`xbox/transport/`).
- **Controllers:** the Gaming Input Protocol (GIP): identification, input, guide button, rumble
  and battery level (`xbox/gip/`). No audio and no authentication (gamepads don't need it).

Plugging the adapter in offers RMX (accept the USB prompt). To pair, press **Pair controller**
on RMX's main screen or the adapter's button, then hold the controller's pair button until its
logo flashes quickly; paired controllers reconnect on their own afterwards. The controllers
work while RMX is open: in a stream they go to the console; on RMX's screens and dialogs the
D-pad or left stick moves, **A** selects and **B** goes back. Other apps can't see them (Android
doesn't let apps add system-wide input devices).

## Controls

- **Back on the remote:** stream menu (stats, keyframe, disconnect).
- **Hold Back on a controller, or press LB+RB+View+Menu together:** the same menu.
- On SHIELD, disable `com.nvidia.shieldtech.hooks` so the View and Xbox buttons reach apps
  unmapped: `adb shell pm disable-user --user 0 com.nvidia.shieldtech.hooks`, then reboot.

## Layout

| Path | What |
| --- | --- |
| `auth/LoginActivity.kt` | xbox.com sign-in in a WebView; captures the `gssv.xboxlive.com` token from localStorage |
| `xhome/XHomeApi.kt` | xHome REST: login, console list, session lifecycle, SDP/ICE exchange |
| `stream/` | WebRTC session, data channels, decoder factory, gamepad capture/encoding |
| `ui/DiagnosticsActivity.kt` | Lists hardware decoders, display modes and the codecs the WebRTC stack advertises |

## Build and install

```sh
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
./gradlew :app:assembleDebug
adb connect <shield-ip>:5555
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Debug builds can start a stream over adb (first console in the list). These extras override
the settings (and persist) for A/B tests: `ll`, `gamemode`, `res` (`P720`, `P1080`, `P1080_HQ`),
`path` (`DIRECT`, `WEBRTC`) and `buffer` (`AUTO`, `OFF`).

```sh
adb shell am start -n io.github.guitar24t.rmx/.ui.MainActivity --ez autostart true --es path DIRECT --es buffer AUTO
adb logcat -s RmxStreamUi RmxDecoder RmxDirect RmxSession   # a stats line every 10 s
# End the stream cleanly (MainActivity is singleTask, so the stream screen closes and the
# session is ended on the service). `am force-stop` instead leaves the session open.
adb shell am start -n io.github.guitar24t.rmx/.ui.MainActivity
```

Each start logs how the previous session ended (`previous session: ended cleanly … / never
ended (app killed or crashed)`), the service's active-session list, and the result of every
end request. When the console sends no video, the session state and active-session list are
logged before RMX retries (`no-video diagnostics:`).

Diagnostics without the UI:

```sh
adb shell am start -n io.github.guitar24t.rmx/.ui.DiagnosticsActivity
adb logcat -s RmxDiag
```

## Credits

The xHome protocol details come from two MIT-licensed projects:
[Better xCloud](https://github.com/redphx/better-xcloud) by redphx and
[Greenlight](https://github.com/unknownskl/greenlight) by unknownskl. The Xbox Wireless Adapter
driver is ported from [xone](https://github.com/dlundqvist/xone) by Severin von Wnuck-Lipinski
and contributors (GPL-2.0-or-later). See `NOTICE`.

## License

RMX is free software under the GNU General Public License, version 3 or (at your option) any
later version. See `LICENSE`.
