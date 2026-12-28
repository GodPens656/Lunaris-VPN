# Optional Concord packages

Concord is fetched **only when the person explicitly installs it**. It is not a build input for the standard or Lite APK/EXE and not part of their prepared-core manifests. The UI/controller behavior is documented separately. A release must change the pinned identity in `app/backend/src/concord_package.rs` to change any payload; installing does **not** follow a live “latest” release.

| Platform | Official download | Download size | Installed payload |
| --- | --- | ---: | --- |
| Windows x64 | [Concord v0.1.1+3 release](https://github.com/concord-net/concord/releases/tag/v0.1.1%2B3), `concord-v0.1.1.3-x86_64-pc-windows-msvc.exe` | 47,321,600 B | Just `concord.exe`, same size |
| Android ARM64 | [FlClash v0.9.7 release](https://github.com/concord-net/FlClash/releases/tag/v0.9.7), `FlClash-0.9.7-android-arm64.apk` | 49,893,320 B | `libconcord.so` 35,673,192 B only |
| Android x86_64 | Same release, `FlClash-0.9.7-android-amd64.apk` | 51,887,588 B | `libconcord.so` 40,437,232 B only |

Windows uses the [matching Concord source](https://github.com/concord-net/concord/tree/v0.1.1%2B3). Android retains only the core from the matching official FlClash build ([Concord source gitlink](https://github.com/concord-net/concord/tree/75f4014f32e149732979cf167485820199263400)); a small Lunaris native bridge calls its public C ABI. The upstream JNI library is **not** imported. **The APK is treated as an archive and is not installed.** No optional Tailscale/EasyTier libraries are imported. Licenses: [Concord GPL-3.0-or-later](https://github.com/concord-net/concord/blob/v0.1.1%2B3/LICENSE), [Concord third-party notices](https://github.com/concord-net/concord/blob/v0.1.1%2B3/THIRD_PARTY_NOTICES.md) and [FlClash GPL-3.0](https://github.com/concord-net/FlClash/blob/v0.9.7/LICENSE). The upstream projects do not endorse Lunaris. The payloads are **not republished** by Lunaris.

## VLESS / TCP / REALITY share links

A valid imported non-default `spx` (Xray `spiderX`) path does not prevent native Concord from authenticating a VLESS / TCP / REALITY connection. [Xray uses that path only following failed REALITY verification](https://github.com/XTLS/Xray-core/blob/v26.12.22/transport/internet/reality/reality.go); it is not the VPN endpoint, SNI, or a request path for the working tunnel. The [pinned Concord configuration](https://github.com/concord-net/concord/blob/v0.1.1%2B3/crates/config/src/proxy/parse/tls.rs) has no spider field. It closes the unauthenticated connection rather than making Xray's optional post-failure request. The original path is retained for Xray; Lunaris never replaces the endpoint with the SNI name or weakens peer authentication. A nonempty additional REALITY verifier (`pqv`) or unsupported security/transport combination is still refused, not dropped.

## Integrity and storage

* Only the compiled-in HTTPS release URL and exact GitHub release asset redirect hosts are accepted. No arbitrary URLs, subscription headers, or bootstrap/auto-selection downloads. The size is bounded even when the response has no Content-Length. The download and the installed files must match the pinned SHA-256 values.
* APK extraction reads only one known deflate member per ABI with exact validated local header, offset and bounded compressed/expanded sizes; archive-supplied paths are never used as destinations. Both the ELF class/architecture and its individual digest are validated. The APK is removed from the successful installation. Allow temporary space for the archive **plus** the extracted library while installing.
* Only the active installed package directory is used: `optional-cores/concord/windows-x64-0.1.1.3` below the app data root or `optional-cores/concord/android-{arm64,x64}-flclash-0.9.7` below Android's private `noBackupFilesDir`. Install verification is persistent across app restarts, not tied to a temporary/cache cleanup. No code is loaded from Downloads or external storage. Windows guard rejects unexpected siblings (including DLLs) and locks the checked regular image and its path against replacement during launch; **never elevate this executable**.
* Staging uses generated directories, a per-install lock, size/digest checks, and same-directory rename. Errors and cancellation before publication leave existing usable files alone. If a valid install already exists, later use never downloads it again. A new APK/release can pin a different core without claiming compatibility with the old one.
* The official APK distribution route is for the project's own distribution. Google Play has separate restrictions for downloadable executable code; for a Play release use store-managed delivery instead of remote native code. [Android documentation](https://developer.android.com/privacy-and-security/risks/dynamic-code-loading).

## Verify and maintain pins

Release API digest records, file hashes, machine types and ZIP member metadata were checked against the exact upstream release assets. To recheck developer copies without launching an EXE, installing an APK, or changing the user's settings, set these three environment variables to absolute paths of the original downloads:

```powershell
$env:LUNARIS_TEST_CONCORD_WIN   = '<path to concord-v0.1.1.3-x86_64-pc-windows-msvc.exe>'
$env:LUNARIS_TEST_CONCORD_ARM64 = '<path to FlClash-0.9.7-android-arm64.apk>'
$env:LUNARIS_TEST_CONCORD_X64   = '<path to FlClash-0.9.7-android-amd64.apk>'
cargo test --locked --manifest-path app/backend/Cargo.toml --lib concord_package::tests::verified_official_packages_offline -- --ignored --exact
```

This developer test performs the production SHA/format checks, extracts the core separately for each ABI, publishes into isolated temporary directories and verifies all installed bytes again. When changing a pin, check upstream provenance, JNI method signatures, native API schema, required dependencies, protocol support, package contents, current OS distributor requirements, and revise the native Android pre-load checks along with the Rust pins. A successful integrity check alone does not establish API compatibility.
