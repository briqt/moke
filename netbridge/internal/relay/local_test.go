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
	if _, err := m.Refresh("s", 1, 1, false); !errors.Is(err, ErrRefused) {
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
	if m.StartLocal("s", 60000, key) == nil {
		t.Fatal("a started relay accepted another start")
	}
	if _, err := m.Refresh("s", 1, 1, false); !errors.Is(err, ErrRefused) {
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
		b, err := m.Refresh("l", backend, request, false)
		done <- refreshed{b, err}
	}()
	return done
}

// readErrorConn fails its reads once fail is closed, without closing
// itself, as a proxy association does when only its datagram socket broke.
// It counts every write.
type readErrorConn struct {
	*fakePacketConn
	fail  chan struct{}
	wrote atomic.Int32
}

func failingConn(address string) *readErrorConn {
	return &readErrorConn{fakePacketConn: fakeConn(address), fail: make(chan struct{})}
}

func (c *readErrorConn) ReadFrom(p []byte) (int, net.Addr, error) {
	select {
	case <-c.fail:
		return 0, nil, errors.New("association read failed")
	case d := <-c.reads:
		return copy(p, d.data), d.addr, nil
	case <-c.closed:
		return 0, nil, net.ErrClosed
	}
}

func (c *readErrorConn) WriteTo(p []byte, addr net.Addr) (int, error) {
	c.wrote.Add(1)
	return c.fakePacketConn.WriteTo(p, addr)
}

func TestRefreshAndAFailedReadReplaceTheBackendOnce(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		first, second := failingConn("100.64.0.1:33000"), fakeConn("100.64.0.1:33001")
		third := fakeConn("100.64.0.1:33002")
		entered, release := make(chan struct{}), make(chan struct{})
		var opens atomic.Int32
		m, local, key := openLocal(t, reopenable(first, func(context.Context) (net.PacketConn, error) {
			if opens.Add(1) > 1 {
				return third, nil
			}
			close(entered)
			<-release
			return second, nil
		}))
		unblock := sync.OnceFunc(func() { close(release) })
		t.Cleanup(unblock) // Before CloseAll, even when an assertion fails.
		d1 := clientDatagram(1, false)
		sendFrame(local, key, 40000, d1)
		receivePacket(t, first.fakePacketConn, d1, "100.64.0.2:60000")

		// The silent backend is being replaced when its read fails as well:
		// it is released at once and nothing more is sent to it.
		result := refreshAsync(m, 1, 1)
		<-entered
		close(first.fail)
		synctest.Wait()
		sendFrame(local, key, 40000, clientDatagram(9, false))
		synctest.Wait()
		if first.closeCount.Load() != 1 || first.wrote.Load() != 1 || m.Dropped() != 1 {
			t.Fatalf("failed backend: closes = %d, writes = %d, drops = %d", first.closeCount.Load(), first.wrote.Load(), m.Dropped())
		}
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
			if b, err := m.Refresh("l", 1, request, false); err != nil || b != 2 {
				t.Fatalf("request %d: %d, %v", request, b, err)
			}
		}
		for _, stale := range []struct{ backend, request uint64 }{{2, 1}, {3, 3}, {0, 3}, {2, 0}} {
			if _, err := m.Refresh("l", stale.backend, stale.request, false); !errors.Is(err, ErrRefused) {
				t.Fatalf("backend %d request %d: %v", stale.backend, stale.request, err)
			}
		}
		if _, err := m.Refresh("other", 1, 9, false); !errors.Is(err, ErrRefused) {
			t.Fatalf("unknown relay: %v", err)
		}
		synctest.Wait() // Counters move after each send returns.
		if opens.Load() != 1 || m.Flow() != [4]int64{3, 2, 1, 1} || second.closeCount.Load() != 0 || first.closeCount.Load() != 1 {
			t.Fatalf("opens = %d, flow = %v, closes = %d/%d", opens.Load(), m.Flow(), first.closeCount.Load(), second.closeCount.Load())
		}
		// Installing a refreshed backend closes the one it replaces; the
		// read that fails on it opens nothing more.
		if b, err := m.Refresh("l", 2, 4, false); err != nil || b != 3 {
			t.Fatalf("second refresh = %d, %v", b, err)
		}
		<-time.After(2 * reopenMin) // Virtual time: past any read-failure backoff.
		synctest.Wait()
		if opens.Load() != 2 || second.closeCount.Load() != 1 || third.closeCount.Load() != 0 || m.Reopens() != 2 {
			t.Fatalf("opens = %d, closes = %d/%d, reopens = %d", opens.Load(), second.closeCount.Load(), third.closeCount.Load(), m.Reopens())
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
		if b, err := m.Refresh("l", 1, 1, false); err != nil || b != 2 || first.closeCount.Load() != 1 {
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

func TestARefreshIsSettledPerRequestAndARecheckNeverReopens(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		first, second := fakeConn("100.64.0.1:33000"), fakeConn("100.64.0.1:33001")
		var opens atomic.Int32
		script := make(chan func() (net.PacketConn, error), 16)
		// fail scripts one replacement's attempts; the channel closes as the last one runs.
		fail := func(reason string) <-chan struct{} {
			last := make(chan struct{})
			for i := range refreshAttempts {
				script <- func() (net.PacketConn, error) {
					if i == refreshAttempts-1 {
						close(last)
					}
					return nil, errors.New(reason)
				}
			}
			return last
		}
		m, local, key := openLocal(t, reopenable(first, func(ctx context.Context) (net.PacketConn, error) {
			opens.Add(1)
			select {
			case open := <-script:
				return open()
			case <-ctx.Done():
				return nil, ctx.Err()
			}
		}))
		expectFailure := func(request uint64, reason string) {
			t.Helper()
			if b, err := m.Refresh("l", 1, request, false); b != 0 || err == nil || errors.Is(err, ErrRefused) || !strings.Contains(err.Error(), reason) {
				t.Fatalf("request %d = %d, %v; want %q", request, b, err, reason)
			}
		}

		// A refresh that fails gives up after its attempts and keeps the
		// backend, which still carries both directions.
		fail("association refused")
		start := time.Now()
		expectFailure(1, "association refused")
		if opens.Load() != refreshAttempts || time.Since(start) != 3*time.Second {
			t.Fatalf("opens = %d after %v", opens.Load(), time.Since(start))
		}
		d1 := clientDatagram(1, false)
		sendFrame(local, key, 40000, d1)
		receivePacket(t, first, d1, "100.64.0.2:60000")
		sendPacket(first, []byte("reply"), "100.64.0.2:60000")
		receivePacket(t, local, []byte("reply"), "127.0.0.1:40000")
		expectFailure(1, "association refused") // Repeated, not run again.

		// At its deadline the next request is still in progress: 0, no error.
		start = time.Now()
		if b, err := m.Refresh("l", 1, 2, false); b != 0 || err != nil || time.Since(start) != refreshWait {
			t.Fatalf("pending refresh = %d, %v after %v", b, err, time.Since(start))
		}
		// Its replacement fails later; checking again reports that failure
		// and opens nothing.
		<-fail("association timed out")
		synctest.Wait()
		if opens.Load() != 2*refreshAttempts {
			t.Fatalf("opens = %d", opens.Load())
		}
		expectFailure(2, "association timed out")
		for _, refused := range []struct{ backend, request uint64 }{{2, 2}, {1, 1}} {
			if _, err := m.Refresh("l", refused.backend, refused.request, false); !errors.Is(err, ErrRefused) {
				t.Fatalf("backend %d request %d: %v", refused.backend, refused.request, err)
			}
		}
		if opens.Load() != 2*refreshAttempts {
			t.Fatalf("a recheck opened again: %d", opens.Load())
		}

		// Only a newer request starts another replacement.
		script <- func() (net.PacketConn, error) { return second, nil }
		for range 2 {
			if b, err := m.Refresh("l", 1, 3, false); b != 2 || err != nil {
				t.Fatalf("request 3 = %d, %v", b, err)
			}
		}
		if _, err := m.Refresh("l", 2, 3, false); !errors.Is(err, ErrRefused) || opens.Load() != 2*refreshAttempts+1 {
			t.Fatalf("request 3 with another backend: %v; opens = %d", err, opens.Load())
		}
	})
}

func TestACancelledRefreshOpensNothing(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var opens, returned atomic.Int32
		network := reopenable(fakeConn("100.64.0.1:33000"), func(context.Context) (net.PacketConn, error) {
			opens.Add(1)
			return fakeConn("100.64.0.1:33001"), nil
		})
		network.Closed = func() { returned.Add(1) }
		m, _, _ := openLocal(t, network)
		m.mu.Lock()
		s := m.relays["l"]
		m.mu.Unlock()
		entered, gate := make(chan struct{}), make(chan struct{})
		s.hook = func(string) {
			close(entered)
			<-gate
		}
		unblock := sync.OnceFunc(func() { close(gate) })
		t.Cleanup(unblock)

		// The replacement is scheduled but has not opened when the relay closes.
		result := refreshAsync(m, 1, 1)
		<-entered
		closeDone := make(chan error, 1)
		go func() { closeDone <- m.Close("l") }()
		synctest.Wait()
		if r := <-result; !errors.Is(r.err, ErrRefused) || returned.Load() != 0 {
			t.Fatalf("refresh = %v; lease returns = %d", r.err, returned.Load())
		}
		unblock()
		if err := <-closeDone; err != nil || opens.Load() != 0 || returned.Load() != 1 {
			t.Fatalf("close = %v; opens = %d; lease returns = %d", err, opens.Load(), returned.Load())
		}
	})
}

func TestARefreshThatFindsItsTimeSpentOpensNothing(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var opens atomic.Int32
		m, _, _ := openLocal(t, reopenable(fakeConn("100.64.0.1:33000"), func(context.Context) (net.PacketConn, error) {
			opens.Add(1)
			return fakeConn("100.64.0.1:33001"), nil
		}))
		// The call is held up for its whole wait before it reaches the relay.
		m.hook = func(string) { <-time.After(refreshWait) }
		for range 2 {
			if b, err := m.Refresh("l", 1, 1, false); b != 0 || !errors.Is(err, context.DeadlineExceeded) || errors.Is(err, ErrRefused) {
				t.Fatalf("late refresh = %d, %v", b, err)
			}
		}
		m.hook = nil
		if opens.Load() != 0 {
			t.Fatalf("a late refresh opened %d sockets", opens.Load())
		}
		if b, err := m.Refresh("l", 1, 2, false); b != 2 || err != nil || opens.Load() != 1 {
			t.Fatalf("next refresh = %d, %v; opens = %d", b, err, opens.Load())
		}
	})
}

func TestARefreshWaitsWhileTheCurrentBackendIsDetached(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		first, second := failingConn("100.64.0.1:33000"), failingConn("100.64.0.1:33001")
		third := fakeConn("100.64.0.1:33002")
		installed, entered, gate := make(chan struct{}), make(chan struct{}), make(chan struct{})
		var opens atomic.Int32
		m, local, key := openLocal(t, reopenable(first, func(context.Context) (net.PacketConn, error) {
			if opens.Add(1) == 1 {
				close(installed)
				return second, nil
			}
			close(entered)
			<-gate
			return third, nil
		}))
		unblock := sync.OnceFunc(func() { close(gate) })
		t.Cleanup(unblock)

		// The caller last saw backend 1. Reads fail on 1, then on 2, and
		// the replacement of 2 is still opening.
		close(first.fail)
		<-installed
		synctest.Wait()
		close(second.fail)
		synctest.Wait()

		// A new request for backend 1 must not be told 2 is usable.
		start := time.Now()
		if b, err := m.Refresh("l", 1, 1, false); b != 0 || err != nil || time.Since(start) != refreshWait {
			t.Fatalf("refresh while detached = %d, %v after %v", b, err, time.Since(start))
		}
		<-entered
		unblock()
		synctest.Wait()
		if b, err := m.Refresh("l", 1, 1, false); b != 3 || err != nil {
			t.Fatalf("same request after the replacement = %d, %v", b, err)
		}
		if opens.Load() != 2 || m.Reopens() != 2 {
			t.Fatalf("opens = %d, reopens = %d", opens.Load(), m.Reopens())
		}
		d := clientDatagram(1, false)
		sendFrame(local, key, 40000, d)
		receivePacket(t, third, d, "100.64.0.2:60000")
	})
}

func TestAFailedReadReleasesItsBackendBeforeTheBackoff(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		first, second := failingConn("100.64.0.1:33000"), fakeConn("100.64.0.1:33001")
		opened := make(chan struct{})
		var opens atomic.Int32
		m, local, key := openLocal(t, reopenable(first, func(context.Context) (net.PacketConn, error) {
			if opens.Add(1) == 1 {
				close(opened)
			}
			return second, nil
		}))
		d1 := clientDatagram(1, false)
		sendFrame(local, key, 40000, d1)
		receivePacket(t, first.fakePacketConn, d1, "100.64.0.2:60000")

		// The read fails while the association itself stays open.
		start := time.Now()
		close(first.fail)
		synctest.Wait()
		sendFrame(local, key, 40000, clientDatagram(2, false))
		synctest.Wait()
		if first.closeCount.Load() != 1 || first.wrote.Load() != 1 || opens.Load() != 0 || m.Dropped() != 1 {
			t.Fatalf("before the backoff: closes = %d, writes = %d, opens = %d, drops = %d",
				first.closeCount.Load(), first.wrote.Load(), opens.Load(), m.Dropped())
		}
		<-opened
		synctest.Wait()
		if time.Since(start) != reopenMin {
			t.Fatalf("reopened after %v", time.Since(start))
		}
		d3 := clientDatagram(3, false)
		sendFrame(local, key, 40000, d3)
		receivePacket(t, second, d3, "100.64.0.2:60000")
		sendPacket(second, []byte("reply"), "100.64.0.2:60000")
		receivePacket(t, local, []byte("reply"), "127.0.0.1:40000")
		if second.closeCount.Load() != 0 || first.closeCount.Load() != 1 || first.wrote.Load() != 1 || m.Reopens() != 1 {
			t.Fatalf("closes = %d/%d, writes to the failed backend = %d, reopens = %d",
				first.closeCount.Load(), second.closeCount.Load(), first.wrote.Load(), m.Reopens())
		}
	})
}

func TestANeededRefreshGivesUpTheBackendThatTheNetworkAllowsNoOtherBeside(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		first, second := fakeConn("100.64.0.1:33000"), fakeConn("100.64.0.1:33001")
		var opens, returned atomic.Int32
		var reachable atomic.Bool
		// One backend at a time, as an account may have one association.
		network := reopenable(first, func(context.Context) (net.PacketConn, error) {
			opens.Add(1)
			switch {
			case !reachable.Load():
				return nil, errors.New("no route")
			case first.closeCount.Load() == 0 || opens.Load() > 8:
				return nil, fmt.Errorf("%w: limit reached", ErrDenied)
			}
			return second, nil
		})
		network.Closed = func() { returned.Add(1) }
		m, local, key := openLocal(t, network)
		carries := func(seq uint64, remote *fakePacketConn) {
			t.Helper()
			d := clientDatagram(seq, false)
			sendFrame(local, key, 40000, d)
			receivePacket(t, remote, d, "100.64.0.2:60000")
			sendPacket(remote, []byte("reply"), "100.64.0.2:60000")
			receivePacket(t, local, []byte("reply"), "127.0.0.1:40000")
		}
		carries(1, first)

		// A network that cannot be reached denies nothing. Without need for it,
		// neither does a denial cost the backend that still carries datagrams.
		if _, err := m.Refresh("l", 1, 1, true); err == nil || errors.Is(err, ErrDenied) {
			t.Fatalf("unreachable: %v", err)
		}
		reachable.Store(true)
		if _, err := m.Refresh("l", 1, 2, false); !errors.Is(err, ErrDenied) {
			t.Fatalf("not needed: %v", err)
		}
		if opens.Load() != 2*refreshAttempts || first.closeCount.Load() != 0 {
			t.Fatalf("opens = %d, closes = %d", opens.Load(), first.closeCount.Load())
		}
		carries(2, first)

		// Needed, the denied one gets the place of the current one, once.
		start := time.Now()
		if b, err := m.Refresh("l", 1, 3, true); b != 2 || err != nil || time.Since(start) != reopenMin {
			t.Fatalf("needed: %d, %v after %v", b, err, time.Since(start))
		}
		synctest.Wait()
		if opens.Load() != 2*refreshAttempts+2 || m.Reopens() != 1 || first.closeCount.Load() != 1 || second.closeCount.Load() != 0 {
			t.Fatalf("opens = %d, reopens = %d, closes = %d/%d", opens.Load(), m.Reopens(), first.closeCount.Load(), second.closeCount.Load())
		}
		carries(3, second)

		// Denied without end, it goes on like after a failed read: the caller is
		// told so, and closing the relay ends it at once.
		if b, err := m.Refresh("l", 2, 4, true); b != 0 || err != nil {
			t.Fatalf("still denied: %d, %v", b, err)
		}
		start = time.Now()
		before := opens.Load()
		if err := m.Close("l"); err != nil || time.Since(start) != 0 {
			t.Fatalf("close: %v after %v", err, time.Since(start))
		}
		<-time.After(2 * reopenMax)
		if opens.Load() != before || second.closeCount.Load() != 1 || returned.Load() != 1 {
			t.Fatalf("opens = %d, closes = %d, lease returns = %d", opens.Load()-before, second.closeCount.Load(), returned.Load())
		}
	})
}
