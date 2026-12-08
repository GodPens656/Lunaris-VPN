//go:build windows

package main

import (
	"path/filepath"
	"strings"
	"testing"
)

func TestLunarisExtractCommandExecutable(t *testing.T) {
	cases := []struct {
		in   string
		want string
	}{
		{
			in:   `"C:\Program Files\Mozilla Firefox\firefox.exe" -osint -url "%1"`,
			want: filepath.Clean(`C:\Program Files\Mozilla Firefox\firefox.exe`),
		},
		{
			in:   `"C:\Program Files\Google\Chrome\Application\chrome.exe" --single-argument %1`,
			want: filepath.Clean(`C:\Program Files\Google\Chrome\Application\chrome.exe`),
		},
		{
			in:   `C:\Users\Test\AppData\Local\Yandex\YandexBrowser\Application\browser.exe -- "%1"`,
			want: filepath.Clean(`C:\Users\Test\AppData\Local\Yandex\YandexBrowser\Application\browser.exe`),
		},
	}
	for _, tc := range cases {
		if got := lunarisExtractCommandExecutable(tc.in); !strings.EqualFold(got, tc.want) {
			t.Errorf("lunarisExtractCommandExecutable(%q) = %q, want %q", tc.in, got, tc.want)
		}
	}
}
