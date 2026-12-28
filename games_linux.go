//go:build amd64 || arm64

package main

import (
	"encoding/binary"
	"net"
	"net/netip"
	"os"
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
func clientInode(src, dst netip.AddrPort) uint32 {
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

var games struct {
	sync.Mutex
	checked time.Time
	dirs    []string
}

func gameDirs() []string {
	games.Lock()
	defer games.Unlock()
	if time.Since(games.checked) < time.Second {
		return games.dirs
	}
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
		if strings.Contains(exe, "/wine") {
			// Wine's executable path points to the loader, not the game.
			if comm, err := os.ReadFile(base + "/comm"); err == nil {
				exe = strings.TrimSpace(string(comm))
			}
		}
		if gameImage(exe) {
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
				return true
			}
		}
	}
	return false
}
