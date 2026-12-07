package netbridge

import (
	"bufio"
	"crypto/aes"
	"crypto/rand"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/ProtonMail/go-crypto/ocb"
	"github.com/briqt/moke/netbridge/internal/codes"
	"github.com/briqt/moke/netbridge/internal/tailnet"
	"tailscale.com/derp/derpserver"
	"tailscale.com/envknob"
	"tailscale.com/logtail"
	"tailscale.com/net/netns"
	"tailscale.com/net/stun/stuntest"
	"tailscale.com/tailcfg"
	"tailscale.com/tailcfg/nodecap"
	"tailscale.com/tsnet"
	"tailscale.com/tstest/integration/testcontrol"
	"tailscale.com/types/key"
	"tailscale.com/types/logger"
	"tailscale.com/types/nettype"
	"tailscale.com/util/clientmetric"
)

func startInProcessTailnetLab(t *testing.T, peerCapOverride tailcfg.CapabilityVersion, disablePeerHybrid bool) (string, *testcontrol.Server) {
	t.Helper()
	envknob.SetNoLogsNoSupport()
	logtail.Disable()
	netns.SetEnabled(false)
	t.Cleanup(func() { netns.SetEnabled(true) })

	derpSrv := derpserver.New(key.NewNode(), logger.Discard)
	derpLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	httpsrv := httptest.NewUnstartedServer(derpserver.Handler(derpSrv))
	httpsrv.Listener.Close()
	httpsrv.Listener = derpLn
	httpsrv.Config.ErrorLog = logger.StdLogger(logger.Discard)
	httpsrv.Config.TLSNextProto = make(map[string]func(*http.Server, *tls.Conn, http.Handler))
	httpsrv.StartTLS()

	stunAddr, stunCleanup := stuntest.ServeWithPacketListener(t, nettype.Std{})
	t.Cleanup(func() {
		httpsrv.CloseClientConnections()
		httpsrv.Close()
		derpSrv.Close()
		stunCleanup()
		derpLn.Close()
	})

	derpMap := &tailcfg.DERPMap{
		Regions: map[tailcfg.DERPRegionID]*tailcfg.DERPRegion{
			1: {
				RegionID:   1,
				RegionCode: "test",
				Nodes: []*tailcfg.DERPNode{{
					Name:             "test-derp-1",
					RegionID:         1,
					HostName:         "127.0.0.1",
					IPv4:             "127.0.0.1",
					IPv6:             "none",
					STUNPort:         stunAddr.Port,
					DERPPort:         httpsrv.Listener.Addr().(*net.TCPAddr).Port,
					InsecureForTests: true,
					STUNTestIP:       "127.0.0.1",
				}},
			},
		},
	}

	control := &testcontrol.Server{
		DERPMap:          derpMap,
		MagicDNSDomain:   "tail-test.ts.net",
		AllNodesSameUser: true,
		AllOnline:        true,
		Logf:             logger.Discard,
	}
	if disablePeerHybrid {
		caps := tailcfg.NodeCapMap{nodecap.DisableHybridHandshakes: nil}
		control.DefaultNodeCapabilities = &caps
	}
	if peerCapOverride != 0 {
		control.ModifyFirstMapResponse = func(resp *tailcfg.MapResponse, _ *tailcfg.MapRequest) {
			for _, p := range resp.Peers {
				p.Cap = peerCapOverride
			}
		}
	}
	control.HTTPTestServer = httptest.NewUnstartedServer(control)
	control.HTTPTestServer.Start()
	t.Cleanup(control.HTTPTestServer.Close)
	return control.HTTPTestServer.URL, control
}

func startPeerServer(t *testing.T, controlURL, hostname string) (peerIP string, udpPort int, peerKey key.NodePublic) {
	t.Helper()
	dir := filepath.Join(t.TempDir(), "peer")
	srv := &tsnet.Server{
		Dir:        dir,
		Hostname:   hostname,
		ControlURL: controlURL,
		AuthKey:    "test-auth-key",
		Logf:       logger.Discard,
		UserLogf:   logger.Discard,
	}
	t.Cleanup(func() { _ = srv.Close() })

	if err := srv.Start(); err != nil {
		t.Fatalf("peer start: %v", err)
	}
	lc, err := srv.LocalClient()
	if err != nil {
		t.Fatalf("peer local client: %v", err)
	}
	deadline := time.Now().Add(15 * time.Second)
	for {
		st, err := lc.StatusWithoutPeers(t.Context())
		if err == nil && st.BackendState == "Running" && len(st.TailscaleIPs) > 0 && st.Self != nil {
			peerIP = st.TailscaleIPs[0].String()
			peerKey = st.Self.PublicKey
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("peer never reached Running: %v", err)
		}
		time.Sleep(50 * time.Millisecond)
	}

	tcpLn, err := srv.Listen("tcp", ":22")
	if err != nil {
		t.Fatalf("peer listen tcp: %v", err)
	}
	t.Cleanup(func() { _ = tcpLn.Close() })
	go func() {
		for {
			c, err := tcpLn.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_, _ = conn.Write([]byte("SSH-2.0-test-server\r\n"))
				_, _ = io.Copy(conn, conn)
			}(c)
		}
	}()

	udpConn, err := srv.ListenPacket("udp4", peerIP+":0")
	if err != nil {
		t.Fatalf("peer listen udp: %v", err)
	}
	t.Cleanup(func() { _ = udpConn.Close() })
	udpPort = udpConn.LocalAddr().(*net.UDPAddr).Port
	go func() {
		buf := make([]byte, 2048)
		for {
			n, addr, err := udpConn.ReadFrom(buf)
			if err != nil {
				return
			}
			reply := make([]byte, n)
			copy(reply, buf[:n])
			// Echo back with TO_CLIENT direction bit set in the 8-byte mosh header.
			if len(reply) >= 8 {
				reply[0] |= 0x80
			}
			_, _ = udpConn.WriteTo(reply, addr)
		}
	}()
	return peerIP, udpPort, peerKey
}

func newRealNodeBridge(t *testing.T, controlURL string) *bridge {
	t.Helper()
	b := newBridge()
	b.reportDefault = func(string) {}
	b.store = &memStore{}
	origNewNode := b.newNode
	b.newNode = func(c tailnet.Config, s tailnet.Store) tailnetNode {
		c.ControlURL = controlURL
		return origNewNode(c, s)
	}
	if err := b.setLogsDir(filepath.Join(t.TempDir(), "logs")); err != nil {
		t.Fatal(err)
	}
	if err := b.initialize(snapshot); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		b.mu.Lock()
		ln := b.ln
		b.mu.Unlock()
		if ln != nil {
			_ = ln.Close()
		}
		b.socks.CloseAll()
		b.relays.CloseAll()
	})
	return b
}

func clientMetricValue(name string) int64 {
	for _, m := range clientmetric.Metrics() {
		if m.Name() == name {
			v, _ := strconv.ParseInt(fmt.Sprint(m.Value()), 10, 64)
			return v
		}
	}
	return 0
}

func makeMoshClientDatagram(t *testing.T, keyBase64 string, seq uint64, payload string) []byte {
	t.Helper()
	rawKey, err := base64.RawStdEncoding.DecodeString(keyBase64)
	if err != nil {
		t.Fatal(err)
	}
	block, err := aes.NewCipher(rawKey)
	if err != nil {
		t.Fatal(err)
	}
	aead, err := ocb.NewOCBWithNonceAndTagSize(block, 12, 16)
	if err != nil {
		t.Fatal(err)
	}
	var nonce [12]byte
	binary.BigEndian.PutUint64(nonce[4:], seq)
	return aead.Seal(append([]byte(nil), nonce[4:]...), nonce[:], []byte(payload), nil)
}

// TestUserspaceTailnetDataPlane exercises the real tsnet WireGuard + DERP data plane
// end-to-end across both ML-KEM-768 hybrid post-quantum handshakes (Cap >= 152) and
// classical WireGuard fallback for older peers (Cap < 152), covering TCP SOCKS5 dials,
// MagicDNS resolution, off-tailnet isolation, and authenticated Mosh UDP relays.
func TestUserspaceTailnetDataPlane(t *testing.T) {
	t.Setenv("NO_PROXY", "127.0.0.1,localhost")
	t.Setenv("no_proxy", "127.0.0.1,localhost")

	t.Run("hybrid_pq_tcp_and_mosh_udp", func(t *testing.T) {
		controlURL, _ := startInProcessTailnetLab(t, 0, false)
		peerIP, udpPort, _ := startPeerServer(t, controlURL, "server-pq")

		beforeHybrid := clientMetricValue("wireguard_handshake_hybrid_initiator_completed")
		beforeClassic := clientMetricValue("wireguard_handshake_initiator_completed")

		b := newRealNodeBridge(t, controlURL)
		cfg := fmt.Sprintf(`{"id":"pq","dir":%q,"controlURL":"https://control.example","authKey":"test-auth-key","hostname":"client-pq"}`,
			filepath.Join(t.TempDir(), "node"))
		if err := b.startNode(cfg); err != nil {
			t.Fatalf("startNode: %v", err)
		}
		defer func() {
			_ = b.logout("pq")
			waitUntil(t, func() bool { return b.leaseCount("pq") == 0 })
			_ = b.stop("pq")
		}()

		deadline := time.Now().Add(15 * time.Second)
		for {
			st, err := b.nodeStatus("pq")
			if err == nil && st.State == "Running" && len(st.IPs) > 0 {
				break
			}
			if time.Now().After(deadline) {
				t.Fatalf("client never reached Running: %+v %v", st, err)
			}
			time.Sleep(50 * time.Millisecond)
		}

		peers, err := b.nodePeers("pq")
		if err != nil || len(peers) != 1 || len(peers[0].IPs) == 0 || peers[0].IPs[0] != peerIP {
			t.Fatalf("nodePeers = %+v, err = %v; want peer %s", peers, err, peerIP)
		}

		// 1. Dial by MagicDNS short name over real WireGuard tunnel (expects hybrid PQ handshake).
		info, err := b.openDial("pq")
		if err != nil {
			t.Fatalf("openDial: %v", err)
		}
		conn, err := dialVia(t, info, "server-pq:22")
		if err != nil {
			t.Fatalf("dialVia MagicDNS: %v (%v)", err, b.dialErrorOf(info.Username))
		}
		conn.SetDeadline(time.Now().Add(5 * time.Second))
		banner, err := bufio.NewReader(conn).ReadString('\n')
		if err != nil || !strings.HasPrefix(banner, "SSH-2.0-test-server") {
			conn.Close()
			t.Fatalf("unexpected SSH banner: %q (%v)", banner, err)
		}
		conn.Close()

		afterHybrid := clientMetricValue("wireguard_handshake_hybrid_initiator_completed")
		afterClassic := clientMetricValue("wireguard_handshake_initiator_completed")
		if afterHybrid <= beforeHybrid || afterClassic != beforeClassic {
			t.Fatalf("expected hybrid PQ handshake completion (hybrid delta=%d, classic delta=%d)",
				afterHybrid-beforeHybrid, afterClassic-beforeClassic)
		}

		// 2. Off-tailnet targets must never leak to host sockets or system DNS.
		for want, off := range map[codes.Code]string{
			codes.NotInTailnet: "192.0.2.10:80",
			codes.NameNotFound: "github.com:443",
		} {
			offInfo, err := b.openDial("pq")
			if err != nil {
				t.Fatal(err)
			}
			if c, err := dialVia(t, offInfo, off); err == nil {
				c.Close()
				t.Fatalf("off-tailnet target %s unexpectedly connected", off)
			}
			if e := b.dialErrorOf(offInfo.Username); e == nil || e.Code != want {
				t.Fatalf("%s: got %+v, want %s", off, e, want)
			}
		}

		// 3. Authenticated Mosh UDP relay over the live userspace tailnet.
		resolved, err := b.resolveTarget("pq", "server-pq:"+strconv.Itoa(udpPort))
		if err != nil || resolved != net.JoinHostPort(peerIP, strconv.Itoa(udpPort)) {
			t.Fatalf("resolveTarget = %q, %v", resolved, err)
		}
		rawKey := make([]byte, 16)
		_, _ = rand.Read(rawKey)
		moshKey := base64.RawStdEncoding.EncodeToString(rawKey)

		relayInfo, err := b.openUDPRelay(fmt.Sprintf(`{"id":"mosh1","networkID":"pq","targetHost":%q}`, peerIP))
		if err != nil {
			t.Fatalf("openUDPRelay: %v", err)
		}
		defer b.closeUDPRelay(relayInfo.ID)
		if err := b.startUDPRelay(relayInfo.ID, udpPort, moshKey); err != nil {
			t.Fatalf("startUDPRelay: %v", err)
		}

		localClient, err := net.DialUDP("udp4", nil, &net.UDPAddr{IP: net.ParseIP(relayInfo.LocalHost), Port: relayInfo.LocalPort})
		if err != nil {
			t.Fatal(err)
		}
		defer localClient.Close()
		pkt := makeMoshClientDatagram(t, moshKey, 1, "hello-tailnet-udp")
		if _, err := localClient.Write(pkt); err != nil {
			t.Fatal(err)
		}
		localClient.SetReadDeadline(time.Now().Add(5 * time.Second))
		reply := make([]byte, 2048)
		n, err := localClient.Read(reply)
		if err != nil || n != len(pkt) || reply[0]&0x80 == 0 {
			t.Fatalf("UDP relay round-trip failed: n=%d err=%v", n, err)
		}
		if got := b.relays.Flow(); got != ([4]int64{1, 1, 1, 1}) {
			t.Fatalf("unexpected relay flow counters: %v", got)
		}
	})

	t.Run("classic_fallback_for_pre_1_106_peer_cap", func(t *testing.T) {
		const preHybridCap tailcfg.CapabilityVersion = 148
		controlURL, control := startInProcessTailnetLab(t, preHybridCap, true)
		peerIP, _, peerKey := startPeerServer(t, controlURL, "server-classic")
		if pn := control.Node(peerKey); pn != nil {
			cloned := pn.Clone()
			cloned.Cap = preHybridCap
			control.UpdateNode(cloned)
		}

		beforeHybridTX := clientMetricValue("wireguard_message_hybrid_initiation_tx_attempt_initial")
		beforeClassicOK := clientMetricValue("wireguard_handshake_initiator_completed")

		b := newRealNodeBridge(t, controlURL)
		cfg := fmt.Sprintf(`{"id":"classic","dir":%q,"controlURL":"https://control.example","authKey":"test-auth-key","hostname":"client-classic"}`,
			filepath.Join(t.TempDir(), "node"))
		if err := b.startNode(cfg); err != nil {
			t.Fatalf("startNode: %v", err)
		}
		defer func() {
			_ = b.logout("classic")
			waitUntil(t, func() bool { return b.leaseCount("classic") == 0 })
			_ = b.stop("classic")
		}()

		deadline := time.Now().Add(15 * time.Second)
		for {
			st, err := b.nodeStatus("classic")
			if err == nil && st.State == "Running" && len(st.IPs) > 0 {
				break
			}
			if time.Now().After(deadline) {
				t.Fatalf("client never reached Running: %+v %v", st, err)
			}
			time.Sleep(50 * time.Millisecond)
		}

		info, err := b.openDial("classic")
		if err != nil {
			t.Fatalf("openDial: %v", err)
		}
		conn, err := dialVia(t, info, net.JoinHostPort(peerIP, "22"))
		if err != nil {
			t.Fatalf("dialVia literal IP: %v (%v)", err, b.dialErrorOf(info.Username))
		}
		conn.SetDeadline(time.Now().Add(5 * time.Second))
		banner, err := bufio.NewReader(conn).ReadString('\n')
		conn.Close()
		if err != nil || !strings.HasPrefix(banner, "SSH-2.0-test-server") {
			t.Fatalf("unexpected SSH banner: %q (%v)", banner, err)
		}

		afterHybridTX := clientMetricValue("wireguard_message_hybrid_initiation_tx_attempt_initial")
		afterClassicOK := clientMetricValue("wireguard_handshake_initiator_completed")
		if afterClassicOK <= beforeClassicOK || afterHybridTX != beforeHybridTX {
			t.Fatalf("expected classical WireGuard handshake without hybrid initiation (classicOK delta=%d, hybridTX delta=%d)",
				afterClassicOK-beforeClassicOK, afterHybridTX-beforeHybridTX)
		}
	})
}
