package main

import (
	"errors"
	"fmt"
	"net"
	"slices"
	"strings"
)

var errLunarisConfigPending = errors.New("tunnel configuration is not available yet")
var lunarisDirectFallbackPort uint16

func lunarisCanRetryDirect(tp *TurnParams, err error) bool {
	return desktopBridgeMode && lunarisDirectFallbackPort != 0 &&
		!tp.RawMode && !tp.NoDTLS && len(tp.WrapKey) == wrapKeyLen &&
		strings.HasPrefix(err.Error(), "WRAP_AUTH_TIMEOUT: DTLS timeout")
}

func lunarisSessionRoute(tp *TurnParams, peer *net.UDPAddr, tryDirect bool) (*TurnParams, *net.UDPAddr) {
	if !tryDirect {
		return tp, peer
	}
	direct := *tp
	direct.NoDTLS = true
	directPeer := *peer
	directPeer.Port = int(lunarisDirectFallbackPort)
	return &direct, &directPeer
}

func lunarisTunnelStage(stage string) {
	fmt.Println("LUNARIS_QWDTT_STAGE " + stage)
}

func lunarisRequestTunnelConfig(conn net.Conn, raw bool, port, device, password string) (string, error) {
	if desktopBridgeMode {
		lunarisTunnelStage("config_requested")
	}
	config, err := lunarisReadTunnelConfig(conn, raw, port, device, password)
	if desktopBridgeMode && err != nil && !strings.Contains(err.Error(), "FATAL_AUTH") {
		lunarisTunnelStage("config_retry")
	}
	return config, err
}

func lunarisReadTunnelConfig(conn net.Conn, raw bool, port, device, password string) (string, error) {
	if raw {
		ip, dns, mtu, err := RequestRawConfig(conn, device, password)
		if err != nil {
			return "", err
		}
		if ip == "" {
			return "", errLunarisConfigPending
		}
		return fmt.Sprintf("RAWCONF:%s|%s|%d", ip, dns, mtu), nil
	}
	config, err := RequestConfig(conn, port, device, password)
	if err != nil {
		return "", err
	}
	if config == "" {
		return "", errLunarisConfigPending
	}
	return config, nil
}

// Keep the worker's identity while trying the next relay after a startup failure.
func lunarisRotateTurnAddresses(addresses []string, failures int) []string {
	if len(addresses) < 2 || failures == 0 {
		return addresses
	}
	offset := failures % len(addresses)
	return slices.Concat(addresses[offset:], addresses[:offset])
}
