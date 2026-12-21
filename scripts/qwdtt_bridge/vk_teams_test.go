package main

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestLunarisTeamsBridge(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "bridge.json")
	input := bridgeConfig{
		Peer: "192.0.2.1:56000", Password: "fixture", DeviceID: "device",
		Listen: "127.0.0.1:9000", SOCKS: "127.0.0.1:9001", SOCKSUser: "local", SOCKSPass: "fixture",
		VKAuthMode: "teams", Workers: 54, Obfs: "unified",
	}
	data, err := json.Marshal(input)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, data, 0600); err != nil {
		t.Fatal(err)
	}
	config, err := readBridgeConfig(path)
	if err != nil {
		t.Fatal(err)
	}
	if config.Workers != 54 || len(config.Hashes) != 1 || config.Hashes[0] != teamsLinkPlaceholder {
		t.Fatal("expected six groups without a VK call link")
	}
	if normalizeObfsMode(config.Obfs) != "unified" {
		t.Fatal("Teams bridge lost mixed audio/video mode")
	}

	previous := getVkAuthMode()
	defer setVkAuthMode(previous)
	setVkAuthMode(config.VKAuthMode)
	if lunarisVKFailure(errors.New("sensitive provider details")) != "teams_unavailable" {
		t.Fatal("unexpected Teams failure category")
	}
	mints := withFakeSource(t, fakeTeams(t, time.Now(), goodTurnReply()))
	setTeamsCacheFile(filepath.Join(dir, "teams.json"))
	const stream = 100
	cache := getStreamCache(stream)
	defer cache.invalidate(stream)
	for range 2 {
		user, pass, urls, err := GetCreds(context.Background(), config.Hashes[0], stream)
		if err != nil || user == "" || pass == "" || len(urls) == 0 {
			t.Fatalf("expected Teams credentials, err=%v", err)
		}
	}
	if *mints != 1 || time.Until(cache.creds.ExpiresAt) < time.Hour {
		t.Fatal("Teams lifetime or reuse lost in the bridge")
	}
	cache.invalidate(stream)
	if _, ok := loadTeamsStored(getCacheID(stream), time.Now()); ok {
		t.Fatal("invalidated Teams credentials remain on disk")
	}
}
