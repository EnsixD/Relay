//go:build amd64 || arm64

package main

import (
	"bufio"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.org/x/sys/unix"
)

func init() {
	gameClient = func(c net.Conn) bool {
		return linuxGame(c.RemoteAddr().(*net.TCPAddr).AddrPort(), c.LocalAddr().(*net.TCPAddr).AddrPort())
	}
}

// Query one client socket by its original four-tuple, including the pre-NAT
// destination. A source port alone can be shared by unrelated applications.
func diagInode(src, dst netip.AddrPort) uint32 {
	fd, err := unix.Socket(unix.AF_NETLINK, unix.SOCK_RAW|unix.SOCK_CLOEXEC, unix.NETLINK_SOCK_DIAG)
	if err != nil {
		return 0
	}
	defer unix.Close(fd)
	var req [unix.NLMSG_HDRLEN + 56]byte // nlmsghdr + inet_diag_req_v2
	binary.NativeEndian.PutUint32(req[:], uint32(len(req)))
	binary.NativeEndian.PutUint16(req[4:], unix.SOCK_DIAG_BY_FAMILY)
	binary.NativeEndian.PutUint16(req[6:], unix.NLM_F_REQUEST)
	q := req[unix.NLMSG_HDRLEN:]
	q[0], q[1] = unix.AF_INET, unix.IPPROTO_TCP
	if dst.Addr().Is6() {
		q[0] = unix.AF_INET6
	}
	binary.NativeEndian.PutUint32(q[4:], 1<<1) // TCP_ESTABLISHED
	binary.BigEndian.PutUint16(q[8:], src.Port())
	binary.BigEndian.PutUint16(q[10:], dst.Port())
	copy(q[12:], src.Addr().AsSlice())
	copy(q[28:], dst.Addr().AsSlice())
	binary.NativeEndian.PutUint64(q[48:], ^uint64(0)) // INET_DIAG_NOCOOKIE
	if unix.SetsockoptTimeval(fd, unix.SOL_SOCKET, unix.SO_RCVTIMEO, &unix.Timeval{Usec: 50000}) != nil ||
		unix.Sendto(fd, req[:], 0, &unix.SockaddrNetlink{Family: unix.AF_NETLINK}) != nil {
		return 0
	}
	var reply [512]byte
	n, _, err := unix.Recvfrom(fd, reply[:], 0)
	if err != nil || n < unix.NLMSG_HDRLEN+72 || binary.NativeEndian.Uint16(reply[4:]) != unix.SOCK_DIAG_BY_FAMILY {
		return 0
	}
	msg := reply[unix.NLMSG_HDRLEN:]
	if binary.NativeEndian.Uint32(msg[64:]) != uint32(os.Getuid()) {
		return 0
	}
	return binary.NativeEndian.Uint32(msg[68:])
}

// Some sandboxes deny SOCK_DIAG. /proc/net/tcp uses native-endian
// 32-bit words even for IPv6; never decide by the source port alone.
func procAddress(addr netip.AddrPort) string {
	var s strings.Builder
	for b := addr.Addr().AsSlice(); len(b) >= 4; b = b[4:] {
		fmt.Fprintf(&s, "%08X", binary.NativeEndian.Uint32(b))
	}
	fmt.Fprintf(&s, ":%04X", addr.Port())
	return s.String()
}

func procInode(table io.Reader, src, dst netip.AddrPort, uid int) uint32 {
	from, to, user := procAddress(src), procAddress(dst), strconv.Itoa(uid)
	scanner := bufio.NewScanner(table)
	for scanner.Scan() {
		fields := strings.Fields(scanner.Text())
		if len(fields) >= 10 && fields[1] == from && fields[2] == to && fields[3] == "01" && fields[7] == user {
			inode, err := strconv.ParseUint(fields[9], 10, 32)
			if err == nil {
				return uint32(inode)
			}
		}
	}
	return 0
}

func clientInode(src, dst netip.AddrPort) uint32 {
	src = netip.AddrPortFrom(src.Addr().Unmap(), src.Port())
	dst = netip.AddrPortFrom(dst.Addr().Unmap(), dst.Port())
	if !src.IsValid() || !dst.IsValid() || src.Addr().BitLen() != dst.Addr().BitLen() {
		return 0
	}
	if inode := diagInode(src, dst); inode != 0 {
		return inode
	}
	name := "/proc/self/net/tcp"
	if src.Addr().Is6() {
		name += "6"
	}
	f, err := os.Open(name)
	if err != nil {
		return 0
	}
	defer f.Close()
	return procInode(f, src, dst, os.Getuid())
}

func linuxGameProcess(base, exe string) bool {
	switch filepath.Base(exe) {
	case "wine", "wine64", "wine-preloader", "wine64-preloader", "wine-staging", "wine64-staging":
		// comm is truncated at 15 bytes. Wine normally puts the complete DOS
		// path in argv[0]. Do not inspect unrelated command line arguments.
		if f, err := os.Open(base + "/cmdline"); err == nil {
			arg, _ := bufio.NewReader(io.LimitReader(f, 4096)).ReadString(0)
			f.Close()
			if gameImage(strings.Trim(strings.TrimSuffix(arg, "\x00"), "\"")) {
				return true
			}
		}
		comm, _ := os.ReadFile(base + "/comm")
		return gameImage(strings.TrimSpace(string(comm)))
	}
	return gameExecutable(strings.TrimSuffix(exe, " (deleted)"))
}

var games struct {
	sync.Mutex
	checked time.Time
	lastPID string
	dirs    []string
}

func gameDirs() []string {
	games.Lock()
	defer games.Unlock()
	last, _ := os.ReadFile("/proc/sys/kernel/ns_last_pid")
	if len(last) > 0 && games.lastPID == string(last) && time.Since(games.checked) < time.Second {
		return games.dirs
	}
	games.lastPID = string(last)
	games.dirs = nil
	procs, _ := os.ReadDir("/proc")
	for _, entry := range procs {
		if _, err := strconv.Atoi(entry.Name()); err != nil {
			continue
		}
		base := "/proc/" + entry.Name()
		exe, err := os.Readlink(base + "/exe")
		if err != nil {
			continue
		}
		if linuxGameProcess(base, exe) {
			games.dirs = append(games.dirs, base+"/fd")
		}
	}
	games.checked = time.Now()
	return games.dirs
}

func linuxGame(src, dst netip.AddrPort) bool {
	dirs := gameDirs()
	if len(dirs) == 0 {
		return false
	}
	inode := clientInode(src, dst)
	if inode == 0 {
		return false
	}
	socket := "socket:[" + strconv.Itoa(int(inode)) + "]"
	for _, dir := range dirs {
		fds, _ := os.ReadDir(dir)
		for _, fd := range fds {
			if target, _ := os.Readlink(dir + "/" + fd.Name()); target == socket {
				base := filepath.Dir(dir)
				exe, err := os.Readlink(base + "/exe")
				return err == nil && linuxGameProcess(base, exe)
			}
		}
	}
	return false
}
