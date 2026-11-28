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
- **Rendering:** directly into a `SurfaceView`, with the TV switched to a 1080p 60 Hz output
  mode for the duration of the stream.
- **Input:** read straight from Android's gamepad events and sent on the stream's input channel.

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

Diagnostics without the UI:

```sh
adb shell am start -n io.github.guitar24t.rmx/.ui.DiagnosticsActivity
adb logcat -s RmxDiag
```

## Credits

The xHome protocol details come from two MIT-licensed projects:
[Better xCloud](https://github.com/redphx/better-xcloud) by redphx and
[Greenlight](https://github.com/unknownskl/greenlight) by unknownskl. See `NOTICE`.
