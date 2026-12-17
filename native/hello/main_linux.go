// bridge-hello: a small SOCKS5 relay between Aether and Cloudflare's WARP gateways that hides the
// server name in a tunnel's first message (the TLS ClientHello) from the firewall. It sends one
// junk byte as TCP urgent data at the start, which Cloudflare's side leaves out and a firewall
// reading the stream doesn't (see split in hello.go). No root. hello.go is the Windows app's own
// file; this is its phone side. Bridge is left out of the VPN, so a plain connection is enough.
//
//	bridge-hello relay <port> <style>   listens on 127.0.0.1:<port>, prints "ready"; ends with its stdin
//
// Part of Bridge (GPL-3.0-or-later). The idea of hiding a ClientHello with urgent data is from
// github.com/patterniha and from Aether; this is Bridge's own code.
package main

import (
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"strconv"
	"time"

	"golang.org/x/sys/unix"
)

const dialTimeout = 10 * time.Second

func main() {
	args := os.Args[1:]
	if len(args) != 3 || args[0] != "relay" {
		fail("usage: bridge-hello relay <port> <style>")
	}
	port, err := strconv.ParseUint(args[1], 10, 16)
	style, err2 := strconv.Atoi(args[2])
	if err != nil || err2 != nil {
		fail("bad arguments")
	}
	l, err := net.Listen("tcp4", fmt.Sprintf("127.0.0.1:%d", port))
	if err != nil {
		fail(err.Error())
	}
	fmt.Println("ready")
	// Bridge holds the other end of stdin: when it goes away, however it does, so does this.
	go func() {
		_, _ = io.Copy(io.Discard, os.Stdin)
		os.Exit(0)
	}()
	serve(l, style)
}

func fail(text string) {
	fmt.Fprintln(os.Stderr, text)
	os.Exit(1)
}

func serve(l net.Listener, style int) {
	for {
		c, err := l.Accept()
		if err != nil {
			time.Sleep(50 * time.Millisecond)
			continue
		}
		go func() {
			defer c.Close()
			if err := relay(c, style); err != nil {
				fmt.Fprintln(os.Stderr, err)
			}
		}()
	}
}

func relay(c net.Conn, style int) error {
	_ = c.SetDeadline(time.Now().Add(dialTimeout))
	to, err := socksRequest(c)
	if err != nil {
		return err
	}
	out, err := dial(to)
	if err != nil {
		_ = reply(c, replyUnreachable)
		return err
	}
	defer out.Close()
	if err := reply(c, replyOK); err != nil {
		return err
	}
	_ = c.SetDeadline(time.Time{})
	hello, err := readHello(c)
	if err != nil {
		return err
	}
	for i, p := range split(hello, style) {
		if i > 0 {
			time.Sleep(pause)
		}
		if p.oob {
			err = sendUrgent(out, p.data)
		} else {
			_, err = out.Write(p.data)
		}
		if err != nil {
			return err
		}
	}
	// A side that closes ends both: a tunnel has no use for half a connection.
	done := make(chan struct{}, 2)
	go func() { _, _ = io.Copy(out, c); done <- struct{}{} }()
	go func() { _, _ = io.Copy(c, out); done <- struct{}{} }()
	<-done
	return nil
}

// sendUrgent sends data with its last byte as TCP urgent data.
func sendUrgent(c *net.TCPConn, data []byte) error {
	raw, err := c.SyscallConn()
	if err != nil {
		return err
	}
	var sendErr error
	err = raw.Control(func(fd uintptr) {
		_, sendErr = unix.SendmsgN(int(fd), data, nil, nil, unix.MSG_OOB)
	})
	if err != nil {
		return err
	}
	return sendErr
}

func dial(to netip.AddrPort) (*net.TCPConn, error) {
	c, err := (&net.Dialer{Timeout: dialTimeout}).Dial("tcp", to.String())
	if err != nil {
		return nil, err
	}
	return c.(*net.TCPConn), nil
}
