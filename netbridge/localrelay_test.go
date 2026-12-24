package netbridge

import (
	"bytes"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"io"
	"net"
	"net/netip"
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/briqt/moke-terminal/netbridge/internal/codes"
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

// soloProxy is a SOCKS5 proxy that serves one UDP association at a time. Beside
// it, down answers the greeting of any other. counts returns how many were
// served and how many were not.
func soloProxy(t *testing.T, down func(net.Conn)) (port string, counts func() [2]int) {
	t.Helper()
	upstream, ln := listenTCP(t), listenTCP(t)
	go (&socks5.Server{Logf: logger.Discard}).Serve(upstream)
	var mu sync.Mutex
	var seen [2]int
	open := false
	serve := func(conn net.Conn) {
		defer conn.Close()
		greeting := make([]byte, 3)
		if _, err := io.ReadFull(conn, greeting); err != nil {
			return
		}
		mu.Lock()
		first := !open
		if first {
			seen[0]++
			open = true
		} else {
			seen[1]++
		}
		mu.Unlock()
		if !first {
			down(conn)
			return
		}
		defer func() {
			mu.Lock()
			open = false
			mu.Unlock()
		}()
		up, err := net.Dial("tcp", upstream.Addr().String())
		if err != nil {
			return
		}
		defer up.Close()
		up.Write(greeting)
		go io.Copy(conn, up)
		io.Copy(up, conn)
	}
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			go serve(conn)
		}
	}()
	_, port, _ = net.SplitHostPort(ln.Addr().String())
	return port, func() [2]int {
		mu.Lock()
		defer mu.Unlock()
		return seen
	}
}

func listenTCP(t *testing.T) net.Listener {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	return ln
}

// answering accepts the login without a password and answers the request.
func answering(reply ...byte) func(net.Conn) {
	return func(conn net.Conn) {
		conn.Write([]byte{5, 0})
		if _, err := io.ReadFull(conn, make([]byte, 10)); err == nil {
			conn.Write(reply)
		}
	}
}

// relayClient is the in-process end of a local relay.
type relayClient struct {
	*testing.T
	net.PacketConn
	key   []byte
	relay *net.UDPAddr
}

func newRelayClient(t *testing.T, port int, key []byte) *relayClient {
	t.Helper()
	conn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	return &relayClient{t, conn, key, &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: port}}
}

func (c *relayClient) send(seq uint64) []byte {
	c.Helper()
	datagram := fmt.Appendf(binary.BigEndian.AppendUint64(nil, seq), "%024d", seq)
	source := uint16(c.LocalAddr().(*net.UDPAddr).Port)
	if _, err := c.WriteTo(loopbackFrame(c.key, source, uint16(c.relay.Port), datagram), c.relay); err != nil {
		c.Fatal(err)
	}
	return datagram
}

func (c *relayClient) reply(want []byte) {
	c.Helper()
	buf := make([]byte, 2048)
	c.SetReadDeadline(time.Now().Add(5 * time.Second))
	n, from, err := c.ReadFrom(buf)
	if err != nil || from.String() != c.relay.String() || !bytes.Equal(buf[:n], append([]byte("re:"), want...)) {
		c.Fatalf("reply %q from %v, %v; want %q", buf[:n], from, err, want)
	}
}

// Whatever is not an answer that turns the association down says nothing about
// the one in use, even if nothing can be sent over it at the time.
func TestLocalRelayKeepsItsAssociationWithoutADenial(t *testing.T) {
	for name, down := range map[string]func(net.Conn){
		"cut short after success": answering(5, 0, 0, 1, 127, 0),
		"another version":         func(conn net.Conn) { conn.Write([]byte{4, 0xff}) },
		"another version replies": answering(4, 2, 0, 1, 0, 0, 0, 0, 0, 0),
		"hung up":                 answering(),
		"reset": func(conn net.Conn) {
			answering()(conn)
			conn.(*net.TCPConn).SetLinger(0)
		},
	} {
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			tb := newTestBridge(t)
			t.Cleanup(func() { tb.relays.CloseAll() })
			server := newMutedServer(t)
			port, counts := soloProxy(t, down)
			if err := tb.startProxy(fmt.Sprintf(`{"id":"net","type":"socks5","host":"127.0.0.1","port":%s}`, port)); err != nil {
				t.Fatal(err)
			}
			info, err := tb.openUDPRelay(`{"id":"r","networkID":"net","targetHost":"127.0.0.1"}`)
			if err != nil {
				t.Fatal(err)
			}
			key := make([]byte, 32)
			rand.Read(key)
			if err := tb.startLocalUDPRelay("r", server.port(), bytes.Clone(key)); err != nil {
				t.Fatal(err)
			}
			client := newRelayClient(t, info.LocalPort, key)
			d1 := client.send(1)
			from := server.next(t).from
			client.reply(d1)
			if backend, err := tb.refreshLocalUDPRelay("r", 1, 1, true); err == nil {
				t.Fatalf("refresh = %d", backend)
			}
			if n := counts(); n[0] != 1 || n[1] < 2 || tb.relays.Reopens() != 0 {
				t.Fatalf("associations = %v, reopens = %d", n, tb.relays.Reopens())
			}
			d2 := client.send(2)
			if a := server.next(t); a.from != from {
				t.Fatalf("moved from %v to %v", from, a.from)
			}
			client.reply(d2)
		})
	}
}

func TestLocalRelayRefreshReplacesASilentBackend(t *testing.T) {
	for _, kind := range []string{"tailnet", "socks5", "one association", "one login"} {
		t.Run(kind, func(t *testing.T) {
			tb := newTestBridge(t)
			t.Cleanup(func() { tb.relays.CloseAll() })
			server := newMutedServer(t)
			target := "127.0.0.1"
			var counts func() [2]int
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
				ln := listenTCP(t)
				go (&socks5.Server{Logf: logger.Discard, Username: "u", Password: "p"}).Serve(ln)
				host, port, _ := net.SplitHostPort(ln.Addr().String())
				if err := tb.startProxy(fmt.Sprintf(`{"id":"net","type":"socks5","host":%q,"port":%s,"username":"u","password":"p"}`, host, port)); err != nil {
					t.Fatal(err)
				}
			default:
				down := answering(5, 2, 0, 1, 0, 0, 0, 0, 0, 0)
				if kind == "one login" {
					down = func(conn net.Conn) { conn.Write([]byte{5, 0xff}) }
				}
				var port string
				port, counts = soloProxy(t, down)
				if err := tb.startProxy(fmt.Sprintf(`{"id":"net","type":"socks5","host":"127.0.0.1","port":%s}`, port)); err != nil {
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

			client := newRelayClient(t, info.LocalPort, key)
			send, reply := client.send, client.reply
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
			// The client is waiting for the replacement, whatever that takes.
			if backend, err := tb.refreshLocalUDPRelay("r", 1, 1, true); err != nil || backend != 2 {
				t.Fatalf("refresh = %d, %v", backend, err)
			}
			if counts != nil {
				if n := counts(); n[0] != 2 || n[1] == 0 {
					t.Fatalf("associations let through and denied: %v", n)
				}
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
			if backend, err := tb.refreshLocalUDPRelay("r", 1, 1, true); err != nil || backend != 2 || tb.relays.Reopens() != 1 {
				t.Fatalf("repeat = %d, %v", backend, err)
			}
			if _, err := tb.refreshLocalUDPRelay("r", 0, 2, true); codeOf(t, err) != codes.InvalidArgument {
				t.Fatal("refresh without a backend accepted")
			}

			// The relay holds its network until it is closed; then refreshing it no longer applies.
			if codeOf(t, tb.stop("net")) != codes.Busy {
				t.Fatal("stopped a network under a relay")
			}
			if err := tb.closeUDPRelay("r"); err != nil {
				t.Fatal(err)
			}
			if _, err := tb.refreshLocalUDPRelay("r", 2, 2, true); codeOf(t, err) != codes.InvalidArgument {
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

// handshakeProxy is a SOCKS5 proxy without authentication. It completes the
// first UDP ASSOCIATE and holds it. On every later one it reads the greeting,
// reports it on handshaking and never answers; it reports on released when
// the client lets go. stall drops all stalled connections.
func handshakeProxy(t *testing.T) (port string, handshaking, released <-chan struct{}, stall func()) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	relay, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	started, ended := make(chan struct{}, 8), make(chan struct{}, 8)
	var mu sync.Mutex
	var stalled []net.Conn
	stall = func() {
		mu.Lock()
		defer mu.Unlock()
		for _, c := range stalled {
			c.Close()
		}
	}
	t.Cleanup(func() { ln.Close(); relay.Close(); stall() })
	go func() {
		for i := 0; ; i++ {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			go func() {
				defer conn.Close()
				greeting := make([]byte, 3)
				if _, err := io.ReadFull(conn, greeting); err != nil || !bytes.Equal(greeting, []byte{5, 1, 0}) {
					return
				}
				if i > 0 {
					mu.Lock()
					stalled = append(stalled, conn)
					mu.Unlock()
					started <- struct{}{}
					io.Copy(io.Discard, conn)
					ended <- struct{}{}
					return
				}
				request := make([]byte, 10)
				if _, err := conn.Write([]byte{5, 0}); err != nil {
					return
				}
				if _, err := io.ReadFull(conn, request); err != nil || request[1] != 3 {
					return
				}
				p := relay.LocalAddr().(*net.UDPAddr).Port
				conn.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, byte(p >> 8), byte(p)})
				io.Copy(io.Discard, conn)
			}()
		}
	}()
	_, port, _ = net.SplitHostPort(ln.Addr().String())
	return port, started, ended, stall
}

func TestProxyHandshakesBlockNoOtherRelayAndCloseReleasesOnce(t *testing.T) {
	tb := newTestBridge(t)
	t.Cleanup(func() { tb.relays.CloseAll() })
	port, handshaking, released, stall := handshakeProxy(t)
	if err := tb.startProxy(fmt.Sprintf(`{"id":"net","type":"socks5","host":"127.0.0.1","port":%s}`, port)); err != nil {
		t.Fatal(err)
	}
	// Another lease on the same network shows a second return of the relay's.
	ticket, err := tb.openDial("net")
	if err != nil {
		t.Fatal(err)
	}
	defer tb.cancelDial(ticket.Username)
	if _, err := tb.openUDPRelay(`{"id":"r","networkID":"net","targetHost":"127.0.0.1"}`); err != nil {
		t.Fatal(err)
	}
	key := make([]byte, 32)
	rand.Read(key)
	if err := tb.startLocalUDPRelay("r", 60000, key); err != nil {
		t.Fatal(err)
	}
	wait := func(done <-chan struct{}, what string) {
		t.Helper()
		select {
		case <-done:
		case <-time.After(5 * time.Second):
			t.Fatal(what)
		}
	}

	// A second relay stays in its proxy handshake while the first refreshes.
	opened := make(chan error, 1)
	go func() {
		_, err := tb.openUDPRelay(`{"id":"r2","networkID":"net","targetHost":"127.0.0.1"}`)
		opened <- err
	}()
	wait(handshaking, "the second relay never reached the proxy")
	refreshed := make(chan error, 1)
	go func() {
		_, err := tb.refreshLocalUDPRelay("r", 1, 1, true)
		refreshed <- err
	}()
	wait(handshaking, "the refresh waited for another relay's handshake")

	// Closing during the refresh's handshake lets go of the proxy connection
	// and installs nothing; the relay's lease returns exactly once.
	closing := make(chan error, 1)
	go func() { closing <- tb.closeUDPRelay("r") }()
	wait(released, "closing the relay did not release the proxy connection")
	for _, result := range []struct {
		ch   <-chan error
		want codes.Code
	}{{closing, ""}, {refreshed, codes.InvalidArgument}} {
		select {
		case err := <-result.ch:
			if (result.want == "" && err != nil) || (result.want != "" && codeOf(t, err) != result.want) {
				t.Fatalf("got %v, want %q", err, result.want)
			}
		case <-time.After(5 * time.Second):
			t.Fatal("close or refresh waited out the proxy handshake")
		}
	}
	if tb.leaseCount("net") != 2 || tb.relays.Reopens() != 0 || tb.relays.Count() != 0 {
		t.Fatalf("leases = %d, reopens = %d, relays = %d", tb.leaseCount("net"), tb.relays.Reopens(), tb.relays.Count())
	}
	stall()
	select {
	case err := <-opened:
		if err == nil {
			t.Fatal("the stalled relay opened")
		}
	case <-time.After(5 * time.Second):
		t.Fatal("the stalled open did not end")
	}
	if tb.leaseCount("net") != 1 {
		t.Fatalf("leases = %d", tb.leaseCount("net"))
	}
}
