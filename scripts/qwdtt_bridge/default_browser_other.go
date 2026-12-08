//go:build !windows && !android

package main

func lunarisDefaultBrowserExecutable() string {
	return ""
}
