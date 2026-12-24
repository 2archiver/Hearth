# Open-source acknowledgements

Hearth is built on the work of the following projects. Thank you to their maintainers and contributors.

| Project | Role in Hearth | License / reference |
| --- | --- | --- |
| [PhairPlay](https://github.com/mazer666/PhairPlay) | Original Android receiver base; frame safety and discovery reference. Upstream reviewed again at `558d05f` for 3.9 and 4.0; no performance changes found to bring over. 4.1 brings over the idea of `14f3cc6` (Back leaves the receiver running); no newer commits on 25 December 2026. | Preserve the inherited notices and source credits. |
| [AndroidX Media3](https://github.com/androidx/media) | Actual URL-video/HLS playback engine and data-source contracts | Apache-2.0; dependency is 1.11.1. |
| [UxPlay](https://github.com/FDH2/UxPlay) | AirPlay direct-video, FCUP and playlist transport research | GPL-3.0; reviewed source at `28ed70a9876fe3f5864479f4e0d07abe4678383a`; 4.0 compared the FCUP request against `5393cdc`. No source copied. |
| [android-airplay-server](https://github.com/jqssun/android-airplay-server) | Decoder backpressure/draining and sender compatibility research; 4.0 decoder operating-rate idea | GPL-3.0; reviewed source at `a46cca0a6a1274e9e33c0e750f0f1c1eb1d881ea`. Ideas only; no source copied. |
| [shield-airplay](https://github.com/ebreen/shield-airplay) | 3.9 decoder priority, low-latency decoder and URL buffering ideas | GPL-3.0; reviewed source at `9949f34` (unchanged for 4.0 and 4.1). 4.1 takes the idea of matching the TV to a cast video's frame rate, written fresh from Android's public display documentation. Ideas only; no source copied. |
| [moonlight-android](https://github.com/moonlight-stream/moonlight-android) | 4.0 Wi-Fi low-latency lock idea for streaming sessions | GPL-3.0; reviewed source at `b33c545`. Ideas only; implemented from Android's public WifiManager documentation. |
| [RPiPlay](https://github.com/FD-/RPiPlay) | Existing mirroring/protocol reference | GPL-3.0; see the project's own notices. |
| [OpenAirPlay specification](https://github.com/openairplay/airplay-spec) | HTTP video controls and reverse-event documentation | Documentation reference; consult the upstream license. |

The 2.6 changes are independent Kotlin implementations of protocol/data-source behavior and the
bounded drain/retry idea. This release does not vendor new GPL source files or change dependency
versions. Existing native-code notices and obligations remain applicable; this document does not
replace them or assert that all inherited components share Hearth's top-level license.

Additional primary references: [WebKit on Safari/AirPlay sources](https://webkit.org/blog/15036/how-to-use-media-source-extensions-with-airplay/),
[RFC 8216 HLS](https://www.rfc-editor.org/rfc/rfc8216), and
[Android MediaCodec](https://developer.android.com/reference/android/media/MediaCodec).
