//go:build !android

package main

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	fhttp "github.com/bogdanfinn/fhttp"
	fhttptest "github.com/bogdanfinn/fhttp/httptest"
	"github.com/bogdanfinn/websocket"
)

func TestLunarisCallNavigationRetriesStalledPage(t *testing.T) {
	navigation := lunarisCallNavigation{candidates: []string{"stalled", "unreachable", "working"}}
	var visited []string
	navigate := func(page string) error {
		visited = append(visited, page)
		if page == "unreachable" {
			return errors.New("navigation failed")
		}
		return nil
	}
	if err := navigation.advance(navigate, false); err != nil {
		t.Fatal(err)
	}
	if !navigation.deadline.After(time.Now()) {
		t.Fatal("loaded call page has no time limit")
	}
	if err := navigation.advance(navigate, false); err != nil {
		t.Fatal(err)
	}
	if want := navigation.candidates; !reflect.DeepEqual(visited, want) {
		t.Fatalf("visited pages = %v, want %v", visited, want)
	}
	if err := navigation.advance(navigate, true); err == nil || errors.Is(err, errLunarisCallNotFound) {
		t.Fatalf("mixed navigation outcomes reported as a missing room: %v", err)
	}
}

func TestLunarisBrowserFamilyDetection(t *testing.T) {
	firefoxPaths := []string{
		`C:\Program Files\Mozilla Firefox\firefox.exe`,
		`/usr/bin/firefox`,
		`C:\Program Files\LibreWolf\librewolf.exe`,
		`C:\Program Files\Zen Browser\zen.exe`,
	}
	for _, p := range firefoxPaths {
		if !lunarisIsFirefoxBrowser(p) {
			t.Errorf("expected Firefox family for %q", p)
		}
	}

	chromiumPaths := []string{
		`C:\Program Files\Google\Chrome\Application\chrome.exe`,
		`C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe`,
		`C:\Users\User\AppData\Local\Yandex\YandexBrowser\Application\browser.exe`,
		`C:\Program Files\BraveSoftware\Brave-Browser\Application\brave.exe`,
	}
	for _, p := range chromiumPaths {
		if lunarisIsFirefoxBrowser(p) {
			t.Errorf("did not expect Firefox family for %q", p)
		}
		if !lunarisIsChromiumBrowser(p) {
			t.Errorf("expected Chromium family for %q", p)
		}
	}
}

func TestLunarisIsOnVKLoginFlow(t *testing.T) {
	loginURLs := []string{
		"",
		"about:blank",
		"https://m.vk.ru/login",
		"https://vk.com/login.php",
		"https://vk.ru/?act=login",
		"https://id.vk.ru/auth?app_id=123",
		"https://id.vk.com/authorize?client_id=123",
	}
	for _, u := range loginURLs {
		if !lunarisIsOnVKLoginFlow(u) {
			t.Errorf("expected login flow for %q", u)
		}
	}

	signedInURLs := []string{
		"https://m.vk.ru/feed",
		"https://vk.ru/im",
		"https://m.vk.ru/call/join/abc123",
	}
	for _, u := range signedInURLs {
		if lunarisIsOnVKLoginFlow(u) {
			t.Errorf("did not expect login flow for %q", u)
		}
	}
}

func TestLunarisExtractTurnServerFormats(t *testing.T) {
	cases := []struct {
		name string
		body string
		user string
		pass string
		urls int
	}{
		{
			name: "top_level_turn_server",
			body: `{"turn_server":{"username":"u1","credential":"p1","urls":["turn:1.2.3.4:3478?transport=tcp"]}}`,
			user: "u1", pass: "p1", urls: 1,
		},
		{
			name: "vk_response_turn_server",
			body: `{"response":{"turn_server":{"username":"u2","credential":"p2","urls":["turn:5.6.7.8:3478","turns:5.6.7.8:5349"]}}}`,
			user: "u2", pass: "p2", urls: 2,
		},
		{
			name: "vk_al_calls_comment_prefix_nested_payload",
			body: `<!--{"payload":[0,[{"join":{"turn_server":{"username":"u3","credential":"p3","urls":["turn:9.9.9.9:3478"]}}}]]}`,
			user: "u3", pass: "p3", urls: 1,
		},
		{
			name: "rtc_ice_servers_single_string_url",
			body: `{"iceServers":[{"urls":"stun:stun.example:19302"},{"urls":"turn:4.4.4.4:3478","username":"u4","credential":"p4"}]}`,
			user: "u4", pass: "p4", urls: 1,
		},
		{
			name: "embedded_json_inside_html_script_with_uppercase_turn_slashes",
			body: `<html><head><style>body{color:#fff}</style></head><body><script>var a = {broken:1}; window.initCall({"turn_server":{"username":"u5","credential":"p5","urls":["TURN://6.7.8.9:3478?transport=tcp"]}});</script></body></html>`,
			user: "u5", pass: "p5", urls: 1,
		},
	}

	for _, tc := range cases {
		u, p, urls, ok := lunarisExtractTurnServer([]byte(tc.body))
		if !ok {
			t.Fatalf("%s: expected extraction to succeed", tc.name)
		}
		if u != tc.user || p != tc.pass || len(urls) != tc.urls {
			t.Fatalf("%s: got (%q, %q, %v), want (%q, %q, len=%d)", tc.name, u, p, urls, tc.user, tc.pass, tc.urls)
		}
		if tc.name == "embedded_json_inside_html_script_with_uppercase_turn_slashes" && urls[0] != "turn:6.7.8.9:3478?transport=tcp" {
			t.Fatalf("expected normalized turn URL, got %q", urls[0])
		}
	}

	// Non-TURN STUN-only objects should not be mistaken for TURN credentials, even under iceServers.
	if _, _, _, ok := lunarisExtractTurnServer([]byte(`{"iceServers":[{"urls":"stun:stun.example:19302","username":"u","credential":"p"}]}`)); ok {
		t.Fatalf("expected STUN-only iceServers to be rejected")
	}
}

func TestLunarisExtractTurnFromCapturedJSONPreservesValidEntry(t *testing.T) {
	payload := `["{\"iceServers\":[{\"urls\":\"stun:stun.example:19302\",\"username\":\"u\",\"credential\":\"p\"}]}","{\"turn_server\":{\"username\":\"u_ok\",\"credential\":\"p_ok\",\"urls\":[\"turn:1.2.3.4:3478\"]}}","window.turnServer = false;"]`
	u, p, urls, ok := lunarisExtractTurnFromCapturedJSON(payload)
	if !ok {
		t.Fatalf("expected valid TURN entry to be extracted despite surrounding noise")
	}
	if u != "u_ok" || p != "p_ok" || len(urls) != 1 || urls[0] != "turn:1.2.3.4:3478" {
		t.Fatalf("unexpected extracted credentials: (%q, %q, %v)", u, p, urls)
	}
}

func TestLunarisParseFirefoxBiDiEndpoint(t *testing.T) {
	cases := []struct {
		line string
		want string
		ok   bool
	}{
		{"WebDriver BiDi listening on ws://127.0.0.1:9222", "ws://127.0.0.1:9222/session", true},
		{"console.warn: WebDriver BiDi listening on ws://localhost:54321/", "ws://localhost:54321/session", true},
		{"WebDriver BiDi listening on ws://[::1]:61234", "ws://[::1]:61234/session", true},
		{"WebDriver BiDi listening on ws://192.168.1.2:9222", "", false},
		{"unrelated stderr line", "", false},
	}
	for _, tc := range cases {
		got, ok := lunarisParseFirefoxBiDiEndpoint(tc.line)
		if ok != tc.ok || got != tc.want {
			t.Fatalf("line=%q: got (%q, %v), want (%q, %v)", tc.line, got, ok, tc.want, tc.ok)
		}
	}
}

func TestLunarisReadFirefoxDevToolsActivePort(t *testing.T) {
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, "DevToolsActivePort"), []byte("58123\n/devtools/browser/abc\n"), 0600); err != nil {
		t.Fatal(err)
	}
	ep, ok := lunarisReadFirefoxDevToolsActivePort(dir)
	if !ok || ep != "ws://127.0.0.1:58123/session" {
		t.Fatalf("got (%q, %v), want (ws://127.0.0.1:58123/session, true)", ep, ok)
	}
}

func TestLunarisReadFirefoxBiDiServerJSON(t *testing.T) {
	cases := []struct {
		name    string
		content string
		want    string
		ok      bool
	}{
		{
			name:    "ipv4",
			content: `{"ws_host":"127.0.0.1","ws_port":54321}`,
			want:    "ws://127.0.0.1:54321/session",
			ok:      true,
		},
		{
			name:    "ipv6_bare",
			content: `{"ws_host":"::1","ws_port":54322}`,
			want:    "ws://[::1]:54322/session",
			ok:      true,
		},
		{
			name:    "ipv6_bracketed",
			content: `{"ws_host":"[::1]","ws_port":54322}`,
			want:    "ws://[::1]:54322/session",
			ok:      true,
		},
		{
			name:    "localhost",
			content: `{"ws_host":"localhost","ws_port":54323}`,
			want:    "ws://localhost:54323/session",
			ok:      true,
		},
		{
			name:    "empty_host_defaults_loopback",
			content: `{"ws_host":"","ws_port":54324}`,
			want:    "ws://127.0.0.1:54324/session",
			ok:      true,
		},
		{
			name:    "reject_non_loopback",
			content: `{"ws_host":"192.168.1.5","ws_port":54321}`,
			want:    "",
			ok:      false,
		},
		{
			name:    "reject_zero_port",
			content: `{"ws_host":"127.0.0.1","ws_port":0}`,
			want:    "",
			ok:      false,
		},
		{
			name:    "reject_out_of_range_port",
			content: `{"ws_host":"127.0.0.1","ws_port":70000}`,
			want:    "",
			ok:      false,
		},
		{
			name:    "reject_malformed_json",
			content: `{"ws_host":`,
			want:    "",
			ok:      false,
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			dir := t.TempDir()
			if err := os.WriteFile(filepath.Join(dir, "WebDriverBiDiServer.json"), []byte(tc.content), 0600); err != nil {
				t.Fatal(err)
			}
			got, ok := lunarisReadFirefoxBiDiServerJSON(dir)
			if ok != tc.ok || got != tc.want {
				t.Fatalf("got (%q, %v), want (%q, %v)", got, ok, tc.want, tc.ok)
			}
		})
	}
}

func TestLunarisFirefoxBiDiEndpointCandidates(t *testing.T) {
	got := lunarisFirefoxBiDiEndpointCandidates([]string{
		"ws://localhost:54321/session",
		"ws://127.0.0.1:54321/session",
		"",
	}, 55000)
	want := []string{
		"ws://127.0.0.1:54321/session",
		"ws://[::1]:54321/session",
		"ws://localhost:54321/session",
		"ws://127.0.0.1:55000/session",
		"ws://[::1]:55000/session",
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v, want %v", got, want)
	}
}

func TestLunarisConnectFirefoxBiDiWithMockServer(t *testing.T) {
	t.Setenv("HTTP_PROXY", "http://127.0.0.1:1")
	t.Setenv("HTTPS_PROXY", "http://127.0.0.1:1")
	t.Setenv("NO_PROXY", "")

	newMockBiDi := func(t *testing.T, tabsBeforeReady int, supportCreate bool) string {
		t.Helper()
		var upgrader websocket.Upgrader
		var getTreeCalls atomic.Int32
		srv := fhttptest.NewServer(fhttp.HandlerFunc(func(w fhttp.ResponseWriter, r *fhttp.Request) {
			if r.URL.Path != "/session" {
				fhttp.NotFound(w, r)
				return
			}
			conn, err := upgrader.Upgrade(w, r, nil)
			if err != nil {
				return
			}
			defer conn.Close()
			for {
				var req struct {
					ID     int    `json:"id"`
					Method string `json:"method"`
				}
				if err := conn.ReadJSON(&req); err != nil {
					return
				}
				var result any
				switch req.Method {
				case "session.new":
					result = map[string]any{"sessionId": "s1"}
				case "browsingContext.getTree":
					n := getTreeCalls.Add(1)
					if int(n) > tabsBeforeReady {
						result = map[string]any{
							"contexts": []map[string]any{{"context": "ctx-initial", "url": "about:blank"}},
						}
					} else {
						result = map[string]any{"contexts": []map[string]any{}}
					}
				case "browsingContext.create":
					if !supportCreate {
						_ = conn.WriteJSON(map[string]any{"id": req.ID, "type": "error", "error": "unknown command"})
						continue
					}
					result = map[string]any{"context": "ctx-created"}
				case "browser.close":
					result = map[string]any{}
				default:
					result = map[string]any{}
				}
				raw, _ := json.Marshal(result)
				if err := conn.WriteJSON(map[string]any{
					"id":     req.ID,
					"type":   "success",
					"result": json.RawMessage(raw),
				}); err != nil {
					return
				}
			}
		}))
		t.Cleanup(srv.Close)
		return "ws://" + strings.TrimPrefix(srv.URL, "http://") + "/session"
	}

	t.Run("immediate_tab", func(t *testing.T) {
		ep := newMockBiDi(t, 0, false)
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		client, err := lunarisConnectFirefoxBiDi(ctx, ep)
		if err != nil {
			t.Fatalf("unexpected error: %v", err)
		}
		defer client.conn.Close()
		if client.context != "ctx-initial" {
			t.Fatalf("got context %q, want ctx-initial", client.context)
		}
	})

	t.Run("delayed_tab", func(t *testing.T) {
		ep := newMockBiDi(t, 2, false)
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		client, err := lunarisConnectFirefoxBiDi(ctx, ep)
		if err != nil {
			t.Fatalf("unexpected error: %v", err)
		}
		defer client.conn.Close()
		if client.context != "ctx-initial" {
			t.Fatalf("got context %q, want ctx-initial", client.context)
		}
	})

	t.Run("fallback_create_tab", func(t *testing.T) {
		ep := newMockBiDi(t, 1000, true)
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		client, err := lunarisConnectFirefoxBiDi(ctx, ep)
		if err != nil {
			t.Fatalf("unexpected error: %v", err)
		}
		defer client.conn.Close()
		if client.context != "ctx-created" {
			t.Fatalf("got context %q, want ctx-created", client.context)
		}
	})
}
