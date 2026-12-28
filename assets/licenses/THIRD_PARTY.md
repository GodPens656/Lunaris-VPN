# Third-party components

Lunaris VPN source code is GPL-3.0-or-later. The complete license is in `LICENSE`.
The name Lunaris VPN does not imply affiliation with sing-box or SagerNet.

| Component | License / source |
| --- | --- |
| sing-box 1.14.11, Windows executable | GPL-3.0-or-later; upstream additionally prohibits implying association without consent. Original notice preserved in assets/licenses/sing-box-LICENSE. [Source at the matching tag](https://github.com/SagerNet/sing-box/tree/v1.14.11), commit dd41fd809165ededc39f55d8017713cc7a223b30 |
| Xray-core 26.12.22, Windows and Android executables | MPL-2.0; official [release](https://github.com/XTLS/Xray-core/releases/tag/v26.12.22), [matching source](https://github.com/XTLS/Xray-core/tree/v26.12.22). Original LICENSE preserved in assets/licenses/xray-LICENSE. Archive and executable SHA-256 values pinned in scripts/fetch_core.py; Android executes the upstream binary as libxray.so in a separate OS process |
| Mihomo 1.19.36, Windows and Android executables | GPL-3.0; official [release](https://github.com/MetaCubeX/mihomo/releases/tag/v1.19.36), [matching source](https://github.com/MetaCubeX/mihomo/tree/v1.19.36). Original LICENSE preserved in assets/licenses/mihomo-LICENSE. Archive, executable and license SHA-256 values pinned in scripts/fetch_core.py; The legacy Android extension uses libmihomo.so |
| FlClashCore, Windows and Android | GPL-3.0. Lunaris builds the [FlClash 0.9.5 adapter](https://github.com/concord-net/FlClash/tree/deba70d80d2af509171f9c6465de9d14719f0399/core) with [Mihomo 1.19.36](https://github.com/MetaCubeX/mihomo/tree/v1.19.36) and the [FlClash platform changes](https://github.com/chen08209/Clash.Meta/tree/fea29264f541cba170bb8b7dda84697aa1dbcc3b) relative to [Mihomo 1.19.34](https://github.com/MetaCubeX/mihomo/tree/v1.19.34). See `scripts/build_flclash_android.py` for the pinned merge and Android JNI bridge. |
| Wintun, Windows Xray TUN | [WireGuard Wintun](https://www.wintun.net/), redistributed unmodified from the pinned Xray Windows archive under the Prebuilt Binaries License in `wintun-LICENSE`. |
| zapret 2, Windows x64 | Strategies and runtime assets from the pinned [Flowseal 2.0.0 release](https://github.com/Flowseal/zapret-discord-youtube/releases/tag/2.0.0). [Flowseal source](https://github.com/Flowseal/zapret-discord-youtube/tree/2.0.0) and [zapret2 winws2 1.0.7 source](https://github.com/bol-van/zapret2/tree/038c97e5819df10f8e8c22a2f1fffe57f2f7379b) are MIT-licensed. The release includes [WinDivert 2.2](https://github.com/basil00/WinDivert/tree/v2.2.2) (LGPL-3.0 or GPL-2.0) and [Cygwin 3.4.10](https://cygwin.com/licensing.html) (LGPL-3.0-or-later, [source repository](https://cygwin.com/git/newlib-cygwin.git)). See `../core/zapret2/licenses` for license texts, including LGPL-3.0 in `WinDivert-LICENSE`. |
| Android libbox.aar | sing-box-derived native library, GPL-3.0-or-later obligations apply. **Third-party prebuilt binary**, [release](https://github.com/singbox-android/libbox/releases/tag/1.14.10), [publisher repository](https://github.com/singbox-android/libbox). Reproducibility and exact correspondence to upstream have not been established. Pinned asset checksum is in README and fetch_core.py |
| libcronet.dll in the official Windows archive | Chromium/Cronet, BSD and included dependency licenses; [Chromium source](https://chromium.googlesource.com/chromium/src/). Retained as a companion of the upstream archive. The supported Go TLS/QUIC paths were tested without invoking a Cronet transport |
| Flet 1.0.3 (legacy tests only; not in 0.6.0 binaries) | Apache-2.0; [source](https://github.com/flet-dev/flet/tree/v1.0.3) |
| Twemoji 14.0.2 country flags | Graphics by Twitter, Inc and other contributors, CC-BY-4.0, [matching source](https://github.com/twitter/twemoji/tree/v14.0.2). Compose uses rasterized copies of the original SVG flags in a PNG atlas. The license is included with the flags and in assets/licenses/twemoji-LICENSE-GRAPHICS. |
| Flutter engine/framework (legacy builds only) | BSD-3-Clause and dependency notices; [source](https://github.com/flutter/flutter). Flutter build bundles its generated NOTICES |
| Tauri 2 / Wry / Tao | MIT or Apache-2.0; [Tauri source](https://github.com/tauri-apps/tauri). Versions and transitive dependencies pinned in app/src-tauri/Cargo.lock |
| Chaquopy 17.0.0, Android Python runtime | MIT; [source](https://github.com/chaquo/chaquopy). Android cryptography 42.0.8 wheel is used only by the QUIC latency probe; Windows cryptography is 46.0.3 |
| dayplanner | Architecture reference only: [MixiYT/dayplanner](https://github.com/MixiYT/dayplanner), Apache-2.0. No planner logic, artwork or source files are bundled |
| CPython | Python Software Foundation license, including bundled dependency notices; [source](https://github.com/python/cpython), [Android runtime](https://github.com/chaquo/chaquopy) |
| HTTPX/httpcore/h11/certifi/idna/anyio/sniffio/socksio | Their own MIT/BSD/MPL and other package license notices, retained by packaging where provided. [HTTPX](https://github.com/encode/httpx/tree/0.28.1); certifi's Mozilla CA bundle is MPL-2.0 |
| Kotlin / kotlinx.coroutines | Apache-2.0; [Kotlin](https://github.com/JetBrains/kotlin), [coroutines](https://github.com/Kotlin/kotlinx.coroutines) |
| Dart JNI support (legacy builds only) | BSD-3-Clause; [dart-lang/native](https://github.com/dart-lang/native) |
| cryptography (Windows 46.0.3, Android 42.0.8) | Apache-2.0 or BSD-3-Clause; used by the QUIC latency probe; TLS for VPN traffic is implemented by the selected native core |
| pytest, pytest-asyncio (development only) | MIT; test tools, excluded from production |

Before distributing a binary to other people, provide the corresponding source
and required notices for the included GPL components, including their build
inputs/modifications. The third-party Android release provides a download, but
we have not verified a reproducible mapping to an exact source/build. The
upstream CI workflow offers a route to build from a fixed official commit; it
has not yet been executed. Do not describe that CI route or the downloaded AAR
as a verified official Android release.

This table records the direct components and their provenance; it is not a
complete license audit of every transitive dependency. Python package licenses
are retained where provided by the packager. Keep the full
portable Windows folder, these project notices and the matching source when
sharing a development build.

## Optional Concord runtime (not bundled)

The optional Windows x64 runtime is downloaded directly from the [Concord v0.1.1+3 release](https://github.com/concord-net/concord/releases/tag/v0.1.1%2B3) only on explicit installation. Android extracts only the matching Concord native core from the [official FlClash v0.9.7 release](https://github.com/concord-net/FlClash/releases/tag/v0.9.7); FlClash itself is not installed. These third-party runtime binaries are not shipped or republished in the Lunaris base installers.

[Concord source and license](https://github.com/concord-net/concord/tree/v0.1.1%2B3) · [Concord third-party notices](https://github.com/concord-net/concord/blob/v0.1.1%2B3/THIRD_PARTY_NOTICES.md) · [FlClash source and license](https://github.com/concord-net/FlClash/tree/v0.9.7).
