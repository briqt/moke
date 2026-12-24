// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

// The integration test controls one real relay over inherited pipes.
// Only the test backend knows how to reach the server.
package main

import (
	"encoding/binary"
	"io"
	"net"
	"os"
	"sync"
	"sync/atomic"
	"time"

	"github.com/briqt/moke-terminal/netbridge/internal/relay"
)

// A silent association still writes successfully. A read already inside the
// socket must also stop returning packets until replacement closes it.
type backend struct {
	net.PacketConn
	silent  atomic.Bool
	writes  atomic.Int64
	reads   atomic.Int64
	blocked chan struct{}
	closed  chan struct{}
	once    sync.Once
}

func (b *backend) ReadFrom(p []byte) (int, net.Addr, error) {
	n, a, err := b.PacketConn.ReadFrom(p)
	if err == nil && b.silent.Load() {
		close(b.blocked)
		<-b.closed
		return 0, nil, net.ErrClosed
	}
	if err == nil {
		b.reads.Add(1)
	}
	return n, a, err
}

func (b *backend) WriteTo(p []byte, a net.Addr) (int, error) {
	n, err := b.PacketConn.WriteTo(p, a)
	if err == nil {
		b.writes.Add(1)
	}
	return n, err
}

func (b *backend) Close() error {
	b.once.Do(func() { close(b.closed) })
	return b.PacketConn.Close()
}

func check(ok bool) {
	if !ok {
		os.Exit(1)
	}
}

func read() uint64 {
	var n uint64
	check(binary.Read(os.Stdin, binary.BigEndian, &n) == nil)
	return n
}

func send(n uint64) {
	check(binary.Write(os.Stdout, binary.BigEndian, n) == nil)
}

func main() {
	time.AfterFunc(time.Minute, func() { os.Exit(2) })
	const id = "test"
	manager := relay.NewManager()
	sockets := make(chan *backend, 2)
	var released, denied atomic.Int32
	var last *backend
	network := relay.Network{
		ID: id, AnySource: true, Reopen: true,
		Closed: func() { released.Add(1) },
		// One backend at a time, as an account may have one association.
		ListenPacket: func(_, _ string) (net.PacketConn, error) {
			if last != nil {
				select {
				case <-last.closed:
				default:
					denied.Add(1)
					return nil, relay.ErrDenied
				}
			}
			c, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
			if err != nil {
				return nil, err
			}
			b := &backend{PacketConn: c, blocked: make(chan struct{}), closed: make(chan struct{})}
			last = b
			sockets <- b
			return b, nil
		},
	}
	info, err := manager.Open(relay.Config{ID: id, NetworkID: id, TargetHost: "127.0.0.1"}, network)
	check(err == nil)
	port := read()
	var key [32]byte
	_, err = io.ReadFull(os.Stdin, key[:])
	if err == nil {
		err = manager.StartLocal(id, int(port), key[:])
	}
	clear(key[:])
	check(err == nil)
	send(uint64(info.LocalPort))
	old := <-sockets
	check(read() == 1 && old.reads.Load() > 0)
	old.silent.Store(true)
	written := old.writes.Load()
	send(1)
	check(read() == 2)
	<-old.blocked
	check(old.writes.Load() > written && manager.Reopens() == 0)
	send(2)
	request := read()
	next, err := manager.Refresh(id, 1, request, true)
	check(err == nil && next == 2 && manager.Reopens() == 1 && denied.Load() == 1)
	<-old.closed
	fresh := <-sockets
	check(old.LocalAddr().String() != fresh.LocalAddr().String())
	send(next)
	check(read() == 3)
	check(manager.Close(id) == nil && released.Load() == 1 && manager.Count() == 0 && len(sockets) == 0)
	check(fresh.writes.Load() > 0 && fresh.reads.Load() > 0 && manager.Rejected() == 0)
	for _, n := range manager.Flow() {
		check(n > 0)
	}
	send(3)
}
