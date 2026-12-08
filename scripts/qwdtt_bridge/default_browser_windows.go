//go:build windows

package main

import (
	"os"
	"path/filepath"
	"strings"

	"golang.org/x/sys/windows/registry"
)

func lunarisDefaultBrowserExecutable() string {
	for _, scheme := range []string{"https", "http"} {
		progID := lunarisReadUserChoiceProgID(scheme)
		if progID == "" {
			continue
		}
		if cmd := lunarisReadProgIDOpenCommand(progID); cmd != "" {
			if exe := lunarisExtractCommandExecutable(cmd); exe != "" {
				if info, err := os.Stat(exe); err == nil && !info.IsDir() {
					return exe
				}
			}
		}
	}
	return ""
}

func lunarisReadUserChoiceProgID(scheme string) string {
	keyPath := `Software\Microsoft\Windows\Shell\Associations\UrlAssociations\` + scheme + `\UserChoice`
	k, err := registry.OpenKey(registry.CURRENT_USER, keyPath, registry.QUERY_VALUE)
	if err != nil {
		return ""
	}
	defer k.Close()
	progID, _, err := k.GetStringValue("ProgId")
	if err != nil {
		return ""
	}
	return strings.TrimSpace(progID)
}

func lunarisReadProgIDOpenCommand(progID string) string {
	candidates := []struct {
		root registry.Key
		path string
	}{
		{registry.CURRENT_USER, `Software\Classes\` + progID + `\shell\open\command`},
		{registry.CLASSES_ROOT, progID + `\shell\open\command`},
		{registry.LOCAL_MACHINE, `SOFTWARE\Classes\` + progID + `\shell\open\command`},
	}
	for _, c := range candidates {
		k, err := registry.OpenKey(c.root, c.path, registry.QUERY_VALUE)
		if err != nil {
			continue
		}
		val, _, err := k.GetStringValue("")
		k.Close()
		if err == nil && strings.TrimSpace(val) != "" {
			return strings.TrimSpace(val)
		}
	}
	return ""
}

func lunarisExtractCommandExecutable(cmdLine string) string {
	s := strings.TrimSpace(cmdLine)
	if s == "" {
		return ""
	}
	var raw string
	if strings.HasPrefix(s, `"`) {
		rest := s[1:]
		if end := strings.IndexByte(rest, '"'); end > 0 {
			raw = rest[:end]
		}
	} else {
		lower := strings.ToLower(s)
		if idx := strings.Index(lower, ".exe"); idx > 0 {
			raw = s[:idx+4]
		} else if parts := strings.Fields(s); len(parts) > 0 {
			raw = parts[0]
		}
	}
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return ""
	}
	// Expand %VAR% placeholders if present.
	if strings.Contains(raw, "%") {
		raw = lunarisExpandWindowsEnv(raw)
	}
	return filepath.Clean(raw)
}

func lunarisExpandWindowsEnv(s string) string {
	var b strings.Builder
	for i := 0; i < len(s); {
		if s[i] == '%' {
			if end := strings.IndexByte(s[i+1:], '%'); end > 0 {
				name := s[i+1 : i+1+end]
				if val, ok := os.LookupEnv(name); ok {
					b.WriteString(val)
					i += end + 2
					continue
				}
			}
		}
		b.WriteByte(s[i])
		i++
	}
	return b.String()
}
