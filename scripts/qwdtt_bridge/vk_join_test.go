package main

import (
	"context"
	"fmt"
	"net/url"
	"testing"
)

func TestLunarisVKJoinFormPreservesOpaqueValues(t *testing.T) {
	const room = "oa_Room-name_with_ID"
	const anonymous = "A+b/=x&parameter=attacker"
	const session = "S+/==?x%y"
	for _, legacy := range []bool{false, true} {
		query, err := url.ParseQuery(lunarisVKJoinForm(room, anonymous, session, legacy))
		if err != nil {
			t.Fatal(err)
		}
		if query.Get("joinLink") != room || query.Get("anonymToken") != anonymous || query.Get("session_key") != session || query.Has("parameter") {
			t.Fatalf("opaque values did not survive form encoding (legacy=%v)", legacy)
		}
		if query.Has("capabilities") != legacy {
			t.Fatalf("incorrect capabilities for legacy=%v", legacy)
		}
	}
}

func TestLunarisVKFailureReportsOnlyFixedCategories(t *testing.T) {
	for _, fixture := range []struct {
		err  error
		want string
	}{
		{&CallUnavailableError{Code: 954, Message: "opaque room or provider token"}, "invalid_room_code"},
		{&CallUnavailableError{Code: 951}, "room_unavailable"},
		{fmt.Errorf("stage: %w", context.DeadlineExceeded), "network"},
		{fmt.Errorf("CAPTCHA_WAIT_REQUIRED"), "verification_required"},
		{fmt.Errorf("VK account auth cancelled"), "vk_account_cancelled"},
		{fmt.Errorf("VK account auth timeout"), "vk_account_timeout"},
		{fmt.Errorf("VK account auth timeout: %w", context.DeadlineExceeded), "vk_account_timeout"},
		{fmt.Errorf("VK account login required"), "vk_account_login_required"},
		{fmt.Errorf("browser_unavailable: Firefox WebDriver BiDi did not start"), "vk_account_browser_unavailable"},
		{fmt.Errorf("VK call link not found"), "invalid_room_code"},
		{errLunarisCallNotFound, "invalid_room_code"},
		{fmt.Errorf("wrapped: %w", context.Canceled), "vk_account_cancelled"},
		{fmt.Errorf("missing turn_server"), "credentials_unavailable"},
	} {
		if got := lunarisVKFailure(fixture.err); got != fixture.want {
			t.Errorf("unexpected failure category: %s, expected %s", got, fixture.want)
		}
	}
	if _, ok := asCallUnavailableError(errLunarisCallNotFound); !ok {
		t.Fatalf("expected errLunarisCallNotFound to match asCallUnavailableError")
	}
}
