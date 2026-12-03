package main

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/url"
	"strings"
)

// The call code and the tokens returned by VK are opaque form values.
func lunarisVKJoinForm(code, anonymousToken, sessionKey string, legacy bool) string {
	values := url.Values{
		"joinLink":        {code},
		"isVideo":         {"false"},
		"protocolVersion": {"5"},
		"anonymToken":     {anonymousToken},
		"method":          {"vchat.joinConversationByLink"},
		"format":          {"JSON"},
		"application_key": {"CGMMEJLGDIHBABABA"},
		"session_key":     {sessionKey},
	}
	if legacy {
		values.Set("capabilities", "2F7F")
	}
	return values.Encode()
}

// Report only fixed categories. Provider errors can contain the call code and tokens.
func lunarisReportVKFailure(err error) {
	fmt.Println("LUNARIS_QWDTT_VK_ERROR " + lunarisVKFailure(err))
}

func lunarisVKFailure(err error) string {
	if call, ok := asCallUnavailableError(err); ok {
		switch call.Code {
		case 951:
			return "room_unavailable"
		case 954:
			return "invalid_room_code"
		default:
			return "room_rejected"
		}
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return "network"
	}
	var networkError net.Error
	if errors.As(err, &networkError) {
		return "network"
	}
	message := err.Error()
	if strings.Contains(message, "CAPTCHA_WAIT_REQUIRED") || strings.Contains(message, "FATAL_CAPTCHA") {
		return "verification_required"
	}
	return "credentials_unavailable"
}
