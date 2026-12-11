//go:build !android

package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"

	"github.com/bogdanfinn/websocket"
)

func lunarisIsFirefoxBrowser(path string) bool {
	base := strings.ToLower(filepath.Base(strings.TrimSpace(path)))
	for _, token := range []string{"firefox", "librewolf", "waterfox", "floorp", "zen"} {
		if strings.Contains(base, token) {
			return true
		}
	}
	return false
}

func lunarisIsChromiumBrowser(path string) bool {
	base := strings.ToLower(filepath.Base(strings.TrimSpace(path)))
	for _, token := range []string{"chrome", "msedge", "edge", "brave", "vivaldi", "opera", "chromium", "browser", "thorium", "arc"} {
		if strings.Contains(base, token) {
			return true
		}
	}
	return false
}

func lunarisFirefoxProfileDir(profileDir string) string {
	return filepath.Join(profileDir, "firefox-profile")
}

type lunarisFirefoxBiDi struct {
	conn    *websocket.Conn
	id      int
	context string
	wait    time.Duration
}

func (c *lunarisFirefoxBiDi) call(method string, params any) (json.RawMessage, error) {
	c.id++
	id := c.id
	deadline := time.Now().Add(c.wait)
	_ = c.conn.SetWriteDeadline(deadline)
	_ = c.conn.SetReadDeadline(deadline)
	if err := c.conn.WriteJSON(map[string]any{
		"id":     id,
		"method": method,
		"params": params,
	}); err != nil {
		return nil, err
	}
	for {
		var resp struct {
			ID      int             `json:"id"`
			Type    string          `json:"type"`
			Result  json.RawMessage `json:"result"`
			Error   string          `json:"error"`
			Message string          `json:"message"`
		}
		if err := c.conn.ReadJSON(&resp); err != nil {
			return nil, err
		}
		if resp.ID != id {
			continue
		}
		if resp.Type == "error" || resp.Error != "" {
			if resp.Message != "" {
				return nil, fmt.Errorf("firefox bidi %s: %s (%s)", method, resp.Error, resp.Message)
			}
			return nil, fmt.Errorf("firefox bidi %s: %s", method, resp.Error)
		}
		return resp.Result, nil
	}
}

type lunarisBiDiTab struct {
	Context  string           `json:"context"`
	URL      string           `json:"url"`
	Children []lunarisBiDiTab `json:"children"`
}

func (c *lunarisFirefoxBiDi) tabs() ([]lunarisBiDiTab, error) {
	result, err := c.call("browsingContext.getTree", map[string]any{"maxDepth": 0})
	if err != nil {
		return nil, err
	}
	var tree struct {
		Contexts []lunarisBiDiTab `json:"contexts"`
	}
	if err := json.Unmarshal(result, &tree); err != nil {
		return nil, err
	}
	return tree.Contexts, nil
}

func (c *lunarisFirefoxBiDi) allContexts() ([]lunarisBiDiTab, error) {
	result, err := c.call("browsingContext.getTree", map[string]any{})
	if err != nil {
		return nil, err
	}
	var tree struct {
		Contexts []lunarisBiDiTab `json:"contexts"`
	}
	if err := json.Unmarshal(result, &tree); err != nil {
		return nil, err
	}
	var flat []lunarisBiDiTab
	var walk func(items []lunarisBiDiTab)
	walk = func(items []lunarisBiDiTab) {
		for _, item := range items {
			flat = append(flat, lunarisBiDiTab{Context: item.Context, URL: item.URL})
			if len(item.Children) > 0 {
				walk(item.Children)
			}
		}
	}
	walk(tree.Contexts)
	return flat, nil
}

func (c *lunarisFirefoxBiDi) createTab() (string, error) {
	result, err := c.call("browsingContext.create", map[string]any{"type": "tab"})
	if err != nil {
		return "", err
	}
	var created struct {
		Context string `json:"context"`
	}
	if err := json.Unmarshal(result, &created); err != nil {
		return "", err
	}
	if strings.TrimSpace(created.Context) == "" {
		return "", errors.New("firefox bidi browsingContext.create: empty context")
	}
	return created.Context, nil
}

func (c *lunarisFirefoxBiDi) navigate(targetURL string) error {
	_, err := c.call("browsingContext.navigate", map[string]any{
		"context": c.context,
		"url":     targetURL,
		"wait":    "none",
	})
	return err
}

func (c *lunarisFirefoxBiDi) evaluateString(expression string) (string, error) {
	return c.evaluateStringInContext(c.context, expression)
}

func (c *lunarisFirefoxBiDi) evaluateStringInContext(targetContext, expression string) (string, error) {
	result, err := c.call("script.evaluate", map[string]any{
		"expression":   expression,
		"target":       map[string]any{"context": targetContext},
		"awaitPromise": false,
	})
	if err != nil {
		return "", err
	}
	var parsed struct {
		Type   string `json:"type"`
		Result struct {
			Type  string `json:"type"`
			Value any    `json:"value"`
		} `json:"result"`
	}
	if err := json.Unmarshal(result, &parsed); err != nil {
		return "", err
	}
	if parsed.Type == "exception" {
		return "", errors.New("script exception")
	}
	if s, ok := parsed.Result.Value.(string); ok {
		return s, nil
	}
	return "", nil
}

func (c *lunarisFirefoxBiDi) addPreloadScript(fnDecl string) error {
	_, err := c.call("script.addPreloadScript", map[string]any{
		"functionDeclaration": fnDecl,
	})
	return err
}

func (c *lunarisFirefoxBiDi) hasRemixSid() bool {
	result, err := c.call("storage.getCookies", map[string]any{})
	if err != nil {
		return false
	}
	var data struct {
		Cookies []struct {
			Name   string `json:"name"`
			Domain string `json:"domain"`
			Value  struct {
				Type  string `json:"type"`
				Value string `json:"value"`
			} `json:"value"`
		} `json:"cookies"`
	}
	if err := json.Unmarshal(result, &data); err != nil {
		return false
	}
	for _, cookie := range data.Cookies {
		if cookie.Name != "remixsid" || cookie.Value.Type != "string" {
			continue
		}
		if len(strings.TrimSpace(cookie.Value.Value)) < 8 {
			continue
		}
		domain := strings.TrimPrefix(strings.ToLower(strings.TrimSpace(cookie.Domain)), ".")
		if domain == "vk.com" || domain == "vk.ru" || strings.HasSuffix(domain, ".vk.com") || strings.HasSuffix(domain, ".vk.ru") {
			return true
		}
	}
	return false
}

func (c *lunarisFirefoxBiDi) closeBrowser() {
	c.wait = 2 * time.Second
	_, _ = c.call("browser.close", map[string]any{})
}

func lunarisWriteFirefoxUserPrefs(ffProfile string) {
	const prefs = `// Managed by Lunaris for VK call join automation.
user_pref("browser.launcherProcess.enabled", false);
user_pref("media.navigator.permission.disabled", true);
user_pref("media.navigator.streams.fake", true);
user_pref("network.protocol-handler.external.vk", false);
user_pref("network.protocol-handler.external.vkcalls", false);
user_pref("network.protocol-handler.warn-external.vk", false);
user_pref("network.protocol-handler.warn-external.vkcalls", false);
user_pref("network.protocol-handler.expose-all", false);
`
	_ = os.WriteFile(filepath.Join(ffProfile, "user.js"), []byte(prefs), 0600)
}

func lunarisParseFirefoxBiDiEndpoint(line string) (string, bool) {
	const prefix = "WebDriver BiDi listening on "
	idx := strings.Index(line, prefix)
	if idx < 0 {
		return "", false
	}
	raw := strings.TrimSpace(line[idx+len(prefix):])
	if fields := strings.Fields(raw); len(fields) > 0 {
		raw = fields[0]
	}
	ep, err := url.Parse(raw)
	if err != nil || ep.Scheme != "ws" || ep.Port() == "" {
		return "", false
	}
	host := strings.ToLower(ep.Hostname())
	if host != "127.0.0.1" && host != "localhost" && host != "::1" {
		return "", false
	}
	ep.Path = "/session"
	return ep.String(), true
}

func lunarisReadFirefoxDevToolsActivePort(ffProfile string) (string, bool) {
	data, err := os.ReadFile(filepath.Join(ffProfile, "DevToolsActivePort"))
	if err != nil {
		return "", false
	}
	for _, line := range strings.Split(strings.ReplaceAll(string(data), "\r\n", "\n"), "\n") {
		trimmed := strings.TrimSpace(line)
		if trimmed == "" {
			continue
		}
		port, err := strconv.Atoi(trimmed)
		if err != nil || port < 1 || port > 65535 {
			return "", false
		}
		return fmt.Sprintf("ws://127.0.0.1:%d/session", port), true
	}
	return "", false
}

func lunarisReadFirefoxBiDiServerJSON(ffProfile string) (string, bool) {
	data, err := os.ReadFile(filepath.Join(ffProfile, "WebDriverBiDiServer.json"))
	if err != nil {
		return "", false
	}
	var server struct {
		WSHost string `json:"ws_host"`
		WSPort int    `json:"ws_port"`
	}
	if err := json.Unmarshal(data, &server); err != nil {
		return "", false
	}
	if server.WSPort < 1 || server.WSPort > 65535 {
		return "", false
	}
	host := strings.TrimSpace(server.WSHost)
	host = strings.TrimPrefix(host, "[")
	host = strings.TrimSuffix(host, "]")
	if host == "" {
		host = "127.0.0.1"
	}
	lowerHost := strings.ToLower(host)
	if lowerHost != "127.0.0.1" && lowerHost != "localhost" && lowerHost != "::1" {
		return "", false
	}
	if lowerHost == "localhost" {
		host = "localhost"
	}
	return fmt.Sprintf("ws://%s/session", net.JoinHostPort(host, strconv.Itoa(server.WSPort))), true
}

func lunarisReserveLocalPort() int {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0
	}
	defer ln.Close()
	addr, ok := ln.Addr().(*net.TCPAddr)
	if !ok || addr.Port < 1 || addr.Port > 65535 {
		return 0
	}
	return addr.Port
}

func lunarisFirefoxBiDiEndpointCandidates(discovered []string, reservedPort int) []string {
	var out []string
	seen := make(map[string]bool)
	add := func(ep string) {
		ep = strings.TrimSpace(ep)
		if ep == "" || seen[ep] {
			return
		}
		seen[ep] = true
		out = append(out, ep)
	}
	for _, ep := range discovered {
		ep = strings.TrimSpace(ep)
		if ep == "" {
			continue
		}
		if parsed, err := url.Parse(ep); err == nil && strings.EqualFold(parsed.Hostname(), "localhost") && parsed.Port() != "" {
			port := parsed.Port()
			path := parsed.Path
			if path == "" {
				path = "/session"
			}
			add(fmt.Sprintf("ws://127.0.0.1:%s%s", port, path))
			add(fmt.Sprintf("ws://[::1]:%s%s", port, path))
		}
		add(ep)
	}
	if reservedPort > 0 && reservedPort <= 65535 {
		add(fmt.Sprintf("ws://127.0.0.1:%d/session", reservedPort))
		add(fmt.Sprintf("ws://[::1]:%d/session", reservedPort))
	}
	return out
}

func lunarisFirefoxBiDiDialer() *websocket.Dialer {
	return &websocket.Dialer{
		HandshakeTimeout: 3 * time.Second,
	}
}

func lunarisConnectFirefoxBiDi(ctx context.Context, endpoint string) (*lunarisFirefoxBiDi, error) {
	dialCtx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()

	conn, _, err := lunarisFirefoxBiDiDialer().DialContext(dialCtx, endpoint, nil)
	if err != nil {
		return nil, fmt.Errorf("browser_unavailable: connect Firefox BiDi: %w", err)
	}

	client := &lunarisFirefoxBiDi{
		conn: conn,
		wait: 10 * time.Second,
	}
	if _, err := client.call("session.new", map[string]any{"capabilities": map[string]any{}}); err != nil {
		_ = conn.Close()
		return nil, fmt.Errorf("browser_unavailable: Firefox session.new: %w", err)
	}

	client.wait = 20 * time.Second
	tabDeadline := time.Now().Add(5 * time.Second)
	for {
		tabs, err := client.tabs()
		if err == nil && len(tabs) > 0 {
			client.context = tabs[0].Context
			return client, nil
		}
		if time.Now().After(tabDeadline) || ctx.Err() != nil {
			break
		}
		select {
		case <-ctx.Done():
			_ = conn.Close()
			return nil, fmt.Errorf("browser_unavailable: Firefox tab not found: %w", ctx.Err())
		case <-time.After(200 * time.Millisecond):
		}
	}

	if tabCtx, err := client.createTab(); err == nil {
		client.context = tabCtx
		return client, nil
	}

	client.closeBrowser()
	_ = conn.Close()
	return nil, errors.New("browser_unavailable: Firefox tab not found")
}

func lunarisCloseStaleFirefoxBiDi(ctx context.Context, ffProfile string) {
	var stale []string
	if ep, ok := lunarisReadFirefoxBiDiServerJSON(ffProfile); ok {
		stale = append(stale, ep)
	}
	if ep, ok := lunarisReadFirefoxDevToolsActivePort(ffProfile); ok {
		stale = append(stale, ep)
	}
	for _, ep := range lunarisFirefoxBiDiEndpointCandidates(stale, 0) {
		attemptCtx, cancel := context.WithTimeout(ctx, 1500*time.Millisecond)
		conn, _, err := lunarisFirefoxBiDiDialer().DialContext(attemptCtx, ep, nil)
		cancel()
		if err != nil {
			continue
		}
		client := &lunarisFirefoxBiDi{
			conn: conn,
			wait: 1500 * time.Millisecond,
		}
		_, _ = client.call("session.new", map[string]any{"capabilities": map[string]any{}})
		client.closeBrowser()
		_ = conn.Close()
		return
	}
}

func lunarisStopFirefox(cmd *exec.Cmd, client *lunarisFirefoxBiDi) {
	if client != nil {
		client.closeBrowser()
		if client.conn != nil {
			_ = client.conn.Close()
		}
	}
	if cmd == nil || cmd.Process == nil {
		return
	}
	done := make(chan error, 1)
	go func() {
		done <- cmd.Wait()
	}()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		_ = cmd.Process.Kill()
		<-done
	}
}

func lunarisStartFirefoxBiDi(ctx context.Context, exePath, profileDir string, visible bool) (*exec.Cmd, *lunarisFirefoxBiDi, error) {
	ffProfile := lunarisFirefoxProfileDir(profileDir)
	if err := os.MkdirAll(ffProfile, 0700); err != nil {
		return nil, nil, err
	}
	// Wait briefly for a just-closed Firefox instance (e.g. headless -> visible fallback) to release parent.lock.
	// If an orphaned instance from an earlier attempt still holds the profile, ask it to close via BiDi first.
	lockPath := filepath.Join(ffProfile, "parent.lock")
	if err := os.Remove(lockPath); err != nil && !os.IsNotExist(err) {
		lunarisCloseStaleFirefoxBiDi(ctx, ffProfile)
		for wait := 0; wait < 20; wait++ {
			if err := os.Remove(lockPath); err == nil || os.IsNotExist(err) {
				break
			}
			select {
			case <-ctx.Done():
				return nil, nil, ctx.Err()
			case <-time.After(150 * time.Millisecond):
			}
		}
	}
	// Remove stale endpoint files before starting a fresh Firefox instance.
	_ = os.Remove(filepath.Join(ffProfile, "WebDriverBiDiServer.json"))
	_ = os.Remove(filepath.Join(ffProfile, "DevToolsActivePort"))
	lunarisWriteFirefoxUserPrefs(ffProfile)
	port := lunarisReserveLocalPort()
	args := []string{
		"--no-remote",
		"--new-instance",
		"--profile", ffProfile,
		"--remote-debugging-port", strconv.Itoa(port),
	}
	if runtime.GOOS == "windows" {
		args = append(args, "--wait-for-browser")
	}
	if !visible {
		args = append(args, "--headless")
	}
	args = append(args, "about:blank")

	cmd := exec.CommandContext(ctx, exePath, args...)
	cmd.Env = append(os.Environ(), "MOZ_NO_REMOTE=1", "MOZ_CRASHREPORTER_DISABLE=1")
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return nil, nil, err
	}
	stderr, err := cmd.StderrPipe()
	if err != nil {
		return nil, nil, err
	}
	if err := cmd.Start(); err != nil {
		return nil, nil, fmt.Errorf("browser_unavailable: %w", err)
	}

	success := false
	defer func() {
		if !success && cmd.Process != nil {
			_ = cmd.Process.Kill()
			_ = cmd.Wait()
		}
	}()

	endpoints := make(chan string, 2)
	scanPipe := func(pipe io.ReadCloser) {
		scanner := bufio.NewScanner(pipe)
		for scanner.Scan() {
			if ep, ok := lunarisParseFirefoxBiDiEndpoint(scanner.Text()); ok {
				select {
				case endpoints <- ep:
				default:
				}
			}
		}
	}
	go scanPipe(stdout)
	go scanPipe(stderr)

	var discovered []string
	var lastErr error
	startWait := time.NewTimer(30 * time.Second)
	defer startWait.Stop()
	pollTicker := time.NewTicker(250 * time.Millisecond)
	defer pollTicker.Stop()

	tryConnect := func() (*lunarisFirefoxBiDi, bool) {
		var current []string
		current = append(current, discovered...)
		if ep, ok := lunarisReadFirefoxBiDiServerJSON(ffProfile); ok {
			current = append(current, ep)
		}
		if ep, ok := lunarisReadFirefoxDevToolsActivePort(ffProfile); ok {
			current = append(current, ep)
		}
		for _, ep := range lunarisFirefoxBiDiEndpointCandidates(current, port) {
			client, err := lunarisConnectFirefoxBiDi(ctx, ep)
			if err == nil {
				return client, true
			}
			lastErr = err
		}
		return nil, false
	}

	for {
		select {
		case ep := <-endpoints:
			discovered = append(discovered, ep)
			if client, ok := tryConnect(); ok {
				success = true
				return cmd, client, nil
			}
		case <-pollTicker.C:
		drainEndpoints:
			for {
				select {
				case ep := <-endpoints:
					discovered = append(discovered, ep)
				default:
					break drainEndpoints
				}
			}
			if client, ok := tryConnect(); ok {
				success = true
				return cmd, client, nil
			}
		case <-ctx.Done():
			if lastErr != nil {
				return nil, nil, fmt.Errorf("browser_unavailable: Firefox WebDriver BiDi did not start (%v): %w", lastErr, ctx.Err())
			}
			return nil, nil, fmt.Errorf("browser_unavailable: Firefox WebDriver BiDi did not start: %w", ctx.Err())
		case <-startWait.C:
			if lastErr != nil {
				return nil, nil, fmt.Errorf("browser_unavailable: Firefox WebDriver BiDi did not start: %w", lastErr)
			}
			return nil, nil, errors.New("browser_unavailable: Firefox WebDriver BiDi did not start")
		}
	}
}

func lunarisFirefoxSyncContext(client *lunarisFirefoxBiDi) (string, bool) {
	tabs, err := client.tabs()
	if err != nil || len(tabs) == 0 {
		return "", false
	}
	// If VK opened a newer tab specifically for the call, prefer it.
	for i := len(tabs) - 1; i >= 0; i-- {
		tab := tabs[i]
		lower := strings.ToLower(tab.URL)
		if lunarisIsVKHost(tab.URL) && (strings.Contains(lower, "/call/") || strings.Contains(lower, "calls.")) {
			client.context = tab.Context
			return tab.URL, true
		}
	}
	for _, tab := range tabs {
		if tab.Context == client.context {
			return tab.URL, true
		}
	}
	for _, tab := range tabs {
		if lunarisIsVKHost(tab.URL) {
			client.context = tab.Context
			return tab.URL, true
		}
	}
	client.context = tabs[0].Context
	return tabs[0].URL, true
}

func lunarisFirefoxVKLogin(exePath, profileDir string) error {
	ctx, cancel := context.WithTimeout(context.Background(), lunarisVKVisibleTimeout)
	defer cancel()

	log.Printf("[VK Auth] Opening default browser (Firefox): %s", exePath)
	cmd, client, err := lunarisStartFirefoxBiDi(ctx, exePath, profileDir, true)
	if err != nil {
		return err
	}
	defer lunarisStopFirefox(cmd, client)

	if err := client.navigate("https://m.vk.ru/login"); err != nil {
		_ = client.navigate("https://vk.ru/login")
	}

	ticker := time.NewTicker(600 * time.Millisecond)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return fmt.Errorf("VK account auth timeout: %w", ctx.Err())
		case <-ticker.C:
			tabURL, alive := lunarisFirefoxSyncContext(client)
			if !alive {
				return errors.New("VK account auth cancelled")
			}
			currentURL, evalErr := client.evaluateString("location.href")
			if evalErr != nil || currentURL == "" {
				currentURL = tabURL
			}
			readyState, _ := client.evaluateString("document.readyState")
			if client.hasRemixSid() && !lunarisIsOnVKLoginFlow(currentURL) && (readyState == "complete" || readyState == "interactive") {
				// Let Firefox flush cookies.sqlite before closing.
				time.Sleep(700 * time.Millisecond)
				lunarisWriteVKSessionMarker(profileDir, exePath)
				return nil
			}
		}
	}
}

const lunarisTurnInterceptPreloadJS = "() => {" + lunarisTurnInterceptCoreJS + "}"

func lunarisFirefoxDesktopJoin(parent context.Context, exePath, profileDir, hash string, visible bool) (string, string, []string, error) {
	timeout := lunarisVKSilentTimeout
	if visible {
		timeout = lunarisVKVisibleTimeout
	}
	ctx, cancel := context.WithTimeout(parent, timeout)
	defer cancel()

	cmd, client, err := lunarisStartFirefoxBiDi(ctx, exePath, profileDir, visible)
	if err != nil {
		return "", "", nil, err
	}
	defer lunarisStopFirefox(cmd, client)

	_ = client.addPreloadScript(lunarisTurnInterceptPreloadJS)

	navigation := lunarisCallNavigation{candidates: lunarisJoinURLCandidates(hash)}
	awaitingLogin := visible && !lunarisHasSavedVKSessionForBrowser(profileDir, exePath)
	if awaitingLogin {
		fmt.Println("LUNARIS_QWDTT_STAGE vk_login")
		if err := client.navigate("https://m.vk.ru/login"); err != nil {
			if err := client.navigate("https://vk.ru/login"); err != nil {
				return "", "", nil, err
			}
		}
	} else if err := navigation.advance(client.navigate, false); err != nil {
		return "", "", nil, err
	}

	ticker := time.NewTicker(600 * time.Millisecond)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return "", "", nil, fmt.Errorf("VK account auth timeout: %w", ctx.Err())
		case <-ticker.C:
			tabURL, alive := lunarisFirefoxSyncContext(client)
			if !alive {
				return "", "", nil, errors.New("VK account auth cancelled")
			}
			// Check all tabs and nested iframes for captured TURN credentials, and ensure hooks are installed.
			contexts, ctxErr := client.allContexts()
			if ctxErr != nil || len(contexts) == 0 {
				contexts = []lunarisBiDiTab{{Context: client.context, URL: tabURL}}
			}
			for _, frame := range contexts {
				if frame.Context == client.context || lunarisIsVKHost(frame.URL) {
					_, _ = client.evaluateStringInContext(frame.Context, lunarisTurnInterceptIIFE)
				}
				if captured, err := client.evaluateStringInContext(frame.Context, lunarisReadCapturedTurnJS); err == nil && captured != "" {
					if user, pass, urls, ok := lunarisExtractTurnFromCapturedJSON(captured); ok {
						lunarisWriteVKSessionMarker(profileDir, exePath)
						return user, pass, urls, nil
					}
				}
			}
			currentURL, evalErr := client.evaluateString("location.href")
			if evalErr != nil || currentURL == "" {
				currentURL = tabURL
			}
			if awaitingLogin {
				if client.hasRemixSid() && !lunarisIsOnVKLoginFlow(currentURL) {
					awaitingLogin = false
					lunarisWriteVKSessionMarker(profileDir, exePath)
					navigation = lunarisCallNavigation{candidates: navigation.candidates}
					if err := navigation.advance(client.navigate, false); err != nil {
						return "", "", nil, err
					}
				}
				continue
			}
			onLogin := currentURL != "" && currentURL != "about:blank" && lunarisIsOnVKLoginFlow(currentURL)
			if onLogin && visible && !client.hasRemixSid() {
				fmt.Println("LUNARIS_QWDTT_STAGE vk_login")
				awaitingLogin = true
				continue
			}
			page404, _ := client.evaluateString(lunarisPage404JS)
			if onLogin || page404 == "404" || time.Now().After(navigation.deadline) {
				if err := navigation.advance(client.navigate, page404 == "404"); err != nil {
					return "", "", nil, err
				}
				continue
			}
			for _, frame := range contexts {
				if frame.Context == client.context || lunarisIsVKHost(frame.URL) {
					_, _ = client.evaluateStringInContext(frame.Context, lunarisAutoJoinJS)
				}
			}
		}
	}
}
