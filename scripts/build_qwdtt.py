"""Build the pinned qWDTT carrier for Lunaris's Windows and Android clients."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from urllib.request import Request, urlopen
import zipfile

ROOT = Path(__file__).resolve().parents[1]
REVISION = "1b4277fda92a8364f17315f6651dd28392a90cfc"
ARCHIVE_SHA256 = "5af8e54438283854768f6a4ddac3637035e74154878902b15a6ee0f5f66ba477"
SOURCE = f"https://codeload.github.com/ttrroyy/Rawline/zip/{REVISION}"
TEAMS_VERSION = "1.5.1"
TEAMS_SOURCE = f"https://codeload.github.com/SpaceNeuroX/proxy-turn-vk-android/zip/refs/tags/v{TEAMS_VERSION}"
TEAMS_SHA256 = "5975fd90dca78fc21474aa4208547c52ab7b12f6ae62684e6fa68c456abd3a4c"
ANDROID = ROOT / "app/plugins/lunaris-native/android/src/main"


def checked_archive(archive, url, checksum):
    if not archive.is_file():
        with tempfile.NamedTemporaryFile(dir=archive.parent, delete=False) as temporary:
            downloaded = Path(temporary.name)
            try:
                request = Request(url, headers={"User-Agent": "Lunaris qWDTT build"})
                with urlopen(request, timeout=90) as response:
                    shutil.copyfileobj(response, temporary)
                temporary.close()
                verify(downloaded, checksum)
                downloaded.replace(archive)
            finally:
                temporary.close()
                downloaded.unlink(missing_ok=True)
    verify(archive, checksum)
    return archive


def verify(path, checksum):
    with path.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != checksum:
            raise SystemExit(f"qWDTT source archive checksum mismatch: {path}")


def patch_source(package, filename, before, after):
    path = package / filename
    code = path.read_text(encoding="utf-8")
    if code.count(before) != 1:
        raise SystemExit(f"qWDTT source patch no longer matches {filename}")
    path.write_text(code.replace(before, after), encoding="utf-8", newline="\n")


def prepare_tunnel_startup(package):
    patch_source(
        package, "bridge_config.go",
        '\tNoDTLS          bool     `json:"no_dtls"`',
        '\tNoDTLS          bool     `json:"no_dtls"`\n'
        '\tDirectFallbackPort uint16 `json:"direct_fallback_port"`\n'
        '\tDiscoverRoute bool `json:"discover_route"`',
    )
    patch_source(
        package, "bridge_config.go",
        "\tdesktopBridgeMode = true",
        "\tdesktopBridgeMode = true\n"
        "\tlunarisDirectFallbackPort = c.DirectFallbackPort\n"
        "\tlunarisDiscoverRoute = c.DiscoverRoute",
    )
    patch_source(
        package, "main.go",
        "\t// Слушаем локально (SO_REUSEADDR",
        "\tif desktopBridgeMode && lunarisDiscoverRoute && !tp.NoDTLS && !tp.RawMode {\n"
        "\t\tif err := lunarisDiscoverBridgeRoute(ctx, diagCfg); err != nil {\n"
        "\t\t\tif ctx.Err() == nil {\n"
        "\t\t\t\tlog.Printf(\"[qWDTT] %v\", err)\n"
        "\t\t\t}\n"
        "\t\t\treturn\n"
        "\t\t}\n"
        "\t\tpeer = diagCfg.Peer\n"
        "\t\t*peerAddr = peer.String()\n"
        "\t\tif tp.RawMode {\n"
        '\t\t\tactiveConnMode = "rawtun"\n'
        "\t\t}\n"
        "\t}\n\n"
        "\t// Слушаем локально (SO_REUSEADDR",
    )
    patch_source(
        package, "session.go",
        "\tconfigCh chan<- string,",
        "\tdeliverConfig func(string),",
    )
    # Closing the direct connection must unblock a relay read even if a worker
    # just replaced its read deadline while stopSessionIO was cancelling it.
    patch_source(
        package, "session.go",
        "func (c *obfsDirectConn) Close() error                       { return nil }",
        "func (c *obfsDirectConn) Close() error                       { return c.relay.Close() }",
    )
    patch_source(
        package, "session.go",
        '\tlog.Printf("[СЕССИЯ #%d] Relay: %s", sessionID, relay.LocalAddr())',
        '\tlog.Printf("[СЕССИЯ #%d] Relay: %s", sessionID, relay.LocalAddr())\n'
        '\tif desktopBridgeMode && getConfig {\n'
        '\t\tlunarisTunnelStage("relay_allocated")\n'
        '\t}',
    )
    session = package / "session.go"
    code = session.read_text(encoding="utf-8")
    start = code.index("\t// Запрос конфига\n")
    end = code.index('\tlog.Printf("[ВОРКЕР #%d] [READY]', start)
    session.write_text(
        code[:start] +
        '\tif getConfig && deliverConfig != nil {\n'
        '\t\tconf, err := lunarisRequestTunnelConfig(activeConn, tp.RawMode, localPort, deviceID, password)\n'
        '\t\tif err != nil {\n'
        '\t\t\tif desktopBridgeMode || strings.Contains(err.Error(), "FATAL_AUTH") {\n'
        '\t\t\t\treturn false, err\n'
        '\t\t\t}\n'
        '\t\t\tlog.Printf("[ВОРКЕР #%d] Ошибка конфига: %v", sessionID, err)\n'
        '\t\t} else {\n'
        '\t\t\tdeliverConfig(conf)\n'
        '\t\t\tconfigDelivered = true\n'
        '\t\t}\n'
        '\t} else if err := SendAuth(activeConn, deviceID, password); err != nil {\n'
        '\t\tlog.Printf("[ВОРКЕР #%d] Ошибка авторизации: %v", sessionID, err)\n'
        '\t}\n\n' + code[end:],
        encoding="utf-8", newline="\n",
    )
    patch_source(
        package, "group.go",
        "\tfor i, wid := range workerIDs {",
        "\tvar configReady chan struct{}\n"
        "\tif desktopBridgeMode && getConfig && getVkAuthMode() == \"account\" {\n"
        "\t\tconfigReady = make(chan struct{})\n"
        "\t}\n\n"
        "\tfor i, wid := range workerIDs {",
    )
    patch_source(
        package, "group.go",
        "\t\t\tdefer wg.Done()\n\n\t\t\tif delay > 0 {",
        "\t\t\tdefer wg.Done()\n\n"
        "\t\t\tif configReady != nil {\n"
        "\t\t\t\tif i == 0 {\n"
        "\t\t\t\t\tdefer func() {\n"
        "\t\t\t\t\t\tif atomic.LoadInt32(&configSent) == 0 && bridgeCancel != nil {\n"
        "\t\t\t\t\t\t\tbridgeCancel()\n"
        "\t\t\t\t\t\t}\n"
        "\t\t\t\t\t}()\n"
        "\t\t\t\t} else {\n"
        "\t\t\t\t\tselect {\n"
        "\t\t\t\t\tcase <-configReady:\n"
        "\t\t\t\t\tcase <-ctx.Done():\n"
        "\t\t\t\t\t\treturn\n"
        "\t\t\t\t\t}\n"
        "\t\t\t\t}\n"
        "\t\t\t}\n\n"
        "\t\t\tif delay > 0 {",
    )
    patch_source(
        package, "group.go",
        "\t\t\t\tvar cc chan<- string\n"
        "\t\t\t\tif getConf {\n"
        "\t\t\t\t\tcc = configCh\n"
        "\t\t\t\t}",
        "\t\t\t\tvar deliverConfig func(string)\n"
        "\t\t\t\tif getConf && configCh != nil {\n"
        "\t\t\t\t\tdeliverConfig = func(conf string) {\n"
        "\t\t\t\t\t\tselect {\n"
        "\t\t\t\t\t\tcase configCh <- conf:\n"
        "\t\t\t\t\t\tdefault:\n"
        "\t\t\t\t\t\t}\n"
        "\t\t\t\t\t\tatomic.StoreInt32(&configSent, 1)\n"
        "\t\t\t\t\t\tif configReady != nil {\n"
        "\t\t\t\t\t\t\tclose(configReady)\n"
        "\t\t\t\t\t\t}\n"
        "\t\t\t\t\t}\n"
        "\t\t\t\t}",
    )
    patch_source(
        package, "group.go",
        "\t\t\t\t\tgetConf, cc, wid, &credsSnapshot, deviceID, password, stats, allocateTicker.C)",
        "\t\t\t\t\tgetConf, deliverConfig, wid, &credsSnapshot, deviceID, password, stats, allocateTicker.C)",
    )
    patch_source(
        package, "group.go",
        "\t\t\tshouldGetConfig := getConfig",
        "\t\t\ttryDirect := false\n"
        "\t\t\tshouldGetConfig := getConfig",
    )
    patch_source(
        package, "group.go",
        "\t\t\t\tconfigDelivered, sessErr := RunSession(ctx, tp, peer, d, localPort,",
        "\t\t\t\tsessionParams, sessionPeer := lunarisSessionRoute(tp, peer, tryDirect)\n"
        "\t\t\t\tconfigDelivered, sessErr := RunSession(ctx, sessionParams, sessionPeer, d, localPort,",
    )
    patch_source(
        package, "group.go",
        "\t\t\t\t\tattempt++",
        "\t\t\t\t\ttryDirect = !tryDirect && lunarisCanRetryDirect(tp, sessErr)\n"
        "\t\t\t\t\tif tryDirect && getConf {\n"
        '\t\t\t\t\t\tlunarisTunnelStage("direct_retry")\n'
        "\t\t\t\t\t}\n"
        "\t\t\t\t\tattempt++",
    )
    patch_source(
        package, "group.go",
        "\t\t\t\tcredsMu.RUnlock()\n\n\t\t\t\tsessStarted",
        "\t\t\t\tcredsMu.RUnlock()\n"
        "\t\t\t\tif desktopBridgeMode && getConf {\n"
        "\t\t\t\t\tcredsSnapshot.TurnURLs = lunarisRotateTurnAddresses(credsSnapshot.TurnURLs, attempt)\n"
        "\t\t\t\t}\n\n"
        "\t\t\t\tsessStarted",
    )


def prepare_teams_source(package):
    # Keep Rawline's desktop bridge and use the upstream guest provider unchanged.
    archive = checked_archive(ROOT / f"build/qwdtt/qwdtt-v{TEAMS_VERSION}.zip", TEAMS_SOURCE, TEAMS_SHA256)
    with zipfile.ZipFile(archive) as source:
        prefix = f"proxy-turn-vk-android-{TEAMS_VERSION}/go_client/"
        for name in ("creds_teams.go", "creds_teams_store.go", "creds_teams_test.go",
                     "obfs.go", "rtp_streams.go", "obfs_test.go"):
            (package / name).write_bytes(source.read(prefix + name))
        upstream = source.read(prefix + "session.go").decode("utf-8")
    # Keep Rawline's session cancellation and tunnel startup, but use qWDTT's
    # negotiated RTP streams for both RAW/Direct and DTLS.
    session = (package / "session.go").read_text(encoding="utf-8")

    def use_upstream_section(start, end):
        def section(code):
            pos = code.index(start)
            return code[pos:code.index(end, pos)]

        patch_source(package, "session.go", section(session), section(upstream))

    use_upstream_section("func (c *obfsDirectConn) Read(", "func (c *obfsDirectConn) Write(")
    use_upstream_section("\tif useWrap && (tp.NoDTLS || tp.RawMode) {", "\t\t\t\t\tpayload = plain[:m]")
    patch_source(package, "session.go", "if !replay.accept(payload) {", "if !replay.accept(tp.WrapKey, payload) {")
    patch_source(package, "session.go", "make([]byte, readBufSize+80)", "make([]byte, readBufSize+128)")
    patch_source(
        package, "bridge_config.go", 'if c.Obfs != "audio" && c.Obfs != "video" {',
        'if c.Obfs != "audio" && c.Obfs != "video" && c.Obfs != "unified" {',
    )
    # Windows exposes ACLs instead of POSIX permission bits.
    patch_source(package, "creds_teams_test.go", 'import (\n', 'import (\n\t"runtime"\n')
    patch_source(package, "creds_teams_test.go", 'info.Mode().Perm() != 0o600',
                 '(runtime.GOOS != "windows" && info.Mode().Perm() != 0o600)')
    patch_source(
        package, "vk_account.go", 'if mode != "anonymous" {',
        'if mode != "anonymous" && mode != vkAuthModeTeams {',
    )
    patch_source(
        package, "bridge_config.go", '\tif len(c.Hashes) == 0 || len(c.Hashes) > 6 {',
        '\tif c.VKAuthMode == vkAuthModeTeams {\n'
        '\t\tc.Hashes = []string{teamsLinkPlaceholder}\n'
        '\t\tc.VKCredsFile, c.VKProfileDir = "", ""\n'
        '\t}\n'
        '\tif len(c.Hashes) == 0 || len(c.Hashes) > 6 {',
    )
    patch_source(
        package, "bridge_config.go", '\treturn enterDesktopState(c.DeviceID)',
        '\tif err := enterDesktopState(c.DeviceID); err != nil {\n'
        '\t\treturn err\n'
        '\t}\n'
        '\tif c.VKAuthMode == vkAuthModeTeams {\n'
        '\t\tsetTeamsCacheFile("teams_creds.json")\n'
        '\t}\n'
        '\treturn nil',
    )
    patch_source(
        package, "creds.go", '\tuser, pass, addrs, err := fetchVkCredsSerialized(ctx, link, streamID)',
        '\tif getVkAuthMode() == vkAuthModeTeams {\n'
        '\t\tfresh, err := fetchTeamsCredentials(ctx, link, streamID)\n'
        '\t\tif err != nil {\n'
        '\t\t\treturn "", "", nil, err\n'
        '\t\t}\n'
        '\t\tfresh.Link = link\n'
        '\t\tcache.creds = fresh\n'
        '\t\treturn fresh.Username, fresh.Password, cloneStringSlice(fresh.ServerAddrs), nil\n'
        '\t}\n'
        '\tuser, pass, addrs, err := fetchVkCredsSerialized(ctx, link, streamID)',
    )
    patch_source(
        package, "creds.go", '\tc.creds = TurnCredentials{}',
        '\tc.creds = TurnCredentials{}\n'
        '\tif getVkAuthMode() == vkAuthModeTeams {\n'
        '\t\tdropTeamsStored(getCacheID(streamID))\n'
        '\t}',
    )
    patch_source(
        package, "main.go", '\tnumGroups := (*numW + workersPerGroup - 1) / workersPerGroup',
        '\tif activeVkAuthMode == vkAuthModeTeams {\n'
        '\t\tenableTeamsUseTracking()\n'
        '\t}\n'
        '\tnumGroups := (*numW + workersPerGroup - 1) / workersPerGroup',
    )
    patch_source(
        package, "session.go", '\tlog.Printf("[ВОРКЕР #%d] [READY]',
        '\tif getVkAuthMode() == vkAuthModeTeams {\n'
        '\t\tconfirmTeamsStored(getCacheID(creds.CacheStreamID))\n'
        '\t}\n'
        '\tlog.Printf("[ВОРКЕР #%d] [READY]',
    )


def prepare_vk_source(package):
    for source in (ROOT / "scripts/qwdtt_bridge").glob("*.go"):
        shutil.copyfile(source, package / f"lunaris_{source.name}")
    prepare_tunnel_startup(package)
    prepare_teams_source(package)
    patch_source(
        package, "creds_vkcalls.go",
        'step5URL := fmt.Sprintf(\n'
        '\t\t"https://calls.okcdn.ru/fb.do?joinLink=%s&isVideo=false&protocolVersion=5&anonymToken=%s&method=vchat.joinConversationByLink&format=JSON&application_key=CGMMEJLGDIHBABABA&session_key=%s",\n'
        '\t\tlink, okAnonymToken, sessionKey,\n\t)',
        'step5URL := "https://calls.okcdn.ru/fb.do?" + lunarisVKJoinForm(link, okAnonymToken, sessionKey, false)',
    )
    patch_source(
        package, "creds.go",
        'data = fmt.Sprintf("joinLink=%s&isVideo=false&protocolVersion=5&capabilities=2F7F&anonymToken=%s&method=vchat.joinConversationByLink&format=JSON&application_key=CGMMEJLGDIHBABABA&session_key=%s", link, token2, token3)',
        'data = lunarisVKJoinForm(link, token2, token3, true)',
    )
    patch_source(
        package, "creds.go",
        'data = fmt.Sprintf("vk_join_link=https://vk.com/call/join/%s&fields=photo_200&access_token=%s", link, token1)',
        'joinURL := neturl.QueryEscape("https://vk.com/call/join/" + link)\n\t'
        'accessToken := neturl.QueryEscape(token1)\n\t'
        'data = fmt.Sprintf("vk_join_link=%s&fields=photo_200&access_token=%s", joinURL, accessToken)',
    )
    patch_source(
        package, "creds.go",
        'originalData := fmt.Sprintf("vk_join_link=https://vk.com/call/join/%s&name=%s&access_token=%s", link, escapedName, token1)',
        'originalData := fmt.Sprintf("vk_join_link=%s&name=%s&access_token=%s", joinURL, escapedName, accessToken)',
    )
    patch_source(
        package, "creds.go",
        'data = fmt.Sprintf("vk_join_link=https://vk.com/call/join/%s&name=%s&captcha_key=&captcha_sid=%s&is_sound_captcha=0&success_token=%s&captcha_ts=%s&captcha_attempt=%s&access_token=%s",\n'
        '\t\t\t\t\tlink, escapedName, captchaErr.CaptchaSid, neturl.QueryEscape(successToken), captchaErr.CaptchaTs, captchaAttempt, token1)',
        'data = fmt.Sprintf("vk_join_link=%s&name=%s&captcha_key=&captcha_sid=%s&is_sound_captcha=0&success_token=%s&captcha_ts=%s&captcha_attempt=%s&access_token=%s",\n'
        '\t\t\t\t\tjoinURL, escapedName, captchaErr.CaptchaSid, neturl.QueryEscape(successToken), captchaErr.CaptchaTs, captchaAttempt, accessToken)',
    )
    patch_source(
        package, "group.go",
        'if getConfig && desktopBridgeMode && bridgeCancel != nil {\n\t\t\tbridgeCancel()\n\t\t}',
        'if getConfig && desktopBridgeMode && bridgeCancel != nil {\n'
        '\t\t\tif ctx.Err() == nil {\n'
        '\t\t\t\tlunarisReportVKFailure(err)\n'
        '\t\t\t}\n\t\t\tbridgeCancel()\n\t\t}',
    )
    patch_source(
        package, "bridge_config.go",
        '\tVKAnonPath         string `json:"vk_anon_path"`\n'
        '\tCaptchaMode        string `json:"captcha_mode"`',
        '\tVKAuthMode         string `json:"vk_auth_mode"`\n'
        '\tVKCredsFile        string `json:"vk_creds_file"`\n'
        '\tVKProfileDir       string `json:"vk_profile_dir"`\n'
        '\tVKAnonPath         string `json:"vk_anon_path"`\n'
        '\tCaptchaMode        string `json:"captcha_mode"`',
    )
    patch_source(
        package, "bridge_config.go",
        '\tc.Workers = max(9, min(c.Workers, len(c.Hashes)*27)) / 9 * 9',
        '\tif c.VKAuthMode == vkAuthModeTeams {\n'
        '\t\tc.Workers = max(9, min(c.Workers, 54)) / 9 * 9\n'
        '\t} else if c.VKAuthMode != "account" {\n'
        '\t\tc.Workers = max(9, min(c.Workers, len(c.Hashes)*27)) / 9 * 9\n'
        '\t}',
    )
    patch_source(
        package, "bridge_config.go",
        '\tif c.VKAnonPath == "" {\n'
        '\t\tc.VKAnonPath = "vkcalls"\n'
        '\t}',
        '\tif c.VKAuthMode == "" {\n'
        '\t\tc.VKAuthMode = "anonymous"\n'
        '\t}\n'
        '\tif c.VKAuthMode != "anonymous" && c.VKAuthMode != "account" && c.VKAuthMode != vkAuthModeTeams {\n'
        '\t\treturn nil, fmt.Errorf("invalid VK auth mode")\n'
        '\t}\n'
        '\tif c.VKAnonPath == "" {\n'
        '\t\tc.VKAnonPath = "vkcalls"\n'
        '\t}',
    )
    patch_source(
        package, "bridge_config.go",
        '\t\t"captcha-mode": c.CaptchaMode, "vk-auth": "anonymous", "vk-anon-path": c.VKAnonPath,',
        '\t\t"captcha-mode": c.CaptchaMode, "vk-auth": c.VKAuthMode, "vk-anon-path": c.VKAnonPath,\n'
        '\t\t"vk-creds-file": c.VKCredsFile,',
    )
    patch_source(
        package, "bridge_config.go",
        '\tdesktopInteractiveProbe = c.ProbeOnly && c.InteractiveCaptcha',
        '\tdesktopInteractiveProbe = c.ProbeOnly && c.InteractiveCaptcha\n'
        '\tif strings.TrimSpace(c.VKProfileDir) != "" {\n'
        '\t\tif absVKProfileDir, err := filepath.Abs(c.VKProfileDir); err == nil {\n'
        '\t\t\tlunarisVKProfileDir = absVKProfileDir\n'
        '\t\t} else {\n'
        '\t\t\tlunarisVKProfileDir = c.VKProfileDir\n'
        '\t\t}\n'
        '\t}',
    )
    patch_source(
        package, "vk_account.go",
        '\treturn requestAccountTurnCreds(ctx, link, streamID)\n}',
        '\tif lunarisAccountTurnFetcher != nil && strings.TrimSpace(lunarisVKProfileDir) != "" {\n'
        '\t\treturn lunarisAccountTurnFetcher(ctx, link, streamID)\n'
        '\t}\n'
        '\treturn requestAccountTurnCreds(ctx, link, streamID)\n}',
    )
    patch_source(
        package, "main.go",
        '\tif len(os.Args) == 3 && os.Args[1] == "-csqtt-config" {\n'
        '\t\tif err := runCSQTTBridge(os.Args[2]); err != nil {\n'
        '\t\t\tlog.Printf("[CSQTT] %v", err)\n'
        '\t\t\tos.Exit(1)\n'
        '\t\t}\n'
        '\t\treturn\n'
        '\t}',
        '\tif len(os.Args) == 3 && os.Args[1] == "-csqtt-config" {\n'
        '\t\tif err := runCSQTTBridge(os.Args[2]); err != nil {\n'
        '\t\t\tlog.Printf("[CSQTT] %v", err)\n'
        '\t\t\tos.Exit(1)\n'
        '\t\t}\n'
        '\t\treturn\n'
        '\t}\n'
        '\tif handled, code := lunarisHandleVKAccountCLI(os.Args[1:]); handled {\n'
        '\t\tos.Exit(code)\n'
        '\t}',
    )


def prepare_android_source(package):
    # The desktop snapshot dispatches MRTT from main.go, but its implementation
    # is excluded on Android. Lunaris invokes only the qWDTT configuration mode.
    main = package / "main.go"
    code = main.read_text(encoding="utf-8")
    start = code.index('\tif len(os.Args) == 2 && (os.Args[1] == "-mrtt-share-decode"')
    end = code.index('\tif len(os.Args) == 3 && os.Args[1] == "-csqtt-config"', start)
    main.write_text(code[:start] + code[end:], encoding="utf-8", newline="\n")
    (package / "mrtt_bridge.go").unlink()
    (package / "lunaris_network_android.go").write_text(
        """package main

/*
#cgo LDFLAGS: -landroid
#include <android/multinetwork.h>
*/
import "C"

import (
    "log"
    "os"
    "strconv"
)

// A separately exec'd carrier does not share the VPN service's network binding.
func init() {
    if value := os.Getenv("LUNARIS_QWDTT_NETWORK"); value != "" {
        handle, err := strconv.ParseUint(value, 10, 64)
        if err != nil || handle == 0 || C.android_setprocnetwork(C.net_handle_t(handle)) != 0 {
            log.Fatal("[qWDTT] Cannot bind carrier to the physical network")
        }
    }
}
""",
        encoding="utf-8", newline="\n",
    )


def build(target, ndk):
    cache = ROOT / "build/qwdtt"
    cache.mkdir(parents=True, exist_ok=True)
    archive = checked_archive(cache / f"rawline-{REVISION}.zip", SOURCE, ARCHIVE_SHA256)
    env = dict(os.environ, GOOS=target, GOARCH="amd64", CGO_ENABLED="0", GOTOOLCHAIN="local")
    flags = ["-ldflags=-s -w"]
    binary = ROOT / "assets/core/qwdtt.exe"
    license_path = ROOT / "assets/licenses/qwdtt-LICENSE"
    if target == "android":
        if ndk is None:
            raise SystemExit("Pass the Android NDK path with --ndk")
        clang_name = "clang.exe" if os.name == "nt" else "clang"
        compilers = list(ndk.glob(f"toolchains/llvm/prebuilt/*/bin/{clang_name}"))
        if len(compilers) != 1:
            raise SystemExit(f"Expected one Clang installation under the Android NDK: {ndk}")
        env.update(GOARCH="arm64", CGO_ENABLED="1", CC=f'"{compilers[0]}" --target=aarch64-linux-android26')
        # qWDTT's upstream Android build uses this for anet's net.zoneCache link.
        flags = ["-buildmode=pie", "-ldflags=-s -w -checklinkname=0 -extldflags=-Wl,-z,max-page-size=16384"]
        binary = ANDROID / "jniLibs/arm64-v8a/libqwdtt.so"
        license_path = ANDROID / "assets/licenses/qwdtt-LICENSE"

    with tempfile.TemporaryDirectory(prefix="lunaris-qwdtt-") as working:
        work = Path(working)
        prefix = f"Rawline-{REVISION}/qwdtt/"
        with zipfile.ZipFile(archive) as source:
            source.extractall(work, [name for name in source.namelist() if name.startswith(prefix)])
        package = work / prefix
        prepare_vk_source(package)
        if target == "android":
            prepare_android_source(package)
        output = work / binary.name
        subprocess.run(["go", "build", "-trimpath", "-buildvcs=false", "-mod=readonly", *flags,
                        "-o", output, "."], cwd=package, env=env, check=True)
        binary.parent.mkdir(parents=True, exist_ok=True)
        license_path.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(package / "LICENSE", license_path)
        shutil.copyfile(output, binary)
    print(f"Built qWDTT {REVISION[:12]} for {target}: {binary}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=["windows", "android"])
    parser.add_argument("--ndk", type=lambda path: Path(path).resolve())
    args = parser.parse_args()
    build(args.target, args.ndk)
