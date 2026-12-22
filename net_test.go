package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	utls "github.com/refraction-networking/utls"
)

func TestRealityProfile(t *testing.T) {
	pin := bytes.Repeat([]byte{27}, 32)
	password := "unit-test-credential-never-used"
	priv, pub, sid, err := deriveRealityKeys(password, pin)
	if err != nil || !priv.PublicKey().Equal(pub) {
		t.Fatal("key pair mismatch")
	}
	_, same, second, err := deriveRealityKeys(password, pin)
	if err != nil || !same.Equal(pub) || sid != second {
		t.Fatal("configuration must be reproducible")
	}
	pin[4]++
	_, different, other, err := deriveRealityKeys(password, pin)
	if err != nil || different.Equal(pub) || sid == other {
		t.Fatal("pin not bound to the profile")
	}
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	u := utls.UClient(a, &utls.Config{ServerName: realityServerName, SessionTicketsDisabled: true}, utls.HelloChrome_Auto)
	if err := u.BuildHandshakeState(); err != nil {
		t.Fatal(err)
	}
	if utls.HelloChrome_Auto.Version != "133" {
		t.Fatal("check advertised Chrome version after dependency upgrade")
	}
	for _, share := range u.HandshakeState.Hello.KeyShares {
		if share.Group == utls.X25519MLKEM768 {
			return
		}
	}
	t.Fatal("missing hybrid key share")
}

func TestExtractClientHelloSNI(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	want := "edge-010203.cloud-stat.ru"
	u := utls.UClient(a, &utls.Config{ServerName: want}, utls.HelloChrome_120)
	if err := u.BuildHandshakeState(); err != nil {
		t.Fatal(err)
	}
	raw := u.HandshakeState.Hello.Raw
	rec := make([]byte, 5+len(raw))
	rec[0], rec[1], rec[2] = 0x16, 0x03, 0x01
	rec[3], rec[4] = byte(len(raw)>>8), byte(len(raw))
	copy(rec[5:], raw)
	if got := extractClientHelloSNI(rec); got != want {
		t.Fatalf("extractClientHelloSNI = %q, want %q", got, want)
	}
	if got := extractClientHelloSNI([]byte{0x16, 0x03, 0x01, 0x00, 0x02, 0x01}); got != "" {
		t.Fatalf("truncated record returned %q", got)
	}
}

func TestSessionID(t *testing.T) {
	id := newSessionID()
	if !validSessionID(id) || validSessionID("") || validSessionID(id+"=") || validSessionID(strings.Repeat("!", 43)) {
		t.Fatal("non-canonical session id")
	}
}

func waitUntil(t *testing.T, d time.Duration, condition func() bool) {
	t.Helper()
	until := time.Now().Add(d)
	for !condition() {
		if time.Now().After(until) {
			t.Fatal("timed out waiting for state transition")
		}
		time.Sleep(time.Millisecond)
	}
}

func pipeLane(t *testing.T) (*muxSession, *muxSession, *muxStream, *muxStream) {
	t.Helper()
	a, b := net.Pipe()
	// Both ends accept a test-controlled socket replacement, so no WAN dial is possible.
	x := newMuxSession(a, bufio.NewReader(a), false, newSessionID())
	y := newMuxSession(b, bufio.NewReader(b), false, newSessionID())
	t.Cleanup(func() { x.closeAll(); y.closeAll() })
	tx, rx := newMuxStream(x, 1), newMuxStream(y, 1)
	x.streams[1] = tx
	y.streams[1] = rx
	x.activeStreams.Add(1)
	y.activeStreams.Add(1)
	go x.readLoop()
	go y.readLoop()
	return x, y, tx, rx
}

func replacePipes(x, y *muxSession) {
	a, b := net.Pipe()
	x.resume.attach(a, bufio.NewReader(a))
	y.resume.attach(b, bufio.NewReader(b))
}

func TestResumePreservesBothDirections(t *testing.T) {
	x, y, tx, rx := pipeLane(t)
	data := make([]byte, 12<<20)
	rand.Read(data)
	for i := 0; i < 2; i++ {
		sender, receiver := tx, rx
		if i > 0 {
			sender, receiver = rx, tx
		}
		done := make(chan error, 1)
		go func() {
			_, err := sender.Write(data)
			if err == nil {
				err = sender.CloseWrite()
			}
			done <- err
		}()
		var got bytes.Buffer
		for _, offset := range []int64{31, 65537, 1 << 20, 2 << 20, 3 << 20} {
			if _, err := io.CopyN(&got, receiver, offset); err != nil {
				t.Fatal(err)
			}
			x.resume.detach(nil)
			waitUntil(t, time.Second, y.offline.Load)
			if x.closed.Load() || y.closed.Load() {
				t.Fatal("logical session was destroyed")
			}
			replacePipes(x, y)
		}
		if _, err := io.Copy(&got, receiver); err != nil {
			t.Fatal(err)
		}
		if err := <-done; err != nil {
			t.Fatal(err)
		}
		if !bytes.Equal(got.Bytes(), data) {
			t.Fatalf("stream corrupted after handoff (%d/%d bytes)", got.Len(), len(data))
		}
	}
	waitUntil(t, 2*time.Second, func() bool {
		x.resume.mu.Lock()
		defer x.resume.mu.Unlock()
		y.resume.mu.Lock()
		defer y.resume.mu.Unlock()
		return x.resume.buffered == 0 && y.resume.buffered == 0
	})
}

func TestResumeBoundedAndCloseUnblocks(t *testing.T) {
	x, _, _, _ := pipeLane(t)
	r := x.resume
	r.detach(nil)
	for i := 0; i < resumePackets; i++ {
		if err := r.enqueue([]byte("test")); err != nil {
			t.Fatal(err)
		}
	}
	ch := make(chan error, 1)
	go func() { ch <- r.enqueue([]byte("blocked")) }()
	select {
	case <-ch:
		t.Fatal("replay queue exceeded packet cap")
	case <-time.After(25 * time.Millisecond):
	}
	x.closeAll()
	select {
	case err := <-ch:
		if err == nil {
			t.Fatal("closed queue accepted data")
		}
	case <-time.After(time.Second):
		t.Fatal("stuck sender")
	}
	if _, found := remoteLanes.Load(r.id); found {
		t.Fatal("session retained after close")
	}
}

func TestResumeRejectsBadSequence(t *testing.T) {
	a, b := net.Pipe()
	defer b.Close()
	m := newMuxSession(a, bufio.NewReader(a), false, newSessionID())
	defer m.closeAll()
	go m.readLoop()
	go io.Copy(io.Discard, b)
	buf := make([]byte, 26)
	binary.BigEndian.PutUint64(buf, 42)
	bw := bufio.NewWriter(b)
	rng := newFastRng()
	var tmp []byte
	if err := wsWriteFrameFast(bw, &rng, 2, buf, true, &tmp); err != nil {
		t.Fatal(err)
	}
	bw.Flush()
	waitUntil(t, time.Second, m.closed.Load)
}

func TestResumeBackpressureAcrossStreams(t *testing.T) {
	x, y, tx, rx := pipeLane(t)
	// The bulk stream reaches its receive window. A separate interactive
	// stream must still make progress on this lane.
	newStream := func(m *muxSession) *muxStream {
		m.mu.Lock()
		defer m.mu.Unlock()
		st := newMuxStream(m, 2)
		m.streams[2] = st
		m.activeStreams.Add(1)
		return st
	}
	small, peer := newStream(x), newStream(y)
	data := bytes.Repeat([]byte{0x41}, muxInitWin+500)
	done := make(chan error, 1)
	go func() { _, err := tx.Write(data); done <- err }()
	waitUntil(t, time.Second, func() bool { tx.sendMu.Lock(); defer tx.sendMu.Unlock(); return tx.sendWin == 0 })
	if _, err := small.Write([]byte("ping")); err != nil {
		t.Fatal(err)
	}
	msg := make([]byte, 4)
	peer.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := io.ReadFull(peer, msg); err != nil || string(msg) != "ping" {
		t.Fatal(err)
	}
	payload := make([]byte, len(data))
	if _, err := io.ReadFull(rx, payload); err != nil || !bytes.Equal(payload, data) {
		t.Fatal("window refill failed", err)
	}
	if err := <-done; err != nil {
		t.Fatal(err)
	}
}

func TestZombieEvictionAndSlowTarget(t *testing.T) {
	var wg sync.WaitGroup
	for _, live := range []bool{false, true} {
		wg.Add(1)
		go func(live bool) {
			defer wg.Done()
			a, b := net.Pipe()
			defer b.Close()
			m := newMuxSession(a, bufio.NewReader(a), true, "")
			defer m.closeAll()
			go io.Copy(io.Discard, b)
			if live {
				time.AfterFunc(2500*time.Millisecond, func() { m.lastRecv.Store(time.Now().UnixNano()) })
			}
			_, err := m.openStream("unused.invalid:80", false)
			if err != os.ErrDeadlineExceeded || m.closed.Load() == live {
				t.Errorf("live=%t err=%v closed=%v", live, err, m.closed.Load())
			}
		}(live)
	}
	wg.Wait()
}

func TestPinValidation(t *testing.T) {
	prev, pin, cert := cfg, pinnedSHA256, pinnedCertDER
	defer func() { cfg = prev; pinnedSHA256 = pin; pinnedCertDER = cert }()
	cfg = options{}
	for _, bad := range []string{"abc", strings.Repeat("!", 43), strings.Repeat("A", 42) + "B"} {
		cfg.Proxy.Pin = bad
		if initPinnedCert() == nil {
			t.Fatal("invalid pin accepted")
		}
	}
	cfg.Proxy.Pin = base64.RawURLEncoding.EncodeToString(make([]byte, 32))
	if err := initPinnedCert(); err != nil || len(pinnedSHA256) != 32 {
		t.Fatal("valid pin refused")
	}
}

func TestRemoteAddressPolicy(t *testing.T) {
	for _, ip := range []string{"127.0.0.1", "::1", "10.0.0.1", "192.168.1.1", "169.254.169.254", "100.64.0.1", "::ffff:127.0.0.1", "fe80::1", "0.0.0.0"} {
		if c := dialPublic(context.Background(), ip, 80); c != nil {
			c.Close()
			t.Fatal("destination should remain local")
		}
	}
}

func TestStreamCredit(t *testing.T) {
	s := newMuxStream(&muxSession{}, 1)
	if s.addWindow(1) {
		t.Fatal("accepted unsolicited window credit")
	}
	if s.pushData(make([]byte, muxMaxChunk+1)) {
		t.Fatal("accepted oversized chunk")
	}
	chunk := make([]byte, muxMaxChunk)
	for i := 0; i < muxInitWin/muxMaxChunk; i++ {
		if !s.pushData(chunk) {
			t.Fatal("receive window closed early")
		}
	}
	if s.pushData(chunk) {
		t.Fatal("unbounded receive queue")
	}
	s.forceClose()
}

func TestSilentLaneHandoff(t *testing.T) {
	a, b := net.Pipe()
	defer b.Close()
	x := newMuxSession(a, bufio.NewReader(a), false, newSessionID())
	defer x.closeAll()
	go io.Copy(io.Discard, b)
	y := &muxSession{}
	muxClientMu.Lock()
	before := muxLanes
	muxLanes = []*muxSession{x, y}
	muxClientMu.Unlock()
	defer func() { muxClientMu.Lock(); muxLanes = before; muxClientMu.Unlock() }()
	start := time.Now()
	_, err := x.openStream("unused.invalid:80", true)
	if err != errRetryLane || time.Since(start) > time.Second {
		t.Fatal("silent OPEN was not handed off", err)
	}
	muxClientMu.Lock()
	best := pickLiveMuxLaneLocked()
	muxClientMu.Unlock()
	if best != y {
		t.Fatal("selected suspect lane again")
	}
	waitUntil(t, 2*time.Second, x.offline.Load)
}

func TestManagedCoreReady(t *testing.T) {
	if os.Getenv("RELAY_TEST_MANAGED") == "yes" {
		os.Args = []string{"relay-net", "managed"}
		main()
		return
	}
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := listener.Addr().(*net.TCPAddr).Port
	listener.Close()
	cmd := exec.Command(os.Args[0], "-test.run=^TestManagedCoreReady$")
	cmd.Env = append(os.Environ(), "RELAY_TEST_MANAGED=yes")
	input, _ := cmd.StdinPipe()
	output, _ := cmd.StdoutPipe()
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	defer cmd.Process.Kill()
	if err := json.NewEncoder(input).Encode(options{Port: port, Final: "block"}); err != nil {
		t.Fatal(err)
	}
	ready, err := bufio.NewReader(output).ReadString('\n')
	if err != nil || strings.TrimSpace(ready) != "READY "+strconv.Itoa(port) {
		t.Fatal("unconfirmed listener", err)
	}
	io.WriteString(input, "network\n")
	input.Close()
	if err := cmd.Wait(); err != nil {
		t.Fatal(err)
	}
}

func TestChildProxy(t *testing.T) {
	if os.Getenv("RELAY_TEST_LOCAL_CHILD") == "yes" {
		os.Args = []string{"relay-net", "child"}
		main()
		return
	}
	cmd := exec.Command(os.Args[0], "-test.run=^TestChildProxy$")
	cmd.Env = append(os.Environ(), "RELAY_TEST_LOCAL_CHILD=yes")
	input, _ := cmd.StdinPipe()
	output, _ := cmd.StdoutPipe()
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	defer cmd.Process.Kill()
	token := base64.RawURLEncoding.EncodeToString(make([]byte, 32))
	if err := json.NewEncoder(input).Encode(options{LocalToken: token, Final: "block"}); err != nil {
		t.Fatal(err)
	}
	ready, err := bufio.NewReader(output).ReadString('\n')
	if err != nil || !strings.HasPrefix(ready, "READY ") {
		t.Fatal("missing child readiness", err)
	}
	port, err := strconv.Atoi(strings.TrimSpace(strings.TrimPrefix(ready, "READY ")))
	if err != nil || port <= 0 {
		t.Fatal("invalid port")
	}
	for _, auth := range []bool{false, true} {
		c, err := net.DialTimeout("tcp", "127.0.0.1:"+strconv.Itoa(port), time.Second)
		if err != nil {
			t.Fatal(err)
		}
		c.SetDeadline(time.Now().Add(time.Second))
		req := "CONNECT server.invalid:443 HTTP/1.1\r\nHost: server.invalid:443\r\n"
		want := 407
		if auth {
			req += "Proxy-Authorization: Bearer " + token + "\r\n"
			want = 502
		}
		io.WriteString(c, req+"\r\n")
		res, err := http.ReadResponse(bufio.NewReader(c), nil)
		c.Close()
		if err != nil || res.StatusCode != want {
			t.Fatalf("child auth=%t want=%d err=%v", auth, want, err)
		}
	}
	io.WriteString(input, "network\n")
	input.Close()
	exited := make(chan error, 1)
	go func() { exited <- cmd.Wait() }()
	select {
	case err := <-exited:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("parent EOF left an orphan core")
	}
}
