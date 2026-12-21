package main

import (
	"context"
	"encoding/json"
	"net"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/pion/turn/v5"
)

func TestLunarisWorkerRetriesWhenServerReturnsNoConfig(t *testing.T) {
	testLunarisWorkerRetry(t, false, "account")
}

func TestLunarisTeamsWorkerRetriesWhenServerReturnsNoConfig(t *testing.T) {
	testLunarisWorkerRetry(t, false, vkAuthModeTeams)
}

func TestLunarisWorkerUsesAdvertisedDirectPortAfterDTLSTimeout(t *testing.T) {
	testLunarisWorkerRetry(t, true, "account")
}

func lunarisFakeTeamsRelay(t *testing.T, creds Credentials) {
	t.Helper()
	reply, err := json.Marshal(map[string]any{"turn_server": map[string]any{
		"username": creds.User, "credential": creds.Pass, "urls": []string{"turn:" + creds.TurnURLs[0]},
	}})
	if err != nil {
		t.Fatal(err)
	}
	withFakeSource(t, fakeTeams(t, time.Now(), string(reply)))
}

func testLunarisWorkerRetry(t *testing.T, useDirectFallback bool, auth string) {
	t.Helper()
	const device, password = "test-device", "test-password"
	room := "lunaris-test-room"
	creds := lunarisTestRelay(t)
	if auth == vkAuthModeTeams {
		room = teamsLinkPlaceholder
		lunarisFakeTeamsRelay(t, creds)
	}

	peer, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer peer.Close()
	wrapKey, err := deriveWrapKey(password)
	if err != nil {
		t.Fatal(err)
	}
	obfs, err := NewObfsConfig("audio")
	if err != nil {
		t.Fatal(err)
	}
	state, err := NewObfsState()
	if err != nil {
		t.Fatal(err)
	}

	expectedConfig := "RAWCONF:10.20.30.40|192.0.2.53|1280"
	requestPrefix := "GETCONF_RAW:"
	expectedRequests := int32(2)
	groupID := 36
	timeout := 8 * time.Second
	primaryPeer := peer.LocalAddr().(*net.UDPAddr)
	oldDirectPort := lunarisDirectFallbackPort
	if useDirectFallback {
		silentPeer, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
		if err != nil {
			t.Fatal(err)
		}
		defer silentPeer.Close()
		primaryPeer = silentPeer.LocalAddr().(*net.UDPAddr)
		lunarisDirectFallbackPort = uint16(peer.LocalAddr().(*net.UDPAddr).Port)
		expectedConfig = "[Interface]\nAddress = 10.20.30.40/32"
		requestPrefix = "GETCONF:"
		expectedRequests = 1
		groupID = 37
		timeout += dtlsHandshakeTimeout
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	oldMode, oldAuth, oldCancel := desktopBridgeMode, getVkAuthMode(), bridgeCancel
	desktopBridgeMode, bridgeCancel = true, cancel
	setVkAuthMode(auth)
	if auth == "account" {
		injectTurnCreds(room, creds.User, creds.Pass, creds.TurnURLs)
		defer invalidateInjectedTurnCreds(room)
	}
	defer func() {
		getStreamCache(groupID * 100).invalidate(groupID * 100)
		lunarisDirectFallbackPort = oldDirectPort
		desktopBridgeMode, bridgeCancel = oldMode, oldCancel
		setVkAuthMode(oldAuth)
	}()

	var requests atomic.Int32
	peerDone := make(chan error, 1)
	go func() {
		var wire, payload [4096]byte
		_ = peer.SetReadDeadline(time.Now().Add(timeout))
		for {
			n, from, err := peer.ReadFromUDP(wire[:])
			if err != nil {
				peerDone <- err
				return
			}
			n, err = obfsUnwrapPacket(wrapKey, wire[:n], payload[:])
			if err != nil || !strings.HasPrefix(string(payload[:n]), requestPrefix) {
				continue
			}
			reply := "NOCONF"
			success := requests.Add(1) == expectedRequests
			if success {
				reply = expectedConfig
			}
			packet, err := obfsWrapPacket(wrapKey, []byte(reply), obfs, state)
			if err == nil {
				_, err = peer.WriteToUDP(packet, from)
			}
			if err != nil || success {
				peerDone <- err
				return
			}
		}
	}()

	stats := &Stats{}
	dispatcher := NewDispatcherPendingTUN(ctx, stats)
	defer dispatcher.Shutdown()
	config := make(chan string, 1)
	done := make(chan struct{})
	go func() {
		defer close(done)
		var pause int32
		params := &TurnParams{Hashes: []string{room}, WrapKey: wrapKey, RawMode: !useDirectFallback, ObfsMode: "audio", Transport: turnTransportUDP}
		WorkerGroup(ctx, groupID, 0, params, primaryPeer, dispatcher,
			"9000", true, config, []int{1, 2}, &pause, device, password, stats, nil, nil)
	}()
	defer func() {
		cancel()
		<-done
	}()
	select {
	case got := <-config:
		if got != expectedConfig || requests.Load() != expectedRequests {
			t.Fatalf("configuration = %q after %d requests", got, requests.Load())
		}
		if err := <-peerDone; err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatalf("worker stopped without the configuration after %d requests", requests.Load())
	}
}

func lunarisTestRelay(t *testing.T) Credentials {
	t.Helper()
	const relayUser, relayPassword, realm = "test-user", "test-turn-password", "lunaris.test"
	socket, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = socket.Close() })
	relay, err := turn.NewServer(turn.ServerConfig{
		Realm: realm,
		AuthHandler: func(attrs *turn.RequestAttributes) (string, []byte, bool) {
			return attrs.Username, turn.GenerateAuthKey(relayUser, realm, relayPassword), attrs.Username == relayUser
		},
		PacketConnConfigs: []turn.PacketConnConfig{{
			PacketConn: socket,
			RelayAddressGenerator: &turn.RelayAddressGeneratorStatic{
				RelayAddress: net.IPv4(127, 0, 0, 1),
				Address:      "127.0.0.1",
			},
		}},
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = relay.Close() })
	return Credentials{User: relayUser, Pass: relayPassword, TurnURLs: []string{socket.LocalAddr().String()}}
}

func TestLunarisDiscoversRawPortMissingFromExport(t *testing.T) {
	testLunarisDiscovery(t, "account", diagStatusOK)
}

func TestLunarisTeamsDiscoveryDefersAuthToTunnel(t *testing.T) {
	testLunarisDiscovery(t, vkAuthModeTeams, diagStatusDeviceLimit)
}

func testLunarisDiscovery(t *testing.T, auth, status string) {
	t.Helper()
	const password = "test-password"
	room := "lunaris-raw-discovery"
	creds := lunarisTestRelay(t)
	oldAuth := getVkAuthMode()
	setVkAuthMode(auth)
	if auth == vkAuthModeTeams {
		room = teamsLinkPlaceholder
		lunarisFakeTeamsRelay(t, creds)
	} else {
		injectTurnCreds(room, creds.User, creds.Pass, creds.TurnURLs)
		t.Cleanup(func() { invalidateInjectedTurnCreds(room) })
	}
	t.Cleanup(func() {
		getStreamCache(100).invalidate(100)
		setVkAuthMode(oldAuth)
	})
	wrapKey, err := deriveWrapKey(password)
	if err != nil {
		t.Fatal(err)
	}
	obfs, err := NewObfsConfig("audio")
	if err != nil {
		t.Fatal(err)
	}
	primary := lunarisTestListener(t)
	raw := lunarisTestListener(t)
	rawPort := raw.LocalAddr().(*net.UDPAddr).Port
	var probed atomic.Bool
	for listener, socket := range map[string]*net.UDPConn{"dtls": primary, "raw": raw} {
		state, err := NewObfsState()
		if err != nil {
			t.Fatal(err)
		}
		go func() {
			var wire, plain [2048]byte
			for {
				n, sender, err := socket.ReadFromUDP(wire[:])
				if err != nil {
					return
				}
				m, err := obfsUnwrapPacket(wrapKey, wire[:n], plain[:])
				if err != nil {
					continue
				}
				body, ok := strings.CutPrefix(string(plain[:m]), diagRequestMagic)
				var request diagRequest
				if !ok || json.Unmarshal([]byte(body), &request) != nil {
					continue
				}
				probed.Store(true)
				reply, _ := json.Marshal(diagReply{Nonce: request.Nonce, Status: status, Listener: listener,
					Proto: 1, Ports: map[string]int{"raw": rawPort}})
				packet, err := obfsWrapPacket(wrapKey, append([]byte(diagReplyMagic), reply...), obfs, state)
				if err == nil {
					_, _ = socket.WriteToUDP(packet, sender)
				}
			}
		}()
	}
	ctx, cancel := context.WithTimeout(context.Background(), 14*time.Second)
	defer cancel()
	cfg := &diagConfig{
		TP:   &TurnParams{Hashes: []string{room}, WrapKey: wrapKey, ObfsMode: "audio", Transport: turnTransportUDP},
		Peer: primary.LocalAddr().(*net.UDPAddr), Listener: "dtls", Password: password, DeviceID: "test-device",
	}
	if err := lunarisDiscoverBridgeRoute(ctx, cfg); err != nil {
		t.Fatal(err)
	}
	if !probed.Load() {
		t.Fatal("no diagnostic request")
	}
	if status != diagStatusOK {
		if cfg.Listener != "dtls" || cfg.Peer.String() != primary.LocalAddr().String() ||
			cfg.TP.RawMode || cfg.TP.NoDTLS || cfg.Password != password || cfg.DeviceID != "test-device" {
			t.Fatal("diagnostics changed the configured tunnel or its credentials")
		}
		// The tunnel's own access decision must still be authoritative.
		for _, reply := range []string{"[Interface]\nAddress = 10.20.30.40/32", "DENIED:device_mismatch"} {
			client, server := net.Pipe()
			defer client.Close()
			go func() {
				defer server.Close()
				var request [128]byte
				n, err := server.Read(request[:])
				if err == nil && string(request[:n]) == "GETCONF:9000|test-device|test-password" {
					_, _ = server.Write([]byte(reply))
				}
			}()
			conf, err := lunarisRequestTunnelConfig(client, cfg.TP.RawMode, "9000", cfg.DeviceID, cfg.Password)
			if strings.HasPrefix(reply, "DENIED:") {
				if err == nil || !strings.Contains(err.Error(), "FATAL_AUTH") || conf != "" {
					t.Fatal("server denial was not terminal")
				}
			} else if err != nil || conf != reply {
				t.Fatalf("valid profile failed after diagnostic denial: %v", err)
			}
		}
		return
	}
	if cfg.Listener != "raw" || cfg.Peer.Port != rawPort || !cfg.TP.RawMode || cfg.TP.NoDTLS {
		t.Fatalf("route = %s on port %d, want RAW on port %d", cfg.Listener, cfg.Peer.Port, rawPort)
	}
}

func lunarisTestListener(t *testing.T) *net.UDPConn {
	t.Helper()
	listener, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = listener.Close() })
	return listener
}
