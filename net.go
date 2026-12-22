// Relay is an explicit application proxy. It never opens a virtual network device.
package main

import (
	"bufio"
	"crypto/subtle"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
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
	Scheme, Server, Username, Password, Cert string
	Port                                     int `json:"server_port"`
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
	Remote               bool
	Proxy                upstream
	Rules                []rule
	Final, Strategy, PAC string
}

var cfg options
var clientSessions = tls.NewLRUClientSessionCache(128)
var copyBufPool = sync.Pool{New: func() any { b := make([]byte, 128*1024); return &b }}
var preferredTier atomic.Int32
var pinnedCertDER []byte

func initPinnedCert() {
	if cfg.Proxy.Cert == "" {
		return
	}
	block, _ := pem.Decode([]byte(cfg.Proxy.Cert))
	if block != nil && len(block.Bytes) > 0 {
		pinnedCertDER = block.Bytes
	}
}

func tuneTCP(c net.Conn) {
	if tc, ok := c.(*net.TCPConn); ok {
		tc.SetNoDelay(true)
		tc.SetKeepAlive(true)
		tc.SetKeepAlivePeriod(30 * time.Second)
		tc.SetReadBuffer(256 * 1024)
		tc.SetWriteBuffer(256 * 1024)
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

// splitHelloConn splits the initial TLS ClientHello at the TLS record layer (5-byte
// first record keeping the 4-byte Handshake header intact) or TCP segment layer so
// mobile carrier and ISP DPI (Beeline, MTS, Megafon, Tele2, etc.) cannot drop it.
type splitHelloConn struct {
	net.Conn
	delay       time.Duration
	recordSplit bool
	done        bool
}

func (s *splitHelloConn) Write(p []byte) (int, error) {
	if !s.done && len(p) > 10 && p[0] == 0x16 {
		s.done = true
		if s.recordSplit {
			recLen := int(p[3])<<8 | int(p[4])
			const cut = 5
			if recLen > cut+4 && 5+recLen <= len(p) {
				rec1 := make([]byte, 5+cut)
				rec1[0], rec1[1], rec1[2] = p[0], p[1], p[2]
				rec1[3], rec1[4] = 0, byte(cut)
				copy(rec1[5:], p[5:5+cut])

				rem := recLen - cut
				tail := len(p) - (5 + recLen)
				rec2 := make([]byte, 5+rem+tail)
				rec2[0], rec2[1], rec2[2] = p[0], p[1], p[2]
				rec2[3], rec2[4] = byte(rem>>8), byte(rem)
				copy(rec2[5:], p[5+cut:5+recLen])
				if tail > 0 {
					copy(rec2[5+rem:], p[5+recLen:])
				}

				if _, err := s.Conn.Write(rec1); err != nil {
					return 0, err
				}
				time.Sleep(s.delay)
				if _, err := s.Conn.Write(rec2); err != nil {
					return 0, err
				}
				return len(p), nil
			}
		}
		n1, err := s.Conn.Write(p[:2])
		if err != nil {
			return n1, err
		}
		time.Sleep(s.delay)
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
	type tlsTier struct {
		delay       time.Duration
		timeout     time.Duration
		maxVer      uint16
		recordSplit bool
		coverSNI    bool
	}
	allTiers := []tlsTier{
		{15 * time.Millisecond, 5 * time.Second, 0, true, false},
		{20 * time.Millisecond, 5 * time.Second, tls.VersionTLS12, true, false},
		{25 * time.Millisecond, 6 * time.Second, tls.VersionTLS12, true, true},
		{20 * time.Millisecond, 6 * time.Second, tls.VersionTLS12, false, false},
	}
	_, isIP := netip.ParseAddr(p.Server)
	canCoverSNI := len(pinnedCertDER) > 0 && isIP == nil

	pref := int(preferredTier.Load())
	order := make([]int, 0, len(allTiers))
	if pref >= 0 && pref < len(allTiers) && (!allTiers[pref].coverSNI || canCoverSNI) {
		order = append(order, pref)
	}
	for i := range allTiers {
		if i == pref || (allTiers[i].coverSNI && !canCoverSNI) {
			continue
		}
		order = append(order, i)
	}

	for _, tierIdx := range order {
		a := allTiers[tierIdx]
		c, e := net.DialTimeout("tcp", net.JoinHostPort(p.Server, strconv.Itoa(p.Port)), 6*time.Second)
		if e != nil {
			return nil, nil
		}
		tuneTCP(c)
		c.SetDeadline(time.Now().Add(a.timeout))
		if p.Scheme == "socks5" {
			if !socks(c, host, port) {
				c.Close()
				return nil, nil
			}
			return c, c
		}
		if p.Scheme == "https" {
			t := &tls.Config{
				ServerName:         p.Server,
				MinVersion:         tls.VersionTLS12,
				MaxVersion:         a.maxVer,
				CurvePreferences:   []tls.CurveID{tls.X25519, tls.CurveP256},
				ClientSessionCache: clientSessions,
			}
			if a.coverSNI && canCoverSNI {
				// Exact leaf certificate pin verified below; cover SNI bypasses carrier no-SNI DPI.
				t.ServerName = "www.cloudflare.com"
				t.InsecureSkipVerify = true
				t.VerifyPeerCertificate = func(rawCerts [][]byte, _ [][]*x509.Certificate) error {
					if len(rawCerts) == 0 || subtle.ConstantTimeCompare(rawCerts[0], pinnedCertDER) != 1 {
						return fmt.Errorf("pinned certificate mismatch")
					}
					return nil
				}
			} else if p.Cert != "" {
				t.RootCAs = x509.NewCertPool()
				t.RootCAs.AppendCertsFromPEM([]byte(p.Cert))
			}
			c = tls.Client(&splitHelloConn{Conn: c, delay: a.delay, recordSplit: a.recordSplit}, t)
		}
		fmt.Fprintf(c, "CONNECT %s HTTP/1.1\r\nHost: %s\r\n", dst, dst)
		if p.Username != "" {
			fmt.Fprintf(c, "Proxy-Authorization: %s\r\n", auth())
		}
		io.WriteString(c, "\r\n")
		br := bufio.NewReaderSize(c, 64*1024)
		res, e := http.ReadResponse(br, nil)
		if e == nil && res.StatusCode == 200 {
			preferredTier.Store(int32(tierIdx))
			return c, br
		}
		c.Close()
		if p.Scheme != "https" || (e == nil && res.StatusCode != 200) {
			return nil, nil
		}
	}
	return nil, nil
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
		if cfg.Remote && subtle.ConstantTimeCompare([]byte(req.Header.Get("Proxy-Authorization")), []byte(auth())) != 1 {
			io.WriteString(c, "HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"Relay\"\r\nContent-Length: 0\r\n\r\n")
			return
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
	var l net.Listener
	var err error
	if cfg.Remote {
		if len(os.Args) < 2 || os.Args[1] != "serve" || len(cfg.Proxy.Password) < 24 {
			os.Exit(1)
		}
		cert, e := tls.LoadX509KeyPair("server.crt", key)
		check(e)
		l, err = tls.Listen("tcp", ":"+strconv.Itoa(cfg.Port), &tls.Config{Certificates: []tls.Certificate{cert}, MinVersion: tls.VersionTLS12})
	} else {
		l, err = net.Listen("tcp", "127.0.0.1:"+strconv.Itoa(cfg.Port))
	}
	check(err)
	for {
		c, e := l.Accept()
		if e != nil {
			return
		}
		go handle(c)
	}
}
