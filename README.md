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
- **Rendering:** into a `SurfaceView` at the stream's resolution, scaled by the display hardware.
  While streaming, the TV output switches to exactly 60 Hz at its current resolution.
- **Input:** read straight from Android's gamepad events and sent on the stream's input channel,
  together with per-frame decode telemetry the console expects.
- **Latency:** decoders are configured real-time (`KEY_LOW_LATENCY` where supported,
  `KEY_PRIORITY` 0), and the stream window asks the TV for game mode (HDMI ALLM) where the
  output supports it.

Measured on a SHIELD TV (2019) over Ethernet: Remote Play sends 2560×1440 at 60 fps in H.264
Main profile at about 26 Mb/s. Decode takes about 1.5 ms, the jitter buffer is about 5 ms, and
network round trip is 1–4 ms.

The SHIELD doesn't report HDMI ALLM support, so set the TV's picture mode to Game yourself.
That's usually the biggest latency saving left.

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

Debug builds can start a stream over adb (first console in the list). `ll` and `gamemode`
override the latency settings, for A/B tests:

```sh
adb shell am start -n io.github.guitar24t.rmx/.ui.MainActivity --ez autostart true --ez ll true --ez gamemode true
adb logcat -s RmxStreamUi RmxDecoder   # a stats line every 10 s
```

Diagnostics without the UI:

```sh
adb shell am start -n io.github.guitar24t.rmx/.ui.DiagnosticsActivity
adb logcat -s RmxDiag
```

## Credits

The xHome protocol details come from two MIT-licensed projects:
[Better xCloud](https://github.com/redphx/better-xcloud) by redphx and
[Greenlight](https://github.com/unknownskl/greenlight) by unknownskl. See `NOTICE`.
