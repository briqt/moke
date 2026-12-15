//go:build darwin

package proxynet

import "syscall"

// Darwin names the idle option TCP_KEEPALIVE. The interval and count values are
// spelled out because some darwin architectures lack them in package syscall.
const (
	tcpKeepIdleOpt     = syscall.TCP_KEEPALIVE
	tcpKeepIntervalOpt = 0x101
	tcpKeepCountOpt    = 0x102
)
