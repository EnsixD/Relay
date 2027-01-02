// Relay serves explicit proxies and optional redirected TCP on Linux.
package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/ed25519"
	"crypto/hkdf"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha1"
	"crypto/sha256"
	"crypto/sha512"
	"crypto/subtle"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"encoding/pem"
	"errors"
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

	utls "github.com/refraction-networking/utls"
	"github.com/xtls/reality"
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
	ExtraPorts           []int  `json:"extra_ports,omitempty"`
	LocalToken           string `json:"local_token,omitempty"`
	Remote               bool
	Proxy                upstream
	Rules                []rule
	Final, Strategy, PAC string
	GameBypass           bool
	GeoProfile           bool
	Transparent          bool
	cachedHTTP           bool // Process mode only. Never accepted from a profile or route update.
}

var cfg options
var clientSessions = tls.NewLRUClientSessionCache(128)
var copyBufPool = sync.Pool{New: func() any { b := make([]byte, muxMaxChunk); return &b }}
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

func initPinnedCert() error {
	pinnedCertDER, pinnedSHA256 = nil, nil
	if cfg.Proxy.Cert != "" {
		block, _ := pem.Decode([]byte(cfg.Proxy.Cert))
		if block == nil || block.Type != "CERTIFICATE" || len(block.Bytes) == 0 {
			return errors.New("invalid certificate")
		}
		if _, err := x509.ParseCertificate(block.Bytes); err != nil {
			return err
		}
		pinnedCertDER = block.Bytes
		sum := sha256.Sum256(block.Bytes)
		pinnedSHA256 = sum[:]
	}
	if cfg.Proxy.Pin != "" {
		b, err := base64.RawURLEncoding.Strict().DecodeString(strings.TrimSuffix(cfg.Proxy.Pin, "="))
		if err != nil || len(b) != sha256.Size {
			return errors.New("invalid certificate pin")
		}
		if pinnedSHA256 != nil && !hmac.Equal(pinnedSHA256, b) {
			return errors.New("certificate pin mismatch")
		}
		pinnedSHA256 = b
	}
	return nil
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

// Managed Windows clients replace immutable rules without dropping open streams.
var updatedRoutes atomic.Pointer[options]
var gameClient = func(net.Conn) bool { return false }
var redirectedTCP func(net.Conn) bool

func routingOptions() *options {
	if r := updatedRoutes.Load(); r != nil {
		return r
	}
	return &cfg
}

func updateRoutes(data []byte) bool {
	var next options
	if json.Unmarshal(data, &next) != nil || next.Port != cfg.Port || !next.GameBypass ||
		(next.Final != "proxy" && next.Final != "direct") || next.PAC == "" {
		return false
	}
	next.prepareRoutes()
	updatedRoutes.Store(&next)
	return true
}

func route(host string) string {
	return routingOptions().route(host)
}

var domainDots = strings.NewReplacer("。", ".", "．", ".", "｡", ".")

func (cfg *options) route(host string) string {
	host = strings.TrimSuffix(domainDots.Replace(strings.ToLower(host)), ".")
	if len(host) > 2 && host[0] == '[' && host[len(host)-1] == ']' && strings.Contains(host, ":") {
		host = host[1 : len(host)-1]
	}
	if isMetaHost(host) {
		return "proxy"
	}
	if !cfg.GameBypass && (host == "api.ipify.org" || host == "checkip.amazonaws.com") {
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
	if cfg.GeoProfile && sharedGeo().direct(host, ips) {
		return "direct"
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

// The server often receives many OPENs for the same host in a single burst.
// Only successful answers live in this process-local, short-lived cache.
// Address filtering is repeated at dial time, including on hits.
type addressEntry struct {
	addrs []netip.Addr
	until time.Time
}

var serverDNS = struct {
	sync.Mutex
	entries map[string]addressEntry
}{entries: make(map[string]addressEntry)}

func serverAddresses(ctx context.Context, host string) ([]netip.Addr, error) {
	if ip, err := netip.ParseAddr(host); err == nil {
		return []netip.Addr{ip.Unmap()}, nil
	}
	host = strings.ToLower(host)
	serverDNS.Lock()
	entry := serverDNS.entries[host]
	serverDNS.Unlock()
	if time.Now().Before(entry.until) {
		return entry.addrs, nil
	}

	var addrs []netip.Addr
	var err error
	// A UDP DNS packet can be lost. Do not spend the whole OPEN budget on
	// the default resolver's multi-second first retry.
	for _, budget := range []time.Duration{650 * time.Millisecond, 1400 * time.Millisecond} {
		lookup, cancel := context.WithTimeout(ctx, budget)
		addrs, err = net.DefaultResolver.LookupNetIP(lookup, "ip", host)
		cancel()
		if err == nil || ctx.Err() != nil {
			break
		}
		var dnsErr *net.DNSError
		if errors.As(err, &dnsErr) && dnsErr.IsNotFound {
			break
		}
	}
	if err != nil || len(addrs) == 0 {
		return nil, err
	}
	serverDNS.Lock()
	if len(serverDNS.entries) >= 1024 {
		for key, value := range serverDNS.entries {
			if time.Now().After(value.until) {
				delete(serverDNS.entries, key)
			}
		}
		if len(serverDNS.entries) >= 1024 {
			for key := range serverDNS.entries {
				delete(serverDNS.entries, key)
				break
			}
		}
	}
	serverDNS.entries[host] = addressEntry{addrs, time.Now().Add(20 * time.Second)}
	serverDNS.Unlock()
	return addrs, nil
}

func dialRealityTarget(ctx context.Context, network, address string) (net.Conn, error) {
	if address != realityDest || network != "tcp" {
		return nil, errors.New("unexpected REALITY destination")
	}
	conn := dialPublic(ctx, realityServerName, 443)
	if conn == nil {
		return nil, errors.New("REALITY destination not reachable")
	}
	return conn, nil
}

// Bound DNS and all candidate addresses by the OPEN deadline.
// Dial validated IP literals only. An unreachable first address must not
// block an entire tab while another address is available.
func dialPublic(parent context.Context, host string, port int) net.Conn {
	ctx, cancel := context.WithTimeout(parent, 3900*time.Millisecond)
	defer cancel()
	addrs, err := serverAddresses(ctx, host)
	if err != nil {
		return nil
	}
	results := make(chan net.Conn)
	count := 0
	for _, addr := range addrs {
		ip := addr.Unmap()
		if !ip.IsGlobalUnicast() || ip.IsPrivate() || ip.IsLoopback() || netip.MustParsePrefix("100.64.0.0/10").Contains(ip) {
			continue
		}
		delay := time.Duration(count) * 175 * time.Millisecond
		count++
		go func() {
			if delay > 0 {
				select {
				case <-ctx.Done():
					return
				case <-time.After(delay):
				}
			}
			conn, _ := (&net.Dialer{}).DialContext(ctx, "tcp", net.JoinHostPort(ip.String(), strconv.Itoa(port)))
			select {
			case results <- conn:
			case <-ctx.Done():
				if conn != nil {
					conn.Close()
				}
			}
		}()
		if count >= 6 {
			break
		}
	}
	for range count {
		select {
		case <-ctx.Done():
			return nil
		case c := <-results:
			if c != nil {
				return c
			}
		}
	}
	return nil
}

func dial(host string, port int, client net.Conn, probe bool) (net.Conn, io.Reader) {
	if len(host) == 0 || len(host) > 253 || port < 1 || port > 65535 || strings.ContainsAny(host, "\r\n\t /@?#%\\") {
		return nil, nil
	}
	if cfg.Remote || cfg.cachedHTTP {
		c := dialPublic(context.Background(), host, port)
		return c, c
	}
	policy := routingOptions()
	action := policy.route(host)
	if policy.GameBypass {
		if probe && (host == "api.ipify.org" || host == "checkip.amazonaws.com") {
			action = "proxy"
		} else if isMetaHost(host) {
			action = "proxy"
		} else if action == "proxy" && client != nil && gameClient(client) {
			action = "direct"
		}
	}
	return dialRoute(host, port, action)
}

func dialRoute(host string, port int, action string) (net.Conn, io.Reader) {
	dst := net.JoinHostPort(host, strconv.Itoa(port))
	switch action {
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

	// Share long-lived authenticated WebSockets across application streams.
	if !muxUnsupported.Load() && os.Getenv("RELAY_NO_MUX") == "" {
		for attempt := 0; attempt < 2; attempt++ {
			sess := getClientMux(p, canCoverSNI)
			if sess == nil {
				break
			}
			st, err := sess.openStream(dst, attempt == 0)
			if err == nil {
				return st, st
			}
			if !sess.closed.Load() && !sess.offline.Load() && !errors.Is(err, errRetryLane) {
				// Target itself refused/timed out while mux session is healthy -> do not retry.
				return nil, nil
			}
		}
		if !muxUnsupported.Load() || usesReality(p) {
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
	muxWindowBatch = 64 * 1024
	muxMaxChunk    = 32 * 1024
	muxMaxFrame    = 131072 + 64
	muxWarmLanes   = 2
	muxPoolSize    = 4
	nginx404Body   = "<html>\r\n<head><title>404 Not Found</title></head>\r\n<body>\r\n<center><h1>404 Not Found</h1></center>\r\n<hr><center>nginx</center>\r\n</body>\r\n</html>\r\n"
)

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
	frame    []byte
	frameNum uint32
}

type muxStream struct {
	id         uint32
	sess       *muxSession
	openCh     chan bool
	recvMu     sync.Mutex
	recvCond   *sync.Cond
	recvBuf    [][]byte
	recvBytes  int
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

func (s *muxStream) pushData(data []byte) bool {
	s.recvMu.Lock()
	defer s.recvMu.Unlock()
	if !s.recvClosed {
		if len(data) == 0 || len(data) > muxMaxChunk || s.recvBytes+len(data) > muxInitWin || s.recvEOF {
			return false
		}
		s.recvBytes += len(data)
		s.recvBuf = append(s.recvBuf, data)
		s.recvCond.Broadcast()
	}
	return true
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
	// A FIN may be followed immediately by CLOSE. The reader still owns
	// the bytes received before FIN, even if it hasn't been scheduled yet.
	if !s.recvEOF {
		s.recvBuf = nil
		s.recvBytes = 0
	}
	s.recvCond.Broadcast()
	s.recvMu.Unlock()
	s.sendMu.Lock()
	s.sendClosed = true
	s.sendCond.Broadcast()
	s.sendMu.Unlock()
}

func (s *muxStream) addWindow(delta uint32) bool {
	s.sendMu.Lock()
	defer s.sendMu.Unlock()
	if delta == 0 || s.sendWin+int64(delta) > muxInitWin {
		return false
	}
	s.sendWin += int64(delta)
	s.sendCond.Broadcast()
	return true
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
	s.recvBytes -= n
	if n == len(front) {
		s.recvBuf[0] = nil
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

		if err := s.sess.sendFrame(muxData, s.id, p[:n], fnum); err != nil {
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
	s.sendMu.Lock()
	sentFin := s.sendClosed
	s.sendMu.Unlock()
	s.recvMu.Lock()
	complete := sentFin && s.recvEOF
	s.recvMu.Unlock()
	s.forceClose()
	if !complete {
		_ = s.sess.sendFrame(muxClose, s.id, nil, 0)
	}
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
	resume        *resumeLane
	offline       atomic.Bool
	probing       atomic.Bool
	lastProbe     atomic.Int64
	suspectUntil  atomic.Int64
	conn          net.Conn
	br            *bufio.Reader
	bw            *bufio.Writer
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
	recvVersion   atomic.Uint64
	closed        atomic.Bool
}

func newMuxSession(conn net.Conn, br *bufio.Reader, isClient bool, sessionID string) *muxSession {
	now := time.Now().UnixNano()
	s := &muxSession{
		isClient: isClient,
		highCh:   make(chan muxOutItem, 256),
		bulkCh:   make(chan muxOutItem, 64),
		doneCh:   make(chan struct{}),
		streams:  make(map[uint32]*muxStream),
	}
	s.lastRecv.Store(now)
	s.lastActivity.Store(now)
	if sessionID != "" {
		s.resume = newResumeLane(s, sessionID)
		s.resume.attach(conn, br)
	} else {
		s.conn, s.br = conn, br
		s.bw = bufio.NewWriterSize(conn, 64<<10)
	}
	go s.writeLoop()
	return s
}

func (m *muxSession) accountTraffic(n int, now int64) {
	// Reset on the next transfer, even if nobody asked for a score while idle.
	if now-m.lastActivity.Swap(now) > int64(time.Second) {
		m.recentBytes.Store(0)
	}
	m.recentBytes.Add(int64(n))
}

func (m *muxSession) loadScore() int64 {
	active := int64(m.activeStreams.Load())
	// A file upload can fill the replay queue after leaving bulkCh. Prefer
	// another socket for fresh page loads until the peer catches up.
	queued := int64(len(m.bulkCh)) * 2
	if m.resume != nil {
		queued += m.resume.outstanding.Load() / (32 << 10)
	}
	if active == 0 {
		return queued
	}
	bytes := m.recentBytes.Load()
	if time.Now().UnixNano()-m.lastActivity.Load() > int64(time.Second) {
		bytes = 0
	}
	bulkPenalty := bytes / (128 * 1024)
	if bulkPenalty > 64 {
		bulkPenalty = 64
	}
	return active*4 + bulkPenalty + queued
}

func (m *muxSession) writeLoop() {
	rng := newFastRng()
	var frameBuf []byte
	writeOne := func(item muxOutItem) error {
		buf := item.frame
		if item.wsOpcode != 0x02 {
			return wsWriteFrameFast(m.bw, &rng, item.wsOpcode, buf, m.isClient, &frameBuf)
		}
		padLen := muxPadLen(&rng, buf[0], len(buf)-10, item.frameNum)
		buf[9] = padLen
		if padLen > 0 {
			end := len(buf)
			buf = append(buf, make([]byte, padLen)...)
			rng.fill(buf[end:])
		}
		if m.resume != nil {
			return m.resume.enqueue(buf)
		}
		return wsWriteFrameFast(m.bw, &rng, 0x02, buf, m.isClient, &frameBuf)
	}

	batch := 0
	var pendingBulk muxOutItem
	for {
		var item muxOutItem
		// A select may choose bulk even when both queues have become ready.
		// Recheck highCh before sending it so the first small frame for a new
		// stream always precedes its subsequent data and FIN.
		select {
		case item = <-m.highCh:
		default:
			if pendingBulk.frame != nil {
				item, pendingBulk = pendingBulk, muxOutItem{}
			} else {
				select {
				case item = <-m.highCh:
				case bulk := <-m.bulkCh:
					select {
					case item = <-m.highCh:
						pendingBulk = bulk
					default:
						item = bulk
					}
				case <-m.doneCh:
					return
				}
			}
		}
		if err := writeOne(item); err != nil {
			m.closeAll()
			return
		}
		if m.resume != nil {
			continue
		}
		batch++
		if batch >= 4 || (pendingBulk.frame == nil && len(m.highCh) == 0 && len(m.bulkCh) == 0) {
			if err := m.bw.Flush(); err != nil {
				m.closeAll()
				return
			}
			batch = 0
		}
	}
}

func newMuxItem(ftype byte, id uint32, data []byte, frameNum uint32) muxOutItem {
	// Copy the caller's bytes once. The writer transfers this allocation to
	// the replay queue, where it stays immutable until acknowledged.
	frame := make([]byte, 10+len(data))
	frame[0] = ftype
	binary.BigEndian.PutUint32(frame[1:5], id)
	binary.BigEndian.PutUint32(frame[5:9], uint32(len(data)))
	copy(frame[10:], data)
	return muxOutItem{wsOpcode: 0x02, frame: frame, frameNum: frameNum}
}

func (m *muxSession) sendFrame(ftype byte, id uint32, data []byte, frameNum uint32) error {
	if m.closed.Load() {
		return io.ErrClosedPipe
	}
	item := newMuxItem(ftype, id, data, frameNum)
	// Only abortive CLOSE bypasses bulk traffic. Graceful shutdown uses
	// ordered FIN in each direction and needs no extra CLOSE.
	isControl := ftype == muxOpen || ftype == muxOpenOK || ftype == muxWindow || ftype == muxPing || ftype == muxPong || ftype == muxClose
	if ftype == muxData && len(data) > 0 {
		m.accountTraffic(len(data), time.Now().UnixNano())
		// Only the first small frame (typically a TLS ClientHello) has no
		// preceding stream data it could overtake.
		if frameNum == 1 && len(data) <= 4096 {
			isControl = true
		}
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
	case m.highCh <- muxOutItem{wsOpcode: 0x0A, frame: cp}:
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
	if m.isClient {
		notifyMuxChange()
	}
	if m.resume != nil {
		m.resume.close()
	} else {
		m.conn.Close()
	}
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

var errRetryLane = errors.New("retry on a responsive lane")

// Do not abandon a slow OPEN in favour of another equally silent lane.
// The first OPEN to hit this path asks idle alternatives for proof of life.
// Subsequent streams in the same burst share those probes.
func (m *muxSession) responsiveAlternate(since int64) bool {
	muxClientMu.Lock()
	defer muxClientMu.Unlock()
	now := time.Now().UnixNano()
	for _, other := range muxLanes {
		if other == m || other.closed.Load() || other.offline.Load() || other.suspectUntil.Load() > now {
			continue
		}
		if other.lastRecv.Load() >= since {
			return true
		}
		if now-other.lastProbe.Load() >= int64(time.Second) {
			other.lastProbe.Store(now)
			select {
			case other.highCh <- newMuxItem(muxPing, 0, nil, 0):
			default:
			}
		}
	}
	return false
}

func (m *muxSession) openStream(dst string, canRetry bool) (*muxStream, error) {
	if m.closed.Load() || m.offline.Load() {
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

	started := time.Now()
	before := m.recvVersion.Load()
	if err := m.sendFrame(muxOpen, id, []byte(dst), 0); err != nil {
		m.removeStream(id)
		st.forceClose()
		return nil, err
	}
	timer := time.NewTimer(4500 * time.Millisecond)
	defer timer.Stop()
	var early <-chan time.Time
	if canRetry && m.resume != nil {
		early = time.After(600 * time.Millisecond)
	}
	for {
		select {
		case <-early:
			early = nil
			// A live peer ACKs OPEN even when the target is slow. Retry a silent
			// lane only before reporting CONNECT success or sending user data.
			if m.recvVersion.Load() != before {
				continue
			}
			if !m.responsiveAlternate(started.UnixNano()) {
				if time.Since(started) < 2500*time.Millisecond {
					early = time.After(200 * time.Millisecond)
				}
				continue
			}
			if m.recvVersion.Load() != before {
				continue
			}
			if m.suspectUntil.Swap(time.Now().Add(5*time.Second).UnixNano()) < started.UnixNano() {
				time.AfterFunc(900*time.Millisecond, func() { m.recoverSilent(before) })
			}
			m.removeStream(id)
			st.forceClose()
			_ = m.sendFrame(muxClose, id, nil, 0)
			return nil, errRetryLane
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
			// Evict the physical socket. Preserve established streams on resumable lanes.
			version := m.recvVersion.Load()
			if time.Since(time.Unix(0, m.lastRecv.Load())) > 4*time.Second {
				diagLog("wss-mux lane unresponsive on openStream; evicting zombie lane")
				if m.activeStreams.Load() == 0 {
					m.closeAll()
				} else {
					m.recoverSilent(version)
				}
			}
			_ = m.sendFrame(muxClose, id, nil, 0)
			return nil, os.ErrDeadlineExceeded
		}
	}
}

func (m *muxSession) readLoop() {
	defer m.closeAll()
	for {
		var raw []byte
		var err error
		if m.resume != nil {
			raw, err = m.resume.read()
		} else {
			raw, err = wsReadBinary(m.br, m.sendWsPong)
			if err == nil {
				m.recvVersion.Add(1)
			}
		}
		if err != nil {
			return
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
		if dlen < 0 || dlen > len(raw)-10 || 10+dlen+plen != len(raw) {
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
			if m.closed.Load() || id == 0 || m.streams[id] != nil {
				m.mu.Unlock()
				return
			}
			if len(m.streams) >= 1024 {
				m.mu.Unlock()
				_ = m.sendFrame(muxClose, id, nil, 0)
				continue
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
				m.accountTraffic(dlen, now)
			}
			m.mu.Lock()
			st := m.streams[id]
			m.mu.Unlock()
			if st != nil && !st.pushData(data) {
				st.Close()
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
				if st != nil && !st.addWindow(delta) {
					st.Close()
				}
			}
		}
	}
}

func (m *muxSession) keepaliveLoop() {
	const interval = 12 * time.Second
	tick := interval
	if m.isClient && m.resume != nil {
		tick = 2 * time.Second
	}
	ticker := time.NewTicker(tick)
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
		if m.offline.Load() {
			continue
		}
		if m.isClient && m.resume != nil {
			if w := m.resume.stalledSocket(time.Now()); w != nil {
				diagLog("mux acknowledgements stalled; resuming lane")
				m.resume.detach(w)
				continue
			}
			if time.Since(time.Unix(0, m.lastRecv.Load())) < interval {
				continue
			}
		}
		before := m.recvVersion.Load()
		if err := m.sendFrame(muxPing, 0, nil, 0); err != nil {
			return
		}
		t := time.NewTimer(4 * time.Second)
		select {
		case <-m.doneCh:
			t.Stop()
			return
		case <-t.C:
		}
		if !m.closed.Load() && !m.offline.Load() && m.recvVersion.Load() == before {
			diagLog("wss-mux keepalive timeout; closing stale lane")
			m.recoverSilent(before)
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
	target, _ := dial(host, port, nil, false)
	if target == nil {
		_ = m.sendFrame(muxClose, st.id, nil, 0)
		return
	}
	defer target.Close()
	if st.closed.Load() {
		return
	}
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

const (
	realityServerName = "download.jetbrains.com"
	realityDest       = realityServerName + ":443"
)

func deriveRealityKeys(password string, pin []byte) (*ecdh.PrivateKey, *ecdh.PublicKey, [8]byte, error) {
	h := sha256.New()
	h.Write([]byte("relay-reality-v1-priv"))
	h.Write([]byte(password))
	h.Write(pin)
	raw := h.Sum(nil)
	raw[0] &= 248
	raw[31] &= 127
	raw[31] |= 64
	priv, err := ecdh.X25519().NewPrivateKey(raw)
	if err != nil {
		return nil, nil, [8]byte{}, err
	}
	sh := sha256.New()
	sh.Write([]byte("relay-reality-v1-sid"))
	sh.Write([]byte(password))
	sh.Write(pin)
	var sid [8]byte
	copy(sid[:], sh.Sum(nil)[:8])
	return priv, priv.PublicKey(), sid, nil
}

func dialRealityTLS(ctx context.Context, p upstream) (net.Conn, error) {
	_, serverPub, shortId, err := deriveRealityKeys(p.Password, pinnedSHA256)
	if err != nil {
		return nil, err
	}
	dialer := net.Dialer{Timeout: 3500 * time.Millisecond}
	raw, err := dialer.DialContext(ctx, "tcp", net.JoinHostPort(p.Server, strconv.Itoa(p.Port)))
	if err != nil {
		return nil, err
	}
	tuneTCP(raw)
	raw.SetDeadline(time.Now().Add(4500 * time.Millisecond))

	var authKey []byte
	verified := false
	uCfg := &utls.Config{
		ServerName:             realityServerName,
		InsecureSkipVerify:     true,
		SessionTicketsDisabled: true,
		VerifyPeerCertificate: func(rawCerts [][]byte, _ [][]*x509.Certificate) error {
			if len(rawCerts) == 0 || len(authKey) != 32 {
				return fmt.Errorf("reality: missing certificate")
			}
			cert, perr := x509.ParseCertificate(rawCerts[0])
			if perr != nil {
				return perr
			}
			pub, ok := cert.PublicKey.(ed25519.PublicKey)
			if !ok {
				return fmt.Errorf("reality: non-reality server certificate (fallback)")
			}
			mac := hmac.New(sha512.New, authKey)
			mac.Write(pub)
			if subtle.ConstantTimeCompare(mac.Sum(nil), cert.Signature) != 1 {
				return fmt.Errorf("reality: temporary certificate signature mismatch")
			}
			verified = true
			return nil
		},
	}
	uConn := utls.UClient(raw, uCfg, utls.HelloChrome_Auto)
	if err := uConn.BuildHandshakeState(); err != nil {
		raw.Close()
		return nil, fmt.Errorf("reality build hello: %w", err)
	}
	hello := uConn.HandshakeState.Hello
	ks := uConn.HandshakeState.State13.KeyShareKeys
	if hello == nil || len(hello.Random) != 32 || ks == nil {
		raw.Close()
		return nil, fmt.Errorf("reality: missing TLS 1.3 key shares")
	}
	clientPriv := ks.Ecdhe
	if clientPriv == nil {
		clientPriv = ks.MlkemEcdhe
	}
	if clientPriv == nil {
		raw.Close()
		return nil, fmt.Errorf("reality: missing X25519 client key")
	}
	shared, err := clientPriv.ECDH(serverPub)
	if err != nil {
		raw.Close()
		return nil, fmt.Errorf("reality ecdh: %w", err)
	}
	authKey, err = hkdf.Key(sha256.New, shared, hello.Random[:20], "REALITY", 32)
	if err != nil {
		raw.Close()
		return nil, fmt.Errorf("reality hkdf: %w", err)
	}
	block, err := aes.NewCipher(authKey)
	if err != nil {
		raw.Close()
		return nil, err
	}
	aead, err := cipher.NewGCM(block)
	if err != nil {
		raw.Close()
		return nil, err
	}
	hello.SessionId = make([]byte, 32)
	if err := uConn.MarshalClientHello(); err != nil {
		raw.Close()
		return nil, fmt.Errorf("reality marshal hello: %w", err)
	}
	if len(hello.Raw) < 71 || hello.Raw[38] != 32 {
		raw.Close()
		return nil, fmt.Errorf("reality: unexpected ClientHello layout")
	}
	var plain [16]byte
	plain[0] = 1
	plain[1] = 8
	plain[2] = 0
	plain[3] = 0
	binary.BigEndian.PutUint32(plain[4:8], uint32(time.Now().Unix()))
	copy(plain[8:16], shortId[:])
	sealed := aead.Seal(nil, hello.Random[20:32], plain[:], hello.Raw)
	copy(hello.SessionId, sealed)
	copy(hello.Raw[39:71], sealed)

	if err := uConn.HandshakeContext(ctx); err != nil {
		raw.Close()
		return nil, err
	}
	if !verified {
		uConn.Close()
		return nil, fmt.Errorf("reality: server certificate not verified")
	}
	uConn.SetDeadline(time.Time{})
	return uConn, nil
}

var (
	muxClientMu    sync.Mutex
	muxLanes       []*muxSession
	muxDialWait    chan struct{}
	muxChanged     = make(chan struct{})
	muxLaneFilling atomic.Int32
	muxUnsupported atomic.Bool
	preferReality  atomic.Bool
)

func compactCoverSNI() string {
	if len(pinnedSHA256) >= 3 {
		return fmt.Sprintf("edge-%02x%02x%02x.cloud-stat.ru", pinnedSHA256[0], pinnedSHA256[1], pinnedSHA256[2])
	}
	return "edge.cloud-stat.ru"
}

// Single-packet X25519 TLS 1.3 (~250B ClientHello, ALPN http/1.1) fits within
// mobile carrier MSS (e.g. 1198B on Beeline LTE) and verifies the pinned leaf
// certificate SHA-256 in constant time.
func dialCompactPinnedTLS(ctx context.Context, p upstream) (net.Conn, string, error) {
	sni := compactCoverSNI()
	raw, err := (&net.Dialer{Timeout: 3500 * time.Millisecond}).DialContext(ctx, "tcp", net.JoinHostPort(p.Server, strconv.Itoa(p.Port)))
	if err != nil {
		return nil, sni, err
	}
	tuneTCP(raw)
	raw.SetDeadline(time.Now().Add(4500 * time.Millisecond))
	t := &tls.Config{
		ServerName:         sni,
		MinVersion:         tls.VersionTLS12,
		CurvePreferences:   []tls.CurveID{tls.X25519, tls.CurveP256},
		NextProtos:         []string{"http/1.1"},
		InsecureSkipVerify: true,
		ClientSessionCache: clientSessions,
		VerifyPeerCertificate: func(rawCerts [][]byte, _ [][]*x509.Certificate) error {
			if len(rawCerts) == 0 {
				return fmt.Errorf("no server certificate")
			}
			sum := sha256.Sum256(rawCerts[0])
			if subtle.ConstantTimeCompare(sum[:], pinnedSHA256) != 1 {
				return fmt.Errorf("pinned sha256 mismatch")
			}
			return nil
		},
	}
	tc := tls.Client(raw, t)
	if err := tc.HandshakeContext(ctx); err != nil {
		raw.Close()
		return nil, sni, err
	}
	tc.SetDeadline(time.Time{})
	return tc, sni, nil
}

func dialPinnedMuxTLS(ctx context.Context, p upstream) (net.Conn, string, bool, error) {
	if !preferReality.Load() && os.Getenv("RELAY_FORCE_REALITY") != "1" {
		c, sni, err := dialCompactPinnedTLS(ctx, p)
		if err == nil {
			return c, sni, false, nil
		}
		// Older REALITY-only servers forward non-matching SNIs to the camouflage target,
		// yielding a certificate pin mismatch; fall back to XTLS REALITY cleanly.
		if !strings.Contains(err.Error(), "pinned sha256 mismatch") {
			return nil, sni, false, err
		}
		preferReality.Store(true)
	}
	c, err := dialRealityTLS(ctx, p)
	return c, realityServerName, true, err
}

func usesReality(p upstream) bool {
	return p.Scheme == "https" && len(pinnedSHA256) == 32 && len(p.Password) >= 24 && os.Getenv("RELAY_NO_REALITY") == ""
}

func tryPinnedMux(p upstream) (*muxSession, int, bool) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	c, hostHdr, usedReality, err := dialPinnedMuxTLS(ctx, p)
	cancel()
	if err != nil {
		diagLog("pinned-mux dial failed: %v", err)
		return nil, -1, !strings.Contains(err.Error(), "non-reality server certificate")
	}
	sess, code, err := upgradeClientMux(c, p, hostHdr)
	if err != nil {
		c.Close()
		diagLog("pinned-mux upgrade failed (%d): %v", code, err)
		return nil, -1, code == 0 || code >= 500 && code != 501 && code != 502
	}
	tierLocked.Store(true)
	if usedReality {
		return sess, -3, false
	}
	return sess, -4, false
}

// A slow first handshake should not hold up every new browser request. Use
// the second normal attempt as a staggered spare; never race application data.
func dialFirstPinned(attempt func() (*muxSession, int, bool), delay time.Duration) (*muxSession, int) {
	type result struct {
		session *muxSession
		tag     int
		retry   bool
	}
	results := make(chan result, 2)
	run := func() {
		s, tag, retry := attempt()
		results <- result{s, tag, retry}
	}
	go run()
	timer := time.NewTimer(delay)
	defer timer.Stop()
	select {
	case first := <-results:
		if first.session != nil || !first.retry {
			return first.session, first.tag
		}
		s, tag, _ := attempt()
		return s, tag
	case <-timer.C:
	}
	// Count the slower handshake as the background refill. Keep its result
	// if the pool still needs a spare when it finishes.
	muxLaneFilling.Add(1)
	go run()
	first := <-results
	if first.session == nil {
		second := <-results
		muxLaneFilling.Add(-1)
		return second.session, second.tag
	}
	go func() {
		defer muxLaneFilling.Add(-1)
		spare := (<-results).session
		if spare == nil {
			return
		}
		muxClientMu.Lock()
		pickLiveMuxLaneLocked()
		if !spare.closed.Load() && needMuxLaneLocked() {
			muxLanes = append(muxLanes, spare)
			muxClientMu.Unlock()
			notifyMuxChange()
			return
		}
		muxClientMu.Unlock()
		spare.closeAll()
	}()
	return first.session, first.tag
}

func requestMuxUpgrade(c net.Conn, p upstream, sniHost, resumeID string) (*bufio.Reader, string, int, error) {
	timeout := 5 * time.Second
	if resumeID != "" {
		timeout = 2300 * time.Millisecond
	}
	c.SetDeadline(time.Now().Add(timeout))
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
	if usesReality(p) {
		req.WriteString("Sec-WebSocket-Protocol: " + resumeProtocol + "\r\n")
		if resumeID != "" {
			req.WriteString("X-Relay-Session: " + resumeID + "\r\n")
		}
	}
	if p.Username != "" {
		req.WriteString("Authorization: " + auth() + "\r\n")
	}
	req.WriteString("User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36\r\n\r\n")
	if _, err := io.WriteString(c, req.String()); err != nil {
		return nil, "", 0, err
	}
	br := bufio.NewReaderSize(c, 64*1024)
	res, err := http.ReadResponse(br, nil)
	if err != nil {
		return nil, "", 0, err
	}
	if res.StatusCode != 101 {
		return nil, "", res.StatusCode, fmt.Errorf("ws upgrade status %d", res.StatusCode)
	}
	if strings.TrimSpace(res.Header.Get("Sec-WebSocket-Accept")) != wsAcceptKey(wsKey) {
		return nil, "", res.StatusCode, fmt.Errorf("ws accept mismatch")
	}
	sessionID := ""
	if protocol := res.Header.Get("Sec-WebSocket-Protocol"); protocol != "" {
		sessionID = res.Header.Get("X-Relay-Session")
		if !usesReality(p) || protocol != resumeProtocol || !validSessionID(sessionID) {
			return nil, "", res.StatusCode, fmt.Errorf("invalid mux session response")
		}
	}
	if resumeID != "" && resumeID != sessionID {
		return nil, "", 410, fmt.Errorf("expired mux session")
	}
	c.SetDeadline(time.Time{})
	return br, sessionID, 101, nil
}

func upgradeClientMux(c net.Conn, p upstream, sniHost string) (*muxSession, int, error) {
	br, sessionID, code, err := requestMuxUpgrade(c, p, sniHost, "")
	if err != nil {
		return nil, code, err
	}
	sess := newMuxSession(c, br, true, sessionID)
	go sess.readLoop()
	go sess.keepaliveLoop()
	return sess, 101, nil
}

func dialOneMuxLane(p upstream, canCoverSNI bool) (*muxSession, int) {
	// Never downgrade a pinned profile to a different transport.
	if usesReality(p) {
		sess, tag, _ := tryPinnedMux(p)
		return sess, tag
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
		if s.offline.Load() {
			continue
		}
		sc := s.loadScore()
		if s.suspectUntil.Load() > time.Now().UnixNano() {
			sc += 1 << 40
		}
		if best == nil || sc < bestScore {
			best = s
			bestScore = sc
		}
	}
	clear(muxLanes[n:])
	muxLanes = muxLanes[:n]
	return best
}

// Keep two lanes for ordinary browsing. Extra sockets are useful when a page
// opens many streams or a download shares the same TCP congestion window.
// Count recovering lanes against the hard cap, but not against spare capacity.
func needMuxLaneLocked() bool {
	if len(muxLanes) >= muxPoolSize {
		return false
	}
	live, streams := 0, 0
	for _, s := range muxLanes {
		if !s.offline.Load() && !s.closed.Load() {
			live++
			streams += int(s.activeStreams.Load())
		}
	}
	return live < muxWarmLanes || streams >= live*2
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
		needed := needMuxLaneLocked()
		have := len(muxLanes)
		muxClientMu.Unlock()
		if !needed {
			return
		}
		// Gently stagger additional lanes to avoid TLS handshake bursts on mobile carriers.
		if have >= muxWarmLanes {
			time.Sleep(250 * time.Millisecond)
			muxClientMu.Lock()
			pickLiveMuxLaneLocked()
			needed = needMuxLaneLocked()
			muxClientMu.Unlock()
			if !needed {
				return
			}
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
			more := needMuxLaneLocked()
			muxClientMu.Unlock()
			notifyMuxChange()
			if winIdx == -4 {
				diagLog("tls-mux lane %d/%d ready (1-pkt X25519 -> %s)", cnt, muxPoolSize, compactCoverSNI())
			} else if winIdx == -3 {
				diagLog("reality-mux lane %d/%d ready (%s)", cnt, muxPoolSize, realityServerName)
			} else if winIdx >= 0 && winIdx < len(allTiers) {
				diagLog("wss-mux lane %d/%d ready via %s", cnt, muxPoolSize, allTiers[winIdx].name)
			}
			if more {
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

func notifyMuxChange() {
	muxClientMu.Lock()
	close(muxChanged)
	muxChanged = make(chan struct{})
	muxClientMu.Unlock()
}

func getClientMux(p upstream, canCoverSNI bool) *muxSession {
	muxClientMu.Lock()
	best := pickLiveMuxLaneLocked()
	// A recovering lane may become ready before a concurrent cold dial does.
	// Wake all waiters on either event, without spinning up more dialers.
	if best == nil && (len(muxLanes) >= muxPoolSize || muxDialWait != nil) {
		wait := time.NewTimer(12 * time.Second)
		defer wait.Stop()
		for best == nil && (len(muxLanes) >= muxPoolSize || muxDialWait != nil) {
			changed, dialing := muxChanged, muxDialWait
			muxClientMu.Unlock()
			select {
			case <-changed:
			case <-dialing:
				muxClientMu.Lock()
				s := pickLiveMuxLaneLocked()
				muxClientMu.Unlock()
				return s
			case <-wait.C:
				return nil
			}
			muxClientMu.Lock()
			best = pickLiveMuxLaneLocked()
		}
	}
	if best != nil {
		warm := needMuxLaneLocked()
		muxClientMu.Unlock()
		if warm {
			scheduleMuxLaneWarm(p, canCoverSNI)
		}
		return best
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

	var sess *muxSession
	var winIdx int
	if usesReality(p) {
		sess, winIdx = dialFirstPinned(func() (*muxSession, int, bool) {
			return tryPinnedMux(p)
		}, 600*time.Millisecond)
	} else {
		sess, winIdx = dialOneMuxLane(p, canCoverSNI)
	}
	if sess == nil {
		muxClientMu.Lock()
		existing := pickLiveMuxLaneLocked()
		muxClientMu.Unlock()
		return existing
	}
	if winIdx == -4 {
		diagLog("tls-mux active (1-pkt X25519 -> %s)", compactCoverSNI())
	} else if winIdx == -3 {
		diagLog("reality-mux active (uTLS Chrome 133 -> %s)", realityServerName)
	} else if winIdx >= 0 && winIdx < len(allTiers) {
		diagLog("wss-mux active via %s", allTiers[winIdx].name)
	}
	muxClientMu.Lock()
	existing := pickLiveMuxLaneLocked()
	if len(muxLanes) >= muxPoolSize {
		muxClientMu.Unlock()
		sess.closeAll()
		return existing
	}
	muxLanes = append(muxLanes, sess)
	muxClientMu.Unlock()
	scheduleMuxLaneWarm(p, canCoverSNI)
	return sess
}

func handle(c net.Conn) {
	defer c.Close()
	tuneTCP(c)
	c.SetDeadline(time.Now().Add(25 * time.Second))
	if cfg.Transparent && redirectedTCP != nil && redirectedTCP(c) {
		return
	}
	limit := &io.LimitedReader{R: c, N: 65536}
	// The LimitedReader enforces the header limit. Most CONNECT requests fit
	// in one page, and the reader stays alive for the lifetime of the client.
	br := bufio.NewReader(limit)
	prefix, e := br.Peek(1)
	if e != nil {
		return
	}
	isSocks := !cfg.Remote && prefix[0] == 5
	if isSocks && (cfg.LocalToken != "" || cfg.cachedHTTP) {
		return // A deliberately configured SOCKS client must never silently go direct.
	}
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
		if !cfg.Remote && cfg.LocalToken != "" {
			got := req.Header.Get("Proxy-Authorization")
			if subtle.ConstantTimeCompare([]byte(got), []byte("Bearer "+cfg.LocalToken)) != 1 {
				io.WriteString(c, "HTTP/1.1 407 Proxy Authentication Required\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
				return
			}
			req.Header.Del("Proxy-Authorization")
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
				key := req.Header.Get("Sec-WebSocket-Key")
				keyBytes, keyErr := base64.StdEncoding.DecodeString(key)
				if keyErr != nil || len(keyBytes) != 16 || req.Header.Get("Sec-WebSocket-Version") != "13" {
					return
				}
				var resumed *resumeLane
				sessionID, headers := "", ""
				if req.Header.Get("Sec-WebSocket-Protocol") == resumeProtocol {
					sessionID = req.Header.Get("X-Relay-Session")
					if sessionID == "" {
						sessionID = newSessionID()
					} else {
						lane, found := remoteLanes.Load(sessionID)
						if !validSessionID(sessionID) || !found {
							io.WriteString(c, "HTTP/1.1 410 Gone\r\nConnection: close\r\nContent-Length: 0\r\n\r\n")
							return
						}
						resumed = lane.(*resumeLane)
					}
					headers = "Sec-WebSocket-Protocol: " + resumeProtocol + "\r\nX-Relay-Session: " + sessionID + "\r\n"
				}
				if _, err := fmt.Fprintf(c, "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: %s\r\n%s\r\n", wsAcceptKey(key), headers); err != nil {
					return
				}
				limit.N = 1 << 62
				c.SetDeadline(time.Time{})
				if resumed != nil {
					if w := resumed.attach(c, br); w != nil {
						<-w.done
					}
					return
				}
				sess := newMuxSession(c, br, false, sessionID)
				if sessionID != "" {
					go sess.keepaliveLoop()
				}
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
		if !cfg.Remote && req.URL.Path == "/proxy.pac" && !req.URL.IsAbs() && req.Host == "127.0.0.1:"+strconv.Itoa(cfg.Port) {
			pac := routingOptions().PAC
			fmt.Fprintf(c, "HTTP/1.1 200 OK\r\nContent-Type: application/x-ns-proxy-autoconfig\r\nCache-Control: no-store\r\nContent-Length: %d\r\n\r\n%s", len(pac), pac)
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
	probe := req != nil && req.Header.Get("X-Relay-Probe") == "1"
	if probe && cfg.cachedHTTP {
		return // Never report a direct browser request as a successful upstream probe.
	}
	if probe {
		req.Header.Del("X-Relay-Probe")
	}
	peer, in := dial(host, port, c, probe)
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
	bridge(c, br, peer, in)
}

func bridge(c net.Conn, br io.Reader, peer net.Conn, in io.Reader) {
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

type replayConn struct {
	net.Conn
	r io.Reader
}

func (p *replayConn) Read(b []byte) (int, error) {
	return p.r.Read(b)
}

func (p *replayConn) CloseWrite() error {
	if cw, ok := p.Conn.(interface{ CloseWrite() error }); ok {
		return cw.CloseWrite()
	}
	return nil
}

// extractClientHelloSNI parses a TLS ClientHello record header + handshake message
// to extract the SNI hostname without consuming the underlying connection.
func extractClientHelloSNI(rec []byte) string {
	if len(rec) < 9 || rec[0] != 0x16 || rec[5] != 0x01 {
		return ""
	}
	hsLen := int(rec[6])<<16 | int(rec[7])<<8 | int(rec[8])
	pos := 9
	end := pos + hsLen
	if end > len(rec) {
		end = len(rec)
	}
	// client_version (2) + random (32)
	if pos+34 > end {
		return ""
	}
	pos += 34
	// session_id
	if pos >= end {
		return ""
	}
	sidLen := int(rec[pos])
	pos += 1 + sidLen
	// cipher_suites
	if pos+2 > end {
		return ""
	}
	csLen := int(binary.BigEndian.Uint16(rec[pos : pos+2]))
	pos += 2 + csLen
	// compression_methods
	if pos >= end {
		return ""
	}
	compLen := int(rec[pos])
	pos += 1 + compLen
	// extensions
	if pos+2 > end {
		return ""
	}
	extEnd := pos + 2 + int(binary.BigEndian.Uint16(rec[pos:pos+2]))
	pos += 2
	if extEnd > end {
		extEnd = end
	}
	for pos+4 <= extEnd {
		extType := binary.BigEndian.Uint16(rec[pos : pos+2])
		extLen := int(binary.BigEndian.Uint16(rec[pos+2 : pos+4]))
		pos += 4
		if pos+extLen > extEnd {
			return ""
		}
		if extType == 0 && extLen >= 5 {
			// server_name list: list_len(2) + name_type(1) + name_len(2) + host
			listEnd := pos + 2 + int(binary.BigEndian.Uint16(rec[pos:pos+2]))
			if listEnd > pos+extLen {
				listEnd = pos + extLen
			}
			p := pos + 2
			for p+3 <= listEnd {
				nameType := rec[p]
				nameLen := int(binary.BigEndian.Uint16(rec[p+1 : p+3]))
				p += 3
				if p+nameLen > listEnd {
					return ""
				}
				if nameType == 0 {
					return string(rec[p : p+nameLen])
				}
				p += nameLen
			}
		}
		pos += extLen
	}
	return ""
}

func serveDualConn(raw net.Conn, tlsCfg *tls.Config, realityCfg *reality.Config) {
	tuneTCP(raw)
	raw.SetReadDeadline(time.Now().Add(8 * time.Second))
	var hdr [5]byte
	if _, err := io.ReadFull(raw, hdr[:]); err != nil {
		raw.Close()
		return
	}
	var peeked []byte
	if hdr[0] == 0x16 {
		recLen := int(hdr[3])<<8 | int(hdr[4])
		if recLen > 0 && recLen <= 4096 {
			peeked = make([]byte, 5+recLen)
			copy(peeked[:5], hdr[:])
			if _, err := io.ReadFull(raw, peeked[5:]); err != nil {
				raw.Close()
				return
			}
		} else {
			peeked = hdr[:]
		}
	} else {
		peeked = hdr[:]
	}
	raw.SetReadDeadline(time.Time{})
	wrapped := &replayConn{Conn: raw, r: io.MultiReader(bytes.NewReader(peeked), raw)}
	if realityCfg != nil && extractClientHelloSNI(peeked) == realityServerName {
		rc, err := reality.Server(context.Background(), wrapped, realityCfg)
		if err != nil {
			raw.Close()
			return
		}
		handle(rc)
		return
	}
	handle(tls.Server(wrapped, tlsCfg))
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
	decoder := json.NewDecoder(input)
	check(decoder.Decode(&cfg))
	child := len(os.Args) > 1 && os.Args[1] == "child"
	managed := len(os.Args) > 1 && os.Args[1] == "managed"
	if len(os.Args) > 1 && os.Args[1] == "cached-http" {
		// After a manual disconnect some processes retain HTTP(S)_PROXY until
		// exit. Keep just a loopback HTTP listener with no upstream or rules.
		cfg = options{Port: cfg.Port, cachedHTTP: true, PAC: "function FindProxyForURL(url, host) { return 'DIRECT'; }"}
	}
	if cfg.Transparent && (!managed || redirectedTCP == nil) {
		os.Exit(1)
	}
	if (managed || cfg.cachedHTTP) && (cfg.Remote || cfg.Port < 1 || cfg.Port > 65535) {
		os.Exit(1)
	}
	if child && (cfg.Remote || cfg.Port != 0 || len(cfg.LocalToken) < 32) {
		os.Exit(1)
	}
	check(initPinnedCert())
	cfg.prepareRoutes()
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
		realityPriv, _, realitySid, rerr := deriveRealityKeys(cfg.Proxy.Password, pinnedSHA256)
		check(rerr)
		realityCfg := &reality.Config{
			DialContext:            dialRealityTarget,
			Show:                   os.Getenv("RELAY_REALITY_DEBUG") == "1",
			Type:                   "tcp",
			Dest:                   realityDest,
			ServerNames:            map[string]bool{realityServerName: true},
			SessionTicketsDisabled: true,
			PrivateKey:             realityPriv,
			MaxTimeDiff:            5 * time.Minute,
			ShortIds:               map[[8]byte]bool{realitySid: true},
		}
		tlsCfg := &tls.Config{
			Certificates:     []tls.Certificate{cert},
			MinVersion:       tls.VersionTLS12,
			CurvePreferences: []tls.CurveID{tls.X25519, tls.CurveP256},
			NextProtos:       []string{"http/1.1"},
		}
		go reality.DetectPostHandshakeRecordsLens(realityCfg)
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
			rawLn, err := net.Listen("tcp", ":"+strconv.Itoa(pt))
			check(err)
			listeners = append(listeners, rawLn)
		}
		for i := 1; i < len(listeners); i++ {
			go func(ln net.Listener) {
				for {
					c, err := ln.Accept()
					if err != nil {
						return
					}
					go serveDualConn(c, tlsCfg, realityCfg)
				}
			}(listeners[i])
		}
		for {
			c, err := listeners[0].Accept()
			if err != nil {
				return
			}
			go serveDualConn(c, tlsCfg, realityCfg)
		}
	}
	if (managed || cfg.cachedHTTP) && len(os.Args) == 3 && os.Args[2] == "handoff" {
		// Let the previous process serve until this one has parsed the rules.
		// Only the parent can release its port and authorize the replacement.
		fmt.Printf("BIND %d\n", cfg.Port)
		var bind int
		if decoder.Decode(&bind) != nil || bind != cfg.Port {
			return
		}
	}
	l, err := net.Listen("tcp", "127.0.0.1:"+strconv.Itoa(cfg.Port))
	check(err)
	if cfg.Transparent {
		v6, err := net.Listen("tcp6", "[::1]:"+strconv.Itoa(cfg.Port))
		check(err)
		defer v6.Close()
		go acceptClients(v6)
	}
	if child || managed || cfg.cachedHTTP {
		// The parent keeps stdin open. EOF also covers abrupt process death.
		// READY is written only once the real listener owns the requested port.
		cfg.Port = l.Addr().(*net.TCPAddr).Port
		fmt.Printf("READY %d\n", cfg.Port)
		go func() {
			cmd := bufio.NewScanner(io.MultiReader(decoder.Buffered(), input))
			cmd.Buffer(make([]byte, 4096), 4<<20)
			for cmd.Scan() {
				if managed && bytes.HasPrefix(cmd.Bytes(), []byte("routes ")) {
					if updateRoutes(cmd.Bytes()[len("routes "):]) {
						fmt.Println("ROUTES OK")
					} else {
						fmt.Println("ROUTES ERROR")
					}
					continue
				}
				if !cfg.cachedHTTP && cmd.Text() == "network" {
					refreshNetwork()
				}
			}
			l.Close()
		}()
	}
	acceptClients(l)
}

func acceptClients(l net.Listener) {
	for {
		c, e := l.Accept()
		if e != nil {
			return
		}
		go handle(c)
	}
}
