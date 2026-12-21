package main

import (
	"context"
	"errors"
	"slices"
	"time"
)

var lunarisDiscoverRoute bool

type lunarisRouteProbe struct {
	port int
	diagProbeResult
}

func lunarisDiscoverBridgeRoute(ctx context.Context, cfg *diagConfig) error {
	lunarisTunnelStage("route_check")
	const stream = 100 // First tunnel group, which can reuse this credential cache.
	user, pass, urls, _, err := fetchGroupCredentials(ctx, cfg.TP.Hashes, 0, stream, true, GetCreds)
	if err != nil {
		if ctx.Err() == nil {
			lunarisReportVKFailure(err)
		}
		return err
	}
	creds := &Credentials{User: user, Pass: pass, TurnURLs: urls, CacheStreamID: stream}
	keys, err := cfg.keys()
	if err != nil {
		return err
	}
	for _, transport := range []string{cfg.TP.Transport, otherTransport(cfg.TP.Transport)} {
		probeCtx, cancel := context.WithTimeout(ctx, 9*time.Second)
		result, err := lunarisProbeRoute(probeCtx, cfg, creds, transport, keys)
		cancel()
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if err != nil {
			// A diagnostic reply (possibly from another listener) is not
			// the result of GETCONF. Let the configured Teams tunnel
			// authenticate normally with the original device and password.
			if getVkAuthMode() == vkAuthModeTeams {
				lunarisTunnelStage("route_profile")
				return nil
			}
			return err
		}
		if !result.ok {
			continue
		}
		if result.port != cfg.Peer.Port || result.reply.Listener != cfg.Listener || transport != cfg.TP.Transport {
			lunarisTunnelStage("route_" + result.reply.Listener)
		}
		peer := *cfg.Peer
		peer.Port = result.port
		cfg.Peer, cfg.Listener = &peer, result.reply.Listener
		cfg.TP.Transport = transport
		cfg.TP.NoDTLS = cfg.Listener == "direct"
		cfg.TP.RawMode = cfg.Listener == "raw"
		break
	}
	return nil
}

func lunarisProbeRoute(ctx context.Context, cfg *diagConfig, creds *Credentials, transport string, keys []diagKeyRef) (lunarisRouteProbe, error) {
	// Match the first worker's relay choice.
	relay, err := cfg.openRelay(ctx, creds, 1, transport, keys)
	if err != nil {
		return lunarisRouteProbe{}, nil // Ordinary startup still tries its configured route.
	}
	defer relay.Close()
	passID := wrapKeyID(cfg.Password)
	probe := func(port int) lunarisRouteProbe {
		peer := *cfg.Peer
		peer.Port = port
		return lunarisRouteProbe{port, relay.probeAnyKey(ctx, &peer, passID, cfg.DeviceID, 0, 0)}
	}

	ports := []int{cfg.Peer.Port}
	addPort := func(port int) {
		if port > 0 && port <= 65535 && !slices.Contains(ports, port) {
			ports = append(ports, port)
		}
	}
	listeners := []string{"dtls", "direct", "raw"}
	for _, listener := range listeners {
		addPort(cfg.Ports[listener])
	}

	probePorts := func(ports []int) []lunarisRouteProbe {
		replies := make([]chan lunarisRouteProbe, len(ports))
		for i, port := range ports {
			replies[i] = make(chan lunarisRouteProbe, 1)
			go func() { replies[i] <- probe(port) }()
		}
		results := make([]lunarisRouteProbe, 0, len(ports))
		for _, reply := range replies {
			if result := <-reply; result.ok {
				results = append(results, result)
			}
		}
		return results
	}

	results := probePorts(ports)
	checked := len(ports)
	for _, result := range results {
		for _, listener := range listeners {
			addPort(result.reply.Ports[listener])
		}
		if len(ports) != checked {
			break // One authenticated port advertisement is sufficient.
		}
	}
	results = append(results, probePorts(ports[checked:])...)

	var dtls, direct, raw lunarisRouteProbe
	var denial error
	for _, result := range results {
		switch result.reply.Status {
		case diagStatusUnknown:
			denial = errors.New("FATAL_AUTH: неверный пароль подключения")
		case diagStatusExpired:
			denial = errors.New("FATAL_AUTH: срок действия пароля истёк")
		case diagStatusDeviceLimit:
			denial = errors.New("FATAL_AUTH: достигнут лимит устройств")
		case diagStatusDeactivated:
			denial = errors.New("FATAL_AUTH: пароль отключён")
		case diagStatusOK:
			switch result.reply.Listener {
			case "dtls":
				if !dtls.ok {
					dtls = result
				}
			case "direct":
				if !direct.ok {
					direct = result
				}
			case "raw":
				if !raw.ok {
					raw = result
				}
			}
			if result.port == cfg.Peer.Port && (result.reply.Listener == "direct" || result.reply.Listener == "raw") {
				return result, nil
			}
		}
	}
	if dtls.ok {
		if !direct.ok && !raw.ok {
			return dtls, nil
		}
		// A diagnostic reply confirms the encrypted path, but only a real
		// handshake confirms that starting the DTLS tunnel will work.
		peer := *cfg.Peer
		peer.Port = dtls.port
		params := *cfg.TP
		params.Transport = transport
		params.Hosts = lunarisRotateTurnAddresses(params.Hosts, 1)
		pingCreds := *creds
		pingCreds.TurnURLs = lunarisRotateTurnAddresses(creds.TurnURLs, 1)
		if _, err := RunPing(ctx, &params, &peer, &pingCreds); err == nil {
			return dtls, nil
		}
	}
	if direct.ok {
		return direct, nil
	}
	if raw.ok {
		return raw, nil
	}
	return lunarisRouteProbe{}, denial
}
