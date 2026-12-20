// Package relay provides bounded UDP forwarding for mosh sessions.
//
// A relay is opened before the mosh bootstrap (so a network without UDP fails
// before anything starts on the server) and started once mosh-server has
// printed its port. Only datagrams that authenticate as the session's client
// are forwarded, and the relay follows a new client source port by the same
// rule mosh-server uses for roaming.
//
// A relay is started in one of two ways, fixed for its lifetime. Start takes
// the mosh session key and checks each datagram's own authentication.
// StartLocal takes a random key of the relay lease instead: the in-process
// client wraps each datagram as one version byte, the datagram and an
// HMAC-SHA256 tag over "moke-relay-v1", the sending and listening loopback
// ports (big-endian) and the datagram. The relay forwards only the datagram,
// so the server receives it unchanged, and never needs the session key.
package relay

import (
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"hash"
	"io"
	"net"
	"net/netip"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/ProtonMail/go-crypto/ocb"
)

const (
	maxRelays    = 64
	maxPayload   = 65507 // The IPv4 UDP payload limit also bounds IPv6 relays.
	writeTimeout = 2 * time.Second

	// mosh datagram: 8-byte nonce (direction bit + 63-bit sequence), then
	// AES-128-OCB ciphertext with a 16-byte tag (mosh src/crypto, src/network).
	moshNonceWire = 8
	moshTag       = 16
	directionMask = uint64(1) << 63 // Set = TO_CLIENT.

	reopenMin = time.Second
	reopenMax = 10 * time.Second

	// Loopback frames of StartLocal (see the package comment).
	localKeySize = 32
	localVersion = 1
	localTag     = sha256.Size
	// Sequences below the newest seen, of which each is forwarded once.
	localWindow = 64

	// A backend replacement asked for by Refresh tries this often before it
	// gives up and keeps the backend it would have replaced. One started by a
	// failed read retries until it succeeds or the relay closes.
	refreshAttempts = 3
	// Refresh waits for its replacement until this long after it was called,
	// then answers that it is still in progress; asking again with the same
	// request waits for the same replacement. Measured from the call, so time
	// spent before the relay was found counts.
	refreshWait = 20 * time.Second
)

var localLabel = []byte("moke-relay-v1")

// ErrRefused marks a Refresh that cannot apply: the relay is not open, not
// started with StartLocal or closing, or the request or backend is stale or
// unknown. Nothing was opened.
var ErrRefused = errors.New("UDP relay refresh refused")

// Config opens one session. The mosh port and key are given later to Start.
type Config struct {
	ID        string `json:"id"`
	NetworkID string `json:"networkID"`
	// TargetHost is a literal IP. A proxy backend (AnySource) may also take a
	// DNS name, which the proxy resolves (SOCKS5 ATYP=3); Go never resolves it.
	TargetHost string `json:"targetHost"`
}

// Info contains no credentials.
type Info struct {
	ID        string `json:"id"`
	LocalHost string `json:"localHost"`
	LocalPort int    `json:"localPort"`
	NetworkID string `json:"networkID"`
}

// Network is supplied by the node registry while that node's lifecycle is locked.
// ListenPacket must bind the given literal source address on this network only.
type Network struct {
	ID           string
	IPs          []netip.Addr
	ListenPacket func(network, address string) (net.PacketConn, error)
	// AnySource: the backend picks its own source (e.g. a SOCKS5 UDP association);
	// IPs are ignored and ListenPacket receives an empty address.
	AnySource bool
	// Reopen: the backend socket can end on its own (for example a SOCKS5
	// association whose control connection dropped, or a tailnet packet listener
	// closed across a network transition). The relay then opens a new one instead
	// of ending the session, and Refresh may replace one that went silent.
	Reopen bool
	// ListenContext, if set, opens those replacements instead of ListenPacket;
	// closing the relay cancels ctx, so an open in progress ends early.
	ListenContext func(ctx context.Context, network, address string) (net.PacketConn, error)
	// Closed returns the owner's lease once, after an explicitly removed session
	// has shut down. It runs outside the registry lock, for both single and bulk
	// closes. Failed Open calls do not transfer ownership or invoke Closed.
	Closed func()
}

// HostWriter is a backend socket that sends to a name it resolves itself.
type HostWriter interface {
	WriteToHost(p []byte, host string, port uint16) (int, error)
}

// Manager owns relay sockets. The node owner must CloseNetwork before closing a
// node, and must not Open another relay on that node concurrently with its stop.
type Manager struct {
	mu             sync.Mutex
	relays         map[string]*session
	listenLocal    func(network, address string) (net.PacketConn, error)
	closedDrops    int64 // Drops of already-closed sessions, so the counter is cumulative.
	closedFlow     [4]int64
	closedRebinds  int64
	closedRejected int64
	closedReopens  int64
	// Tests only: called at named points ("refresh" after a Refresh takes its
	// deadline, "attempt" before a replacement attempt checks it may open).
	hook func(point string)
}

func NewManager() *Manager {
	return &Manager{relays: make(map[string]*session), listenLocal: net.ListenPacket}
}

func ParseConfig(data string) (Config, error) {
	var c Config
	if len(data) > 8192 || json.Unmarshal([]byte(data), &c) != nil {
		return c, errors.New("invalid UDP relay configuration JSON")
	}
	// Syntax-level check only; Open applies the per-network rule (names and
	// loopback are meaningful only at a proxy host).
	if _, err := c.targetFor(true); err != nil {
		return Config{}, err
	}
	return c, nil
}

func validID(id string) bool {
	if len(id) == 0 || len(id) > 64 {
		return false
	}
	for _, ch := range id {
		if (ch < 'a' || ch > 'z') && (ch < 'A' || ch > 'Z') && (ch < '0' || ch > '9') && ch != '-' && ch != '_' && ch != '.' {
			return false
		}
	}
	return true
}

// validHostName accepts a DNS name a proxy can resolve (letters, digits, '-', '.').
func validHostName(name string) bool {
	name = strings.TrimSuffix(name, ".")
	if name == "" || len(name) > 253 {
		return false
	}
	for _, label := range strings.Split(name, ".") {
		if label == "" || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
			return false
		}
		for _, ch := range label {
			if (ch < 'a' || ch > 'z') && (ch < 'A' || ch > 'Z') && (ch < '0' || ch > '9') && ch != '-' {
				return false
			}
		}
	}
	return true
}

// target is the remote end: an IP, or a name only a proxy resolves.
type target struct {
	ip   netip.Addr
	name string
}

func (t target) String() string {
	if t.ip.IsValid() {
		return t.ip.String()
	}
	return t.name
}

// targetFor allows names and loopback only for AnySource backends (a proxy),
// where they are interpreted on the proxy host, never on this device.
func (c Config) targetFor(anySource bool) (target, error) {
	if !validID(c.ID) || !validID(c.NetworkID) {
		return target{}, errors.New("invalid UDP relay or network ID")
	}
	ip, err := netip.ParseAddr(c.TargetHost)
	if err != nil {
		if anySource && validHostName(c.TargetHost) {
			return target{name: c.TargetHost}, nil
		}
		return target{}, errors.New("UDP relay requires a literal target IP on this network")
	}
	if ip.Zone() != "" || ip.Is4In6() || !(ip.IsGlobalUnicast() || (anySource && ip.IsLoopback())) {
		return target{}, errors.New("UDP target must be an unzoned, unmapped unicast IP")
	}
	return target{ip: ip}, nil
}

func sourceIP(ips []netip.Addr, target netip.Addr) (netip.Addr, error) {
	// A v4 destination always uses an explicitly assigned v4 source. A v6
	// destination requires v6; never unmap or silently fall back across families.
	for _, ip := range ips {
		if ip.IsValid() && ip.Zone() == "" && !ip.Is4In6() && ip.IsGlobalUnicast() && ip.Is4() == target.Is4() {
			return ip, nil
		}
	}
	return netip.Addr{}, errors.New("selected node has no assigned IP matching the UDP target family")
}

// moshCipher builds the session cipher from a mosh key (22 base64 characters,
// 128 bits; the same canonical form mosh's Base64Key requires).
func moshCipher(key string) (cipher.AEAD, error) {
	if len(key) != 22 {
		return nil, errors.New("mosh key must be 22 base64 characters")
	}
	raw, err := base64.StdEncoding.Strict().DecodeString(key + "==")
	if err != nil || len(raw) != 16 {
		return nil, errors.New("mosh key must encode 128 bits")
	}
	block, err := aes.NewCipher(raw)
	if err != nil {
		return nil, err
	}
	return ocb.NewOCBWithNonceAndTagSize(block, 12, moshTag)
}

func (m *Manager) Open(c Config, network Network) (Info, error) {
	target, err := c.targetFor(network.AnySource)
	if err != nil {
		return Info{}, err
	}
	if c.NetworkID != network.ID || network.ListenPacket == nil {
		return Info{}, errors.New("UDP relay network does not match the selected node")
	}
	bind := ""
	if !network.AnySource {
		source, err := sourceIP(network.IPs, target.ip)
		if err != nil {
			return Info{}, err
		}
		bind = netip.AddrPortFrom(source, 0).String()
	}
	if err := m.admits(c.ID); err != nil {
		return Info{}, err
	}
	// Bind outside the registry lock: a proxy association can take seconds,
	// and Start, Refresh and Close of other relays must not wait for it.
	remote, err := network.ListenPacket("udp", bind)
	if err != nil {
		return Info{}, fmt.Errorf("bind UDP on selected node: %w", err)
	}
	if _, ok := remote.(HostWriter); target.name != "" && !ok {
		remote.Close()
		return Info{}, errors.New("this network cannot send UDP to a host name")
	}
	local, err := m.listenLocal("udp4", "127.0.0.1:0")
	if err != nil {
		remote.Close()
		return Info{}, fmt.Errorf("bind UDP loopback: %w", err)
	}
	localAddr, ok := packetAddr(local.LocalAddr())
	if !ok || localAddr.Addr() != netip.MustParseAddr("127.0.0.1") || localAddr.Port() == 0 {
		local.Close()
		remote.Close()
		return Info{}, errors.New("UDP listener did not bind IPv4 loopback")
	}
	ctx, cancel := context.WithCancel(context.Background())
	s := &session{local: local, localPort: localAddr.Port(), remote: remote, backend: 1, target: target,
		networkID: c.NetworkID, ctx: ctx, cancel: cancel, onClose: network.Closed}
	if network.Reopen {
		listen := network.ListenContext
		if listen == nil {
			listen = func(_ context.Context, kind, address string) (net.PacketConn, error) {
				return network.ListenPacket(kind, address)
			}
		}
		s.reopen = func(ctx context.Context) (net.PacketConn, error) { return listen(ctx, "udp", bind) }
	}
	s.hook = m.hook
	m.mu.Lock()
	if err := m.admitsLocked(c.ID); err != nil {
		m.mu.Unlock()
		cancel()
		local.Close()
		remote.Close()
		return Info{}, err
	}
	m.relays[c.ID] = s
	s.wg.Add(2)
	go s.fromLocal()
	go s.fromRemote()
	m.mu.Unlock()
	return Info{ID: c.ID, LocalHost: "127.0.0.1", LocalPort: int(localAddr.Port()), NetworkID: c.NetworkID}, nil
}

// admits reports whether another relay with this ID could open now. Open
// checks again when it registers, after binding.
func (m *Manager) admits(id string) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.admitsLocked(id)
}

func (m *Manager) admitsLocked(id string) error {
	if _, exists := m.relays[id]; exists {
		return errors.New("UDP relay ID is already open")
	}
	if len(m.relays) >= maxRelays {
		return errors.New("UDP relay limit reached")
	}
	return nil
}

// Start begins forwarding once mosh-server has printed its UDP port and key.
// Until then every datagram is dropped.
func (m *Manager) Start(id string, port int, key string) error {
	if port < 1 || port > 65535 {
		return errors.New("UDP target port must be between 1 and 65535")
	}
	aead, err := moshCipher(key)
	if err != nil {
		return err
	}
	// Linearize Start with registry removal. No I/O or shutdown is performed
	// under either lock, and an old Start cannot act on a reused relay ID.
	m.mu.Lock()
	defer m.mu.Unlock()
	s := m.relays[id]
	if s == nil {
		return errors.New("UDP relay is not open")
	}
	s.clientMu.Lock()
	defer s.clientMu.Unlock()
	if s.ctx.Err() != nil {
		return errors.New("UDP relay is closed")
	}
	if s.aead != nil || s.key != nil {
		return errors.New("UDP relay is already started")
	}
	s.port, s.aead = uint16(port), aead
	return nil
}

// StartLocal begins forwarding to mosh-server's UDP port for a client that
// wraps each datagram for this relay (see the package comment). key is the
// relay lease's 32 random bytes; the relay keeps its own copy, cleared when the
// relay closes. Until then every datagram is dropped.
func (m *Manager) StartLocal(id string, port int, key []byte) error {
	if port < 1 || port > 65535 {
		return errors.New("UDP target port must be between 1 and 65535")
	}
	var set byte
	for _, b := range key {
		set |= b
	}
	if len(key) != localKeySize || set == 0 {
		return errors.New("loopback key must be 32 random bytes")
	}
	// Linearized with registry removal, exactly like Start.
	m.mu.Lock()
	defer m.mu.Unlock()
	s := m.relays[id]
	if s == nil {
		return errors.New("UDP relay is not open")
	}
	s.clientMu.Lock()
	defer s.clientMu.Unlock()
	if s.ctx.Err() != nil {
		return errors.New("UDP relay is closed")
	}
	if s.aead != nil || s.key != nil {
		return errors.New("UDP relay is already started")
	}
	s.port, s.key = uint16(port), newLocalKey(key)
	return nil
}

// Refresh replaces backend, the network-side socket or association of relay
// id, with a new one on the same network for the same target, unless backend
// was already replaced. The first backend of a relay is 1. The loopback
// endpoint, key, client and its sequence state stay as they are.
//
// It returns the sequence of the backend in use once the request is settled,
// 0 with no error while its replacement is still in progress, or why it
// failed; ErrRefused means it no longer applies and nothing was opened.
//
// request numbers the caller's refreshes of this relay. The relay keeps the
// newest request, its backend and outcome until a larger number supersedes
// it: asking again with the same number and backend only waits for or repeats
// that outcome and never opens another socket, the same number with another
// backend is refused, and so is an older number. A replacement started by a
// failed read and one asked for here are the same, run once at a time per
// relay; closing the relay ends it and any wait for it. A request for an
// earlier backend is answered with the current one only while that one is
// attached; while it is being replaced after a failed read, the request waits
// for the replacement. A request that finds its time already spent starts
// nothing. Only relays started with StartLocal
// can be refreshed.
func (m *Manager) Refresh(id string, backend, request uint64) (uint64, error) {
	deadline := time.Now().Add(refreshWait)
	if m.hook != nil {
		m.hook("refresh")
	}
	if backend == 0 || request == 0 {
		return 0, fmt.Errorf("%w: refresh needs a backend and a request number", ErrRefused)
	}
	m.mu.Lock()
	s := m.relays[id]
	m.mu.Unlock()
	if s == nil {
		return 0, fmt.Errorf("%w: UDP relay is not open", ErrRefused)
	}
	s.clientMu.Lock()
	local := s.key != nil
	s.clientMu.Unlock()
	if !local || s.reopen == nil {
		return 0, fmt.Errorf("%w: UDP relay was not started for a local client on a reopenable network", ErrRefused)
	}
	s.remoteMu.Lock()
	call := s.last
	switch {
	case s.ctx.Err() != nil:
		s.remoteMu.Unlock()
		return 0, errRelayClosed()
	case call != nil && request < call.request:
		s.remoteMu.Unlock()
		return 0, fmt.Errorf("%w: stale refresh request", ErrRefused)
	case call != nil && request == call.request:
		if backend != call.backend {
			s.remoteMu.Unlock()
			return 0, fmt.Errorf("%w: refresh request repeated with another backend", ErrRefused)
		}
	default:
		call = &refreshCall{request: request, backend: backend}
		switch {
		case !time.Now().Before(deadline):
			call.err = fmt.Errorf("refresh began after its deadline; nothing was opened: %w", context.DeadlineExceeded)
		case backend > s.backend:
			call.err = fmt.Errorf("%w: unknown UDP backend", ErrRefused)
		case backend < s.backend && s.remote != nil:
			call.answer = s.backend
		default:
			// The expected backend is current, or an earlier one while the
			// current backend is detached after a failed read: wait for the
			// replacement of the current one. The call keeps its own backend
			// for checking a repeated request.
			call.r = s.beginReplace(s.backend, false)
		}
		s.last = call
	}
	s.remoteMu.Unlock()
	return s.settled(call, deadline)
}

// settled waits until deadline for the outcome of call; 0 and no error if it
// is still in progress then.
func (s *session) settled(call *refreshCall, deadline time.Time) (uint64, error) {
	r := call.r
	if r == nil {
		return call.answer, call.err
	}
	select {
	case <-r.done:
	default:
		wait := time.Until(deadline)
		if wait <= 0 {
			return 0, nil
		}
		timer := time.NewTimer(wait)
		defer timer.Stop()
		select {
		case <-r.done:
		case <-s.ctx.Done():
			return 0, errRelayClosed()
		case <-timer.C:
			return 0, nil
		}
	}
	return r.installed, r.err
}

func (m *Manager) Close(id string) error {
	m.mu.Lock()
	s := m.relays[id]
	delete(m.relays, id)
	m.mu.Unlock()
	return m.closeOwned(s)
}

// closeOwned is called only by the owner that removed s under m.mu. Socket
// closure, worker joins and the captured lease release all happen outside it.
func (m *Manager) closeOwned(s *session) error {
	if s == nil {
		return nil
	}
	err := s.close()
	m.retire(s)
	if s.onClose != nil {
		s.onClose()
	}
	return err
}

func (m *Manager) closeMatching(networkID string, all bool) error {
	m.mu.Lock()
	var sessions []*session
	for id, s := range m.relays {
		if all || s.networkID == networkID {
			sessions = append(sessions, s)
			delete(m.relays, id)
		}
	}
	m.mu.Unlock()
	var result error
	for _, s := range sessions {
		result = errors.Join(result, m.closeOwned(s))
	}
	return result
}

func (m *Manager) CloseNetwork(networkID string) error { return m.closeMatching(networkID, false) }

func (m *Manager) CloseAll() error { return m.closeMatching("", true) }

func (m *Manager) Count() int {
	m.mu.Lock()
	defer m.mu.Unlock()
	return len(m.relays)
}

func (m *Manager) retire(s *session) {
	if s == nil {
		return
	}
	m.mu.Lock()
	m.closedDrops += s.dropped.Load()
	m.closedRebinds += s.rebinds.Load()
	m.closedRejected += s.rejected.Load()
	m.closedReopens += s.reopens.Load()
	for i, v := range s.flow() {
		m.closedFlow[i] += v
	}
	m.mu.Unlock()
}

// Rebinds counts client source changes followed by open and closed relays.
func (m *Manager) Rebinds() int64 {
	m.mu.Lock()
	defer m.mu.Unlock()
	total := m.closedRebinds
	for _, s := range m.relays {
		total += s.rebinds.Load()
	}
	return total
}

// Rejected counts datagrams from this device that did not authenticate as the
// session's client (wrong key, wrong direction, malformed) and were dropped. A
// StartLocal relay also refuses here an older datagram that is repeated, too
// old or not from the client source.
func (m *Manager) Rejected() int64 {
	m.mu.Lock()
	defer m.mu.Unlock()
	total := m.closedRejected
	for _, s := range m.relays {
		total += s.rejected.Load()
	}
	return total
}

// Reopens counts backend sockets replaced after they ended or by Refresh (SOCKS5 re-association or tailnet rebind).
func (m *Manager) Reopens() int64 {
	m.mu.Lock()
	defer m.mu.Unlock()
	total := m.closedReopens
	for _, s := range m.relays {
		total += s.reopens.Load()
	}
	return total
}

func (s *session) flow() [4]int64 {
	return [4]int64{s.localIn.Load(), s.remoteOut.Load(), s.remoteIn.Load(), s.localOut.Load()}
}

// Flow returns cumulative datagram counts: localIn, remoteOut, remoteIn, localOut.
func (m *Manager) Flow() [4]int64 {
	m.mu.Lock()
	defer m.mu.Unlock()
	total := m.closedFlow
	for _, s := range m.relays {
		for i, v := range s.flow() {
			total[i] += v
		}
	}
	return total
}

// Dropped counts datagrams lost to transient send errors, cumulative over all relays.
func (m *Manager) Dropped() int64 {
	m.mu.Lock()
	defer m.mu.Unlock()
	total := m.closedDrops
	for _, s := range m.relays {
		total += s.dropped.Load()
	}
	return total
}

// sendFailed decides whether a send error ends the session. A UDP send failure
// (deadline, no route while a path is down, refused loopback peer) loses only that
// datagram; ending the relay would turn a short outage into a dead mosh session.
// Only a closed socket is terminal, and not even that for a backend that is
// reopened (the reader replaces it).
func (s *session) sendFailed(operation string, err error, reopenable bool) bool {
	if s.ctx.Err() != nil || (errors.Is(err, net.ErrClosed) && !reopenable) {
		s.fail(operation, err)
		return true
	}
	s.dropped.Add(1)
	return false
}

type session struct {
	local     net.PacketConn
	localPort uint16 // The loopback listener's port, bound into local frames.
	target    target
	networkID string
	ctx       context.Context
	cancel    context.CancelFunc
	wg        sync.WaitGroup
	once      sync.Once
	closeErr  error
	onClose   func() // Immutable, called only by the registry removal owner.
	errorMu   sync.Mutex
	ioErr     error

	remoteMu sync.Mutex
	remote   net.PacketConn
	backend  uint64       // Sequence of remote, from 1; each replacement adds one.
	change   *replacement // The one replacement in progress, if any.
	last     *refreshCall // The newest Refresh request and its outcome.
	// nil: the backend socket ends the session.
	reopen func(context.Context) (net.PacketConn, error)
	hook   func(point string) // Tests only; see Manager.

	clientMu sync.Mutex
	// Set by Start or StartLocal; both nil until then (every datagram is dropped).
	port uint16
	aead cipher.AEAD
	key  *localKey
	// StartLocal only: bit i marks sequence expectedSeq-1-i as forwarded.
	seen uint64
	// The current client source. mosh-client hops to a new source port after
	// 10 s without a round trip (PORT_HOP_INTERVAL); the relay follows it exactly
	// as mosh-server roams: only for a datagram that authenticates (with the
	// session key, or as a frame under the lease's loopback key), travels toward
	// the server, and is not older than one already seen. Other apps on this
	// device can therefore neither take the session over (they lack the key) nor
	// replay a captured datagram to divert it.
	client      netip.AddrPort
	expectedSeq uint64

	dropped  atomic.Int64 // Datagrams lost to transient send errors (UDP semantics).
	rejected atomic.Int64 // Local datagrams that did not authenticate.
	reopens  atomic.Int64
	// Per-direction datagram counts: client->relay, relay->node, node->relay, relay->client.
	localIn, remoteOut, remoteIn, localOut atomic.Int64
	rebinds                                atomic.Int64 // Client source-port changes followed.
}

func packetAddr(addr net.Addr) (netip.AddrPort, bool) {
	udp, ok := addr.(*net.UDPAddr)
	if !ok {
		return netip.AddrPort{}, false
	}
	ap := udp.AddrPort()
	// net.IP represents IPv4 as either four or sixteen bytes. AddrPort may
	// therefore be mapped even on a udp4 socket; normalize only that net.IP
	// representation. Configured target/source addresses are never unmapped.
	if ap.Addr().Is4In6() {
		ap = netip.AddrPortFrom(ap.Addr().Unmap(), ap.Port())
	}
	return ap, ap.IsValid() && ap.Addr().Zone() == ""
}

func (s *session) currentRemote() net.PacketConn {
	s.remoteMu.Lock()
	defer s.remoteMu.Unlock()
	return s.remote
}

func (s *session) currentBackend() (net.PacketConn, uint64) {
	s.remoteMu.Lock()
	defer s.remoteMu.Unlock()
	return s.remote, s.backend
}

func (s *session) shutdown() {
	s.once.Do(func() {
		// Cancel under remoteMu: a replacement starts (and joins wg) only
		// under it before cancellation, so close's Wait includes it. Whoever
		// takes the backend out of s.remote closes it.
		s.remoteMu.Lock()
		s.cancel()
		remote := s.remote
		s.remote = nil
		s.remoteMu.Unlock()
		s.closeErr = s.local.Close()
		if remote != nil {
			s.closeErr = errors.Join(s.closeErr, remote.Close())
		}
	})
}

func (s *session) fail(operation string, err error) {
	// Ignore cancellation errors produced by our own Close. Retain the first
	// genuine I/O failure so explicit Close reports why forwarding terminated.
	s.errorMu.Lock()
	if s.ctx.Err() == nil && s.ioErr == nil {
		s.ioErr = fmt.Errorf("%s: %w", operation, err)
	}
	s.errorMu.Unlock()
}

func (s *session) close() error {
	s.shutdown()
	s.wg.Wait()
	s.clientMu.Lock()
	if s.key != nil {
		s.key.wipe()
		s.key = nil
	}
	s.clientMu.Unlock()
	s.errorMu.Lock()
	defer s.errorMu.Unlock()
	return errors.Join(s.ioErr, s.closeErr)
}

func writePacket(conn net.PacketConn, payload []byte, target netip.AddrPort) error {
	if err := conn.SetWriteDeadline(time.Now().Add(writeTimeout)); err != nil {
		return err
	}
	n, err := conn.WriteTo(payload, net.UDPAddrFromAddrPort(target))
	if err == nil && n != len(payload) {
		return io.ErrShortWrite
	}
	return err
}

func (s *session) writeRemote(payload []byte, port uint16) error {
	remote := s.currentRemote()
	if remote == nil {
		return errNoBackend
	}
	if s.target.ip.IsValid() {
		return writePacket(remote, payload, netip.AddrPortFrom(s.target.ip, port))
	}
	if err := remote.SetWriteDeadline(time.Now().Add(writeTimeout)); err != nil {
		return err
	}
	n, err := remote.(HostWriter).WriteToHost(payload, s.target.name, port)
	if err == nil && n != len(payload) {
		return io.ErrShortWrite
	}
	return err
}

// localKey checks the loopback frames of one relay lease. HMAC-SHA256 (RFC
// 2104) is written out so that every copy of the key material is owned here
// and cleared by wipe.
type localKey struct {
	inner, outer [sha256.BlockSize]byte // The key with the inner and outer pads.
	h            hash.Hash
}

func newLocalKey(key []byte) *localKey {
	k := &localKey{h: sha256.New()}
	copy(k.inner[:], key)
	copy(k.outer[:], key)
	for i := range k.inner {
		k.inner[i] ^= 0x36
		k.outer[i] ^= 0x5c
	}
	return k
}

// open returns the datagram in frame if frame authenticates as sent from
// loopback port source to this relay's loopback port relay.
func (k *localKey) open(frame []byte, source, relay uint16) ([]byte, bool) {
	if len(frame) < 1+localTag || frame[0] != localVersion {
		return nil, false
	}
	datagram, tag := frame[1:len(frame)-localTag], frame[len(frame)-localTag:]
	var ports [4]byte
	binary.BigEndian.PutUint16(ports[:2], source)
	binary.BigEndian.PutUint16(ports[2:], relay)
	var inner, outer [sha256.Size]byte
	k.h.Reset()
	k.h.Write(k.inner[:])
	k.h.Write(localLabel)
	k.h.Write(ports[:])
	k.h.Write(datagram)
	k.h.Sum(inner[:0])
	k.h.Reset()
	k.h.Write(k.outer[:])
	k.h.Write(inner[:])
	k.h.Sum(outer[:0])
	k.h.Reset()
	return datagram, hmac.Equal(outer[:], tag)
}

func (k *localKey) wipe() {
	clear(k.inner[:])
	clear(k.outer[:])
	k.h.Reset()
}

// admit authenticates a datagram from the client and returns what to forward
// and the target port. It follows a new source under mosh-server's own roaming
// rule (recv_one), and changes nothing before the datagram authenticates.
// scratch receives the plaintext of a Start relay, which is discarded.
func (s *session) admit(datagram, scratch []byte, from netip.AddrPort) ([]byte, uint16, bool) {
	s.clientMu.Lock()
	defer s.clientMu.Unlock()
	switch {
	case s.key != nil:
		return s.admitLocal(datagram, from)
	case s.aead != nil:
		port, ok := s.admitSession(datagram, scratch, from)
		return datagram, port, ok
	}
	return nil, 0, false
}

func (s *session) admitSession(datagram, scratch []byte, from netip.AddrPort) (uint16, bool) {
	if len(datagram) < moshNonceWire+moshTag {
		return 0, false
	}
	wire := binary.BigEndian.Uint64(datagram[:moshNonceWire])
	if wire&directionMask != 0 {
		return 0, false // Toward the client: never forwarded to the server.
	}
	var nonce [12]byte // Four zero bytes, then the wire nonce (mosh Nonce).
	copy(nonce[4:], datagram[:moshNonceWire])
	if _, err := s.aead.Open(scratch[:0], nonce[:], datagram[moshNonceWire:], nil); err != nil {
		return 0, false
	}
	if seq := wire &^ directionMask; seq >= s.expectedSeq {
		s.expectedSeq = seq + 1
		if s.client.IsValid() && s.client != from {
			s.rebinds.Add(1)
		}
		s.client = from
	}
	return s.port, true
}

// admitLocal unwraps a loopback frame. Only a sequence newer than every one
// seen may move the client; an older one is forwarded once, from the current
// client source, within the window. Repeats and old sources are refused.
func (s *session) admitLocal(frame []byte, from netip.AddrPort) ([]byte, uint16, bool) {
	datagram, ok := s.key.open(frame, from.Port(), s.localPort)
	if !ok || len(datagram) < moshNonceWire+moshTag {
		return nil, 0, false
	}
	wire := binary.BigEndian.Uint64(datagram[:moshNonceWire])
	if wire&directionMask != 0 {
		return nil, 0, false // Toward the client: never forwarded to the server.
	}
	seq := wire &^ directionMask
	if seq >= s.expectedSeq {
		if shift := seq - s.expectedSeq + 1; s.expectedSeq == 0 || shift >= localWindow {
			s.seen = 1
		} else {
			s.seen = s.seen<<shift | 1
		}
		s.expectedSeq = seq + 1
		if s.client.IsValid() && s.client != from {
			s.rebinds.Add(1)
		}
		s.client = from
		return datagram, s.port, true
	}
	age := s.expectedSeq - 1 - seq
	if from != s.client || age >= localWindow || s.seen&(1<<age) != 0 {
		return nil, 0, false
	}
	s.seen |= 1 << age
	return datagram, s.port, true
}

func (s *session) fromLocal() {
	defer s.wg.Done()
	defer s.shutdown()
	buffer := make([]byte, maxPayload+1)
	scratch := make([]byte, maxPayload)
	for s.ctx.Err() == nil {
		n, addr, err := s.local.ReadFrom(buffer)
		if err != nil {
			s.fail("read UDP loopback", err)
			return
		}
		if n < 0 || n > maxPayload {
			continue
		}
		client, ok := packetAddr(addr)
		if !ok || client.Addr() != netip.MustParseAddr("127.0.0.1") || client.Port() == 0 {
			continue
		}
		payload, port, ok := s.admit(buffer[:n], scratch, client)
		if !ok {
			s.rejected.Add(1)
			continue
		}
		s.localIn.Add(1)
		err = s.writeRemote(payload, port)
		if err != nil && s.sendFailed("write UDP to selected node", err, s.reopen != nil) {
			return
		}
		if err == nil {
			s.remoteOut.Add(1)
		}
	}
}

// replacement is the one backend replacement of a session at a time. A
// failed read and Refresh requests join it instead of opening another.
type replacement struct {
	from      uint64        // The backend it replaces.
	must      bool          // That backend ended: retry until success or close.
	done      chan struct{} // Closed when it settles; installed or err is set before.
	installed uint64
	err       error
}

// refreshCall is the newest Refresh request of a session and its outcome:
// the replacement it started or joined, or an answer given at once.
type refreshCall struct {
	request, backend uint64
	r                *replacement
	answer           uint64
	err              error
}

func errRelayClosed() error { return fmt.Errorf("%w: UDP relay is closed", ErrRefused) }

// errNoBackend: the backend failed and its replacement is not installed yet.
var errNoBackend = errors.New("UDP backend is being replaced")

// beginReplace returns the replacement of backend from, joining the one in
// progress, or nil if from is no longer current or the session is closing.
// ended reports that from can no longer read. The caller holds remoteMu.
func (s *session) beginReplace(from uint64, ended bool) *replacement {
	if s.backend != from || s.ctx.Err() != nil {
		return nil
	}
	if r := s.change; r != nil {
		r.must = r.must || ended
		return r
	}
	r := &replacement{from: from, must: ended, done: make(chan struct{})}
	s.change = r
	s.wg.Add(1)
	go s.replace(r)
	return r
}

// current reports, under remoteMu, whether r may still act: the session is
// open and r replaces the current backend.
func (s *session) current(r *replacement) bool {
	return s.ctx.Err() == nil && s.change == r && s.backend == r.from
}

// replace opens a new backend outside the locks. Each attempt starts only
// while r is current, and the result is installed only if r is still current;
// otherwise a socket that opened anyway is closed. Installing takes the old
// backend, if one is still attached, and closes it, which ends its reader's
// wait. Closing the session interrupts the backoff and the open.
func (s *session) replace(r *replacement) {
	defer s.wg.Done()
	s.remoteMu.Lock()
	var delay time.Duration
	if r.must {
		delay = reopenMin // A backend that just failed is not reopened in a hot loop.
	}
	s.remoteMu.Unlock()
	settle := func(err error) {
		s.change, r.err = nil, err
		s.remoteMu.Unlock()
		close(r.done)
	}
	for attempt := 1; ; attempt++ {
		if delay > 0 {
			timer := time.NewTimer(delay)
			select {
			case <-s.ctx.Done():
				timer.Stop()
			case <-timer.C:
			}
		}
		if s.hook != nil {
			s.hook("attempt")
		}
		s.remoteMu.Lock()
		if !s.current(r) {
			settle(errRelayClosed())
			return
		}
		s.remoteMu.Unlock()
		remote, err := s.reopen(s.ctx)
		if err == nil && s.target.name != "" {
			if _, ok := remote.(HostWriter); !ok {
				remote.Close()
				err = errors.New("this network cannot send UDP to a host name")
			}
		}
		s.remoteMu.Lock()
		if !s.current(r) {
			settle(errRelayClosed())
			if err == nil {
				remote.Close() // Late: the session closed while it was opening.
			}
			return
		}
		if err == nil {
			old := s.remote
			s.remote, s.backend, s.change = remote, s.backend+1, nil
			r.installed = s.backend
			s.remoteMu.Unlock()
			if old != nil {
				old.Close()
			}
			s.reopens.Add(1)
			close(r.done)
			return
		}
		if !r.must && attempt >= refreshAttempts {
			settle(err)
			return
		}
		s.remoteMu.Unlock()
		delay = min(max(delay*2, reopenMin), reopenMax)
	}
}

// awaitBackend handles a failed read of backend: while it is still the
// current backend, its socket is detached so no further write goes to it and
// closed at once. It returns once a replacement is installed; false if the
// session closes first. A backend replaced meanwhile is neither touched nor
// replaced again. s.remote changes only together with s.backend, or to nil.
func (s *session) awaitBackend(backend uint64) bool {
	s.remoteMu.Lock()
	var detached net.PacketConn
	if s.backend == backend {
		detached, s.remote = s.remote, nil
	}
	r := s.beginReplace(backend, true)
	s.remoteMu.Unlock()
	if detached != nil {
		detached.Close()
	}
	if r != nil {
		select {
		case <-r.done:
		case <-s.ctx.Done():
		}
	}
	return s.ctx.Err() == nil
}

func (s *session) fromRemote() {
	defer s.wg.Done()
	defer s.shutdown()
	buffer := make([]byte, maxPayload+1)
	for s.ctx.Err() == nil {
		remote, backend := s.currentBackend()
		if remote == nil {
			// Detached or taken by shutdown: wait for a replacement or the end.
			if s.reopen != nil && s.awaitBackend(backend) {
				continue
			}
			return
		}
		n, addr, err := remote.ReadFrom(buffer)
		if err != nil {
			if s.ctx.Err() == nil && s.reopen != nil {
				if s.awaitBackend(backend) {
					continue
				}
				return
			}
			s.fail("read UDP from selected node", err)
			return
		}
		if n < 0 || n > maxPayload {
			continue
		}
		if _, current := s.currentBackend(); current != backend {
			continue // Read from a backend already replaced: never delivered.
		}
		s.clientMu.Lock()
		client, port, started := s.client, s.port, s.aead != nil || s.key != nil
		s.clientMu.Unlock()
		if !started {
			continue
		}
		// An IP target must answer from exactly that address. A name target is
		// resolved by the proxy (which may label replies with an IP or the name);
		// its association carries only this session.
		if s.target.ip.IsValid() {
			if peer, ok := packetAddr(addr); !ok || peer != netip.AddrPortFrom(s.target.ip, port) {
				continue
			}
		}
		s.remoteIn.Add(1)
		if client.IsValid() {
			err := writePacket(s.local, buffer[:n], client)
			if err != nil && s.sendFailed("write UDP loopback", err, false) {
				return
			}
			if err == nil {
				s.localOut.Add(1)
			}
		}
	}
}
