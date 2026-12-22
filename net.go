// Relay is an explicit application proxy. It never opens a virtual network device.
package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha1"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"os"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

type upstream struct {
	Scheme, Server, Username, Password, Cert, Pin string
	Port                                          int `json:"server_port"`
}
type rule struct {
	Action                           string
	Suffix, Full, Keyword, Regex, IP []string
	domains, exact                   map[string]bool
	ranges                           map[netip.Prefix]bool
	patterns                         []*regexp.Regexp
}
type options struct {
	Port                 int
	ExtraPorts           []int `json:"extra_ports,omitempty"`
	Remote               bool
	Proxy                upstream
	Rules                []rule
	Final, Strategy, PAC string
}

var cfg options
var clientSessions = tls.NewLRUClientSessionCache(128)
var copyBufPool = sync.Pool{New: func() any { b := make([]byte, 128*1024); return &b }}
var preferredTier atomic.Int32
var tierLocked atomic.Bool
var raceMu sync.Mutex
var raceWait chan struct{}
var pinnedCertDER []byte
var pinnedSHA256 []byte
var diagMu sync.Mutex
var diagWindowStart time.Time
var diagWindowCount int

type warmConn struct {
	conn      net.Conn
	createdAt time.Time
}

const (
	warmPoolMax    = 3
	warmPoolMaxAge = 13 * time.Second
)

var (
	poolMu      sync.Mutex
	warmPool    []warmConn
	poolFilling atomic.Int32
)

func pruneWarmPool() {
	poolMu.Lock()
	defer poolMu.Unlock()
	now := time.Now()
	n := 0
	for _, w := range warmPool {
		if now.Sub(w.createdAt) < warmPoolMaxAge {
			warmPool[n] = w
			n++
		} else {
			w.conn.Close()
		}
	}
	warmPool = warmPool[:n]
}

func popWarmTLS() net.Conn {
	poolMu.Lock()
	defer poolMu.Unlock()
	now := time.Now()
	for len(warmPool) > 0 {
		w := warmPool[len(warmPool)-1]
		warmPool = warmPool[:len(warmPool)-1]
		if now.Sub(w.createdAt) < warmPoolMaxAge {
			return w.conn
		}
		w.conn.Close()
	}
	return nil
}

func pushWarmTLS(c net.Conn) {
	poolMu.Lock()
	now := time.Now()
	n := 0
	for _, w := range warmPool {
		if now.Sub(w.createdAt) < warmPoolMaxAge {
			warmPool[n] = w
			n++
		} else {
			w.conn.Close()
		}
	}
	warmPool = warmPool[:n]
	if len(warmPool) >= warmPoolMax {
		poolMu.Unlock()
		c.Close()
		return
	}
	warmPool = append(warmPool, warmConn{conn: c, createdAt: now})
	poolMu.Unlock()
	time.AfterFunc(warmPoolMaxAge+time.Second, pruneWarmPool)
}

func diagLog(format string, args ...any) {
	diagMu.Lock()
	now := time.Now()
	if now.Sub(diagWindowStart) > 30*time.Second {
		diagWindowStart = now
		diagWindowCount = 0
	}
	if diagWindowCount >= 40 {
		diagMu.Unlock()
		return
	}
	diagWindowCount++
	diagMu.Unlock()
	fmt.Fprintf(os.Stderr, "[relay-net %s] "+format+"\n", append([]any{now.Format("15:04:05.000")}, args...)...)
}

func initPinnedCert() {
	if cfg.Proxy.Cert != "" {
		block, _ := pem.Decode([]byte(cfg.Proxy.Cert))
		if block != nil && len(block.Bytes) > 0 {
			pinnedCertDER = block.Bytes
			sum := sha256.Sum256(block.Bytes)
			pinnedSHA256 = sum[:]
		}
	}
	if len(pinnedSHA256) == 0 && cfg.Proxy.Pin != "" {
		if b, err := base64.RawURLEncoding.DecodeString(strings.TrimRight(cfg.Proxy.Pin, "=")); err == nil && len(b) == 32 {
			pinnedSHA256 = b
		}
	}
}

func tuneTCP(c net.Conn) {
	if tc, ok := c.(*net.TCPConn); ok {
		tc.SetNoDelay(true)
		tc.SetKeepAlive(true)
		tc.SetKeepAlivePeriod(30 * time.Second)
	}
}

func relayStream(dst net.Conn, src io.Reader, srcConn net.Conn, idleAfterHalfClose *atomic.Bool) {
	bp := copyBufPool.Get().(*[]byte)
	defer copyBufPool.Put(bp)
	buf := *bp
	for {
		if idleAfterHalfClose != nil && idleAfterHalfClose.Load() && srcConn != nil {
			srcConn.SetReadDeadline(time.Now().Add(60 * time.Second))
		}
		n, rerr := src.Read(buf)
		if n > 0 {
			if _, werr := dst.Write(buf[:n]); werr != nil {
				return
			}
		}
		if rerr != nil {
			return
		}
	}
}

const (
	splitNone     = 0
	splitRec5     = 1
	splitRecMulti = 2
	splitTcp2     = 3
)

// splitHelloConn splits the initial TLS ClientHello at the TLS record layer (single
// 5-byte or multi-record 5B+40B+rest keeping the 4-byte Handshake header intact) or
// TCP segment layer so mobile carrier and ISP DPI (Beeline, MTS, Megafon, Tele2, etc.)
// cannot drop it.
type splitHelloConn struct {
	net.Conn
	delay    time.Duration
	mode     int
	coverSNI string
	done     bool
}

func writeTLSRecordChunks(w io.Writer, hdr [3]byte, payload, tail []byte, cuts []int, delay time.Duration) error {
	pos := 0
	for _, cut := range cuts {
		if cut <= pos || cut >= len(payload) {
			continue
		}
		seg := payload[pos:cut]
		rec := make([]byte, 5+len(seg))
		rec[0], rec[1], rec[2] = hdr[0], hdr[1], hdr[2]
		rec[3], rec[4] = byte(len(seg)>>8), byte(len(seg))
		copy(rec[5:], seg)
		if _, err := w.Write(rec); err != nil {
			return err
		}
		if delay > 0 {
			time.Sleep(delay)
		}
		pos = cut
	}
	rem := payload[pos:]
	rec := make([]byte, 5+len(rem)+len(tail))
	rec[0], rec[1], rec[2] = hdr[0], hdr[1], hdr[2]
	rec[3], rec[4] = byte(len(rem)>>8), byte(len(rem))
	copy(rec[5:], rem)
	if len(tail) > 0 {
		copy(rec[5+len(rem):], tail)
	}
	_, err := w.Write(rec)
	return err
}

func (s *splitHelloConn) Write(p []byte) (int, error) {
	if !s.done && s.mode != splitNone && len(p) > 10 && p[0] == 0x16 {
		s.done = true
		if s.mode == splitRec5 || s.mode == splitRecMulti {
			recLen := int(p[3])<<8 | int(p[4])
			if recLen > 9 && 5+recLen <= len(p) {
				hdr := [3]byte{p[0], p[1], p[2]}
				payload := p[5 : 5+recLen]
				tail := p[5+recLen:]
				cuts := []int{5}
				if s.mode == splitRecMulti {
					if s.coverSNI != "" {
						if idx := bytes.Index(payload, []byte(s.coverSNI)); idx > 10 && idx+len(s.coverSNI) < len(payload) {
							cuts = []int{5, idx + len(s.coverSNI)/2}
						} else if recLen > 50 {
							cuts = []int{5, 45}
						}
					} else if recLen > 50 {
						cuts = []int{5, 45}
					}
				}
				if err := writeTLSRecordChunks(s.Conn, hdr, payload, tail, cuts, s.delay); err != nil {
					return 0, err
				}
				return len(p), nil
			}
		}
		if s.mode == splitTcp2 {
			cuts := []int{2}
			if s.coverSNI != "" {
				if idx := bytes.Index(p, []byte(s.coverSNI)); idx > 10 && idx+len(s.coverSNI) < len(p) {
					cuts = []int{1, idx + len(s.coverSNI)/2}
				}
			}
			pos := 0
			total := 0
			for _, cut := range cuts {
				if cut <= pos || cut >= len(p) {
					continue
				}
				n, err := s.Conn.Write(p[pos:cut])
				total += n
				if err != nil {
					return total, err
				}
				if s.delay > 0 {
					time.Sleep(s.delay)
				}
				pos = cut
			}
			n, err := s.Conn.Write(p[pos:])
			return total + n, err
		}
		n1, err := s.Conn.Write(p[:2])
		if err != nil {
			return n1, err
		}
		if s.delay > 0 {
			time.Sleep(s.delay)
		}
		n2, err := s.Conn.Write(p[2:])
		return n1 + n2, err
	}
	s.done = true
	return s.Conn.Write(p)
}

func check(e error) {
	if e != nil {
		fmt.Fprintln(os.Stderr, "invalid configuration")
		os.Exit(1)
	}
}
func (r *rule) init() {
	r.domains = make(map[string]bool)
	r.exact = make(map[string]bool)
	r.ranges = make(map[netip.Prefix]bool)
	for _, s := range r.Suffix {
		r.domains[strings.ToLower(s)] = true
	}
	for _, s := range r.Full {
		r.exact[strings.ToLower(s)] = true
	}
	for _, p := range r.IP {
		prefix, e := netip.ParsePrefix(p)
		check(e)
		r.ranges[prefix.Masked()] = true
	}
	for _, s := range r.Regex {
		expr, e := regexp.Compile(s)
		check(e)
		r.patterns = append(r.patterns, expr)
	}
	r.IP = nil
	r.Full = nil
	r.Suffix = nil
	r.Regex = nil
}
func (r *rule) matches(host string, ips []netip.Addr) bool {
	if len(r.ranges) > 0 {
		for _, ip := range ips {
			ip = ip.Unmap()
			for n := ip.BitLen(); n >= 0; n-- {
				if r.ranges[netip.PrefixFrom(ip, n).Masked()] {
					return true
				}
			}
		}
	}
	if r.exact[host] {
		return true
	}
	for name := host; name != ""; {
		if r.domains[name] {
			return true
		}
		_, name, _ = strings.Cut(name, ".")
	}
	for _, s := range r.Keyword {
		if strings.Contains(host, s) {
			return true
		}
	}
	for _, p := range r.patterns {
		if p.MatchString(host) {
			return true
		}
	}
	return false
}
func lookup(host string) []netip.Addr {
	a, _ := net.LookupIP(host)
	var result []netip.Addr
	for _, v := range a {
		if ip, ok := netip.AddrFromSlice(v); ok {
			result = append(result, ip.Unmap())
		}
	}
	return result
}
func route(host string) string {
	host = strings.TrimSuffix(strings.ToLower(host), ".")
	if host == "api.ipify.org" || host == "checkip.amazonaws.com" {
		return "proxy"
	}
	var ips []netip.Addr
	if ip, e := netip.ParseAddr(host); e == nil {
		ips = []netip.Addr{ip}
	} else if cfg.Strategy == "IPOnDemand" {
		ips = lookup(host)
	}
	for i := range cfg.Rules {
		r := &cfg.Rules[i]
		if r.matches(host, ips) {
			return r.Action
		}
	}
	if len(ips) == 0 && cfg.Strategy == "IPIfNonMatch" {
		ips = lookup(host)
		for i := range cfg.Rules {
			r := &cfg.Rules[i]
			if len(r.ranges) > 0 && r.matches(host, ips) {
				return r.Action
			}
		}
	}
	return cfg.Final
}
func auth() string {
	return "Basic " + base64.StdEncoding.EncodeToString([]byte(cfg.Proxy.Username+":"+cfg.Proxy.Password))
}
func readN(r io.Reader, n int) ([]byte, error) {
	b := make([]byte, n)
	_, e := io.ReadFull(r, b)
	return b, e
}
func addr(r io.Reader, t byte) (string, error) {
	switch t {
	case 1, 4:
		n := 4
		if t == 4 {
			n = 16
		}
		b, e := readN(r, n)
		return net.IP(b).String(), e
	case 3:
		l, e := readN(r, 1)
		if e != nil {
			return "", e
		}
		b, e := readN(r, int(l[0]))
		return string(b), e
	}
	return "", io.ErrUnexpectedEOF
}
func socks(c net.Conn, host string, port int) bool {
	p := cfg.Proxy
	method := byte(0)
	if p.Username != "" {
		method = 2
	}
	c.Write([]byte{5, 1, method})
	resp, e := readN(c, 2)
	if e != nil || resp[0] != 5 || resp[1] != method {
		return false
	}
	if method == 2 {
		c.Write([]byte(string([]byte{1, byte(len(p.Username))}) + p.Username + string([]byte{byte(len(p.Password))}) + p.Password))
		resp, e = readN(c, 2)
		if e != nil || resp[1] != 0 {
			return false
		}
	}
	packet := []byte{5, 1, 0}
	if ip, e := netip.ParseAddr(host); e == nil {
		if ip.Is4() {
			packet = append(packet, 1)
		} else {
			packet = append(packet, 4)
		}
		packet = append(packet, ip.AsSlice()...)
	} else {
		packet = append(packet, 3, byte(len(host)))
		packet = append(packet, host...)
	}
	c.Write(append(packet, byte(port>>8), byte(port)))
	b, e := readN(c, 4)
	if e != nil || b[1] != 0 {
		return false
	}
	if _, e = addr(c, b[3]); e != nil {
		return false
	}
	_, e = readN(c, 2)
	return e == nil
}
type tlsTier struct {
	name       string
	delay      time.Duration
	timeout    time.Duration
	maxVer     uint16
	split      int
	coverSNI   string
	requirePin bool
}

var allTiers = []tlsTier{
	{"t0-tls13-rec5-sprint-90", 90 * time.Millisecond, 3200 * time.Millisecond, 0, splitRec5, "sprinthost.ru", true},
	{"t2-tls13-intact-sprint", 0, 3200 * time.Millisecond, 0, splitNone, "sprinthost.ru", true},
	{"t1-tls13-rec5-sprint-180", 180 * time.Millisecond, 3400 * time.Millisecond, 0, splitRec5, "sprinthost.ru", true},
	{"t3-tls12-rec5-beget-120", 120 * time.Millisecond, 3200 * time.Millisecond, tls.VersionTLS12, splitRec5, "beget.com", true},
	{"t4-tls13-midsni-sprint", 100 * time.Millisecond, 3400 * time.Millisecond, 0, splitRecMulti, "sprinthost.ru", true},
	{"t5-tls12-midsni-timeweb", 120 * time.Millisecond, 3400 * time.Millisecond, tls.VersionTLS12, splitRecMulti, "timeweb.ru", true},
	{"t6-tls12-tcp3-fota", 100 * time.Millisecond, 3400 * time.Millisecond, tls.VersionTLS12, splitTcp2, "fota-cloud-dn.ospserver.net", false},
	{"t7-tls13-rec5-plain", 120 * time.Millisecond, 3200 * time.Millisecond, 0, splitRec5, "", false},
}

func dialUpstreamTLS(ctx context.Context, p upstream, a tlsTier, canCoverSNI bool, extraDelay time.Duration) (net.Conn, error) {
	start := time.Now()
	dialer := net.Dialer{Timeout: 3500 * time.Millisecond}
	raw, err := dialer.DialContext(ctx, "tcp", net.JoinHostPort(p.Server, strconv.Itoa(p.Port)))
	if err != nil {
		return nil, fmt.Errorf("tcp(%dms): %w", time.Since(start).Milliseconds(), err)
	}
	tcpMs := time.Since(start).Milliseconds()
	tuneTCP(raw)
	raw.SetDeadline(time.Now().Add(a.timeout + extraDelay))

	var finished atomic.Bool
	doneWatch := make(chan struct{})
	go func() {
		select {
		case <-ctx.Done():
			if !finished.Load() {
				raw.Close()
			}
		case <-doneWatch:
		}
	}()
	cleanupWatch := func() {
		finished.Store(true)
		close(doneWatch)
	}

	var c net.Conn = raw
	if p.Scheme == "https" {
		t := &tls.Config{
			ServerName:         p.Server,
			MinVersion:         tls.VersionTLS12,
			MaxVersion:         a.maxVer,
			CurvePreferences:   []tls.CurveID{tls.X25519, tls.CurveP256},
			ClientSessionCache: clientSessions,
		}
		verifyPinned := func(rawCerts [][]byte, _ [][]*x509.Certificate) error {
			if len(rawCerts) == 0 {
				return fmt.Errorf("no server certificate")
			}
			if len(pinnedCertDER) > 0 {
				if subtle.ConstantTimeCompare(rawCerts[0], pinnedCertDER) != 1 {
					return fmt.Errorf("pinned certificate mismatch")
				}
				return nil
			}
			sum := sha256.Sum256(rawCerts[0])
			if subtle.ConstantTimeCompare(sum[:], pinnedSHA256) != 1 {
				return fmt.Errorf("pinned sha256 mismatch")
			}
			return nil
		}
		if a.coverSNI != "" && canCoverSNI {
			// Exact leaf certificate pin verified below; hosting/fronting cover SNI bypasses carrier DPI.
			t.ServerName = a.coverSNI
			if a.name != "t2-tls13-intact-sprint" {
				t.NextProtos = []string{"http/1.1"}
			}
			t.InsecureSkipVerify = true
			t.VerifyPeerCertificate = verifyPinned
		} else if p.Cert != "" {
			t.RootCAs = x509.NewCertPool()
			t.RootCAs.AppendCertsFromPEM([]byte(p.Cert))
		} else if len(pinnedSHA256) == 32 {
			t.InsecureSkipVerify = true
			t.VerifyPeerCertificate = verifyPinned
		}
		var transport net.Conn = raw
		if a.split != splitNone {
			sni := ""
			if canCoverSNI {
				sni = a.coverSNI
			}
			transport = &splitHelloConn{Conn: raw, delay: a.delay + extraDelay, mode: a.split, coverSNI: sni}
		}
		tlsStart := time.Now()
		tc := tls.Client(transport, t)
		if err := tc.Handshake(); err != nil {
			cleanupWatch()
			raw.Close()
			return nil, fmt.Errorf("tcp=%dms tls(%dms): %w", tcpMs, time.Since(tlsStart).Milliseconds(), err)
		}
		c = tc
	}
	cleanupWatch()
	if ctx.Err() != nil {
		c.Close()
		return nil, ctx.Err()
	}
	c.SetDeadline(time.Time{})
	return c, nil
}

func sendProxyConnect(c net.Conn, p upstream, dst string) (*bufio.Reader, int, error) {
	c.SetDeadline(time.Now().Add(5 * time.Second))
	fmt.Fprintf(c, "CONNECT %s HTTP/1.1\r\nHost: %s\r\n", dst, dst)
	if p.Username != "" {
		fmt.Fprintf(c, "Proxy-Authorization: %s\r\n", auth())
	}
	io.WriteString(c, "\r\n")
	br := bufio.NewReaderSize(c, 64*1024)
	res, err := http.ReadResponse(br, nil)
	if err != nil {
		return nil, 0, err
	}
	if res.StatusCode != 200 {
		return nil, res.StatusCode, fmt.Errorf("http status %d", res.StatusCode)
	}
	c.SetDeadline(time.Time{})
	return br, 200, nil
}

func applicableTiers(canCoverSNI bool) []int {
	order := make([]int, 0, len(allTiers))
	for i, a := range allTiers {
		if a.requirePin && !canCoverSNI {
			continue
		}
		order = append(order, i)
	}
	return order
}

func dialHedgedTLS(p upstream, prefIdx int, canCoverSNI bool) (net.Conn, int, error) {
	order := applicableTiers(canCoverSNI)
	if len(order) == 0 {
		return nil, -1, fmt.Errorf("no applicable tiers")
	}
	altIdx := order[0]
	for i, idx := range order {
		if idx == prefIdx {
			altIdx = order[(i+1)%len(order)]
			break
		}
	}
	type hedgeSpec struct {
		stagger    time.Duration
		tierIdx    int
		extraDelay time.Duration
	}
	specs := []hedgeSpec{
		{0, prefIdx, 0},
		{850 * time.Millisecond, prefIdx, 60 * time.Millisecond},
		{1700 * time.Millisecond, altIdx, 0},
	}
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()
	type win struct {
		conn    net.Conn
		tierIdx int
	}
	winCh := make(chan win, 1)
	var wg sync.WaitGroup
	var lastErr atomic.Value
	for _, sp := range specs {
		wg.Add(1)
		go func(s hedgeSpec) {
			defer wg.Done()
			if s.stagger > 0 {
				t := time.NewTimer(s.stagger)
				select {
				case <-ctx.Done():
					t.Stop()
					return
				case <-t.C:
				}
			}
			if ctx.Err() != nil {
				return
			}
			c, err := dialUpstreamTLS(ctx, p, allTiers[s.tierIdx], canCoverSNI, s.extraDelay)
			if err != nil {
				lastErr.Store(err)
				return
			}
			select {
			case winCh <- win{c, s.tierIdx}:
			default:
				c.Close()
			}
		}(sp)
	}
	done := make(chan struct{})
	go func() { wg.Wait(); close(done) }()
	select {
	case w := <-winCh:
		cancel()
		return w.conn, w.tierIdx, nil
	case <-done:
		select {
		case w := <-winCh:
			return w.conn, w.tierIdx, nil
		default:
			if v := lastErr.Load(); v != nil {
				return nil, -1, v.(error)
			}
			return nil, -1, fmt.Errorf("hedged TLS failed")
		}
	}
}

func scheduleWarmRefill(p upstream, canCoverSNI bool) {
	if !tierLocked.Load() || p.Scheme != "https" || os.Getenv("RELAY_FORCE_TIER") != "" {
		return
	}
	poolMu.Lock()
	need := warmPoolMax - len(warmPool)
	poolMu.Unlock()
	if need <= 0 {
		return
	}
	for i := 0; i < need; i++ {
		if poolFilling.Add(1) > 2 {
			poolFilling.Add(-1)
			return
		}
		go func() {
			defer poolFilling.Add(-1)
			if !tierLocked.Load() {
				return
			}
			pref := int(preferredTier.Load())
			if pref < 0 || pref >= len(allTiers) {
				return
			}
			c, winIdx, err := dialHedgedTLS(p, pref, canCoverSNI)
			if err != nil {
				return
			}
			if winIdx >= 0 {
				preferredTier.Store(int32(winIdx))
			}
			pushWarmTLS(c)
		}()
	}
}

func dialDiscoveryTLS(p upstream, canCoverSNI bool) (net.Conn, int) {
	order := applicableTiers(canCoverSNI)
	if len(order) == 0 {
		return nil, -1
	}
	type raceWin struct {
		tierIdx int
		conn    net.Conn
		ms      int64
	}
	for round := 0; round < 2; round++ {
		extra := time.Duration(round) * 45 * time.Millisecond
		raceCtx, cancel := context.WithTimeout(context.Background(), 6500*time.Millisecond)
		winCh := make(chan raceWin, 1)
		var wg sync.WaitGroup
		raceStart := time.Now()
		for pos, idx := range order {
			wg.Add(1)
			go func(staggerPos, tierIdx int) {
				defer wg.Done()
				if staggerPos > 0 {
					wait := 50 * time.Millisecond
					if staggerPos > 1 {
						wait = time.Duration(staggerPos-1) * 280 * time.Millisecond
					}
					timer := time.NewTimer(wait)
					select {
					case <-raceCtx.Done():
						timer.Stop()
						return
					case <-timer.C:
					}
				}
				if raceCtx.Err() != nil {
					return
				}
				a := allTiers[tierIdx]
				c, err := dialUpstreamTLS(raceCtx, p, a, canCoverSNI, extra)
				if err != nil {
					if raceCtx.Err() == nil {
						diagLog("r%d %s failed: %v", round+1, a.name, err)
					}
					return
				}
				select {
				case winCh <- raceWin{tierIdx, c, time.Since(raceStart).Milliseconds()}:
				default:
					c.Close()
				}
			}(pos, idx)
		}
		allDone := make(chan struct{})
		go func() {
			wg.Wait()
			close(allDone)
		}()
		select {
		case w := <-winCh:
			cancel()
			preferredTier.Store(int32(w.tierIdx))
			tierLocked.Store(true)
			diagLog("connected via %s (r%d) in %dms", allTiers[w.tierIdx].name, round+1, w.ms)
			return w.conn, w.tierIdx
		case <-allDone:
			cancel()
			select {
			case w := <-winCh:
				preferredTier.Store(int32(w.tierIdx))
				tierLocked.Store(true)
				diagLog("connected via %s (r%d) in %dms", allTiers[w.tierIdx].name, round+1, w.ms)
				return w.conn, w.tierIdx
			default:
				diagLog("round %d: all %d tiers failed in %dms", round+1, len(order), time.Since(raceStart).Milliseconds())
			}
		}
	}
	return nil, -1
}

func dial(host string, port int) (net.Conn, io.Reader) {
	if len(host) == 0 || len(host) > 253 || port < 1 || port > 65535 || strings.ContainsAny(host, "\r\n\t /@?#%\\") {
		return nil, nil
	}
	dst := net.JoinHostPort(host, strconv.Itoa(port))
	if cfg.Remote {
		// Resolve once, reject private and metadata destinations, then dial the checked IP.
		for _, ip := range lookup(host) {
			if !ip.IsGlobalUnicast() || ip.IsPrivate() || ip.IsLoopback() || netip.MustParsePrefix("100.64.0.0/10").Contains(ip) {
				continue
			}
			c, e := net.DialTimeout("tcp", net.JoinHostPort(ip.String(), strconv.Itoa(port)), 8*time.Second)
			if e == nil {
				return c, c
			}
		}
		return nil, nil
	}
	switch route(host) {
	case "direct":
		c, _ := net.DialTimeout("tcp", dst, 12*time.Second)
		return c, c
	case "proxy":
	default:
		return nil, nil
	}
	p := cfg.Proxy
	if p.Scheme == "socks5" {
		c, e := net.DialTimeout("tcp", net.JoinHostPort(p.Server, strconv.Itoa(p.Port)), 6*time.Second)
		if e != nil {
			diagLog("socks5 tcp failed: %v", e)
			return nil, nil
		}
		tuneTCP(c)
		c.SetDeadline(time.Now().Add(8 * time.Second))
		if !socks(c, host, port) {
			diagLog("socks5 handshake failed")
			c.Close()
			return nil, nil
		}
		return c, c
	}
	if p.Scheme != "https" {
		plain := tlsTier{name: "plain-http", timeout: 8 * time.Second, split: splitNone}
		c, err := dialUpstreamTLS(context.Background(), p, plain, false, 0)
		if err != nil {
			diagLog("http proxy failed: %v", err)
			return nil, nil
		}
		br, _, err := sendProxyConnect(c, p, dst)
		if err != nil {
			c.Close()
			diagLog("http proxy connect failed: %v", err)
			return nil, nil
		}
		return c, br
	}

	_, isIP := netip.ParseAddr(p.Server)
	hasPin := len(pinnedCertDER) > 0 || len(pinnedSHA256) == 32
	canCoverSNI := hasPin && isIP == nil

	if forced := os.Getenv("RELAY_FORCE_TIER"); forced != "" {
		if idx, err := strconv.Atoi(forced); err == nil && idx >= 0 && idx < len(allTiers) {
			a := allTiers[idx]
			if !a.requirePin || canCoverSNI {
				t0 := time.Now()
				c, err := dialUpstreamTLS(context.Background(), p, a, canCoverSNI, 0)
				if err != nil {
					diagLog("forced %s failed: %v", a.name, err)
					return nil, nil
				}
				br, _, err := sendProxyConnect(c, p, dst)
				if err != nil {
					c.Close()
					diagLog("forced %s connect failed: %v", a.name, err)
					return nil, nil
				}
				diagLog("forced %s ok in %dms", a.name, time.Since(t0).Milliseconds())
				return c, br
			}
		}
	}

	// 0. Primary WSS-MUX path: single long-lived padded WebSocket over TLS (eliminates
	// repeated TLS handshakes and TLS-in-TLS signatures that trigger Beeline/TSPU dynamic bans).
	if !muxUnsupported.Load() && os.Getenv("RELAY_NO_MUX") == "" {
		for attempt := 0; attempt < 2; attempt++ {
			sess := getClientMux(p, canCoverSNI)
			if sess == nil {
				break
			}
			st, err := sess.openStream(dst)
			if err == nil {
				return st, st
			}
			if !sess.closed.Load() {
				// Target itself refused/timed out while mux session is healthy -> do not retry.
				return nil, nil
			}
		}
		if !muxUnsupported.Load() {
			return nil, nil
		}
	}

	// 1. Instant warm TLS pool hit (0ms TLS handshake, zero DPI drop risk on CONNECT!)
	for attempt := 0; attempt < 2; attempt++ {
		if pooled := popWarmTLS(); pooled != nil {
			scheduleWarmRefill(p, canCoverSNI)
			br, code, err := sendProxyConnect(pooled, p, dst)
			if err == nil {
				return pooled, br
			}
			pooled.Close()
			if code == 407 {
				diagLog("pooled upstream rejected credentials (407)")
				return nil, nil
			}
			continue
		}
		break
	}

	// 2. Hedged fast path when a working carrier tier is already locked.
	if tierLocked.Load() {
		pref := int(preferredTier.Load())
		if pref >= 0 && pref < len(allTiers) && (!allTiers[pref].requirePin || canCoverSNI) {
			c, winIdx, err := dialHedgedTLS(p, pref, canCoverSNI)
			if err == nil {
				if winIdx >= 0 {
					preferredTier.Store(int32(winIdx))
				}
				scheduleWarmRefill(p, canCoverSNI)
				br, code, cerr := sendProxyConnect(c, p, dst)
				if cerr == nil {
					return c, br
				}
				c.Close()
				if code == 407 {
					diagLog("tier %s rejected credentials (407)", allTiers[pref].name)
					return nil, nil
				}
			} else {
				diagLog("hedged %s failed (%v); unlocking and racing", allTiers[pref].name, err)
				tierLocked.Store(false)
			}
		}
	}

	// 3. Singleflight discovery gate: only ONE goroutine runs the 8-tier 2-round discovery race.
	raceMu.Lock()
	if !tierLocked.Load() {
		if raceWait != nil {
			waitCh := raceWait
			raceMu.Unlock()
			<-waitCh
			if tierLocked.Load() {
				if pooled := popWarmTLS(); pooled != nil {
					scheduleWarmRefill(p, canCoverSNI)
					if br, _, err := sendProxyConnect(pooled, p, dst); err == nil {
						return pooled, br
					}
					pooled.Close()
				}
				pref := int(preferredTier.Load())
				if pref >= 0 && pref < len(allTiers) && (!allTiers[pref].requirePin || canCoverSNI) {
					if c, _, err := dialHedgedTLS(p, pref, canCoverSNI); err == nil {
						scheduleWarmRefill(p, canCoverSNI)
						if br, _, err := sendProxyConnect(c, p, dst); err == nil {
							return c, br
						}
						c.Close()
					}
				}
			}
			return nil, nil
		}
		myWait := make(chan struct{})
		raceWait = myWait
		raceMu.Unlock()
		defer func() {
			raceMu.Lock()
			if raceWait == myWait {
				raceWait = nil
			}
			raceMu.Unlock()
			close(myWait)
		}()
	} else {
		raceMu.Unlock()
		pref := int(preferredTier.Load())
		if pref >= 0 && pref < len(allTiers) && (!allTiers[pref].requirePin || canCoverSNI) {
			if c, _, err := dialHedgedTLS(p, pref, canCoverSNI); err == nil {
				scheduleWarmRefill(p, canCoverSNI)
				if br, _, err := sendProxyConnect(c, p, dst); err == nil {
					return c, br
				}
				c.Close()
			}
		}
		return nil, nil
	}

	c, _ := dialDiscoveryTLS(p, canCoverSNI)
	if c == nil {
		return nil, nil
	}
	scheduleWarmRefill(p, canCoverSNI)
	br, code, err := sendProxyConnect(c, p, dst)
	if err != nil {
		c.Close()
		if code == 407 {
			diagLog("upstream rejected credentials (407)")
		}
		return nil, nil
	}
	return c, br
}
// --- WSS-MUX v1: Sharded padded RFC 6455 WebSocket multiplexer with priority scheduling ---

const (
	wsGUID         = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
	muxOpen        = 1
	muxOpenOK      = 2
	muxData        = 3
	muxFin         = 4
	muxClose       = 5
	muxPing        = 6
	muxPong        = 7
	muxWindow      = 8
	muxInitWin     = 2 * 1024 * 1024
	muxWindowBatch = 256 * 1024
	muxMaxChunk    = 32 * 1024
	muxMaxFrame    = 131072 + 64
	muxPoolSize    = 4
	nginx404Body   = "<html>\r\n<head><title>404 Not Found</title></head>\r\n<body>\r\n<center><h1>404 Not Found</h1></center>\r\n<hr><center>nginx</center>\r\n</body>\r\n</html>\r\n"
)

type muxAead struct {
	enc    cipher.AEAD
	encIV  [12]byte
	encSeq uint64
	dec    cipher.AEAD
	decIV  [12]byte
	decSeq uint64
}

func (a *muxAead) seal(dst, plain []byte) []byte {
	var nonce [12]byte
	copy(nonce[:], a.encIV[:])
	v := binary.BigEndian.Uint64(nonce[4:12]) ^ a.encSeq
	binary.BigEndian.PutUint64(nonce[4:12], v)
	a.encSeq++
	return a.enc.Seal(dst[:0], nonce[:], plain, nil)
}

func (a *muxAead) open(ct []byte) ([]byte, error) {
	var nonce [12]byte
	copy(nonce[:], a.decIV[:])
	v := binary.BigEndian.Uint64(nonce[4:12]) ^ a.decSeq
	binary.BigEndian.PutUint64(nonce[4:12], v)
	a.decSeq++
	return a.dec.Open(ct[:0], nonce[:], ct, nil)
}

func aeadPsk(password string, pin []byte) []byte {
	h := sha256.New()
	h.Write([]byte(password))
	h.Write(pin)
	return h.Sum(nil)
}

func hmacSha256(key []byte, parts ...[]byte) []byte {
	m := hmac.New(sha256.New, key)
	for _, p := range parts {
		m.Write(p)
	}
	return m.Sum(nil)
}

func deriveMuxAead(psk, shared []byte, wsKey string, tsBytes []byte, isClient bool) (*muxAead, error) {
	prk := hmacSha256(psk, shared, []byte(wsKey), tsBytes)
	c2sKey := hmacSha256(prk, []byte("c2s-key"))
	c2sIV := hmacSha256(prk, []byte("c2s-iv"))[:12]
	s2cKey := hmacSha256(prk, []byte("s2c-key"))
	s2cIV := hmacSha256(prk, []byte("s2c-iv"))[:12]
	c2sBlk, err := aes.NewCipher(c2sKey)
	if err != nil {
		return nil, err
	}
	c2sGcm, err := cipher.NewGCM(c2sBlk)
	if err != nil {
		return nil, err
	}
	s2cBlk, err := aes.NewCipher(s2cKey)
	if err != nil {
		return nil, err
	}
	s2cGcm, err := cipher.NewGCM(s2cBlk)
	if err != nil {
		return nil, err
	}
	a := &muxAead{}
	if isClient {
		a.enc, a.dec = c2sGcm, s2cGcm
		copy(a.encIV[:], c2sIV)
		copy(a.decIV[:], s2cIV)
	} else {
		a.enc, a.dec = s2cGcm, c2sGcm
		copy(a.encIV[:], s2cIV)
		copy(a.decIV[:], c2sIV)
	}
	return a, nil
}

func extractCookieValue(header, name string) string {
	prefix := name + "="
	for _, part := range strings.Split(header, ";") {
		p := strings.TrimSpace(part)
		if strings.HasPrefix(p, prefix) {
			return strings.TrimSpace(p[len(prefix):])
		}
	}
	return ""
}

func wsAcceptKey(key string) string {
	h := sha1.Sum([]byte(strings.TrimSpace(key) + wsGUID))
	return base64.StdEncoding.EncodeToString(h[:])
}

type fastRng struct {
	state uint64
}

func newFastRng() fastRng {
	var b [8]byte
	rand.Read(b[:])
	s := binary.LittleEndian.Uint64(b[:])
	if s == 0 {
		s = uint64(time.Now().UnixNano()) | 1
	}
	return fastRng{state: s}
}

func (r *fastRng) nextU64() uint64 {
	x := r.state
	x ^= x << 13
	x ^= x >> 7
	x ^= x << 17
	r.state = x
	return x
}

func (r *fastRng) byteIn(minV, maxV int) byte {
	return byte(minV + int(r.nextU64()%uint64(maxV-minV+1)))
}

func (r *fastRng) fill(p []byte) {
	i := 0
	for i+8 <= len(p) {
		binary.LittleEndian.PutUint64(p[i:], r.nextU64())
		i += 8
	}
	if i < len(p) {
		v := r.nextU64()
		for i < len(p) {
			p[i] = byte(v)
			v >>= 8
			i++
		}
	}
}

func muxPadLen(rng *fastRng, ftype byte, dataLen int, frameNum uint32) byte {
	switch ftype {
	case muxOpen, muxOpenOK, muxPing, muxPong:
		return rng.byteIn(32, 160)
	case muxData:
		if frameNum <= 4 || dataLen < 1024 {
			return rng.byteIn(40, 220)
		}
		return 0
	default:
		return rng.byteIn(8, 48)
	}
}

func wsWriteFrameFast(w *bufio.Writer, rng *fastRng, opcode byte, payload []byte, mask bool, scratch *[]byte) error {
	plen := len(payload)
	hdrLen := 2
	if plen >= 126 && plen <= 65535 {
		hdrLen += 2
	} else if plen > 65535 {
		hdrLen += 8
	}
	if mask {
		hdrLen += 4
	}
	need := hdrLen + plen
	if cap(*scratch) < need {
		*scratch = make([]byte, need)
	}
	frame := (*scratch)[:need]
	frame[0] = 0x80 | (opcode & 0x0F)
	pos := 2
	if plen < 126 {
		frame[1] = byte(plen)
	} else if plen <= 65535 {
		frame[1] = 126
		binary.BigEndian.PutUint16(frame[2:4], uint16(plen))
		pos = 4
	} else {
		frame[1] = 127
		binary.BigEndian.PutUint64(frame[2:10], uint64(plen))
		pos = 10
	}
	if mask {
		frame[1] |= 0x80
		m64 := rng.nextU64()
		var mk [4]byte
		binary.LittleEndian.PutUint32(mk[:], uint32(m64))
		copy(frame[pos:pos+4], mk[:])
		pos += 4
		dst := frame[pos:]
		m32 := binary.LittleEndian.Uint32(mk[:])
		m64Rep := uint64(m32) | (uint64(m32) << 32)
		i := 0
		for i+8 <= plen {
			v := binary.LittleEndian.Uint64(payload[i:]) ^ m64Rep
			binary.LittleEndian.PutUint64(dst[i:], v)
			i += 8
		}
		for ; i < plen; i++ {
			dst[i] = payload[i] ^ mk[i&3]
		}
	} else {
		copy(frame[pos:], payload)
	}
	_, err := w.Write(frame)
	return err
}

func wsReadBinary(r *bufio.Reader, onPing func([]byte)) ([]byte, error) {
	for {
		var h2 [2]byte
		if _, err := io.ReadFull(r, h2[:]); err != nil {
			return nil, err
		}
		opcode := h2[0] & 0x0F
		masked := (h2[1] & 0x80) != 0
		plen := uint64(h2[1] & 0x7F)
		if plen == 126 {
			var b2 [2]byte
			if _, err := io.ReadFull(r, b2[:]); err != nil {
				return nil, err
			}
			plen = uint64(binary.BigEndian.Uint16(b2[:]))
		} else if plen == 127 {
			var b8 [8]byte
			if _, err := io.ReadFull(r, b8[:]); err != nil {
				return nil, err
			}
			plen = binary.BigEndian.Uint64(b8[:])
		}
		if plen > muxMaxFrame {
			return nil, fmt.Errorf("ws frame too large: %d", plen)
		}
		var mk [4]byte
		if masked {
			if _, err := io.ReadFull(r, mk[:]); err != nil {
				return nil, err
			}
		}
		payload := make([]byte, int(plen))
		if plen > 0 {
			if _, err := io.ReadFull(r, payload); err != nil {
				return nil, err
			}
			if masked {
				m32 := binary.LittleEndian.Uint32(mk[:])
				m64Rep := uint64(m32) | (uint64(m32) << 32)
				i := 0
				for i+8 <= len(payload) {
					v := binary.LittleEndian.Uint64(payload[i:]) ^ m64Rep
					binary.LittleEndian.PutUint64(payload[i:], v)
					i += 8
				}
				for ; i < len(payload); i++ {
					payload[i] ^= mk[i&3]
				}
			}
		}
		switch opcode {
		case 0x08:
			return nil, io.EOF
		case 0x09:
			if onPing != nil {
				onPing(payload)
			}
		case 0x0A:
			continue
		case 0x02:
			return payload, nil
		default:
			continue
		}
	}
}

type muxAddr string

func (a muxAddr) Network() string { return "tcp" }
func (a muxAddr) String() string  { return string(a) }

type muxOutItem struct {
	wsOpcode byte
	ftype    byte
	id       uint32
	data     []byte
	frameNum uint32
}

type muxStream struct {
	id         uint32
	sess       *muxSession
	openCh     chan bool
	recvMu     sync.Mutex
	recvCond   *sync.Cond
	recvBuf    [][]byte
	recvEOF    bool
	recvClosed bool
	deadline   time.Time
	consumed   uint32
	sendMu     sync.Mutex
	sendCond   *sync.Cond
	sendWin    int64
	sendClosed bool
	frameCount uint32
	closed     atomic.Bool
}

func newMuxStream(sess *muxSession, id uint32) *muxStream {
	s := &muxStream{
		id:      id,
		sess:    sess,
		openCh:  make(chan bool, 1),
		sendWin: muxInitWin,
	}
	s.recvCond = sync.NewCond(&s.recvMu)
	s.sendCond = sync.NewCond(&s.sendMu)
	return s
}

func (s *muxStream) pushData(data []byte) {
	s.recvMu.Lock()
	if !s.recvClosed {
		s.recvBuf = append(s.recvBuf, data)
		s.recvCond.Broadcast()
	}
	s.recvMu.Unlock()
}

func (s *muxStream) markRemoteFin() {
	s.recvMu.Lock()
	s.recvEOF = true
	s.recvCond.Broadcast()
	s.recvMu.Unlock()
}

func (s *muxStream) forceClose() {
	s.closed.Store(true)
	select {
	case s.openCh <- false:
	default:
	}
	s.recvMu.Lock()
	s.recvClosed = true
	s.recvBuf = nil
	s.recvCond.Broadcast()
	s.recvMu.Unlock()
	s.sendMu.Lock()
	s.sendClosed = true
	s.sendCond.Broadcast()
	s.sendMu.Unlock()
}

func (s *muxStream) addWindow(delta uint32) {
	s.sendMu.Lock()
	s.sendWin += int64(delta)
	s.sendCond.Broadcast()
	s.sendMu.Unlock()
}

func (s *muxStream) Read(p []byte) (int, error) {
	s.recvMu.Lock()
	for len(s.recvBuf) == 0 && !s.recvEOF && !s.recvClosed {
		if !s.deadline.IsZero() {
			rem := time.Until(s.deadline)
			if rem <= 0 {
				s.recvMu.Unlock()
				return 0, os.ErrDeadlineExceeded
			}
			timer := time.AfterFunc(rem, func() {
				s.recvMu.Lock()
				s.recvCond.Broadcast()
				s.recvMu.Unlock()
			})
			s.recvCond.Wait()
			timer.Stop()
		} else {
			s.recvCond.Wait()
		}
	}
	if len(s.recvBuf) == 0 {
		s.recvMu.Unlock()
		return 0, io.EOF
	}
	front := s.recvBuf[0]
	n := copy(p, front)
	if n == len(front) {
		s.recvBuf = s.recvBuf[1:]
	} else {
		s.recvBuf[0] = front[n:]
	}
	s.consumed += uint32(n)
	var credit uint32
	if s.consumed >= muxWindowBatch {
		credit = s.consumed
		s.consumed = 0
	}
	s.recvMu.Unlock()
	if credit > 0 && !s.closed.Load() {
		wb := make([]byte, 4)
		binary.BigEndian.PutUint32(wb, credit)
		_ = s.sess.sendFrame(muxWindow, s.id, wb, 0)
	}
	return n, nil
}

func (s *muxStream) Write(p []byte) (int, error) {
	written := 0
	for len(p) > 0 {
		s.sendMu.Lock()
		for s.sendWin <= 0 && !s.sendClosed && !s.sess.closed.Load() {
			s.sendCond.Wait()
		}
		if s.sendClosed || s.sess.closed.Load() {
			s.sendMu.Unlock()
			return written, io.ErrClosedPipe
		}
		n := len(p)
		if n > muxMaxChunk {
			n = muxMaxChunk
		}
		if int64(n) > s.sendWin {
			n = int(s.sendWin)
		}
		s.sendWin -= int64(n)
		s.frameCount++
		fnum := s.frameCount
		s.sendMu.Unlock()

		cp := make([]byte, n)
		copy(cp, p[:n])
		if err := s.sess.sendFrame(muxData, s.id, cp, fnum); err != nil {
			return written, err
		}
		written += n
		p = p[n:]
	}
	return written, nil
}

func (s *muxStream) CloseWrite() error {
	s.sendMu.Lock()
	if s.sendClosed {
		s.sendMu.Unlock()
		return nil
	}
	s.sendClosed = true
	s.sendCond.Broadcast()
	s.sendMu.Unlock()
	return s.sess.sendFrame(muxFin, s.id, nil, 0)
}

func (s *muxStream) Close() error {
	if s.closed.Swap(true) {
		return nil
	}
	s.sess.removeStream(s.id)
	s.forceClose()
	_ = s.sess.sendFrame(muxClose, s.id, nil, 0)
	return nil
}

func (s *muxStream) LocalAddr() net.Addr  { return muxAddr("relay-mux") }
func (s *muxStream) RemoteAddr() net.Addr { return muxAddr("relay-mux") }
func (s *muxStream) SetDeadline(t time.Time) error {
	return s.SetReadDeadline(t)
}
func (s *muxStream) SetReadDeadline(t time.Time) error {
	s.recvMu.Lock()
	s.deadline = t
	s.recvCond.Broadcast()
	s.recvMu.Unlock()
	return nil
}
func (s *muxStream) SetWriteDeadline(t time.Time) error { return nil }

type muxSession struct {
	conn          net.Conn
	br            *bufio.Reader
	bw            *bufio.Writer
	aead          *muxAead
	isClient      bool
	highCh        chan muxOutItem
	bulkCh        chan muxOutItem
	doneCh        chan struct{}
	mu            sync.Mutex
	streams       map[uint32]*muxStream
	nextID        atomic.Uint32
	activeStreams atomic.Int32
	recentBytes   atomic.Int64
	lastActivity  atomic.Int64
	lastRecv      atomic.Int64
	closed        atomic.Bool
}

func newMuxSession(conn net.Conn, br *bufio.Reader, isClient bool, aead *muxAead) *muxSession {
	now := time.Now().UnixNano()
	s := &muxSession{
		conn:     conn,
		br:       br,
		bw:       bufio.NewWriterSize(conn, 64*1024),
		aead:     aead,
		isClient: isClient,
		highCh:   make(chan muxOutItem, 256),
		bulkCh:   make(chan muxOutItem, 64),
		doneCh:   make(chan struct{}),
		streams:  make(map[uint32]*muxStream),
	}
	s.lastRecv.Store(now)
	s.lastActivity.Store(now)
	go s.writeLoop()
	return s
}

func (m *muxSession) loadScore() int64 {
	active := int64(m.activeStreams.Load())
	if active == 0 {
		return 0
	}
	// Decay bulk penalty when lane was quiet for >500ms so interactive traffic spreads smoothly.
	bytes := m.recentBytes.Load()
	if time.Now().UnixNano()-m.lastActivity.Load() > int64(500*time.Millisecond) {
		m.recentBytes.Store(0)
		bytes = 0
	}
	bulkPenalty := bytes / (128 * 1024)
	if bulkPenalty > 64 {
		bulkPenalty = 64
	}
	return active*4 + bulkPenalty + int64(len(m.bulkCh))*2
}

func (m *muxSession) writeLoop() {
	rng := newFastRng()
	var payloadBuf []byte
	var encBuf []byte
	var frameBuf []byte
	writeOne := func(item muxOutItem) error {
		if item.wsOpcode != 0x02 {
			return wsWriteFrameFast(m.bw, &rng, item.wsOpcode, item.data, m.isClient, &frameBuf)
		}
		padLen := muxPadLen(&rng, item.ftype, len(item.data), item.frameNum)
		need := 10 + len(item.data) + int(padLen)
		if cap(payloadBuf) < need {
			payloadBuf = make([]byte, need)
		}
		buf := payloadBuf[:need]
		buf[0] = item.ftype
		binary.BigEndian.PutUint32(buf[1:5], item.id)
		binary.BigEndian.PutUint32(buf[5:9], uint32(len(item.data)))
		buf[9] = padLen
		if len(item.data) > 0 {
			copy(buf[10:], item.data)
		}
		if padLen > 0 {
			rng.fill(buf[10+len(item.data):])
		}
		wire := buf
		if m.aead != nil {
			encBuf = m.aead.seal(encBuf, buf)
			wire = encBuf
		}
		return wsWriteFrameFast(m.bw, &rng, 0x02, wire, m.isClient, &frameBuf)
	}

	batch := 0
	for {
		var item muxOutItem
		// Always prioritize highCh (control frames, WINDOW credits, small interactive packets).
		select {
		case item = <-m.highCh:
		default:
			select {
			case item = <-m.highCh:
			case item = <-m.bulkCh:
			case <-m.doneCh:
				return
			}
		}
		if err := writeOne(item); err != nil {
			m.closeAll()
			return
		}
		batch++
		if batch >= 4 || (len(m.highCh) == 0 && len(m.bulkCh) == 0) {
			if err := m.bw.Flush(); err != nil {
				m.closeAll()
				return
			}
			batch = 0
		}
	}
}

func (m *muxSession) sendFrame(ftype byte, id uint32, data []byte, frameNum uint32) error {
	if m.closed.Load() {
		return io.ErrClosedPipe
	}
	item := muxOutItem{wsOpcode: 0x02, ftype: ftype, id: id, data: data, frameNum: frameNum}
	// Only out-of-band control frames (no byte-order dependency with stream data)
	// bypass dataCh; all muxData and muxFin frames stay strictly ordered in dataCh.
	isControl := ftype == muxOpen || ftype == muxOpenOK || ftype == muxWindow || ftype == muxPing || ftype == muxPong || ftype == muxClose
	if ftype == muxData && len(data) > 0 {
		m.recentBytes.Add(int64(len(data)))
		m.lastActivity.Store(time.Now().UnixNano())
	}
	if !isControl {
		select {
		case m.bulkCh <- item:
			return nil
		case <-m.doneCh:
			return io.ErrClosedPipe
		}
	}
	select {
	case m.highCh <- item:
		return nil
	case <-m.doneCh:
		return io.ErrClosedPipe
	}
}

func (m *muxSession) sendWsPong(data []byte) {
	if m.closed.Load() {
		return
	}
	cp := make([]byte, len(data))
	copy(cp, data)
	select {
	case m.highCh <- muxOutItem{wsOpcode: 0x0A, data: cp}:
	case <-m.doneCh:
	}
}

func (m *muxSession) removeStream(id uint32) {
	m.mu.Lock()
	if _, ok := m.streams[id]; ok {
		delete(m.streams, id)
		m.activeStreams.Add(-1)
	}
	m.mu.Unlock()
}

func (m *muxSession) closeAll() {
	if m.closed.Swap(true) {
		return
	}
	close(m.doneCh)
	m.conn.Close()
	m.mu.Lock()
	all := make([]*muxStream, 0, len(m.streams))
	for _, st := range m.streams {
		all = append(all, st)
	}
	m.streams = make(map[uint32]*muxStream)
	m.activeStreams.Store(0)
	m.mu.Unlock()
	for _, st := range all {
		st.forceClose()
	}
}

func (m *muxSession) openStream(dst string) (*muxStream, error) {
	if m.closed.Load() {
		return nil, io.ErrClosedPipe
	}
	id := m.nextID.Add(1)
	st := newMuxStream(m, id)
	m.mu.Lock()
	if m.closed.Load() {
		m.mu.Unlock()
		return nil, io.ErrClosedPipe
	}
	m.streams[id] = st
	m.activeStreams.Add(1)
	m.mu.Unlock()

	if err := m.sendFrame(muxOpen, id, []byte(dst), 0); err != nil {
		m.removeStream(id)
		st.forceClose()
		return nil, err
	}
	timer := time.NewTimer(12 * time.Second)
	defer timer.Stop()
	select {
	case ok := <-st.openCh:
		if ok {
			return st, nil
		}
		m.removeStream(id)
		st.forceClose()
		return nil, fmt.Errorf("remote open failed")
	case <-timer.C:
		m.removeStream(id)
		st.forceClose()
		_ = m.sendFrame(muxClose, id, nil, 0)
		return nil, os.ErrDeadlineExceeded
	}
}

func (m *muxSession) readLoop() {
	defer m.closeAll()
	for {
		raw, err := wsReadBinary(m.br, m.sendWsPong)
		if err != nil {
			return
		}
		if m.aead != nil {
			raw, err = m.aead.open(raw)
			if err != nil {
				return
			}
		}
		now := time.Now().UnixNano()
		m.lastRecv.Store(now)
		if len(raw) < 10 {
			return
		}
		ftype := raw[0]
		id := binary.BigEndian.Uint32(raw[1:5])
		dlen := int(binary.BigEndian.Uint32(raw[5:9]))
		plen := int(raw[9])
		if dlen < 0 || 10+dlen+plen > len(raw) {
			return
		}
		data := raw[10 : 10+dlen]

		switch ftype {
		case muxPing:
			_ = m.sendFrame(muxPong, 0, nil, 0)
		case muxPong:
		case muxOpen:
			if m.isClient {
				continue
			}
			dst := string(data)
			st := newMuxStream(m, id)
			m.mu.Lock()
			if m.closed.Load() {
				m.mu.Unlock()
				return
			}
			m.streams[id] = st
			m.activeStreams.Add(1)
			m.mu.Unlock()
			go serveMuxTarget(m, st, dst)
		case muxOpenOK:
			m.mu.Lock()
			st := m.streams[id]
			m.mu.Unlock()
			if st != nil {
				select {
				case st.openCh <- true:
				default:
				}
			}
		case muxData:
			if dlen > 0 {
				m.recentBytes.Add(int64(dlen))
				m.lastActivity.Store(now)
			}
			m.mu.Lock()
			st := m.streams[id]
			m.mu.Unlock()
			if st != nil {
				st.pushData(data)
			}
		case muxFin:
			m.mu.Lock()
			st := m.streams[id]
			m.mu.Unlock()
			if st != nil {
				st.markRemoteFin()
			}
		case muxClose:
			m.mu.Lock()
			st := m.streams[id]
			if st != nil {
				delete(m.streams, id)
				m.activeStreams.Add(-1)
			}
			m.mu.Unlock()
			if st != nil {
				st.forceClose()
			}
		case muxWindow:
			if len(data) >= 4 {
				delta := binary.BigEndian.Uint32(data[:4])
				m.mu.Lock()
				st := m.streams[id]
				m.mu.Unlock()
				if st != nil {
					st.addWindow(delta)
				}
			}
		}
	}
}

func (m *muxSession) keepaliveLoop() {
	ticker := time.NewTicker(20 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-m.doneCh:
			return
		case <-ticker.C:
		}
		if m.closed.Load() {
			return
		}
		sentAt := time.Now().UnixNano()
		if err := m.sendFrame(muxPing, 0, nil, 0); err != nil {
			return
		}
		t := time.NewTimer(8 * time.Second)
		select {
		case <-m.doneCh:
			t.Stop()
			return
		case <-t.C:
		}
		if !m.closed.Load() && m.lastRecv.Load() < sentAt {
			diagLog("wss-mux keepalive timeout; closing stale lane")
			m.closeAll()
			return
		}
	}
}

func serveMuxTarget(m *muxSession, st *muxStream, dst string) {
	defer func() {
		m.removeStream(st.id)
		st.forceClose()
	}()
	host, portStr, err := net.SplitHostPort(dst)
	if err != nil {
		_ = m.sendFrame(muxClose, st.id, nil, 0)
		return
	}
	port, err := strconv.Atoi(portStr)
	if err != nil || port < 1 || port > 65535 || len(host) == 0 || len(host) > 253 {
		_ = m.sendFrame(muxClose, st.id, nil, 0)
		return
	}
	target, _ := dial(host, port)
	if target == nil {
		_ = m.sendFrame(muxClose, st.id, nil, 0)
		return
	}
	defer target.Close()
	tuneTCP(target)
	if err := m.sendFrame(muxOpenOK, st.id, nil, 0); err != nil {
		return
	}
	var clientHalfClosed atomic.Bool
	go func() {
		relayStream(target, st, nil, nil)
		if w, ok := target.(interface{ CloseWrite() error }); ok {
			w.CloseWrite()
		}
		clientHalfClosed.Store(true)
		target.SetReadDeadline(time.Now().Add(60 * time.Second))
	}()
	relayStream(st, target, target, &clientHalfClosed)
	_ = st.CloseWrite()
}

var (
	muxClientMu          sync.Mutex
	muxLanes             []*muxSession
	muxDialWait          chan struct{}
	muxLaneFilling       atomic.Int32
	muxUnsupported       atomic.Bool
	plainAeadUnsupported atomic.Bool
)

func dialPlainAeadOnce(p upstream, hostHdr string, splitFirst bool) (*muxSession, int, error) {
	t0 := time.Now()
	c, err := net.DialTimeout("tcp", net.JoinHostPort(p.Server, strconv.Itoa(p.Port)), 3000*time.Millisecond)
	if err != nil {
		return nil, 0, err
	}
	tuneTCP(c)
	c.SetDeadline(time.Now().Add(3500 * time.Millisecond))

	var keyBytes [16]byte
	rand.Read(keyBytes[:])
	wsKey := base64.StdEncoding.EncodeToString(keyBytes[:])

	cPriv, err := ecdh.P256().GenerateKey(rand.Reader)
	if err != nil {
		c.Close()
		return nil, 0, err
	}
	clientPub := cPriv.PublicKey().Bytes()
	var tsBytes [8]byte
	binary.BigEndian.PutUint64(tsBytes[:], uint64(time.Now().Unix()))
	psk := aeadPsk(p.Password, pinnedSHA256)
	clientMac := hmacSha256(psk, []byte("relay-aead-v1-c2s"), []byte(wsKey), tsBytes[:], clientPub)
	sidRaw := make([]byte, 0, 8+65+32)
	sidRaw = append(sidRaw, tsBytes[:]...)
	sidRaw = append(sidRaw, clientPub...)
	sidRaw = append(sidRaw, clientMac...)
	sid := base64.RawURLEncoding.EncodeToString(sidRaw)

	var req strings.Builder
	req.WriteString("GET /ws HTTP/1.1\r\n")
	req.WriteString("Host: " + hostHdr + "\r\n")
	req.WriteString("Upgrade: websocket\r\n")
	req.WriteString("Connection: Upgrade\r\n")
	req.WriteString("Sec-WebSocket-Key: " + wsKey + "\r\n")
	req.WriteString("Sec-WebSocket-Version: 13\r\n")
	req.WriteString("Cookie: _sid=" + sid + "\r\n")
	req.WriteString("User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36\r\n\r\n")
	reqBytes := []byte(req.String())
	if splitFirst && len(reqBytes) > 4 {
		if _, err := c.Write(reqBytes[:1]); err != nil {
			c.Close()
			return nil, 0, err
		}
		time.Sleep(60 * time.Millisecond)
		if _, err := c.Write(reqBytes[1:]); err != nil {
			c.Close()
			return nil, 0, err
		}
	} else {
		if _, err := c.Write(reqBytes); err != nil {
			c.Close()
			return nil, 0, err
		}
	}

	br := bufio.NewReaderSize(c, 64*1024)
	res, err := http.ReadResponse(br, nil)
	if err != nil {
		c.Close()
		return nil, 0, err
	}
	if res.StatusCode != 101 {
		c.Close()
		return nil, res.StatusCode, fmt.Errorf("ws-aead status %d", res.StatusCode)
	}
	if strings.TrimSpace(res.Header.Get("Sec-WebSocket-Accept")) != wsAcceptKey(wsKey) {
		c.Close()
		return nil, 101, fmt.Errorf("ws-aead accept mismatch")
	}
	respSid := extractCookieValue(res.Header.Get("Set-Cookie"), "_sid")
	respRaw, err := base64.RawURLEncoding.DecodeString(strings.TrimRight(respSid, "="))
	if err != nil || len(respRaw) != 97 {
		c.Close()
		return nil, 101, fmt.Errorf("ws-aead bad server sid")
	}
	serverPub := respRaw[:65]
	serverMac := respRaw[65:97]
	wantMac := hmacSha256(psk, []byte("relay-aead-v1-s2c"), []byte(wsKey), tsBytes[:], clientPub, serverPub)
	if subtle.ConstantTimeCompare(serverMac, wantMac) != 1 {
		c.Close()
		return nil, 101, fmt.Errorf("ws-aead server auth mismatch")
	}
	sPub, err := ecdh.P256().NewPublicKey(serverPub)
	if err != nil {
		c.Close()
		return nil, 101, err
	}
	shared, err := cPriv.ECDH(sPub)
	if err != nil {
		c.Close()
		return nil, 101, err
	}
	aead, err := deriveMuxAead(psk, shared, wsKey, tsBytes[:], true)
	if err != nil {
		c.Close()
		return nil, 101, err
	}
	c.SetDeadline(time.Time{})
	sess := newMuxSession(c, br, true, aead)
	go sess.readLoop()
	go sess.keepaliveLoop()
	_ = t0
	return sess, 101, nil
}

func dialPlainAeadMux(p upstream) (*muxSession, int64) {
	if len(pinnedSHA256) != 32 || len(p.Password) == 0 || plainAeadUnsupported.Load() || os.Getenv("RELAY_NO_AEAD") != "" {
		return nil, 0
	}
	t0 := time.Now()
	attempts := []struct {
		host  string
		split bool
	}{
		{"sprinthost.ru", false},
		{"beget.com", true},
	}
	for _, a := range attempts {
		sess, code, err := dialPlainAeadOnce(p, a.host, a.split)
		if err == nil {
			return sess, time.Since(t0).Milliseconds()
		}
		if code == 400 || code == 404 || code == 405 || code == 501 || code == 502 {
			plainAeadUnsupported.Store(true)
			diagLog("ws-aead returned %d; falling back to TLS", code)
			return nil, 0
		}
		diagLog("ws-aead (%s split=%v) failed: %v", a.host, a.split, err)
	}
	return nil, 0
}

func upgradeClientMux(c net.Conn, p upstream, sniHost string) (*muxSession, int, error) {
	c.SetDeadline(time.Now().Add(5 * time.Second))
	var keyBytes [16]byte
	rand.Read(keyBytes[:])
	wsKey := base64.StdEncoding.EncodeToString(keyBytes[:])
	hostHdr := sniHost
	if hostHdr == "" {
		hostHdr = p.Server
	}
	var req strings.Builder
	req.WriteString("GET /ws HTTP/1.1\r\n")
	req.WriteString("Host: " + hostHdr + "\r\n")
	req.WriteString("Upgrade: websocket\r\n")
	req.WriteString("Connection: Upgrade\r\n")
	req.WriteString("Sec-WebSocket-Key: " + wsKey + "\r\n")
	req.WriteString("Sec-WebSocket-Version: 13\r\n")
	if p.Username != "" {
		req.WriteString("Authorization: " + auth() + "\r\n")
	}
	req.WriteString("User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36\r\n\r\n")
	if _, err := io.WriteString(c, req.String()); err != nil {
		return nil, 0, err
	}
	br := bufio.NewReaderSize(c, 64*1024)
	res, err := http.ReadResponse(br, nil)
	if err != nil {
		return nil, 0, err
	}
	if res.StatusCode != 101 {
		return nil, res.StatusCode, fmt.Errorf("ws upgrade status %d", res.StatusCode)
	}
	if strings.TrimSpace(res.Header.Get("Sec-WebSocket-Accept")) != wsAcceptKey(wsKey) {
		return nil, res.StatusCode, fmt.Errorf("ws accept mismatch")
	}
	c.SetDeadline(time.Time{})
	sess := newMuxSession(c, br, true, nil)
	go sess.readLoop()
	go sess.keepaliveLoop()
	return sess, 101, nil
}

func dialOneMuxLane(p upstream, canCoverSNI bool) (*muxSession, int) {
	// Primary: Zero-TLS-ClientHello encrypted WebSocket (WS-AEAD-MUX: P-256 ECDH + AES-256-GCM).
	// Completely invisible to TSPU TLS-ClientHello reassembly/SNI blocks on Beeline & mobile LTE.
	if sess, ms := dialPlainAeadMux(p); sess != nil {
		tierLocked.Store(true)
		_ = ms
		return sess, -2
	}
	var c net.Conn
	winIdx := -1
	if tierLocked.Load() {
		pref := int(preferredTier.Load())
		if pref >= 0 && pref < len(allTiers) && (!allTiers[pref].requirePin || canCoverSNI) {
			var err error
			c, winIdx, err = dialHedgedTLS(p, pref, canCoverSNI)
			if err != nil {
				diagLog("mux hedged %s failed (%v); running discovery", allTiers[pref].name, err)
				tierLocked.Store(false)
				c = nil
			}
		}
	}
	if c == nil {
		c, winIdx = dialDiscoveryTLS(p, canCoverSNI)
		if c == nil {
			return nil, -1
		}
	}
	sniHost := ""
	if winIdx >= 0 && winIdx < len(allTiers) && canCoverSNI {
		sniHost = allTiers[winIdx].coverSNI
	}
	sess, code, err := upgradeClientMux(c, p, sniHost)
	if err != nil {
		c.Close()
		if code == 400 || code == 404 || code == 405 || code == 501 || code == 502 {
			muxUnsupported.Store(true)
			diagLog("server returned %d for /ws; falling back to classic CONNECT", code)
		} else {
			diagLog("wss-mux upgrade failed: %v", err)
		}
		return nil, -1
	}
	return sess, winIdx
}

func pickLiveMuxLaneLocked() *muxSession {
	n := 0
	var best *muxSession
	var bestScore int64 = 1<<62 - 1
	for _, s := range muxLanes {
		if s == nil || s.closed.Load() {
			continue
		}
		muxLanes[n] = s
		n++
		sc := s.loadScore()
		if best == nil || sc < bestScore {
			best = s
			bestScore = sc
		}
	}
	muxLanes = muxLanes[:n]
	return best
}

func scheduleMuxLaneWarm(p upstream, canCoverSNI bool) {
	if muxUnsupported.Load() || !tierLocked.Load() {
		return
	}
	if muxLaneFilling.Add(1) > 1 {
		muxLaneFilling.Add(-1)
		return
	}
	go func() {
		defer muxLaneFilling.Add(-1)
		muxClientMu.Lock()
		pickLiveMuxLaneLocked()
		have := len(muxLanes)
		muxClientMu.Unlock()
		if have >= muxPoolSize {
			return
		}
		// Gently stagger additional lanes to avoid TLS handshake bursts on mobile carriers.
		if have >= 2 {
			time.Sleep(250 * time.Millisecond)
		}
		sess, winIdx := dialOneMuxLane(p, canCoverSNI)
		if sess == nil {
			return
		}
		muxClientMu.Lock()
		pickLiveMuxLaneLocked()
		if len(muxLanes) < muxPoolSize {
			muxLanes = append(muxLanes, sess)
			cnt := len(muxLanes)
			muxClientMu.Unlock()
			if winIdx == -2 {
				diagLog("ws-aead-mux lane %d/%d ready", cnt, muxPoolSize)
			} else if winIdx >= 0 && winIdx < len(allTiers) {
				diagLog("wss-mux lane %d/%d ready via %s", cnt, muxPoolSize, allTiers[winIdx].name)
			}
			if cnt < 3 {
				go func() {
					time.Sleep(300 * time.Millisecond)
					scheduleMuxLaneWarm(p, canCoverSNI)
				}()
			}
			return
		}
		muxClientMu.Unlock()
		sess.closeAll()
	}()
}

func getClientMux(p upstream, canCoverSNI bool) *muxSession {
	muxClientMu.Lock()
	best := pickLiveMuxLaneLocked()
	liveCount := len(muxLanes)
	if best != nil {
		score := best.loadScore()
		muxClientMu.Unlock()
		if liveCount < muxPoolSize && (liveCount < 2 || score > 0) {
			scheduleMuxLaneWarm(p, canCoverSNI)
		}
		return best
	}
	if muxDialWait != nil {
		w := muxDialWait
		muxClientMu.Unlock()
		<-w
		muxClientMu.Lock()
		s := pickLiveMuxLaneLocked()
		muxClientMu.Unlock()
		return s
	}
	myWait := make(chan struct{})
	muxDialWait = myWait
	muxClientMu.Unlock()

	defer func() {
		muxClientMu.Lock()
		if muxDialWait == myWait {
			muxDialWait = nil
		}
		muxClientMu.Unlock()
		close(myWait)
	}()

	sess, winIdx := dialOneMuxLane(p, canCoverSNI)
	if sess == nil {
		return nil
	}
	if winIdx == -2 {
		diagLog("ws-aead-mux active (zero-TLS P-256+AES-256-GCM)")
	} else if winIdx >= 0 && winIdx < len(allTiers) {
		diagLog("wss-mux active via %s", allTiers[winIdx].name)
	}
	muxClientMu.Lock()
	pickLiveMuxLaneLocked()
	muxLanes = append(muxLanes, sess)
	muxClientMu.Unlock()
	scheduleMuxLaneWarm(p, canCoverSNI)
	return sess
}

func handle(c net.Conn) {
	defer c.Close()
	tuneTCP(c)
	c.SetDeadline(time.Now().Add(25 * time.Second))
	limit := &io.LimitedReader{R: c, N: 65536}
	br := bufio.NewReaderSize(limit, 64*1024)
	prefix, e := br.Peek(1)
	if e != nil {
		return
	}
	isSocks := !cfg.Remote && prefix[0] == 5
	var host string
	var port int
	var req *http.Request
	if isSocks {
		hello, e := readN(br, 2)
		if e != nil {
			return
		}
		methods, e := readN(br, int(hello[1]))
		if e != nil || !strings.ContainsRune(string(methods), 0) {
			return
		}
		c.Write([]byte{5, 0})
		b, e := readN(br, 4)
		if e != nil || b[0] != 5 || b[1] != 1 {
			return
		}
		host, e = addr(br, b[3])
		if e != nil {
			return
		}
		n, e := readN(br, 2)
		if e != nil {
			return
		}
		port = int(n[0])*256 + int(n[1])
	} else {
		req, e = http.ReadRequest(br)
		if e != nil {
			return
		}
		if cfg.Remote {
			wantAuth := []byte(auth())
			if req.Method == "GET" && req.URL.Path == "/ws" && strings.EqualFold(req.Header.Get("Upgrade"), "websocket") {
				gotA := []byte(req.Header.Get("Authorization"))
				gotP := []byte(req.Header.Get("Proxy-Authorization"))
				ok := subtle.ConstantTimeCompare(gotA, wantAuth) == 1 || subtle.ConstantTimeCompare(gotP, wantAuth) == 1
				if !ok {
					fmt.Fprintf(c, "HTTP/1.1 404 Not Found\r\nServer: nginx\r\nContent-Type: text/html\r\nContent-Length: %d\r\nConnection: close\r\n\r\n%s", len(nginx404Body), nginx404Body)
					return
				}
				accept := wsAcceptKey(req.Header.Get("Sec-WebSocket-Key"))
				fmt.Fprintf(c, "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: %s\r\n\r\n", accept)
				limit.N = 1 << 62
				c.SetDeadline(time.Time{})
				sess := newMuxSession(c, br, false, nil)
				sess.readLoop()
				return
			}
			if subtle.ConstantTimeCompare([]byte(req.Header.Get("Proxy-Authorization")), wantAuth) != 1 {
				if req.Method != "CONNECT" {
					fmt.Fprintf(c, "HTTP/1.1 404 Not Found\r\nServer: nginx\r\nContent-Type: text/html\r\nContent-Length: %d\r\nConnection: close\r\n\r\n%s", len(nginx404Body), nginx404Body)
					return
				}
				io.WriteString(c, "HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"Relay\"\r\nContent-Length: 0\r\n\r\n")
				return
			}
		}
		if !cfg.Remote && req.RequestURI == "/proxy.pac" && req.Host == "127.0.0.1:"+strconv.Itoa(cfg.Port) {
			fmt.Fprintf(c, "HTTP/1.1 200 OK\r\nContent-Type: application/x-ns-proxy-autoconfig\r\nCache-Control: no-store\r\nContent-Length: %d\r\n\r\n%s", len(cfg.PAC), cfg.PAC)
			return
		}
		if req.Method != "CONNECT" && req.URL.Scheme != "http" {
			return
		}
		host = req.URL.Hostname()
		port = 80
		if req.URL.Port() != "" {
			port, _ = strconv.Atoi(req.URL.Port())
		}
	}
	limit.N = 1 << 62
	peer, in := dial(host, port)
	if peer == nil {
		if isSocks {
			c.Write([]byte{5, 5, 0, 1, 0, 0, 0, 0, 0, 0})
		} else {
			io.WriteString(c, "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n")
		}
		return
	}
	defer peer.Close()
	c.SetDeadline(time.Time{})
	peer.SetDeadline(time.Time{})
	if isSocks {
		c.Write([]byte{5, 0, 0, 1, 0, 0, 0, 0, 0, 0})
	} else if req.Method == "CONNECT" {
		io.WriteString(c, "HTTP/1.1 200 Connection Established\r\n\r\n")
	} else {
		req.Header.Del("Proxy-Authorization")
		req.Header.Del("Proxy-Connection")
		req.Close = true
		if req.Write(peer) == nil {
			relayStream(c, in, peer, nil)
		}
		return
	}
	var clientHalfClosed atomic.Bool
	go func() {
		relayStream(peer, br, nil, nil)
		if w, ok := peer.(interface{ CloseWrite() error }); ok {
			w.CloseWrite()
		}
		clientHalfClosed.Store(true)
		peer.SetReadDeadline(time.Now().Add(60 * time.Second))
	}()
	relayStream(c, in, peer, &clientHalfClosed)
}
type prefixConn struct {
	net.Conn
	r io.Reader
}

func (p *prefixConn) Read(b []byte) (int, error) {
	return p.r.Read(b)
}

func sendNginx404(c net.Conn) {
	fmt.Fprintf(c, "HTTP/1.1 404 Not Found\r\nServer: nginx\r\nContent-Type: text/html\r\nContent-Length: %d\r\nConnection: close\r\n\r\n%s", len(nginx404Body), nginx404Body)
}

func handlePlainWS(c net.Conn, rawBr *bufio.Reader) {
	defer c.Close()
	c.SetDeadline(time.Now().Add(15 * time.Second))
	limit := &io.LimitedReader{R: rawBr, N: 65536}
	br := bufio.NewReaderSize(limit, 64*1024)
	req, err := http.ReadRequest(br)
	if err != nil {
		return
	}
	if req.Method != "GET" || req.URL.Path != "/ws" || !strings.EqualFold(req.Header.Get("Upgrade"), "websocket") || len(pinnedSHA256) != 32 {
		sendNginx404(c)
		return
	}
	wsKey := strings.TrimSpace(req.Header.Get("Sec-WebSocket-Key"))
	sid := extractCookieValue(req.Header.Get("Cookie"), "_sid")
	sidRaw, err := base64.RawURLEncoding.DecodeString(strings.TrimRight(sid, "="))
	if err != nil || len(sidRaw) != 105 || wsKey == "" {
		sendNginx404(c)
		return
	}
	tsBytes := sidRaw[:8]
	clientPub := sidRaw[8:73]
	clientMac := sidRaw[73:105]
	ts := int64(binary.BigEndian.Uint64(tsBytes))
	diff := time.Now().Unix() - ts
	if diff < -300 || diff > 300 {
		sendNginx404(c)
		return
	}
	psk := aeadPsk(cfg.Proxy.Password, pinnedSHA256)
	wantMac := hmacSha256(psk, []byte("relay-aead-v1-c2s"), []byte(wsKey), tsBytes, clientPub)
	if subtle.ConstantTimeCompare(clientMac, wantMac) != 1 {
		sendNginx404(c)
		return
	}
	cPub, err := ecdh.P256().NewPublicKey(clientPub)
	if err != nil {
		sendNginx404(c)
		return
	}
	sPriv, err := ecdh.P256().GenerateKey(rand.Reader)
	if err != nil {
		return
	}
	serverPub := sPriv.PublicKey().Bytes()
	shared, err := sPriv.ECDH(cPub)
	if err != nil {
		return
	}
	aead, err := deriveMuxAead(psk, shared, wsKey, tsBytes, false)
	if err != nil {
		return
	}
	serverMac := hmacSha256(psk, []byte("relay-aead-v1-s2c"), []byte(wsKey), tsBytes, clientPub, serverPub)
	respRaw := make([]byte, 0, 97)
	respRaw = append(respRaw, serverPub...)
	respRaw = append(respRaw, serverMac...)
	respSid := base64.RawURLEncoding.EncodeToString(respRaw)

	fmt.Fprintf(c, "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: %s\r\nSet-Cookie: _sid=%s; Path=/; HttpOnly\r\n\r\n", wsAcceptKey(wsKey), respSid)
	limit.N = 1 << 62
	c.SetDeadline(time.Time{})
	sess := newMuxSession(c, br, false, aead)
	sess.readLoop()
}

func handleRemoteConn(raw net.Conn, tlsCfg *tls.Config) {
	tuneTCP(raw)
	raw.SetDeadline(time.Now().Add(15 * time.Second))
	br := bufio.NewReaderSize(raw, 64*1024)
	b, err := br.Peek(1)
	if err != nil {
		raw.Close()
		return
	}
	if b[0] == 0x16 {
		tc := tls.Server(&prefixConn{Conn: raw, r: br}, tlsCfg)
		handle(tc)
		return
	}
	handlePlainWS(raw, br)
}

func main() {
	key := "server.key"
	input := os.Stdin
	if dir := os.Getenv("CREDENTIALS_DIRECTORY"); dir != "" && len(os.Args) > 1 && os.Args[1] == "serve" {
		var err error
		key = dir + "/server.key"
		input, err = os.Open(dir + "/config.json")
		check(err)
		defer input.Close()
	}
	check(json.NewDecoder(input).Decode(&cfg))
	initPinnedCert()
	for i := range cfg.Rules {
		cfg.Rules[i].init()
	}
	if len(os.Args) > 1 && os.Args[1] == "test" {
		for _, h := range os.Args[2:] {
			fmt.Println(route(h))
		}
		return
	}
	if cfg.Remote {
		if len(os.Args) < 2 || os.Args[1] != "serve" || len(cfg.Proxy.Password) < 24 {
			os.Exit(1)
		}
		cert, e := tls.LoadX509KeyPair("server.crt", key)
		check(e)
		if len(cert.Certificate) > 0 {
			sum := sha256.Sum256(cert.Certificate[0])
			pinnedSHA256 = sum[:]
		}
		tlsCfg := &tls.Config{Certificates: []tls.Certificate{cert}, MinVersion: tls.VersionTLS12}
		ports := []int{cfg.Port}
		seen := map[int]bool{cfg.Port: true}
		for _, ep := range cfg.ExtraPorts {
			if ep >= 1 && ep <= 65535 && !seen[ep] {
				seen[ep] = true
				ports = append(ports, ep)
			}
		}
		var listeners []net.Listener
		for _, pt := range ports {
			ln, err := net.Listen("tcp", ":"+strconv.Itoa(pt))
			check(err)
			listeners = append(listeners, ln)
		}
		for i := 1; i < len(listeners); i++ {
			go func(ln net.Listener) {
				for {
					c, err := ln.Accept()
					if err != nil {
						return
					}
					go handleRemoteConn(c, tlsCfg)
				}
			}(listeners[i])
		}
		for {
			c, err := listeners[0].Accept()
			if err != nil {
				return
			}
			go handleRemoteConn(c, tlsCfg)
		}
	}
	l, err := net.Listen("tcp", "127.0.0.1:"+strconv.Itoa(cfg.Port))
	check(err)
	for {
		c, e := l.Accept()
		if e != nil {
			return
		}
		go handle(c)
	}
}
