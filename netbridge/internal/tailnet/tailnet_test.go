package tailnet

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/briqt/moke-terminal/netbridge/internal/codes"
	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/net/tsdial"
	"tailscale.com/tailcfg"
	"tailscale.com/tailcfg/nodecap"
	"tailscale.com/types/key"
)

func status() *ipnstate.Status {
	return &ipnstate.Status{
		BackendState:   "Running",
		CurrentTailnet: &ipnstate.TailnetStatus{Name: "example.com", MagicDNSSuffix: "tail1234.ts.net"},
		Self:           &ipnstate.PeerStatus{DNSName: "phone.tail1234.ts.net.", TailscaleIPs: []netip.Addr{netip.MustParseAddr("100.64.0.1")}},
		Peer: map[key.NodePublic]*ipnstate.PeerStatus{
			key.NewNode().Public(): {DNSName: "Build-Box.tail1234.ts.net.", Online: true,
				TailscaleIPs: []netip.Addr{netip.MustParseAddr("fd7a:115c:a1e0::2"), netip.MustParseAddr("100.64.0.2")}},
			key.NewNode().Public(): {DNSName: "v6only.tail1234.ts.net.", TailscaleIPs: []netip.Addr{netip.MustParseAddr("fd7a:115c:a1e0::3")}},
			key.NewNode().Public(): {DNSName: "shared.other.ts.net.", TailscaleIPs: []netip.Addr{netip.MustParseAddr("100.64.0.4")}},
		},
	}
}

func TestLookupNameMatchesBackendKeys(t *testing.T) {
	st := status()
	cases := map[string]string{
		"build-box":                  "100.64.0.2", // short name, case-insensitive
		"BUILD-BOX.tail1234.ts.net":  "100.64.0.2",
		"build-box.tail1234.ts.net.": "100.64.0.2",
		"phone":                      "100.64.0.1", // self
		"v6only":                     "fd7a:115c:a1e0::3",
		"shared.other.ts.net":        "100.64.0.4", // FQDN outside the suffix
	}
	for host, want := range cases {
		ip, ok := lookupName(st, host, "tcp")
		if !ok || ip.String() != want {
			t.Errorf("%s -> %v %v, want %s", host, ip, ok, want)
		}
	}
	for _, host := range []string{"shared", "example.com", "build", "tail1234.ts.net", "github.com"} {
		if ip, ok := lookupName(st, host, "tcp"); ok {
			t.Errorf("%s must not resolve, got %v", host, ip)
		}
	}
	if ip, _ := lookupName(st, "build-box", "tcp6"); ip.String() != "fd7a:115c:a1e0::2" {
		t.Errorf("tcp6 family: %v", ip)
	}
}

func TestResolveTargetRefusesOutsideTailnet(t *testing.T) {
	st := status()
	routed := func(ip netip.Addr) bool { return netip.MustParsePrefix("100.64.0.0/10").Contains(ip) }
	ap, err := resolveTarget(st, "build-box:22", "tcp", routed)
	if err != nil || ap.String() != "100.64.0.2:22" {
		t.Fatalf("got %v %v", ap, err)
	}
	if _, err := resolveTarget(st, "100.64.9.9:22", "tcp", routed); err != nil {
		t.Fatalf("routed literal refused: %v", err)
	}
	expect := func(target string, code codes.Code) {
		t.Helper()
		_, err := resolveTarget(st, target, "tcp", routed)
		var e *codes.Error
		if !errors.As(err, &e) || e.Code != code {
			t.Fatalf("%s: got %v, want %s", target, err, code)
		}
	}
	expect("192.168.1.10:22", codes.NotInTailnet)
	expect("[2001:db8::1]:22", codes.NotInTailnet)
	expect("github.com:22", codes.NameNotFound)
	expect("build-box", codes.InvalidArgument)
	expect("build-box:0", codes.InvalidArgument)
}

// Exercise the final dial with a real reachable OS socket: a route withdrawal
// must never turn a previously admitted target into a system-network connection.
func TestPlannedTCPNeverFallsBackToSystem(t *testing.T) {
	for _, mode := range []string{"route-withdrawn", "missing-netstack", "cancelled"} {
		t.Run(mode, func(t *testing.T) {
			ln, err := net.Listen("tcp4", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			var systemDials atomic.Int32
			accepted := make(chan struct{})
			go func() {
				defer close(accepted)
				for {
					conn, err := ln.Accept()
					if err != nil {
						return
					}
					systemDials.Add(1)
					conn.Close()
				}
			}()
			defer func() {
				ln.Close()
				<-accepted
				if got := systemDials.Load(); got != 0 {
					t.Errorf("system connections = %d, want zero", got)
				}
			}()
			ctx, cancel := context.WithTimeout(context.Background(), time.Second)
			defer cancel()
			via := true
			netstackCalls := 0
			dialErr := errors.New("userspace route disappeared")
			d := &tsdial.Dialer{UseNetstackForIP: func(netip.Addr) bool { return via }}
			d.NetstackDialTCP = func(gotCtx context.Context, got netip.AddrPort) (net.Conn, error) {
				netstackCalls++
				if got.String() != ln.Addr().String() || gotCtx != ctx {
					t.Errorf("changed admitted target/context: %v", got)
				}
				return nil, dialErr
			}
			d.NetstackDialUDP = d.NetstackDialTCP
			st := status()
			ap, err := resolveTarget(st, ln.Addr().String(), "tcp", func(ip netip.Addr) bool {
				_, routed, err := d.UserDialPlan(ctx, "tcp", netip.AddrPortFrom(ip, 1).String())
				return err == nil && routed
			})
			if err != nil {
				t.Fatal(err)
			}
			via = false // Deterministic withdrawal between admission and the final dial.
			wantCode, wantCalls := codes.TargetUnreachable, 1
			switch mode {
			case "missing-netstack":
				d.NetstackDialTCP = nil
				wantCode, wantCalls = codes.NotReady, 0
			case "cancelled":
				cancel()
				wantCalls = 0
			}
			conn, err := dialPlannedTCP(ctx, ap, st, d)
			if conn != nil {
				conn.Close()
				t.Error("admitted target escaped into an OS connection")
			}
			if err == nil || codes.Of(err, codes.TargetUnreachable).Code != wantCode {
				t.Errorf("error = %v, want %s", err, wantCode)
			}
			if netstackCalls != wantCalls {
				t.Errorf("netstack calls = %d, want %d", netstackCalls, wantCalls)
			}
		})
	}
}

func TestPlannedTCPKeepsUserspaceConnectionAndErrors(t *testing.T) {
	ap := netip.MustParseAddrPort("100.64.0.2:22")
	for _, fail := range []bool{false, true} {
		st := status()
		for _, peer := range st.Peer {
			peer.Online = !fail
		}
		left, right := net.Pipe()
		d := &tsdial.Dialer{UseNetstackForIP: func(netip.Addr) bool { return true }}
		d.NetstackDialTCP = func(context.Context, netip.AddrPort) (net.Conn, error) {
			if fail {
				return nil, errors.New("unreachable")
			}
			return left, nil
		}
		d.NetstackDialUDP = d.NetstackDialTCP
		conn, err := dialPlannedTCP(context.Background(), ap, st, d)
		left.Close()
		right.Close()
		if !fail && (err != nil || conn != left) {
			t.Fatalf("userspace connection lost: %v %v", conn, err)
		}
		if fail && (err == nil || codes.Of(err, codes.Internal).Detail != "peer is offline") {
			t.Fatalf("offline classification lost: %v", err)
		}
	}
}

func TestReadiness(t *testing.T) {
	now := time.Now()
	past, future := now.Add(-time.Hour), now.Add(time.Hour)
	check := func(st *ipnstate.Status, want codes.Code) {
		t.Helper()
		err := readiness(st, now)
		if want == "" {
			if err != nil {
				t.Fatalf("unexpected %v", err)
			}
			return
		}
		var e *codes.Error
		if !errors.As(err, &e) || e.Code != want {
			t.Fatalf("got %v, want %s", err, want)
		}
	}
	check(&ipnstate.Status{BackendState: "Running", Self: &ipnstate.PeerStatus{KeyExpiry: &future}}, "")
	check(&ipnstate.Status{BackendState: "Running", Self: &ipnstate.PeerStatus{KeyExpiry: &past}}, codes.LoginExpired)
	check(&ipnstate.Status{BackendState: "NeedsLogin"}, codes.NeedsLogin)
	check(&ipnstate.Status{BackendState: "NeedsLogin", HaveNodeKey: true}, codes.LoginExpired)
	check(&ipnstate.Status{BackendState: "NeedsMachineAuth"}, codes.NeedsMachineAuth)
	check(&ipnstate.Status{BackendState: "Starting"}, codes.NotReady)
}

type mapStore map[string][]byte

func (m mapStore) Read(key string) ([]byte, error) { return m[key], nil }
func (m mapStore) Write(key string, value []byte) error {
	if value == nil {
		delete(m, key)
	} else {
		m[key] = value
	}
	return nil
}

func TestStateStoreAdapter(t *testing.T) {
	backing := mapStore{}
	s := stateStore{backing}
	if _, err := s.ReadState("k"); !errors.Is(err, ipn.ErrStateNotExist) {
		t.Fatalf("missing: %v", err)
	}
	if err := s.WriteState("k", []byte{}); err != nil {
		t.Fatal(err)
	}
	if v, err := s.ReadState("k"); err != nil || v == nil || len(v) != 0 {
		t.Fatalf("empty value must round-trip as empty, got %v %v", v, err)
	}
	s.WriteState("k", []byte("state"))
	if string(backing["k"]) != "\x01state" {
		t.Fatalf("stored %q", backing["k"])
	}
	if v, _ := s.ReadState("k"); string(v) != "state" {
		t.Fatalf("read %q", v)
	}
	s.WriteState("k", nil)
	if _, ok := backing["k"]; ok {
		t.Fatal("nil must delete")
	}
	backing["k"] = []byte{9, 1}
	if _, err := s.ReadState("k"); err == nil {
		t.Fatal("unknown encoding accepted")
	}
}

func TestIPNVersionPreHybrid(t *testing.T) {
	pre := []string{
		"1.96.4-t8cf541dfd-g62bc84ce7",
		"1.98.4-t9e69045b2-ged3a62f14",
		"1.102.4-t3caf7d9e7-g084ee3b64",
		"1.104.2-tc3430f0d2-g598b63867",
		"1.104.5-ERR-BuildInfo",
		"v1.80.0",
		"1.2.0+distro1",
		"0.99.1",
	}
	for _, v := range pre {
		if !ipnVersionPreHybrid(v) {
			t.Errorf("ipnVersionPreHybrid(%q) = false, want true", v)
		}
	}

	notPre := []string{
		"",
		"dev",
		"date.20261201",
		"1.0.0",
		"1.105.1-t1234",
		"1.106.0",
		"1.106.4-ERR-BuildInfo",
		"1.106.4-t88274021a-g0d21e28df",
		"1.108.2",
		"2.0.0",
	}
	for _, v := range notPre {
		if ipnVersionPreHybrid(v) {
			t.Errorf("ipnVersionPreHybrid(%q) = true, want false", v)
		}
	}
}

func TestHasHybridCapMismatch(t *testing.T) {
	mkNode := func(capVer tailcfg.CapabilityVersion, ver string, capMap tailcfg.NodeCapMap) *tailcfg.Node {
		return &tailcfg.Node{
			Cap:      capVer,
			Hostinfo: (&tailcfg.Hostinfo{IPNVersion: ver}).View(),
			CapMap:   capMap,
		}
	}

	if hasHybridCapMismatch(true, nil) {
		t.Fatal("nil node must be false")
	}
	if hasHybridCapMismatch(true, &tailcfg.Node{Cap: 152}) {
		t.Fatal("zero HostinfoView must not panic or match")
	}
	if hasHybridCapMismatch(false, mkNode(152, "1.104.2", nil)) {
		t.Fatal("official control server must never trigger custom-control mismatch")
	}
	if hasHybridCapMismatch(true, mkNode(148, "1.104.2", nil)) {
		t.Fatal("accurate Cap=148 must not trigger mismatch")
	}
	if hasHybridCapMismatch(true, mkNode(152, "1.106.4-ERR-BuildInfo", nil)) {
		t.Fatal("genuine 1.106.4 peer must not trigger mismatch")
	}
	if hasHybridCapMismatch(true, mkNode(152, "1.104.2", tailcfg.NodeCapMap{nodecap.DisableHybridHandshakes: nil})) {
		t.Fatal("peer with DisableHybridHandshakes must not trigger mismatch")
	}
	if !hasHybridCapMismatch(true, mkNode(152, "1.104.2-tc3430f0d2", nil)) {
		t.Fatal("expected mismatch for custom control Cap=152 on 1.104.2 peer")
	}
}

func TestDialPlannedTCPWithCapCheck(t *testing.T) {
	ap := netip.MustParseAddrPort("100.64.0.2:22")
	st := status()

	t.Run("fast_fails_with_peer_cap_mismatch_on_handshake_timeout", func(t *testing.T) {
		outerCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		d := &tsdial.Dialer{
			NetstackDialTCP: func(dialCtx context.Context, _ netip.AddrPort) (net.Conn, error) {
				<-dialCtx.Done()
				return nil, dialCtx.Err()
			},
		}
		start := time.Now()
		conn, err := dialPlannedTCPWithCapCheck(outerCtx, ap, st, d, true, 40*time.Millisecond)
		if conn != nil {
			conn.Close()
			t.Fatal("expected error")
		}
		if elapsed := time.Since(start); elapsed > time.Second {
			t.Fatalf("did not bound dial timeout: took %v", elapsed)
		}
		if got := codes.Of(err, codes.Internal).Code; got != codes.PeerCapMismatch {
			t.Fatalf("code = %s, want %s (%v)", got, codes.PeerCapMismatch, err)
		}
	})

	t.Run("preserves_existing_session_success_and_port_refused", func(t *testing.T) {
		left, right := net.Pipe()
		defer left.Close()
		defer right.Close()
		okDialer := &tsdial.Dialer{
			NetstackDialTCP: func(context.Context, netip.AddrPort) (net.Conn, error) { return left, nil },
		}
		conn, err := dialPlannedTCPWithCapCheck(context.Background(), ap, st, okDialer, true, 40*time.Millisecond)
		if err != nil || conn != left {
			t.Fatalf("existing session failed: %v", err)
		}

		refusedDialer := &tsdial.Dialer{
			NetstackDialTCP: func(context.Context, netip.AddrPort) (net.Conn, error) {
				return nil, &net.OpError{Op: "dial", Err: syscall.ECONNREFUSED}
			},
		}
		_, err = dialPlannedTCPWithCapCheck(context.Background(), ap, st, refusedDialer, true, 40*time.Millisecond)
		if got := codes.Of(err, codes.Internal).Code; got != codes.TargetRefused {
			t.Fatalf("code = %s, want %s", got, codes.TargetRefused)
		}
	})
}
