package relay

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"
)

// localFrame wraps a client datagram for the relay listening on loopback port
// relay, independently of the relay's own implementation.
func localFrame(key []byte, source, relay uint16, datagram []byte) []byte {
	mac := hmac.New(sha256.New, key)
	mac.Write([]byte("moke-relay-v1"))
	mac.Write(binary.BigEndian.AppendUint16(binary.BigEndian.AppendUint16(nil, source), relay))
	mac.Write(datagram)
	return mac.Sum(append([]byte{1}, datagram...))
}

// clientDatagram is shaped like a datagram toward the server: an 8-byte nonce
// (direction bit and sequence) and a body at least as long as a tag. Only the
// shape matters to a local relay; it never decrypts.
func clientDatagram(seq uint64, toClient bool) []byte {
	wire := seq
	if toClient {
		wire |= directionMask
	}
	return fmt.Appendf(binary.BigEndian.AppendUint64(nil, wire), "datagram-%016d", seq)
}

func node(remote net.PacketConn) Network {
	return Network{ID: "a", IPs: []netip.Addr{netip.MustParseAddr("100.64.0.1")},
		ListenPacket: func(string, string) (net.PacketConn, error) { return remote, nil }}
}

func randomKey(t *testing.T) []byte {
	t.Helper()
	key := make([]byte, localKeySize)
	if _, err := rand.Read(key); err != nil {
		t.Fatal(err)
	}
	return key
}

// openLocal opens relay "l" listening on 127.0.0.1:32000 and starts it for a
// local client with a fresh key.
func openLocal(t *testing.T, network Network) (*Manager, *fakePacketConn, []byte) {
	t.Helper()
	local := fakeConn("127.0.0.1:32000")
	m := NewManager()
	m.listenLocal = func(string, string) (net.PacketConn, error) { return local, nil }
	if _, err := m.Open(Config{ID: "l", NetworkID: network.ID, TargetHost: "100.64.0.2"}, network); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { m.CloseAll() })
	key := randomKey(t)
	if err := m.StartLocal("l", 60000, bytes.Clone(key)); err != nil {
		t.Fatal(err)
	}
	return m, local, key
}

func sendFrame(local *fakePacketConn, key []byte, source uint16, datagram []byte) {
	sendPacket(local, localFrame(key, source, 32000, datagram), fmt.Sprintf("127.0.0.1:%d", source))
}

func TestLocalFramesFollowTheSharedVectors(t *testing.T) {
	data, err := os.ReadFile("testdata/local_relay_v1.json")
	if err != nil {
		t.Fatal(err)
	}
	var vectors struct {
		Label, Key string
		Cases      []struct {
			Name, Frame, Datagram string
			Source, Relay         uint16
			Accept                bool
		}
	}
	if err := json.Unmarshal(data, &vectors); err != nil || vectors.Label != "moke-relay-v1" || len(vectors.Cases) == 0 {
		t.Fatalf("vectors: %v", err)
	}
	key, err := hex.DecodeString(vectors.Key)
	if err != nil {
		t.Fatal(err)
	}
	port := vectors.Cases[0].Relay
	local, remote := fakeConn(fmt.Sprintf("127.0.0.1:%d", port)), fakeConn("100.64.0.1:33000")
	m := NewManager()
	defer m.CloseAll()
	m.listenLocal = func(string, string) (net.PacketConn, error) { return local, nil }
	if _, err := m.Open(Config{ID: "v", NetworkID: "a", TargetHost: "100.64.0.2"}, node(remote)); err != nil {
		t.Fatal(err)
	}
	if err := m.StartLocal("v", 60000, key); err != nil {
		t.Fatal(err)
	}
	rejected := 0
	for _, c := range vectors.Cases {
		frame, err1 := hex.DecodeString(c.Frame)
		datagram, err2 := hex.DecodeString(c.Datagram)
		if err1 != nil || err2 != nil || c.Relay != port {
			t.Fatalf("%s: malformed case", c.Name)
		}
		sendPacket(local, frame, fmt.Sprintf("127.0.0.1:%d", c.Source))
		if !c.Accept {
			rejected++
			continue
		}
		// This side seals the accepted frames byte for byte as well.
		if !bytes.Equal(localFrame(key, c.Source, c.Relay, datagram), frame) {
			t.Fatalf("%s: frame differs from an independent seal", c.Name)
		}
		receivePacket(t, remote, datagram, "100.64.0.2:60000")
	}
	// The last case is accepted, so every frame before it was handled.
	if !vectors.Cases[len(vectors.Cases)-1].Accept || m.Rejected() != int64(rejected) || m.Rebinds() != 1 {
		t.Fatalf("rejected = %d of %d, rebinds = %d", m.Rejected(), rejected, m.Rebinds())
	}
	select {
	case d := <-remote.writes:
		t.Fatalf("forwarded a refused frame (%d bytes)", len(d.data))
	default:
	}
	sendPacket(remote, []byte("reply"), "100.64.0.2:60000")
	receivePacket(t, local, []byte("reply"), "127.0.0.1:40001")
}

func TestLocalFramesMoveTheClientOnlyForward(t *testing.T) {
	remote := fakeConn("100.64.0.1:33000")
	m, local, key := openLocal(t, node(remote))
	send := func(seq uint64, source uint16) { sendFrame(local, key, source, clientDatagram(seq, false)) }
	forwarded := func(seq uint64) { receivePacket(t, remote, clientDatagram(seq, false), "100.64.0.2:60000") }

	send(100, 40000)
	forwarded(100)
	send(100, 40000) // A repeat.
	send(37, 40000)  // Older but unseen, at the window's far edge.
	forwarded(37)
	send(37, 40000)
	send(36, 40000) // Outside the window.
	send(99, 40666) // Older, from another source: no forwarding, no rebind.
	sendFrame(local, key, 40000, clientDatagram(101, true))
	sendFrame(local, key, 40000, clientDatagram(101, false)[:moshNonceWire+moshTag-1])
	sendPacket(local, localFrame(key, 40000, 32001, clientDatagram(101, false)), "127.0.0.1:40000")
	send(102, 40666) // Newer: the client moves.
	forwarded(102)
	send(98, 40000) // The previous source lost the window.
	send(98, 40666)
	forwarded(98)
	if m.Rejected() != 8 || m.Rebinds() != 1 {
		t.Fatalf("rejected = %d, rebinds = %d; want 8, 1", m.Rejected(), m.Rebinds())
	}
	sendPacket(remote, []byte("reply"), "100.64.0.2:60000")
	receivePacket(t, local, []byte("reply"), "127.0.0.1:40666")
}

func TestStartLocalIsOneWayAndWipesItsOwnKeyCopy(t *testing.T) {
	m := NewManager()
	defer m.CloseAll()
	local, remote := fakeConn("127.0.0.1:32000"), fakeConn("100.64.0.1:33000")
	m.listenLocal = func(string, string) (net.PacketConn, error) { return local, nil }
	if _, err := m.Open(Config{ID: "s", NetworkID: "a", TargetHost: "100.64.0.2"}, node(remote)); err != nil {
		t.Fatal(err)
	}
	key := randomKey(t)
	for _, bad := range []struct {
		port int
		key  []byte
	}{{0, key}, {65536, key}, {60000, key[:31]}, {60000, append(bytes.Clone(key), 1)}, {60000, make([]byte, 32)}} {
		if err := m.StartLocal("s", bad.port, bad.key); err == nil {
			t.Fatalf("StartLocal accepted port %d with a %d-byte key", bad.port, len(bad.key))
		}
	}
	if err := m.StartLocal("missing", 60000, key); err == nil {
		t.Fatal("started a relay that is not open")
	}
	if _, err := m.Refresh("s", 1, 1); !errors.Is(err, ErrRefused) {
		t.Fatalf("refreshed a relay that was not started: %v", err)
	}
	given := bytes.Clone(key)
	if err := m.StartLocal("s", 60000, given); err != nil {
		t.Fatal(err)
	}
	given[0] ^= 0xff // The relay authenticates with its own copy.
	d := clientDatagram(1, false)
	sendFrame(local, key, 40000, d)
	receivePacket(t, remote, d, "100.64.0.2:60000")
	if m.StartLocal("s", 60000, key) == nil || m.Start("s", 60000, testKey) == nil {
		t.Fatal("a started relay accepted another start")
	}
	if _, err := m.Refresh("s", 1, 1); !errors.Is(err, ErrRefused) {
		t.Fatalf("refreshed a relay on a network that cannot reopen: %v", err)
	}
	m.mu.Lock()
	s := m.relays["s"]
	m.mu.Unlock()
	k := s.key
	if err := m.Close("s"); err != nil {
		t.Fatal(err)
	}
	if s.key != nil || k.inner != [64]byte{} || k.outer != [64]byte{} {
		t.Fatal("closed relay kept its loopback key")
	}
	if m.StartLocal("s", 60000, key) == nil {
		t.Fatal("started a closed relay")
	}

	// A relay started with the session key stays that way.
	m.listenLocal = func(string, string) (net.PacketConn, error) { return fakeConn("127.0.0.1:32001"), nil }
	if _, err := m.Open(Config{ID: "k", NetworkID: "a", TargetHost: "100.64.0.2"}, node(fakeConn("100.64.0.1:33001"))); err != nil {
		t.Fatal(err)
	}
	if err := m.Start("k", 60000, testKey); err != nil {
		t.Fatal(err)
	}
	if m.StartLocal("k", 60000, key) == nil {
		t.Fatal("a session-key relay switched to loopback frames")
	}
	if _, err := m.Refresh("k", 1, 1); !errors.Is(err, ErrRefused) {
		t.Fatalf("refreshed a session-key relay: %v", err)
	}
}

// reopenable is a node network whose replacements come from listen.
func reopenable(first net.PacketConn, listen func(context.Context) (net.PacketConn, error)) Network {
	n := node(first)
	n.Reopen = true
	n.ListenContext = func(ctx context.Context, network, address string) (net.PacketConn, error) {
		if network != "udp" || address != "100.64.0.1:0" {
			return nil, fmt.Errorf("unexpected bind %s %s", network, address)
		}
		return listen(ctx)
	}
	return n
}

type refreshed struct {
	backend uint64
	err     error
}

func refreshAsync(m *Manager, backend, request uint64) <-chan refreshed {
	done := make(chan refreshed, 1)
	go func() {
		b, err := m.Refresh("l", backend, request)
		done <- refreshed{b, err}
	}()
	return done
}

func TestRefreshAndAFailedReadReplaceTheBackendOnce(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		first, second := fakeConn("100.64.0.1:33000"), fakeConn("100.64.0.1:33001")
		entered, release := make(chan struct{}), make(chan struct{})
		var opens atomic.Int32
		m, local, key := openLocal(t, reopenable(first, func(context.Context) (net.PacketConn, error) {
			if opens.Add(1) == 1 {
				close(entered)
			}
			<-release
			return second, nil
		}))
		unblock := sync.OnceFunc(func() { close(release) })
		t.Cleanup(unblock) // Before CloseAll, even when an assertion fails.
		d1 := clientDatagram(1, false)
		sendFrame(local, key, 40000, d1)
		receivePacket(t, first, d1, "100.64.0.2:60000")

		// The silent backend is being replaced when its read fails as well.
		result := refreshAsync(m, 1, 1)
		<-entered
		first.Close()
		synctest.Wait()
		unblock()
		if r := <-result; r.err != nil || r.backend != 2 {
			t.Fatalf("refresh = %d, %v", r.backend, r.err)
		}
		synctest.Wait()
		if opens.Load() != 1 || m.Reopens() != 1 {
			t.Fatalf("opens = %d, reopens = %d; want one replacement", opens.Load(), m.Reopens())
		}
		d2 := clientDatagram(2, false)
		sendFrame(local, key, 40000, d2)
		receivePacket(t, second, d2, "100.64.0.2:60000")
		sendPacket(second, []byte("reply"), "100.64.0.2:60000")
		receivePacket(t, local, []byte("reply"), "127.0.0.1:40000")

		// The same or a later request for a replaced backend opens nothing.
		for _, request := range []uint64{1, 2} {
			if b, err := m.Refresh("l", 1, request); err != nil || b != 2 {
				t.Fatalf("request %d: %d, %v", request, b, err)
			}
		}
		for _, stale := range []struct{ backend, request uint64 }{{2, 1}, {3, 3}, {0, 3}, {2, 0}} {
			if _, err := m.Refresh("l", stale.backend, stale.request); !errors.Is(err, ErrRefused) {
				t.Fatalf("backend %d request %d: %v", stale.backend, stale.request, err)
			}
		}
		if _, err := m.Refresh("other", 1, 9); !errors.Is(err, ErrRefused) {
			t.Fatalf("unknown relay: %v", err)
		}
		synctest.Wait() // Counters move after each send returns.
		if opens.Load() != 1 || m.Flow() != [4]int64{2, 2, 1, 1} {
			t.Fatalf("opens = %d, flow = %v", opens.Load(), m.Flow())
		}
	})
}

// lateReadConn returns one datagram from its first read only after gate
// closes, even when closed meanwhile; later reads behave normally.
type lateReadConn struct {
	*fakePacketConn
	gate  chan struct{}
	first atomic.Bool
}

func (c *lateReadConn) ReadFrom(p []byte) (int, net.Addr, error) {
	if c.first.CompareAndSwap(false, true) {
		<-c.gate
		return copy(p, "stale"), net.UDPAddrFromAddrPort(netip.MustParseAddrPort("100.64.0.2:60000")), nil
	}
	return c.fakePacketConn.ReadFrom(p)
}

func TestAReplacedBackendCannotDeliverItsLateRead(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		first := &lateReadConn{fakePacketConn: fakeConn("100.64.0.1:33000"), gate: make(chan struct{})}
		second := fakeConn("100.64.0.1:33001")
		m, local, key := openLocal(t, reopenable(first, func(context.Context) (net.PacketConn, error) { return second, nil }))
		d1 := clientDatagram(1, false)
		sendFrame(local, key, 40000, d1)
		receivePacket(t, first.fakePacketConn, d1, "100.64.0.2:60000")
		if b, err := m.Refresh("l", 1, 1); err != nil || b != 2 || first.closeCount.Load() != 1 {
			t.Fatalf("refresh = %d, %v; old closes = %d", b, err, first.closeCount.Load())
		}
		close(first.gate)
		synctest.Wait()
		select {
		case d := <-local.writes:
			t.Fatalf("delivered %q from the replaced backend", d.data)
		default:
		}
		sendPacket(second, []byte("fresh"), "100.64.0.2:60000")
		receivePacket(t, local, []byte("fresh"), "127.0.0.1:40000")
		synctest.Wait()
		if m.Flow() != [4]int64{1, 1, 1, 1} {
			t.Fatalf("flow = %v", m.Flow())
		}
	})
}

func TestCloseWinsOverARefreshInProgress(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		// An open that honours cancellation ends with the close.
		var closed atomic.Int32
		network := reopenable(fakeConn("100.64.0.1:33000"), func(ctx context.Context) (net.PacketConn, error) {
			<-ctx.Done()
			return nil, ctx.Err()
		})
		network.Closed = func() { closed.Add(1) }
		m, _, _ := openLocal(t, network)
		result := refreshAsync(m, 1, 1)
		synctest.Wait()
		start := time.Now()
		if err := m.Close("l"); err != nil || time.Since(start) != 0 {
			t.Fatalf("close: %v after %v", err, time.Since(start))
		}
		if r := <-result; !errors.Is(r.err, ErrRefused) || closed.Load() != 1 {
			t.Fatalf("refresh = %v, lease returns = %d", r.err, closed.Load())
		}
	})
	synctest.Test(t, func(t *testing.T) {
		// One that does not: its late socket is closed before the lease returns.
		late := fakeConn("100.64.0.1:33002")
		gate := make(chan struct{})
		var lateAtRelease atomic.Int32
		network := reopenable(fakeConn("100.64.0.1:33000"), func(context.Context) (net.PacketConn, error) {
			<-gate
			return late, nil
		})
		network.Closed = func() { lateAtRelease.Store(late.closeCount.Load() + 1) }
		m, _, _ := openLocal(t, network)
		unblock := sync.OnceFunc(func() { close(gate) })
		t.Cleanup(unblock)
		result := refreshAsync(m, 1, 1)
		synctest.Wait()
		closeDone := make(chan error, 1)
		go func() { closeDone <- m.Close("l") }()
		synctest.Wait()
		if r := <-result; !errors.Is(r.err, ErrRefused) {
			t.Fatalf("refresh during close = %v", r.err)
		}
		if lateAtRelease.Load() != 0 {
			t.Fatal("lease returned while a replacement was still opening")
		}
		unblock()
		if err := <-closeDone; err != nil {
			t.Fatal(err)
		}
		if late.closeCount.Load() != 1 || lateAtRelease.Load() != 2 {
			t.Fatalf("late socket closes = %d, at lease return = %d", late.closeCount.Load(), lateAtRelease.Load()-1)
		}
	})
}

func TestARefreshGivesUpBoundedlyAndKeepsTheBackend(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		first, second := fakeConn("100.64.0.1:33000"), fakeConn("100.64.0.1:33001")
		var opens atomic.Int32
		gate := make(chan struct{})
		m, local, key := openLocal(t, reopenable(first, func(context.Context) (net.PacketConn, error) {
			if opens.Add(1) <= refreshAttempts {
				return nil, errors.New("association refused")
			}
			<-gate
			return second, nil
		}))
		unblock := sync.OnceFunc(func() { close(gate) })
		t.Cleanup(unblock)
		start := time.Now()
		_, err := m.Refresh("l", 1, 1)
		if err == nil || errors.Is(err, ErrRefused) || !strings.Contains(err.Error(), "association refused") {
			t.Fatalf("refresh = %v", err)
		}
		if opens.Load() != refreshAttempts || time.Since(start) != 3*time.Second {
			t.Fatalf("opens = %d after %v", opens.Load(), time.Since(start))
		}
		d1 := clientDatagram(1, false)
		sendFrame(local, key, 40000, d1)
		receivePacket(t, first, d1, "100.64.0.2:60000")

		// An answer is due before the host's deadline even while the
		// replacement keeps trying; asking again joins it.
		start = time.Now()
		if _, err := m.Refresh("l", 1, 2); !errors.Is(err, context.DeadlineExceeded) || time.Since(start) != refreshWait {
			t.Fatalf("refresh = %v after %v", err, time.Since(start))
		}
		result := refreshAsync(m, 1, 2)
		synctest.Wait()
		unblock()
		if r := <-result; r.err != nil || r.backend != 2 || opens.Load() != refreshAttempts+1 {
			t.Fatalf("refresh = %d, %v; opens = %d", r.backend, r.err, opens.Load())
		}
	})
}
