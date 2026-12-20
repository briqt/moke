package netbridge

import (
	"bytes"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"net"
	"net/netip"
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/briqt/moke/netbridge/internal/codes"
	"tailscale.com/net/socks5"
	"tailscale.com/types/logger"
)

type arrival struct {
	from netip.AddrPort
	data []byte
}

// mutedServer stands in for mosh-server: it answers every datagram with "re:"
// and the datagram, except toward sources it was told to ignore. Sending to an
// ignored source still succeeds and never errors, like an association whose
// path silently stopped carrying replies.
type mutedServer struct {
	conn     net.PacketConn
	arrivals chan arrival
	mu       sync.Mutex
	muted    map[netip.AddrPort]bool
}

func newMutedServer(t *testing.T) *mutedServer {
	t.Helper()
	conn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	s := &mutedServer{conn: conn, arrivals: make(chan arrival, 16), muted: map[netip.AddrPort]bool{}}
	t.Cleanup(func() { conn.Close() })
	go func() {
		buf := make([]byte, 2048)
		for {
			n, addr, err := conn.ReadFrom(buf)
			if err != nil {
				return
			}
			from := addr.(*net.UDPAddr).AddrPort()
			data := bytes.Clone(buf[:n])
			s.arrivals <- arrival{from, data}
			s.mu.Lock()
			muted := s.muted[from]
			s.mu.Unlock()
			if !muted {
				conn.WriteTo(append([]byte("re:"), data...), addr)
			}
		}
	}()
	return s
}

func (s *mutedServer) port() int { return s.conn.LocalAddr().(*net.UDPAddr).Port }

func (s *mutedServer) mute(from netip.AddrPort) {
	s.mu.Lock()
	s.muted[from] = true
	s.mu.Unlock()
}

func (s *mutedServer) next(t *testing.T) arrival {
	t.Helper()
	select {
	case a := <-s.arrivals:
		return a
	case <-time.After(5 * time.Second):
		t.Fatal("server received nothing")
		return arrival{}
	}
}

// peerConn is a node packet socket that reaches the server as tailnet peer.
type peerConn struct {
	net.PacketConn
	peer, server netip.AddrPort
}

func (c *peerConn) WriteTo(p []byte, addr net.Addr) (int, error) {
	if addr.(*net.UDPAddr).AddrPort() != c.peer {
		return 0, fmt.Errorf("unexpected destination %v", addr)
	}
	return c.PacketConn.WriteTo(p, net.UDPAddrFromAddrPort(c.server))
}

func (c *peerConn) ReadFrom(p []byte) (int, net.Addr, error) {
	n, addr, err := c.PacketConn.ReadFrom(p)
	if err == nil && addr.(*net.UDPAddr).AddrPort() == c.server {
		addr = net.UDPAddrFromAddrPort(c.peer)
	}
	return n, addr, err
}

func loopbackFrame(key []byte, source, relay uint16, datagram []byte) []byte {
	mac := hmac.New(sha256.New, key)
	mac.Write([]byte("moke-relay-v1"))
	mac.Write(binary.BigEndian.AppendUint16(binary.BigEndian.AppendUint16(nil, source), relay))
	mac.Write(datagram)
	return mac.Sum(append([]byte{1}, datagram...))
}

func TestLocalRelayRefreshReplacesASilentBackend(t *testing.T) {
	for _, kind := range []string{"tailnet", "socks5"} {
		t.Run(kind, func(t *testing.T) {
			tb := newTestBridge(t)
			t.Cleanup(func() { tb.relays.CloseAll() })
			server := newMutedServer(t)
			target := "127.0.0.1"
			switch kind {
			case "tailnet":
				target = "100.64.0.2"
				peer := netip.AddrPortFrom(netip.MustParseAddr(target), uint16(server.port()))
				real := server.conn.LocalAddr().(*net.UDPAddr).AddrPort()
				tb.startFake(t, "net", &fakeNode{state: "Running", packet: func() (net.PacketConn, error) {
					conn, err := net.ListenPacket("udp4", "127.0.0.1:0")
					if err != nil {
						return nil, err
					}
					return &peerConn{PacketConn: conn, peer: peer, server: real}, nil
				}})
			case "socks5":
				ln, err := net.Listen("tcp", "127.0.0.1:0")
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() { ln.Close() })
				go (&socks5.Server{Logf: logger.Discard, Username: "u", Password: "p"}).Serve(ln)
				host, port, _ := net.SplitHostPort(ln.Addr().String())
				if err := tb.startProxy(fmt.Sprintf(`{"id":"net","type":"socks5","host":%q,"port":%s,"username":"u","password":"p"}`, host, port)); err != nil {
					t.Fatal(err)
				}
			}
			info, err := tb.openUDPRelay(fmt.Sprintf(`{"id":"r","networkID":"net","targetHost":%q}`, target))
			if err != nil {
				t.Fatal(err)
			}
			key := make([]byte, 32)
			rand.Read(key)
			given := bytes.Clone(key)
			if err := tb.startLocalUDPRelay("r", 0, given); err == nil || strings.Contains(err.Error(), hex.EncodeToString(key)) || !bytes.Equal(given, make([]byte, 32)) {
				t.Fatalf("bad port: %v; key cleared: %v", err, bytes.Equal(given, make([]byte, 32)))
			}
			given = bytes.Clone(key)
			if err := tb.startLocalUDPRelay("r", server.port(), given); err != nil || !bytes.Equal(given, make([]byte, 32)) {
				t.Fatalf("start: %v; key cleared: %v", err, bytes.Equal(given, make([]byte, 32)))
			}

			client, err := net.ListenPacket("udp4", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer client.Close()
			source := uint16(client.LocalAddr().(*net.UDPAddr).Port)
			relayAddr := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: info.LocalPort}
			send := func(seq uint64) []byte {
				datagram := fmt.Appendf(binary.BigEndian.AppendUint64(nil, seq), "%024d", seq)
				if _, err := client.WriteTo(loopbackFrame(key, source, uint16(info.LocalPort), datagram), relayAddr); err != nil {
					t.Fatal(err)
				}
				return datagram
			}
			reply := func(want []byte) {
				t.Helper()
				buf := make([]byte, 2048)
				client.SetReadDeadline(time.Now().Add(5 * time.Second))
				n, from, err := client.ReadFrom(buf)
				if err != nil || from.String() != relayAddr.String() || !bytes.Equal(buf[:n], append([]byte("re:"), want...)) {
					t.Fatalf("reply %q from %v, %v; want %q", buf[:n], from, err, want)
				}
			}

			d1 := send(1)
			old := server.next(t)
			if !bytes.Equal(old.data, d1) {
				t.Fatalf("server got %q", old.data)
			}
			reply(d1)
			// The backend still sends but nothing comes back, and reading reports no error.
			server.mute(old.from)
			d2 := send(2)
			if a := server.next(t); a.from != old.from || !bytes.Equal(a.data, d2) {
				t.Fatalf("second datagram %v", a)
			}
			if backend, err := tb.refreshLocalUDPRelay("r", 1, 1); err != nil || backend != 2 {
				t.Fatalf("refresh = %d, %v", backend, err)
			}
			d3 := send(3)
			if a := server.next(t); a.from == old.from || !bytes.Equal(a.data, d3) {
				t.Fatalf("after refresh the server got %q from %v (old %v)", a.data, a.from, old.from)
			}
			reply(d3)
			// Each direction counts after its send returns: wait, boundedly, for the last ones.
			for deadline := time.Now().Add(5 * time.Second); tb.relays.Flow() != [4]int64{3, 3, 2, 2}; runtime.Gosched() {
				if time.Now().After(deadline) {
					t.Fatalf("flow = %v", tb.relays.Flow())
				}
			}
			if tb.relays.Reopens() != 1 {
				t.Fatalf("reopens = %d", tb.relays.Reopens())
			}
			// Asking again for the replaced backend opens nothing.
			if backend, err := tb.refreshLocalUDPRelay("r", 1, 1); err != nil || backend != 2 || tb.relays.Reopens() != 1 {
				t.Fatalf("repeat = %d, %v", backend, err)
			}
			if _, err := tb.refreshLocalUDPRelay("r", 0, 2); codeOf(t, err) != codes.InvalidArgument {
				t.Fatal("refresh without a backend accepted")
			}

			// The relay holds its network until it is closed; then refreshing it no longer applies.
			if codeOf(t, tb.stop("net")) != codes.Busy {
				t.Fatal("stopped a network under a relay")
			}
			if err := tb.closeUDPRelay("r"); err != nil {
				t.Fatal(err)
			}
			if _, err := tb.refreshLocalUDPRelay("r", 2, 2); codeOf(t, err) != codes.InvalidArgument {
				t.Fatal("refreshed a closed relay")
			}
			if tb.leaseCount("net") != 0 {
				t.Fatalf("leases after close: %d", tb.leaseCount("net"))
			}
			if err := tb.stop("net"); err != nil {
				t.Fatal(err)
			}
		})
	}
}
