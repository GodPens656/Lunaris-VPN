//go:build !android

package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"

	"github.com/chromedp/cdproto/network"
	cdppage "github.com/chromedp/cdproto/page"
	"github.com/chromedp/cdproto/target"
	"github.com/chromedp/chromedp"
)

const (
	lunarisVKSessionMarker   = "lunaris_vk_session.json"
	lunarisVKSilentTimeout   = 55 * time.Second
	lunarisVKVisibleTimeout  = 5 * time.Minute
	lunarisVKCallPageTimeout = 12 * time.Second
)

var lunarisDesktopVKSlot = make(chan struct{}, 1)

func init() {
	lunarisAccountTurnFetcher = lunarisFetchDesktopAccountTurnCreds
}

func lunarisHandleVKAccountCLI(args []string) (bool, int) {
	if len(args) == 2 && args[0] == "-lunaris-vk-login" {
		if err := lunarisDesktopVKLogin(args[1]); err != nil {
			fmt.Fprintln(os.Stderr, "LUNARIS_VK_LOGIN_ERROR "+lunarisClassifyLoginError(err))
			log.Printf("[VK Auth] %v", err)
			return true, 1
		}
		return true, 0
	}
	if len(args) == 2 && args[0] == "-lunaris-vk-logout" {
		if err := os.RemoveAll(args[1]); err != nil {
			log.Printf("[VK Auth] %v", err)
			return true, 1
		}
		return true, 0
	}
	return false, 0
}

func lunarisClassifyLoginError(err error) string {
	if err == nil {
		return "unknown"
	}
	msg := strings.ToLower(err.Error())
	switch {
	case strings.Contains(msg, "browser_unavailable"),
		strings.Contains(msg, "executable file not found"),
		strings.Contains(msg, "cannot find the file"):
		return "browser_unavailable"
	case strings.Contains(msg, "timeout"), errors.Is(err, context.DeadlineExceeded):
		return "timeout"
	case strings.Contains(msg, "cancelled"), errors.Is(err, context.Canceled):
		return "cancelled"
	default:
		return "failed"
	}
}

func lunarisVKSessionPath(profileDir string) string {
	return filepath.Join(profileDir, lunarisVKSessionMarker)
}

func lunarisHasSavedVKSession(profileDir string) bool {
	if strings.TrimSpace(profileDir) == "" {
		return false
	}
	info, err := os.Stat(lunarisVKSessionPath(profileDir))
	return err == nil && !info.IsDir()
}

func lunarisReadSavedVKBrowser(profileDir string) string {
	if strings.TrimSpace(profileDir) == "" {
		return ""
	}
	raw, err := os.ReadFile(lunarisVKSessionPath(profileDir))
	if err != nil {
		return ""
	}
	var marker struct {
		Browser string `json:"browser"`
	}
	if json.Unmarshal(raw, &marker) != nil {
		return ""
	}
	return strings.TrimSpace(marker.Browser)
}

func lunarisHasSavedVKSessionForBrowser(profileDir, exePath string) bool {
	if !lunarisHasSavedVKSession(profileDir) {
		return false
	}
	if lunarisIsFirefoxBrowser(exePath) {
		info, err := os.Stat(filepath.Join(lunarisFirefoxProfileDir(profileDir), "cookies.sqlite"))
		return err == nil && !info.IsDir()
	}
	return true
}

func lunarisWriteVKSessionMarker(profileDir, exePath string) {
	if strings.TrimSpace(profileDir) == "" {
		return
	}
	_ = os.MkdirAll(profileDir, 0700)
	payload, err := json.Marshal(struct {
		LoggedIn bool   `json:"logged_in"`
		Browser  string `json:"browser,omitempty"`
	}{
		LoggedIn: true,
		Browser:  strings.TrimSpace(exePath),
	})
	if err != nil {
		return
	}
	_ = os.WriteFile(lunarisVKSessionPath(profileDir), payload, 0600)
}

func lunarisJoinURLCandidates(hash string) []string {
	return []string{
		"https://vk.ru/call/join/" + hash,
		"https://vk.com/call/join/" + hash,
		"https://m.vk.ru/call/join/" + hash,
		"https://m.vk.com/call/join/" + hash,
	}
}

// A call page can load successfully but never expose its in-browser join flow.
// Bound each attempt so a stalled page cannot consume the entire account login.
type lunarisCallNavigation struct {
	candidates []string
	next       int
	notFound   int
	deadline   time.Time
}

func (n *lunarisCallNavigation) advance(navigate func(string) error, notFound bool) error {
	if notFound {
		n.notFound++
	}
	for n.next < len(n.candidates) {
		if n.next > 0 {
			fmt.Println("LUNARIS_QWDTT_STAGE vk_next_page")
		}
		target := n.candidates[n.next]
		n.next++
		if err := navigate(target); err == nil {
			n.deadline = time.Now().Add(lunarisVKCallPageTimeout)
			return nil
		}
	}
	if n.notFound == len(n.candidates) {
		return errLunarisCallNotFound
	}
	return errors.New("VK did not provide TURN credentials")
}

func lunarisIsOnVKLoginFlow(rawURL string) bool {
	u := strings.ToLower(strings.TrimSpace(rawURL))
	if u == "" || u == "about:blank" {
		return true
	}
	parsed, err := url.Parse(u)
	if err == nil {
		host := strings.ToLower(parsed.Hostname())
		path := strings.ToLower(parsed.Path)
		if (host == "id.vk.com" || host == "id.vk.ru") &&
			(strings.Contains(u, "authorize") || strings.Contains(u, "login") || strings.Contains(u, "auth")) {
			return true
		}
		if host == "vk.com" || host == "vk.ru" || strings.HasSuffix(host, ".vk.com") || strings.HasSuffix(host, ".vk.ru") {
			if path == "/login" || path == "/login.php" || path == "/auth" || path == "/authorize" || parsed.Query().Get("act") == "login" {
				return true
			}
		}
	}
	return (strings.Contains(u, "id.vk.com") || strings.Contains(u, "id.vk.ru")) &&
		(strings.Contains(u, "authorize") || strings.Contains(u, "login") || strings.Contains(u, "auth"))
}

func lunarisIsVKHost(rawURL string) bool {
	u, err := url.Parse(rawURL)
	if err != nil || (u.Scheme != "https" && u.Scheme != "wss") {
		return false
	}
	h := strings.ToLower(u.Hostname())
	for _, root := range []string{"vk.com", "vk.ru", "vk.me", "vkcalls.ru", "vkvideo.ru", "vkmessenger.ru", "okcdn.ru", "ok.ru", "mycdn.me", "vk-portal.net", "userapi.com", "mail.ru"} {
		if h == root || strings.HasSuffix(h, "."+root) {
			return true
		}
	}
	return false
}

func lunarisHasRemixSid(ctx context.Context) bool {
	var cookies []*network.Cookie
	if err := chromedp.Run(ctx, chromedp.ActionFunc(func(c context.Context) error {
		var err error
		cookies, err = network.GetCookies().WithURLs([]string{
			"https://vk.com",
			"https://vk.ru",
			"https://m.vk.com",
			"https://m.vk.ru",
			"https://id.vk.com",
			"https://id.vk.ru",
		}).Do(c)
		return err
	})); err != nil {
		return false
	}
	for _, cookie := range cookies {
		if cookie.Name == "remixsid" && len(strings.TrimSpace(cookie.Value)) >= 8 {
			return true
		}
	}
	return false
}

func lunarisExtractTurnFromCapturedJSON(raw string) (string, string, []string, bool) {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return "", "", nil, false
	}
	var candidates []string
	if err := json.Unmarshal([]byte(raw), &candidates); err != nil {
		return lunarisExtractTurnServer([]byte(raw))
	}
	for _, candidate := range candidates {
		if u, p, urls, ok := lunarisExtractTurnServer([]byte(candidate)); ok {
			return u, p, urls, true
		}
	}
	return "", "", nil, false
}

func lunarisExtractTurnServer(body []byte) (string, string, []string, bool) {
	raw := strings.TrimSpace(string(body))
	if raw == "" {
		return "", "", nil, false
	}
	lower := strings.ToLower(raw)
	if !strings.Contains(lower, "turn_server") &&
		!strings.Contains(lower, "turnserver") &&
		!strings.Contains(lower, "iceserver") &&
		!strings.Contains(lower, "ice_server") &&
		!strings.Contains(lower, "turn:") &&
		!strings.Contains(lower, "turns:") {
		return "", "", nil, false
	}
	raw = strings.TrimPrefix(raw, "\ufeff")
	raw = strings.TrimSpace(strings.TrimPrefix(raw, "<!--"))
	raw = strings.TrimSpace(strings.TrimPrefix(raw, "for (;;);"))
	raw = strings.TrimSpace(strings.TrimPrefix(raw, ")]}'"))

	var parsed any
	if err := json.Unmarshal([]byte(raw), &parsed); err == nil {
		if u, p, urls, ok := lunarisFindTurnInValue(parsed, false); ok {
			return u, p, urls, true
		}
	}

	// Try extracting an embedded JSON object/array (e.g. JSONP or prefixed payload).
	startObj := strings.IndexByte(raw, '{')
	endObj := strings.LastIndexByte(raw, '}')
	if startObj >= 0 && endObj > startObj {
		var obj any
		if json.Unmarshal([]byte(raw[startObj:endObj+1]), &obj) == nil {
			if u, p, urls, ok := lunarisFindTurnInValue(obj, false); ok {
				return u, p, urls, true
			}
		}
	}
	startArr := strings.IndexByte(raw, '[')
	endArr := strings.LastIndexByte(raw, ']')
	if startArr >= 0 && endArr > startArr {
		var arr any
		if json.Unmarshal([]byte(raw[startArr:endArr+1]), &arr) == nil {
			if u, p, urls, ok := lunarisFindTurnInValue(arr, false); ok {
				return u, p, urls, true
			}
		}
	}

	return lunarisExtractTurnAroundKeywords(raw, lower)
}

func lunarisExtractTurnAroundKeywords(raw, lower string) (string, string, []string, bool) {
	keywords := []string{"turn_server", "turnserver", "iceserver", "ice_server", "turn:", "turns:"}
	tried := make(map[int]bool)
	matches := 0
	for _, kw := range keywords {
		offset := 0
		for matches < 64 {
			rel := strings.Index(lower[offset:], kw)
			if rel < 0 {
				break
			}
			pos := offset + rel
			offset = pos + len(kw)
			matches++

			minStart := pos - 16384
			if minStart < 0 {
				minStart = 0
			}
			candidatesTried := 0
			for idx := pos; idx >= minStart && candidatesTried < 24; idx-- {
				ch := raw[idx]
				if ch != '{' && ch != '[' {
					continue
				}
				if tried[idx] {
					continue
				}
				tried[idx] = true
				candidatesTried++
				var node any
				dec := json.NewDecoder(strings.NewReader(raw[idx:]))
				if dec.Decode(&node) == nil {
					if u, p, urls, ok := lunarisFindTurnInValue(node, false); ok {
						return u, p, urls, true
					}
				}
			}
		}
	}
	return "", "", nil, false
}

func lunarisFindTurnInValue(v any, underTurnKey bool) (string, string, []string, bool) {
	switch node := v.(type) {
	case map[string]any:
		if u, p, urls, ok := lunarisTurnFromMap(node, underTurnKey); ok {
			return u, p, urls, true
		}
		for _, priorityKey := range []string{"turn_server", "turnServer", "turn_servers", "turnServers", "ice_servers", "iceServers"} {
			if child, exists := node[priorityKey]; exists {
				if u, p, urls, ok := lunarisFindTurnInValue(child, true); ok {
					return u, p, urls, true
				}
			}
		}
		for key, child := range node {
			if key == "turn_server" || key == "turnServer" || key == "turn_servers" || key == "turnServers" || key == "ice_servers" || key == "iceServers" {
				continue
			}
			if u, p, urls, ok := lunarisFindTurnInValue(child, false); ok {
				return u, p, urls, true
			}
		}
	case []any:
		for _, item := range node {
			if u, p, urls, ok := lunarisFindTurnInValue(item, underTurnKey); ok {
				return u, p, urls, true
			}
		}
	}
	return "", "", nil, false
}

func lunarisTurnFromMap(m map[string]any, underTurnKey bool) (string, string, []string, bool) {
	user, _ := m["username"].(string)
	user = strings.TrimSpace(user)
	pass, _ := m["credential"].(string)
	if strings.TrimSpace(pass) == "" {
		pass, _ = m["password"].(string)
	}
	pass = strings.TrimSpace(pass)
	if user == "" || pass == "" {
		return "", "", nil, false
	}

	rawURLs := m["urls"]
	if rawURLs == nil {
		rawURLs = m["url"]
	}
	var urls []string
	appendURL := func(raw string) {
		trimmed := strings.TrimSpace(raw)
		if trimmed == "" {
			return
		}
		lu := strings.ToLower(trimmed)
		if strings.HasPrefix(lu, "stun:") || strings.HasPrefix(lu, "stuns:") {
			return
		}
		if strings.HasPrefix(lu, "turns:") {
			trimmed = "turns:" + strings.TrimPrefix(trimmed[len("turns:"):], "//")
		} else if strings.HasPrefix(lu, "turn:") {
			trimmed = "turn:" + strings.TrimPrefix(trimmed[len("turn:"):], "//")
		}
		urls = append(urls, trimmed)
	}
	switch typed := rawURLs.(type) {
	case string:
		appendURL(typed)
	case []any:
		for _, item := range typed {
			if s, ok := item.(string); ok {
				appendURL(s)
			}
		}
	}
	if len(urls) == 0 {
		return "", "", nil, false
	}
	hasTurnScheme := false
	for _, u := range urls {
		lu := strings.ToLower(u)
		if strings.HasPrefix(lu, "turn:") || strings.HasPrefix(lu, "turns:") {
			hasTurnScheme = true
			break
		}
	}
	if !underTurnKey && !hasTurnScheme {
		return "", "", nil, false
	}
	return user, pass, urls, true
}

func lunarisBrowserCandidates(preferred string) []string {
	var out []string
	seen := make(map[string]bool)
	add := func(candidate string) {
		trimmed := strings.TrimSpace(candidate)
		if trimmed == "" {
			return
		}
		info, err := os.Stat(trimmed)
		if err != nil || info.IsDir() {
			return
		}
		cleaned := filepath.Clean(trimmed)
		key := cleaned
		if runtime.GOOS == "windows" {
			key = strings.ToLower(cleaned)
		}
		if seen[key] {
			return
		}
		seen[key] = true
		out = append(out, cleaned)
	}

	if preferred != "" && (lunarisIsFirefoxBrowser(preferred) || lunarisIsChromiumBrowser(preferred)) {
		add(preferred)
	}
	if def := lunarisDefaultBrowserExecutable(); def != "" {
		if lunarisIsFirefoxBrowser(def) || lunarisIsChromiumBrowser(def) {
			add(def)
		}
	}
	if runtime.GOOS == "windows" {
		for _, rel := range []string{
			filepath.Join("Microsoft", "Edge", "Application", "msedge.exe"),
			filepath.Join("Google", "Chrome", "Application", "chrome.exe"),
			filepath.Join("BraveSoftware", "Brave-Browser", "Application", "brave.exe"),
			filepath.Join("Mozilla Firefox", "firefox.exe"),
			filepath.Join("Yandex", "YandexBrowser", "Application", "browser.exe"),
		} {
			for _, key := range []string{"ProgramFiles", "ProgramFiles(x86)", "LOCALAPPDATA"} {
				root := os.Getenv(key)
				if root == "" {
					continue
				}
				add(filepath.Join(root, rel))
			}
		}
		for _, name := range []string{"msedge", "msedge.exe", "chrome", "chrome.exe", "brave", "brave.exe", "firefox", "firefox.exe"} {
			if path, err := exec.LookPath(name); err == nil {
				add(path)
			}
		}
	}
	if edge := edgeExecutable(); edge != "" {
		add(edge)
	}
	for _, name := range []string{"google-chrome", "chromium", "chromium-browser", "brave-browser", "firefox", "firefox-esr"} {
		if path, err := exec.LookPath(name); err == nil {
			add(path)
		}
	}
	return out
}

func lunarisBrowserExecutable() string {
	candidates := lunarisBrowserCandidates("")
	if len(candidates) == 0 {
		return ""
	}
	return candidates[0]
}

func lunarisIsBrowserUnavailableErr(err error) bool {
	if err == nil {
		return false
	}
	msg := strings.ToLower(err.Error())
	return strings.Contains(msg, "browser_unavailable") ||
		strings.Contains(msg, "executable file not found") ||
		strings.Contains(msg, "cannot find the file")
}

func lunarisWaitForChromiumProfileUnlock(ctx context.Context, profileDir string) {
	if strings.TrimSpace(profileDir) == "" {
		return
	}
	locks := []string{
		filepath.Join(profileDir, "SingletonLock"),
		filepath.Join(profileDir, "lockfile"),
	}
	for wait := 0; wait < 16; wait++ {
		locked := false
		for _, lock := range locks {
			if err := os.Remove(lock); err != nil && !os.IsNotExist(err) {
				locked = true
			}
		}
		if !locked {
			return
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(150 * time.Millisecond):
		}
	}
}

func lunarisBrowserOptions(exePath, profileDir string, visible bool) []chromedp.ExecAllocatorOption {
	opts := append([]chromedp.ExecAllocatorOption{}, chromedp.DefaultExecAllocatorOptions[:]...)
	if exePath != "" {
		opts = append(opts, chromedp.ExecPath(exePath))
	}
	headlessOpt := chromedp.Flag("headless", "new")
	if visible {
		headlessOpt = chromedp.Flag("headless", false)
	}
	opts = append(
		opts,
		headlessOpt,
		chromedp.UserDataDir(profileDir),
		chromedp.WindowSize(520, 740),
		chromedp.Flag("remote-debugging-address", "127.0.0.1"),
		chromedp.Flag("disable-blink-features", "AutomationControlled"),
		chromedp.Flag("disable-features", "ExternalProtocolDialog,ExternalProtocolDialogShowAlwaysOpenCheckbox"),
		chromedp.Flag("use-fake-ui-for-media-stream", true),
		chromedp.Flag("use-fake-device-for-media-stream", true),
		chromedp.Flag("autoplay-policy", "no-user-gesture-required"),
		chromedp.Flag("no-first-run", true),
		chromedp.Flag("no-default-browser-check", true),
	)
	return opts
}

func lunarisNavigateNonBlocking(ctx context.Context, targetURL string) (string, error) {
	var errorText string
	err := chromedp.Run(ctx, chromedp.ActionFunc(func(c context.Context) error {
		_, _, errText, _, err := cdppage.Navigate(targetURL).Do(c)
		errorText = errText
		if err != nil {
			return err
		}
		if errText != "" && errText != "net::ERR_ABORTED" {
			return fmt.Errorf("navigation error: %s", errText)
		}
		return nil
	}))
	return errorText, err
}

func lunarisIsContextClosed(ctx context.Context, err error) bool {
	if ctx.Err() != nil {
		return true
	}
	if err == nil {
		return false
	}
	if errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) {
		return true
	}
	msg := strings.ToLower(err.Error())
	return strings.Contains(msg, "target closed") ||
		strings.Contains(msg, "session closed") ||
		strings.Contains(msg, "browser has been closed") ||
		strings.Contains(msg, "use of closed network connection")
}

func lunarisDesktopVKLogin(profileDir string) error {
	profileDir = strings.TrimSpace(profileDir)
	if profileDir == "" {
		return errors.New("empty VK profile directory")
	}
	if err := os.MkdirAll(profileDir, 0700); err != nil {
		return err
	}
	candidates := lunarisBrowserCandidates(lunarisReadSavedVKBrowser(profileDir))
	if len(candidates) == 0 {
		return errors.New("browser_unavailable: no supported desktop browser found")
	}
	var lastErr error
	for _, exePath := range candidates {
		err := lunarisDesktopVKLoginWithBrowser(exePath, profileDir)
		if err == nil {
			return nil
		}
		lastErr = err
		if !lunarisIsBrowserUnavailableErr(err) {
			return err
		}
		log.Printf("[VK Auth] Browser unavailable (%s): %v", exePath, err)
	}
	return lastErr
}

func lunarisDesktopVKLoginWithBrowser(exePath, profileDir string) error {
	if lunarisIsFirefoxBrowser(exePath) {
		return lunarisFirefoxVKLogin(exePath, profileDir)
	}
	log.Printf("[VK Auth] Opening default browser: %s", exePath)
	ctx, cancel := context.WithTimeout(context.Background(), lunarisVKVisibleTimeout)
	defer cancel()

	lunarisWaitForChromiumProfileUnlock(ctx, profileDir)
	alloc, closeAlloc := chromedp.NewExecAllocator(ctx, lunarisBrowserOptions(exePath, profileDir, true)...)
	defer closeAlloc()
	page, closePage := chromedp.NewContext(alloc)
	defer closePage()

	if err := chromedp.Run(page, network.Enable()); err != nil {
		return fmt.Errorf("browser_unavailable: %w", err)
	}
	if _, err := lunarisNavigateNonBlocking(page, "https://m.vk.ru/login"); err != nil {
		if lunarisIsContextClosed(page, err) {
			return errors.New("VK account auth cancelled")
		}
		if _, err2 := lunarisNavigateNonBlocking(page, "https://vk.ru/login"); err2 != nil && lunarisIsContextClosed(page, err2) {
			return errors.New("VK account auth cancelled")
		}
	}

	ticker := time.NewTicker(700 * time.Millisecond)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return fmt.Errorf("VK account auth timeout: %w", ctx.Err())
		case <-page.Done():
			return errors.New("VK account auth cancelled")
		case <-ticker.C:
			var currentURL string
			if err := chromedp.Run(page, chromedp.Location(&currentURL)); err != nil {
				if lunarisIsContextClosed(page, err) {
					return errors.New("VK account auth cancelled")
				}
				continue
			}
			if lunarisHasRemixSid(page) && !lunarisIsOnVKLoginFlow(currentURL) {
				// A normal browser shutdown persists the session for the carrier process.
				if err := chromedp.Cancel(page); err != nil {
					return err
				}
				lunarisWriteVKSessionMarker(profileDir, exePath)
				return nil
			}
		}
	}
}

const lunarisTurnInterceptCoreJS = `
	if (window.__lunarisTurnHooked) return;
	window.__lunarisTurnHooked = true;
	function hasTurnHint(text) {
		if (typeof text !== 'string' || text.length < 16) return false;
		var lower = text.toLowerCase();
		return lower.indexOf('turn_server') !== -1 ||
			lower.indexOf('turnserver') !== -1 ||
			lower.indexOf('iceserver') !== -1 ||
			lower.indexOf('ice_server') !== -1 ||
			lower.indexOf('turn:') !== -1 ||
			lower.indexOf('turns:') !== -1;
	}
	function pushTurnBody(arr, text) {
		if (!Array.isArray(arr) || typeof text !== 'string' || !text) return;
		for (var i = 0; i < arr.length; i++) {
			if (arr[i] === text) return;
		}
		if (arr.length >= 48) arr.shift();
		arr.push(text);
	}
	function emitTurnBody(text, verified) {
		if (typeof text !== 'string' || !text) return;
		if (!Array.isArray(window.__lunarisTurnBodies)) window.__lunarisTurnBodies = [];
		if (verified) {
			window.__lunarisTurnVerified = text;
			window.__lunarisTurnBody = text;
		} else {
			pushTurnBody(window.__lunarisTurnBodies, text);
			if (!window.__lunarisTurnVerified) window.__lunarisTurnBody = text;
		}
		try {
			if (window.top && window.top !== window) {
				try {
					if (!Array.isArray(window.top.__lunarisTurnBodies)) window.top.__lunarisTurnBodies = [];
					if (verified) {
						window.top.__lunarisTurnVerified = text;
						window.top.__lunarisTurnBody = text;
					} else {
						pushTurnBody(window.top.__lunarisTurnBodies, text);
						if (!window.top.__lunarisTurnVerified) window.top.__lunarisTurnBody = text;
					}
				} catch (e) {}
				try { window.top.postMessage({ __lunarisTurnBody: text, __lunarisTurnVerified: !!verified }, '*'); } catch (e) {}
			}
		} catch (e) {}
	}
	function captureText(text) {
		if (hasTurnHint(text)) {
			emitTurnBody(text, false);
		}
	}
	function captureIceServers(servers) {
		if (!Array.isArray(servers)) return;
		for (var i = 0; i < servers.length; i++) {
			var s = servers[i];
			if (!s || !s.username || !s.credential) continue;
			var raw = s.urls || s.url;
			var list = Array.isArray(raw) ? raw : (typeof raw === 'string' ? [raw] : []);
			var turnUrls = [];
			for (var j = 0; j < list.length; j++) {
				var u = String(list[j] || '').trim();
				if (/^turns?:/i.test(u)) turnUrls.push(u);
			}
			if (turnUrls.length > 0) {
				emitTurnBody(JSON.stringify({
					turn_server: {
						username: String(s.username),
						credential: String(s.credential),
						urls: turnUrls
					}
				}), true);
				return;
			}
		}
	}
	window.addEventListener('message', function(ev) {
		try {
			if (ev && ev.data && typeof ev.data.__lunarisTurnBody === 'string') {
				if (!Array.isArray(window.__lunarisTurnBodies)) window.__lunarisTurnBodies = [];
				if (ev.data.__lunarisTurnVerified) {
					window.__lunarisTurnVerified = ev.data.__lunarisTurnBody;
					window.__lunarisTurnBody = ev.data.__lunarisTurnBody;
				} else {
					pushTurnBody(window.__lunarisTurnBodies, ev.data.__lunarisTurnBody);
					if (!window.__lunarisTurnVerified) window.__lunarisTurnBody = ev.data.__lunarisTurnBody;
				}
			}
		} catch (e) {}
	});
	document.addEventListener('click', function(ev) {
		try {
			var a = ev.target && ev.target.closest ? ev.target.closest('a[href]') : null;
			if (!a) return;
			var href = String(a.getAttribute('href') || '').trim().toLowerCase();
			if (href.indexOf('vkcalls://') === 0 || href.indexOf('vk://') === 0 || href.indexOf('intent://') === 0) {
				ev.preventDefault();
				ev.stopPropagation();
			}
		} catch (e) {}
	}, true);
	if (typeof window.fetch === 'function') {
		var origFetch = window.fetch.bind(window);
		window.fetch = function() {
			return origFetch.apply(window, arguments).then(function(resp) {
				try {
					resp.clone().text().then(captureText).catch(function() {});
				} catch (e) {}
				return resp;
			});
		};
	}
	if (typeof XMLHttpRequest !== 'undefined') {
		var origSend = XMLHttpRequest.prototype.send;
		XMLHttpRequest.prototype.send = function() {
			this.addEventListener('load', function() {
				try {
					if (this.responseType === 'json' && this.response) {
						captureText(JSON.stringify(this.response));
					} else if ((!this.responseType || this.responseType === 'text') && typeof this.responseText === 'string') {
						captureText(this.responseText);
					}
				} catch (e) {}
			});
			return origSend.apply(this, arguments);
		};
	}
	if (typeof window.WebSocket === 'function') {
		var OrigWS = window.WebSocket;
		var WrappedWS = function(url, protocols) {
			var ws = protocols !== undefined ? new OrigWS(url, protocols) : new OrigWS(url);
			try {
				ws.addEventListener('message', function(ev) {
					if (ev && typeof ev.data === 'string') {
						captureText(ev.data);
					}
				});
			} catch (e) {}
			return ws;
		};
		WrappedWS.prototype = OrigWS.prototype;
		WrappedWS.CONNECTING = OrigWS.CONNECTING;
		WrappedWS.OPEN = OrigWS.OPEN;
		WrappedWS.CLOSING = OrigWS.CLOSING;
		WrappedWS.CLOSED = OrigWS.CLOSED;
		window.WebSocket = WrappedWS;
	}
	function hookRTC(name) {
		var OrigPC = window[name];
		if (typeof OrigPC !== 'function') return;
		var WrappedPC = function(config, constraints) {
			try {
				if (config && config.iceServers) captureIceServers(config.iceServers);
			} catch (e) {}
			return constraints !== undefined ? new OrigPC(config, constraints) : new OrigPC(config);
		};
		WrappedPC.prototype = OrigPC.prototype;
		if (OrigPC.prototype && typeof OrigPC.prototype.setConfiguration === 'function') {
			var origSetConfig = OrigPC.prototype.setConfiguration;
			OrigPC.prototype.setConfiguration = function(config) {
				try {
					if (config && config.iceServers) captureIceServers(config.iceServers);
				} catch (e) {}
				return origSetConfig.apply(this, arguments);
			};
		}
		window[name] = WrappedPC;
	}
	hookRTC('RTCPeerConnection');
	hookRTC('webkitRTCPeerConnection');
`

const lunarisTurnInterceptIIFE = "(function(){" + lunarisTurnInterceptCoreJS + "})();"

const lunarisReadCapturedTurnJS = `(function(){
	var list = [];
	if (typeof window.__lunarisTurnVerified === 'string' && window.__lunarisTurnVerified) {
		list.push(window.__lunarisTurnVerified);
	}
	if (Array.isArray(window.__lunarisTurnBodies)) {
		for (var i = 0; i < window.__lunarisTurnBodies.length; i++) {
			if (typeof window.__lunarisTurnBodies[i] === 'string' && window.__lunarisTurnBodies[i]) {
				list.push(window.__lunarisTurnBodies[i]);
			}
		}
	}
	if (typeof window.__lunarisTurnBody === 'string' && window.__lunarisTurnBody) {
		list.push(window.__lunarisTurnBody);
	}
	return list.length ? JSON.stringify(list) : '';
})()`

const lunarisAutoJoinJS = `
(function() {
	var rejectPhrases = [
		'открыть в приложении',
		'open in app',
		'open in the',
		'vk звонки',
		'скачать приложение',
		'установить приложение'
	];
	function norm(s) { return (s || '').replace(/\s+/g, ' ').trim().toLowerCase(); }
	function elementText(el) { return norm(el.innerText || el.textContent || el.value || el.getAttribute('aria-label') || ''); }
	function isVisible(el) {
		try {
			var r = el.getBoundingClientRect();
			return r.width > 0 && r.height > 0;
		} catch (e) {
			return true;
		}
	}
	function scoreElement(el) {
		if (!isVisible(el)) return -1;
		var href = norm(el.getAttribute && el.getAttribute('href'));
		if (href && (href.indexOf('vkcalls://') === 0 || href.indexOf('vk://') === 0 || href.indexOf('intent://') === 0)) return -1;
		var text = elementText(el);
		if (!text || text.length > 120) return -1;
		for (var r = 0; r < rejectPhrases.length; r++) {
			if (text.indexOf(rejectPhrases[r]) !== -1) return -1;
		}
		if (text.indexOf('продолжить в браузере') !== -1 && text.indexOf('открыть') !== -1 && text.length > 30) return -1;
		if (text === 'продолжить в браузере' || text === 'continue in browser') return 100;
		if (text.indexOf('продолжить в браузере') !== -1) return 90 - Math.min(text.length, 80);
		if (text.indexOf('continue in browser') !== -1) return 85 - Math.min(text.length, 80);
		if (text === 'присоединиться' || text === 'join' || text === 'join call') return 95;
		if (text.indexOf('присоединиться к звонку через браузер') !== -1) return 75;
		if (text.indexOf('присоединиться через браузер') !== -1) return 70;
		if (text.indexOf('присоединиться к звонку') !== -1) return 65;
		if (text.indexOf('подключиться к звонку') !== -1) return 64;
		if (text.indexOf('войти без камеры') !== -1 || text.indexOf('войти без микрофона') !== -1) return 62;
		if (text.indexOf('продолжить без камеры') !== -1 || text.indexOf('продолжить без микрофона') !== -1) return 60;
		if (text.indexOf('присоединиться') !== -1 && text.length <= 40) return 55;
		if (text.indexOf('подключиться') !== -1 && text.length <= 40) return 54;
		if (text.indexOf('войти в звонок') !== -1) return 52;
		if (text === 'продолжить' || text === 'continue') return 40;
		if (text.indexOf('продолжить') !== -1 && text.length <= 25) return 35;
		return -1;
	}
	function hasBetterChild(el, parentScore) {
		var kids = el.querySelectorAll('button, a, [role="button"], input[type="button"], input[type="submit"]');
		for (var i = 0; i < kids.length; i++) {
			if (kids[i] === el) continue;
			if (scoreElement(kids[i]) >= parentScore) return true;
		}
		return false;
	}
	function pickBest(minScore) {
		var nodes = document.querySelectorAll('button, a, [role="button"], input[type="button"], input[type="submit"], .vkuiButton, [class*="Button"]');
		var best = null, bestScore = -1, bestLen = 9999;
		for (var i = 0; i < nodes.length; i++) {
			var el = nodes[i];
			var sc = scoreElement(el);
			if (sc < minScore || hasBetterChild(el, sc)) continue;
			var tlen = elementText(el).length;
			if (sc > bestScore || (sc === bestScore && tlen < bestLen)) {
				best = el; bestScore = sc; bestLen = tlen;
			}
		}
		return best;
	}
	var now = Date.now();
	if (window.__lunaris_last_click && now - window.__lunaris_last_click < 2200) return '';
	var btn = pickBest(50) || pickBest(35);
	if (!btn) return '';
	window.__lunaris_last_click = now;
	try { btn.scrollIntoView({block:'center', inline:'nearest'}); } catch (e) {}
	try {
		if (typeof btn.click === 'function') {
			btn.click();
		} else {
			btn.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true, view: window }));
		}
	} catch (e) {}
	return 'clicked';
})()
`

const lunarisPage404JS = `(function(){var t=(document.body&&document.body.innerText)||'';return (t.indexOf('Такой страницы нет')!==-1||t.indexOf('Страница не найдена')!==-1)?'404':'';})()`

var errLunarisCallNotFound error = &CallUnavailableError{Code: 954, Message: "VK call link not found"}

func lunarisRunDesktopJoin(parent context.Context, profileDir, hash string, visible bool) (string, string, []string, error) {
	if err := os.MkdirAll(profileDir, 0700); err != nil {
		return "", "", nil, err
	}
	candidates := lunarisBrowserCandidates(lunarisReadSavedVKBrowser(profileDir))
	if len(candidates) == 0 {
		return "", "", nil, errors.New("browser_unavailable: no supported desktop browser found")
	}
	var lastErr error
	for _, exePath := range candidates {
		user, pass, urls, err := lunarisRunDesktopJoinWithBrowser(parent, exePath, profileDir, hash, visible)
		if err == nil {
			return user, pass, urls, nil
		}
		lastErr = err
		if !lunarisIsBrowserUnavailableErr(err) || parent.Err() != nil {
			return "", "", nil, err
		}
		log.Printf("[VK Auth] Browser unavailable (%s): %v", exePath, err)
	}
	return "", "", nil, lastErr
}

func lunarisRunDesktopJoinWithBrowser(parent context.Context, exePath, profileDir, hash string, visible bool) (string, string, []string, error) {
	if lunarisIsFirefoxBrowser(exePath) {
		return lunarisFirefoxDesktopJoin(parent, exePath, profileDir, hash, visible)
	}
	timeout := lunarisVKSilentTimeout
	if visible {
		timeout = lunarisVKVisibleTimeout
	}
	ctx, cancel := context.WithTimeout(parent, timeout)
	defer cancel()

	lunarisWaitForChromiumProfileUnlock(ctx, profileDir)
	alloc, closeAlloc := chromedp.NewExecAllocator(ctx, lunarisBrowserOptions(exePath, profileDir, visible)...)
	defer closeAlloc()
	page, closePage := chromedp.NewContext(alloc)
	defer closePage()

	type turnResult struct {
		user string
		pass string
		urls []string
	}
	found := make(chan turnResult, 1)
	emitTurn := func(body []byte) {
		if user, pass, urls, ok := lunarisExtractTurnServer(body); ok {
			select {
			case found <- turnResult{user: user, pass: pass, urls: urls}:
			default:
			}
		}
	}

	attachListener := func(tabCtx context.Context) {
		var mu sync.Mutex
		pending := make(map[network.RequestID]bool)
		chromedp.ListenTarget(tabCtx, func(event any) {
			switch e := event.(type) {
			case *network.EventResponseReceived:
				if lunarisIsVKHost(e.Response.URL) {
					mime := strings.ToLower(e.Response.MimeType)
					if strings.Contains(mime, "json") || strings.Contains(mime, "text") || strings.Contains(mime, "javascript") || mime == "" {
						mu.Lock()
						pending[e.RequestID] = true
						mu.Unlock()
					}
				}
			case *network.EventLoadingFinished:
				mu.Lock()
				matched := pending[e.RequestID]
				delete(pending, e.RequestID)
				mu.Unlock()
				if !matched {
					return
				}
				go func() {
					var body []byte
					if chromedp.Run(tabCtx, chromedp.ActionFunc(func(c context.Context) error {
						var err error
						body, err = network.GetResponseBody(e.RequestID).Do(c)
						return err
					})) != nil {
						return
					}
					emitTurn(body)
				}()
			case *network.EventWebSocketFrameReceived:
				if e.Response != nil && e.Response.PayloadData != "" {
					emitTurn([]byte(e.Response.PayloadData))
				}
			}
		})
	}
	attachListener(page)

	attachedTabs := make(map[target.ID]context.Context)
	var extraCancels []context.CancelFunc
	defer func() {
		for _, cancelTab := range extraCancels {
			cancelTab()
		}
	}()

	navigation := lunarisCallNavigation{candidates: lunarisJoinURLCandidates(hash)}
	navigate := func(target string) error {
		_, err := lunarisNavigateNonBlocking(page, target)
		return err
	}
	awaitingLogin := visible && !lunarisHasSavedVKSessionForBrowser(profileDir, exePath)

	if err := chromedp.Run(page,
		network.Enable(),
		chromedp.ActionFunc(func(c context.Context) error {
			_, err := cdppage.AddScriptToEvaluateOnNewDocument(lunarisTurnInterceptIIFE).Do(c)
			return err
		}),
	); err != nil {
		if ctx.Err() != nil {
			if errors.Is(parent.Err(), context.Canceled) {
				return "", "", nil, errors.New("VK account auth cancelled")
			}
			return "", "", nil, fmt.Errorf("VK account auth timeout: %w", ctx.Err())
		}
		if lunarisIsContextClosed(page, err) {
			return "", "", nil, errors.New("VK account auth cancelled")
		}
		return "", "", nil, fmt.Errorf("browser_unavailable: %w", err)
	}
	if awaitingLogin {
		fmt.Println("LUNARIS_QWDTT_STAGE vk_login")
		if err := navigate("https://m.vk.ru/login"); err != nil {
			if lunarisIsContextClosed(page, err) {
				return "", "", nil, errors.New("VK account auth cancelled")
			}
			if err := navigate("https://vk.ru/login"); err != nil {
				return "", "", nil, err
			}
		}
	} else if err := navigation.advance(navigate, false); err != nil {
		return "", "", nil, err
	}
	if c := chromedp.FromContext(page); c != nil && c.Target != nil {
		attachedTabs[c.Target.TargetID] = page
	}

	ticker := time.NewTicker(700 * time.Millisecond)
	defer ticker.Stop()
	for {
		select {
		case res := <-found:
			_ = chromedp.Cancel(page)
			lunarisWriteVKSessionMarker(profileDir, exePath)
			return res.user, res.pass, res.urls, nil
		case <-ctx.Done():
			if errors.Is(parent.Err(), context.Canceled) {
				return "", "", nil, errors.New("VK account auth cancelled")
			}
			return "", "", nil, fmt.Errorf("VK account auth timeout: %w", ctx.Err())
		case <-page.Done():
			return "", "", nil, errors.New("VK account auth cancelled")
		case <-ticker.C:
			// Attach to any newly opened VK tabs/popups/iframes and inspect their JS capture buffers too.
			if targets, err := chromedp.Targets(page); err == nil {
				for _, info := range targets {
					if info == nil {
						continue
					}
					if info.Type != "page" && !(info.Type == "iframe" && lunarisIsVKHost(info.URL)) {
						continue
					}
					if _, exists := attachedTabs[info.TargetID]; exists {
						continue
					}
					if !lunarisIsVKHost(info.URL) && info.URL != "" && info.URL != "about:blank" {
						continue
					}
					tabCtx, cancelTab := chromedp.NewContext(page, chromedp.WithTargetID(info.TargetID))
					extraCancels = append(extraCancels, cancelTab)
					attachedTabs[info.TargetID] = tabCtx
					attachListener(tabCtx)
					_ = chromedp.Run(tabCtx,
						network.Enable(),
						chromedp.ActionFunc(func(c context.Context) error {
							_, err := cdppage.AddScriptToEvaluateOnNewDocument(lunarisTurnInterceptIIFE).Do(c)
							return err
						}),
						chromedp.Evaluate(lunarisTurnInterceptIIFE, nil),
					)
				}
			}

			// Check JS-intercepted TURN credentials across all attached tabs (handles iframes, WebSockets, RTCPeerConnection).
			for _, tabCtx := range attachedTabs {
				var captured string
				if chromedp.Run(tabCtx, chromedp.Evaluate(lunarisReadCapturedTurnJS, &captured)) == nil && captured != "" {
					if user, pass, urls, ok := lunarisExtractTurnFromCapturedJSON(captured); ok {
						_ = chromedp.Cancel(page)
						lunarisWriteVKSessionMarker(profileDir, exePath)
						return user, pass, urls, nil
					}
				}
			}

			var currentURL string
			if err := chromedp.Run(page, chromedp.Location(&currentURL)); err != nil {
				if lunarisIsContextClosed(page, err) {
					return "", "", nil, errors.New("VK account auth cancelled")
				}
				continue
			}
			if awaitingLogin {
				if lunarisHasRemixSid(page) && !lunarisIsOnVKLoginFlow(currentURL) {
					awaitingLogin = false
					lunarisWriteVKSessionMarker(profileDir, exePath)
					navigation = lunarisCallNavigation{candidates: navigation.candidates}
					if err := navigation.advance(navigate, false); err != nil {
						return "", "", nil, err
					}
				}
				continue
			}
			onLogin := currentURL != "" && currentURL != "about:blank" && lunarisIsOnVKLoginFlow(currentURL)
			if onLogin && visible && !lunarisHasRemixSid(page) {
				fmt.Println("LUNARIS_QWDTT_STAGE vk_login")
				awaitingLogin = true
				continue
			}
			var page404 string
			_ = chromedp.Run(page, chromedp.Evaluate(lunarisPage404JS, &page404))
			if onLogin || page404 == "404" || time.Now().After(navigation.deadline) {
				if err := navigation.advance(navigate, page404 == "404"); err != nil {
					return "", "", nil, err
				}
				continue
			}
			for _, tabCtx := range attachedTabs {
				var clicked string
				_ = chromedp.Run(tabCtx, chromedp.Evaluate(lunarisAutoJoinJS, &clicked))
			}
		}
	}
}

func lunarisFetchDesktopAccountTurnCreds(ctx context.Context, link string, streamID int) (string, string, []string, error) {
	link = strings.TrimSpace(link)
	if u, p, urls, ok := getInjectedTurnCreds(link); ok {
		return u, p, urls, nil
	}

	select {
	case lunarisDesktopVKSlot <- struct{}{}:
		defer func() { <-lunarisDesktopVKSlot }()
	case <-ctx.Done():
		return "", "", nil, ctx.Err()
	}

	if u, p, urls, ok := getInjectedTurnCreds(link); ok {
		return u, p, urls, nil
	}

	profileDir := strings.TrimSpace(lunarisVKProfileDir)
	if profileDir == "" {
		return "", "", nil, errors.New("VK account login required")
	}

	candidates := lunarisBrowserCandidates(lunarisReadSavedVKBrowser(profileDir))
	if len(candidates) == 0 {
		return "", "", nil, errors.New("browser_unavailable: no supported desktop browser found")
	}
	ctx, cancel := context.WithTimeout(ctx, lunarisVKVisibleTimeout-time.Second*10)
	defer cancel()
	if lunarisHasSavedVKSessionForBrowser(profileDir, candidates[0]) {
		fmt.Println("LUNARIS_QWDTT_STAGE vk_saved_session")
		user, pass, urls, err := lunarisRunDesktopJoin(ctx, profileDir, link, false)
		if err == nil {
			injectTurnCreds(link, user, pass, urls)
			if u, p, addrs, ok := getInjectedTurnCreds(link); ok {
				return u, p, addrs, nil
			}
			return user, pass, turnURLsToAddresses(urls), nil
		}
		if _, unavailable := asCallUnavailableError(err); unavailable || errors.Is(err, errLunarisCallNotFound) || ctx.Err() != nil {
			return "", "", nil, err
		}
		if desktopProbeOnly {
			return "", "", nil, err
		}
		log.Printf("[STREAM %d] [VK Auth] Silent join failed (%v), opening browser window...", streamID, err)
		select {
		case <-ctx.Done():
			return "", "", nil, ctx.Err()
		case <-time.After(350 * time.Millisecond):
		}
	} else if desktopProbeOnly {
		return "", "", nil, errors.New("VK account login required")
	}

	fmt.Println("LUNARIS_QWDTT_STAGE vk_browser")
	user, pass, urls, err := lunarisRunDesktopJoin(ctx, profileDir, link, true)
	if err != nil {
		return "", "", nil, err
	}
	injectTurnCreds(link, user, pass, urls)
	if u, p, addrs, ok := getInjectedTurnCreds(link); ok {
		return u, p, addrs, nil
	}
	return user, pass, turnURLsToAddresses(urls), nil
}
