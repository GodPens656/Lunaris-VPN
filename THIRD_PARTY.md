# Third-party components

Lunaris VPN source code is GPL-3.0-or-later. The complete license is in `LICENSE`.
The name Lunaris VPN does not imply affiliation with sing-box or SagerNet.

| Component | License / source |
| --- | --- |
| Monocraft Regular and SemiBold | Copyright © 2022 Idrees Hassan. [Source](https://github.com/IdreesInc/Monocraft/tree/e498bf70aeb25b4bdcff1e44d878fb2cb4f7c2a9) · [SIL Open Font License 1.1](app/compose/ui/src/commonMain/composeResources/files/monocraft-license.txt). Both files and the license are bundled with the Compose UI. |
| Rust backend dependencies | Exact versions in `app/backend/Cargo.lock` and `app/src-tauri/Cargo.lock`. Includes [Tokio](https://github.com/tokio-rs/tokio) (MIT), [Serde](https://github.com/serde-rs/serde) (MIT/Apache-2.0), [Reqwest](https://github.com/seanmonstar/reqwest) (MIT/Apache-2.0), [Rustls](https://github.com/rustls/rustls) (Apache-2.0/ISC/MIT), [ring](https://github.com/briansmith/ring) (ISC/MIT/OpenSSL notices), RustCrypto SHA-2/BLAKE2 (MIT/Apache-2.0), and platform support crates. TLS certificates remain verified for subscription and HTTPS requests; QUIC latency validates RFC 9001 Initial/Retry integrity. |
| sing-box 1.14.4, Windows executable | GPL-3.0-or-later; upstream additionally prohibits implying association without consent. Original notice preserved in assets/licenses/sing-box-LICENSE. [Source at the matching tag](https://github.com/SagerNet/sing-box/tree/v1.14.4), commit c005f35300ce76427dc285481ec5695f5b179cd2 |
| Xray-core 26.11.9, Windows and Android executables | MPL-2.0; official [release](https://github.com/XTLS/Xray-core/releases/tag/v26.11.9), [matching source](https://github.com/XTLS/Xray-core/tree/v26.11.9). Original LICENSE preserved in assets/licenses/xray-LICENSE. Archive and executable SHA-256 values pinned in scripts/fetch_core.py; Android executes the upstream binary as libxray.so in a separate OS process |
| Mihomo 1.19.34, Windows and Android executables | GPL-3.0; official [release](https://github.com/MetaCubeX/mihomo/releases/tag/v1.19.34), [matching source](https://github.com/MetaCubeX/mihomo/tree/v1.19.34). Original LICENSE preserved in assets/licenses/mihomo-LICENSE. Archive, executable and license SHA-256 values pinned in scripts/fetch_core.py; Android executes upstream binaries as libmihomo.so in a separate OS process |
| FlClashCore v0.9.4, Tauri Windows and Android | GPL-3.0. [FlClash source and build inputs](https://github.com/chen08209/FlClash/tree/89791d7c11978bf9b580ba71bffcb00506a17659) and [Mihomo fork](https://github.com/chen08209/Clash.Meta/tree/5b453f80dbcee6b3ecfb0415bcace24a48c88707). Windows extracts the core from the official FlClash portable archive. Android builds it with Lunaris's JNI bridge using `scripts/build_flclash_android.py`. The GPL text is in `assets/licenses/GPL-3.0-or-later.txt`. |
| qWDTT, Windows x64 and Android ARM64 | GPL-3.0. [Rawline's qWDTT carrier](https://github.com/ttrroyy/Rawline/tree/1b4277fda92a8364f17315f6651dd28392a90cfc/qwdtt) adapts the [qWDTT project core](https://github.com/SpaceNeuroX/proxy-turn-vk-android). The VK Teams guest provider, cache and RTP stream negotiation come from [qWDTT v1.5.1](https://github.com/SpaceNeuroX/proxy-turn-vk-android/tree/v1.5.1/go_client). `scripts/build_qwdtt.py` verifies both source archives against pinned SHA-256 digests and builds a separate executable with an authenticated loopback SOCKS5 bridge. The Android build omits Rawline's MRTT command dispatch. The script copies the carrier's original LICENSE into the runtime package. |
| Wintun, Windows Xray TUN | [WireGuard Wintun](https://www.wintun.net/), redistributed unmodified from the pinned Xray Windows archive under its Prebuilt Binaries License in `assets/licenses/wintun-LICENSE`. |
| zapret 2, Windows x64 | Strategies and runtime assets from the pinned [Flowseal 2.0.0 release](https://github.com/Flowseal/zapret-discord-youtube/releases/tag/2.0.0). [Flowseal source](https://github.com/Flowseal/zapret-discord-youtube/tree/2.0.0) and [zapret2 winws2 1.0.7 source](https://github.com/bol-van/zapret2/tree/038c97e5819df10f8e8c22a2f1fffe57f2f7379b) are MIT-licensed. The release includes [WinDivert 2.2](https://github.com/basil00/WinDivert/tree/v2.2.2) (LGPL-3.0 or GPL-2.0) and [Cygwin 3.4.10](https://cygwin.com/licensing.html) (LGPL-3.0-or-later, [source repository](https://cygwin.com/git/newlib-cygwin.git)). License texts are staged in `assets/core/zapret2/licenses`, including LGPL-3.0 in `WinDivert-LICENSE`. |
| Android libbox.aar | sing-box-derived native library, GPL-3.0-or-later obligations apply. **Third-party prebuilt binary**, [release](https://github.com/singbox-android/libbox/releases/tag/1.14.4), [publisher repository](https://github.com/singbox-android/libbox). Reproducibility and exact correspondence to upstream have not been established. Pinned asset checksum is in README and fetch_core.py |
| libcronet.dll in the official Windows archive | Chromium/Cronet, BSD and included dependency licenses; [Chromium source](https://chromium.googlesource.com/chromium/src/). Retained as a companion of the upstream archive. The supported Go TLS/QUIC paths were tested without invoking a Cronet transport |
| Flet 1.0.3 (legacy tests only; not in 0.6.1 binaries) | Apache-2.0; [source](https://github.com/flet-dev/flet/tree/v1.0.3) |
| Country flags | The Compose thumbnail atlas and backdrop images use public-domain SVGs from the [country-flags collection](https://github.com/hampusborgos/country-flags/tree/c09927e63705529bbf59ca6684cd9b23225dddad), rasterized at their source proportions. |
| Twemoji 14.0.2 country flags | Graphics by Twitter, Inc and other contributors, CC-BY-4.0, [matching source](https://github.com/twitter/twemoji/tree/v14.0.2). Compose uses seven of these flags (AC, CP, DG, EA, IC, TA, UN) in the thumbnail atlas and backdrop images. The license is included with the flags and in assets/licenses/twemoji-LICENSE-GRAPHICS. |
| Flutter engine/framework (legacy builds only) | BSD-3-Clause and dependency notices; [source](https://github.com/flutter/flutter). Flutter build bundles its generated NOTICES |
| Tauri 2 / Wry / Tao | MIT or Apache-2.0; [Tauri source](https://github.com/tauri-apps/tauri). Versions and transitive dependencies pinned in app/src-tauri/Cargo.lock |
| Chaquopy 17.0.0, Android Python runtime | MIT; [source](https://github.com/chaquo/chaquopy). Android cryptography 42.0.8 wheel is used only by the QUIC latency probe; Windows cryptography is 46.0.3 |
| dayplanner | Animated canvas backgrounds in `app/ui/bg.js` adapted from [MixiYT/dayplanner](https://github.com/MixiYT/dayplanner/blob/main/app/ui/bg.js), Apache-2.0. Modified for Lunaris option validation, palette caching, bounded rendering and animation lifecycle. Original license preserved in `assets/licenses/dayplanner-LICENSE`. Also used as an architecture reference; no planner logic or artwork is bundled |
| CPython (legacy tests/build tools only, absent from 0.6.1 runtime) | Python Software Foundation license, including bundled dependency notices; [source](https://github.com/python/cpython), [Android runtime](https://github.com/chaquo/chaquopy) |
| HTTPX/httpcore/h11/certifi/idna/anyio/sniffio/socksio (legacy tests only) | Their own MIT/BSD/MPL and other package license notices, retained by packaging where provided. [HTTPX](https://github.com/encode/httpx/tree/0.28.1); certifi's Mozilla CA bundle is MPL-2.0 |
| Kotlin / kotlinx.coroutines | Apache-2.0; [Kotlin](https://github.com/JetBrains/kotlin), [coroutines](https://github.com/Kotlin/kotlinx.coroutines) |
| Dart JNI support (legacy builds only) | BSD-3-Clause; [dart-lang/native](https://github.com/dart-lang/native) |
| cryptography (legacy tests only) | Apache-2.0 or BSD-3-Clause; used by the legacy QUIC latency probe; TLS for VPN traffic is implemented by the selected native core |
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
