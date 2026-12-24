package netbridge

import (
	"fmt"
	"net"
	"net/http"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/briqt/moke-terminal/netbridge/internal/codes"
	"github.com/briqt/moke-terminal/netbridge/internal/tailnet"
	"tailscale.com/tstest/integration/testcontrol"
)

// answerRegister makes a control server answer registration number n (from 1)
// itself instead of handling it, when answer returns a status.
func answerRegister(c *testcontrol.Server, answer func(n int32) (status int, retryAfter, body string)) *atomic.Int32 {
	seen := new(atomic.Int32)
	c.MaybeRejectRequest = func(r *http.Request) (int, string, string) {
		if r.URL.Path != "/machine/register" {
			return 0, "", ""
		}
		return answer(seen.Add(1))
	}
	return seen
}

// TestLoginWithKey runs the real client against control servers on loopback.
func TestLoginWithKey(t *testing.T) {
	t.Setenv("NO_PROXY", "127.0.0.1,localhost")
	t.Setenv("no_proxy", "127.0.0.1,localhost")
	const key = "tskey-auth-kTESTONLY-notarealkey"

	closed, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	away := "http://" + closed.Addr().String()
	closed.Close()

	refusal := func(int32) (int, string, string) {
		return 200, "", fmt.Sprintf(`{"Error":"invalid key: %s"}`, key)
	}
	confirmed := make(chan struct{})
	cases := []struct {
		id string
		// nil: nothing listens there.
		answer func(n int32) (int, string, string)
		want   codes.Code // "" for a login that needs no page.
		// Registrations the server may see; 0 for any number.
		registers int32
	}{
		{"refused", refusal, codes.RegistrationRefused, 0},
		// Nothing in the answer tells a bad key from a device that is not let in.
		{"device", func(int32) (int, string, string) { return 200, "", `{"Error":"device not permitted by policy"}` }, codes.RegistrationRefused, 0},
		{"unauthorized", func(int32) (int, string, string) { return 401, "", `{"MachineAuthorized":false}` }, codes.RegistrationRefused, 0},
		// None of these says anything about the key.
		{"away", nil, codes.Timeout, 0},
		{"limited", func(int32) (int, string, string) { return 429, "3600", "slow down" }, codes.Timeout, 1},
		{"broken", func(int32) (int, string, string) { return 500, "", "internal server error" }, codes.Timeout, 0},
		// The client tries again by itself, and the server takes the key then.
		{"passing", func(n int32) (int, string, string) {
			if n <= 4 {
				return refusal(n)
			}
			return 0, "", ""
		}, "", 0},
		// A key good for one use, taken at once and confirmed late: asking twice
		// would be refused.
		{"once", func(n int32) (int, string, string) {
			if n > 1 {
				return 200, "", `{"Error":"authkey already used"}`
			}
			<-confirmed
			return 0, "", ""
		}, "", 1},
	}

	urls := map[string]string{"away": away}
	counts := map[string]*atomic.Int32{}
	for _, c := range cases {
		if c.answer != nil {
			url, control := startInProcessTailnetLab(t, 0, false)
			counts[c.id] = answerRegister(control, c.answer)
			urls[c.id] = url
		}
	}
	b := newRealNodeBridge(t, "")
	real := newBridge().newNode
	b.newNode = func(c tailnet.Config, s tailnet.Store) tailnetNode {
		c.ControlURL = urls[c.ID]
		return real(c, s)
	}

	type outcome struct {
		url  string
		err  error
		took time.Duration
	}
	results := make([]chan outcome, len(cases))
	for i, c := range cases {
		if err := b.startNode(fmt.Sprintf(`{"id":%q,"dir":%q,"controlURL":"https://control.example","authKey":%q,"hostname":"client"}`,
			c.id, filepath.Join(t.TempDir(), "node"), key)); err != nil {
			t.Fatalf("%s: start: %v", c.id, err)
		}
		t.Cleanup(func() { _ = b.stop(c.id) })
		results[i] = make(chan outcome, 1)
		go func() {
			began := time.Now()
			if c.id == "once" {
				// Late enough to see a registration started over after five seconds.
				// Counted from here, connecting does not use up the request's time.
				time.AfterFunc(6500*time.Millisecond, func() { close(confirmed) })
			}
			url, err := b.loginURL(c.id)
			results[i] <- outcome{url, err, time.Since(began)}
		}()
	}
	for i, c := range cases {
		got := <-results[i]
		var code codes.Code
		if got.err != nil {
			code = codes.Of(got.err, codes.Internal).Code
			if strings.Contains(got.err.Error(), key) {
				t.Errorf("%s: the error repeats the key", c.id)
			}
		}
		t.Logf("%s: %q %v after %v", c.id, code, got.err, got.took)
		if code != c.want || got.url != "" {
			t.Errorf("%s: code %q (%v), url %q; want %q", c.id, code, got.err, got.url, c.want)
		}
		if c.want == "" {
			var state tailnet.Snapshot
			for deadline := time.Now().Add(10 * time.Second); state.State != "Running" && time.Now().Before(deadline); time.Sleep(50 * time.Millisecond) {
				state, _ = b.nodeStatus(c.id)
			}
			if state.State != "Running" {
				t.Errorf("%s: never ran: %s", c.id, state.State)
			}
		}
		if n := counts[c.id]; c.registers != 0 && n.Load() != c.registers {
			t.Errorf("%s: registered %d times, want %d", c.id, n.Load(), c.registers)
		}
	}
}
