package main

import (
	"encoding/binary"
	"net"
	"sync"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

func init() { gameClient = windowsGameClient }

var tcpTable = windows.NewLazySystemDLL("iphlpapi.dll").NewProc("GetExtendedTcpTable")

// One IPv4 listener on 127.0.0.1. Match the reverse tuple, never just a port.
// Reuse results only for connections in the same short burst.
var owners struct {
	sync.Mutex
	buf      []byte
	bySocket map[uint64]uint32
	stamp    time.Time
}

func clientPID(source *net.TCPAddr, listener int) uint32 {
	ip := source.IP.To4()
	if ip == nil || ip[0] != 127 {
		return 0
	}
	owners.Lock()
	defer owners.Unlock()
	key := uint64(binary.BigEndian.Uint32(ip))<<32 | uint64(source.Port)<<16 | uint64(listener)
	if time.Since(owners.stamp) < 40*time.Millisecond && owners.bySocket[key] != 0 {
		return owners.bySocket[key]
	}
	if owners.buf == nil {
		owners.buf = make([]byte, 65536)
	}
	size := uint32(len(owners.buf))
	for {
		// TCP_TABLE_OWNER_PID_CONNECTIONS = 4, MIB_TCPROW_OWNER_PID = six DWORDs.
		rc, _, _ := tcpTable.Call(uintptr(unsafe.Pointer(&owners.buf[0])), uintptr(unsafe.Pointer(&size)), 0, windows.AF_INET, 4, 0)
		if rc == 0 {
			break
		}
		if rc != uintptr(windows.ERROR_INSUFFICIENT_BUFFER) || size > 16<<20 || size <= uint32(len(owners.buf)) {
			return 0
		}
		owners.buf = make([]byte, size+4096)
		size = uint32(len(owners.buf))
	}
	if owners.bySocket == nil {
		owners.bySocket = make(map[uint64]uint32)
	}
	clear(owners.bySocket)
	rows := owners.buf[4:]
	for n := binary.LittleEndian.Uint32(owners.buf); n > 0 && len(rows) >= 24; n-- {
		if binary.LittleEndian.Uint32(rows) == 5 && rows[4] == 127 && binary.BigEndian.Uint32(rows[12:]) == 0x7f000001 {
			pair := uint32(binary.BigEndian.Uint16(rows[8:]))<<16 | uint32(binary.BigEndian.Uint16(rows[16:]))
			key := uint64(binary.BigEndian.Uint32(rows[4:]))<<32 | uint64(pair)
			owners.bySocket[key] = binary.LittleEndian.Uint32(rows[20:])
		}
		rows = rows[24:]
	}
	owners.stamp = time.Now()
	return owners.bySocket[key]
}

func windowsGameClient(c net.Conn) bool {
	local, ok := c.LocalAddr().(*net.TCPAddr)
	remote, ok2 := c.RemoteAddr().(*net.TCPAddr)
	if !ok || !ok2 || !remote.IP.IsLoopback() {
		return false
	}
	pid := clientPID(remote, local.Port)
	if pid == 0 {
		return false
	}
	h, err := windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION, false, pid)
	if err != nil {
		return false
	}
	defer windows.CloseHandle(h)
	buf := make([]uint16, 1024)
	size := uint32(len(buf))
	return windows.QueryFullProcessImageName(h, 0, &buf[0], &size) == nil && gameExecutable(windows.UTF16ToString(buf[:size]))
}
