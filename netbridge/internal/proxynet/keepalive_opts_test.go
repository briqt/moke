//go:build !darwin

package proxynet

import "syscall"

const (
	tcpKeepIdleOpt     = syscall.TCP_KEEPIDLE
	tcpKeepIntervalOpt = syscall.TCP_KEEPINTVL
	tcpKeepCountOpt    = syscall.TCP_KEEPCNT
)
