package main

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"strconv"
	"time"
)

type dialer func(ctx context.Context, address string) (net.Conn, error)

// datagrams is a network that carries UDP too.
type datagrams interface {
	// Port opens a UDP port inside the network, and tells how names are found there.
	Port(ctx context.Context) (net.PacketConn, func(ctx context.Context, address string) (string, error), error)
}

// serve is a SOCKS5 server without a password, for CONNECT, and for UDP when the network has it. It
// only listens on this computer.
func serve(ctx context.Context, l net.Listener, dial dialer, udp datagrams) {
	for {
		conn, err := l.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			time.Sleep(50 * time.Millisecond)
			continue
		}
		go handle(ctx, conn, dial, udp)
	}
}

const (
	socksOK          = 0
	socksFailed      = 1
	socksRefused     = 5
	socksUnsupported = 7
)

func reply(c net.Conn, code byte) { _, _ = c.Write([]byte{5, code, 0, 1, 0, 0, 0, 0, 0, 0}) }

func handle(ctx context.Context, c net.Conn, dial dialer, udp datagrams) {
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(40 * time.Second))
	address, err := readRequest(c)
	if err != nil {
		if errors.Is(err, errUDP) && udp != nil {
			_ = c.SetDeadline(time.Time{})
			associate(ctx, c, udp)
		} else if errors.Is(err, errCommand) || errors.Is(err, errUDP) {
			reply(c, socksUnsupported)
		}
		return
	}
	d, cancel := context.WithTimeout(ctx, 25*time.Second)
	up, err := dial(d, address)
	cancel()
	if err != nil {
		var about *refusal
		if errors.As(err, &about) {
			reply(c, socksRefused)
		} else {
			reply(c, socksFailed)
		}
		return
	}
	defer up.Close()
	reply(c, socksOK)
	_ = c.SetDeadline(time.Time{})
	relay(c, up)
}

var (
	errCommand = errors.New("that command isn't supported")
	errUDP     = errors.New("UDP was asked for")
)

func readRequest(c net.Conn) (string, error) {
	head := make([]byte, 2)
	if _, err := io.ReadFull(c, head); err != nil {
		return "", err
	}
	if head[0] != 5 {
		return "", errors.New("not SOCKS5")
	}
	if _, err := io.ReadFull(c, make([]byte, head[1])); err != nil {
		return "", err
	}
	if _, err := c.Write([]byte{5, 0}); err != nil {
		return "", err
	}
	req := make([]byte, 4)
	if _, err := io.ReadFull(c, req); err != nil {
		return "", err
	}
	var host string
	switch req[3] {
	case 1, 4:
		ip := make(net.IP, net.IPv4len)
		if req[3] == 4 {
			ip = make(net.IP, net.IPv6len)
		}
		if _, err := io.ReadFull(c, ip); err != nil {
			return "", err
		}
		host = ip.String()
	case 3:
		n := make([]byte, 1)
		if _, err := io.ReadFull(c, n); err != nil {
			return "", err
		}
		name := make([]byte, n[0])
		if _, err := io.ReadFull(c, name); err != nil {
			return "", err
		}
		for _, b := range name {
			// It goes into an HTTP request line as it is.
			if b <= ' ' || b >= 0x7f {
				return "", errors.New("bad name")
			}
		}
		host = string(name)
	default:
		return "", errors.New("unknown address type")
	}
	port := make([]byte, 2)
	if _, err := io.ReadFull(c, port); err != nil {
		return "", err
	}
	if req[1] == 3 {
		return "", errUDP
	}
	if req[1] != 1 {
		return "", errCommand
	}
	return net.JoinHostPort(host, strconv.Itoa(int(binary.BigEndian.Uint16(port)))), nil
}

func relay(a, b net.Conn) {
	done := make(chan struct{}, 2)
	pipe := func(to, from net.Conn) {
		_, _ = io.Copy(to, from)
		if c, ok := to.(interface{ CloseWrite() error }); ok {
			_ = c.CloseWrite()
		}
		done <- struct{}{}
	}
	go pipe(a, b)
	go pipe(b, a)
	<-done
	// The other direction may still have something to finish.
	select {
	case <-done:
	case <-time.After(30 * time.Second):
	}
}

// socksDial connects to address through a SOCKS5 server on this computer. args, when there are any,
// go in as the user name and password, which is how a Tor transport takes a bridge's settings.
func socksDial(ctx context.Context, server, args, address string) (net.Conn, error) {
	host, portText, err := net.SplitHostPort(address)
	if err != nil {
		return nil, err
	}
	port, err := strconv.ParseUint(portText, 10, 16)
	if err != nil {
		return nil, err
	}
	var d net.Dialer
	conn, err := d.DialContext(ctx, "tcp", server)
	if err != nil {
		return nil, err
	}
	// Closing it is what ends a read that waits when ctx is over.
	stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
	if err := socksAsk(conn, args, host, uint16(port)); err != nil {
		stop()
		_ = conn.Close()
		return nil, err
	}
	if !stop() {
		return nil, ctx.Err()
	}
	return conn, nil
}

func socksAsk(conn net.Conn, args, host string, port uint16) error {
	method := byte(0)
	if args != "" {
		method = 2
	}
	two := make([]byte, 2)
	if _, err := conn.Write([]byte{5, 1, method}); err != nil {
		return err
	}
	if _, err := io.ReadFull(conn, two); err != nil {
		return err
	}
	if two[0] != 5 || two[1] != method {
		return errors.New("the proxy wants another sign-in")
	}
	if args != "" {
		user, pass := args, "\x00"
		if len(user) > 255 {
			user, pass = args[:255], args[255:]
		}
		if len(pass) > 255 {
			return errors.New("too many settings")
		}
		if _, err := conn.Write([]byte("\x01" + string([]byte{byte(len(user))}) + user + string([]byte{byte(len(pass))}) + pass)); err != nil {
			return err
		}
		if _, err := io.ReadFull(conn, two); err != nil {
			return err
		}
		if two[1] != 0 {
			return errors.New("the proxy refused the settings")
		}
	}
	req := []byte{5, 1, 0}
	if ip := net.ParseIP(host); ip == nil {
		if len(host) > 255 {
			return errors.New("the name is too long")
		}
		req = append(append(req, 3, byte(len(host))), host...)
	} else if v4 := ip.To4(); v4 != nil {
		req = append(append(req, 1), v4...)
	} else {
		req = append(append(req, 4), ip...)
	}
	if _, err := conn.Write(binary.BigEndian.AppendUint16(req, port)); err != nil {
		return err
	}
	head := make([]byte, 4)
	if _, err := io.ReadFull(conn, head); err != nil {
		return err
	}
	if head[1] != 0 {
		return fmt.Errorf("the proxy couldn't connect (code %d)", head[1])
	}
	rest := 0
	switch head[3] {
	case 1:
		rest = net.IPv4len
	case 4:
		rest = net.IPv6len
	case 3:
		if _, err := io.ReadFull(conn, head[:1]); err != nil {
			return err
		}
		rest = int(head[0])
	}
	_, err := io.ReadFull(conn, make([]byte, rest+2))
	return err
}
