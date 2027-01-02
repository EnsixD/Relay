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
	"sync/atomic"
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

func pipeLane(t testing.TB) (*muxSession, *muxSession, *muxStream, *muxStream) {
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
	y, _, _, _ := pipeLane(t)
	muxClientMu.Lock()
	before := muxLanes
	muxLanes = []*muxSession{x, y}
	muxClientMu.Unlock()
	defer func() { muxClientMu.Lock(); muxLanes = before; muxClientMu.Unlock() }()
	start := time.Now()
	_, err := x.openStream("unused.invalid:80", true)
	if err != errRetryLane || time.Since(start) > 1200*time.Millisecond {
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

func TestColdDialUsesFirstReadyAndReusesSpare(t *testing.T) {
	x, y, _, _ := pipeLane(t)
	muxClientMu.Lock()
	orig := muxLanes
	muxLanes = nil
	muxClientMu.Unlock()
	defer func() { muxClientMu.Lock(); muxLanes = orig; muxClientMu.Unlock() }()
	var calls atomic.Int32
	release := make(chan struct{})
	late := time.AfterFunc(2*time.Second, func() { close(release) })
	start := time.Now()
	s, tag := dialFirstPinned(func() (*muxSession, int, bool) {
		if calls.Add(1) == 1 {
			<-release
			return x, -4, false
		}
		return y, -3, false
	}, 25*time.Millisecond)
	if late.Stop() {
		close(release)
	}
	waitUntil(t, time.Second, func() bool { return muxLaneFilling.Load() == 0 })
	if s != y || tag != -3 || time.Since(start) > time.Second || calls.Load() != 2 {
		t.Fatal("first slow dial blocked the second")
	}
	muxClientMu.Lock()
	spare := pickLiveMuxLaneLocked()
	muxClientMu.Unlock()
	if spare != x {
		t.Fatal("late connection was wasted")
	}
	calls.Store(0)
	s, _ = dialFirstPinned(func() (*muxSession, int, bool) {
		calls.Add(1)
		return nil, -1, false
	}, time.Second)
	if s != nil || calls.Load() != 1 {
		t.Fatal("repeated a permanent failure")
	}
}

func TestNetworkNotificationsKeepLiveSockets(t *testing.T) {
	x, y, tx, rx := pipeLane(t)
	muxClientMu.Lock()
	orig := muxLanes
	muxLanes = []*muxSession{x, y}
	muxClientMu.Unlock()
	defer func() { muxClientMu.Lock(); muxLanes = orig; muxClientMu.Unlock() }()
	socket := func(m *muxSession) *laneSocket {
		m.resume.mu.Lock()
		defer m.resume.mu.Unlock()
		return m.resume.current
	}
	left, right := socket(x), socket(y)
	for range 10 {
		refreshNetwork()
	}
	waitUntil(t, 3*time.Second, func() bool { return !x.probing.Load() && !y.probing.Load() })
	if socket(x) != left || socket(y) != right {
		t.Fatal("address notification replaced a responsive socket")
	}
	before := x.recvVersion.Load()
	replacePipes(x, y)
	x.recoverSilent(before)
	if socket(x) == nil {
		t.Fatal("old timeout evicted a replacement socket")
	}
	payload := []byte("hello")
	if _, err := tx.Write(payload); err != nil {
		t.Fatal(err)
	}
	clear(payload)
	rx.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := io.ReadFull(rx, payload); err != nil || string(payload) != "hello" {
		t.Fatalf("caller-owned buffer reused: %q, %v", payload, err)
	}
}

func TestNetworkProbeIsolatesSilentSocket(t *testing.T) {
	a, b := net.Pipe()
	defer b.Close()
	s := newMuxSession(a, bufio.NewReader(a), false, newSessionID())
	defer s.closeAll()
	go io.Copy(io.Discard, b)
	s.probeNetwork()
	waitUntil(t, 3*time.Second, s.offline.Load)
	if s.closed.Load() {
		t.Fatal("network probe destroyed resumable streams")
	}
}

func TestSlowOpenDoesNotSwitchToSilentPeer(t *testing.T) {
	a, b := net.Pipe()
	defer b.Close()
	s := newMuxSession(a, bufio.NewReader(a), false, newSessionID())
	defer s.closeAll()
	go io.Copy(io.Discard, b)
	other := &muxSession{highCh: make(chan muxOutItem, 1)}
	muxClientMu.Lock()
	orig := muxLanes
	muxLanes = []*muxSession{s, other}
	muxClientMu.Unlock()
	defer func() { muxClientMu.Lock(); muxLanes = orig; muxClientMu.Unlock() }()
	go func() {
		select {
		case <-s.doneCh:
			return
		case <-other.highCh:
			s.mu.Lock()
			for _, st := range s.streams {
				st.openCh <- true
			}
			s.mu.Unlock()
		}
	}()
	st, err := s.openStream("unused.invalid:80", true)
	if err != nil {
		t.Fatal("abandoned the only responding lane", err)
	}
	st.Close()
}

func TestLoadAndAckBounds(t *testing.T) {
	muxClientMu.Lock()
	orig := muxLanes
	defer func() { muxLanes = orig; muxClientMu.Unlock() }()
	x, y := &muxSession{}, &muxSession{}
	muxLanes = []*muxSession{x, y}
	if needMuxLaneLocked() {
		t.Fatal("idle pool grew")
	}
	x.activeStreams.Store(4)
	if !needMuxLaneLocked() {
		t.Fatal("busy pool did not expand")
	}
	muxLanes = append(muxLanes, &muxSession{}, &muxSession{})
	x.activeStreams.Store(20)
	y.offline.Store(true)
	if needMuxLaneLocked() {
		t.Fatal("pool exceeded its cap")
	}
	now := time.Now()
	r := &resumeLane{current: &laneSocket{}, unansweredSince: now}
	if r.stalledSocket(now.Add(time.Hour)) != nil {
		t.Fatal("idle lane reported stalled")
	}
	r.pending = [][]byte{{1}}
	if r.stalledSocket(now.Add(time.Second)) != nil || r.stalledSocket(now.Add(6*time.Second)) != r.current {
		t.Fatal("missing or premature ACK timeout")
	}
}

func TestGracefulCloseDrainsFinalPayload(t *testing.T) {
	s := newMuxStream(&muxSession{}, 1)
	if !s.pushData([]byte("last bytes")) {
		t.Fatal("payload rejected")
	}
	s.markRemoteFin()
	s.forceClose()
	got, err := io.ReadAll(s)
	if err != nil || string(got) != "last bytes" {
		t.Fatal(string(got), err)
	}
}

func TestBusyLaneAndFirstFrameOrder(t *testing.T) {
	x, y, tx, rx := pipeLane(t)
	x.resume.outstanding.Store(512 << 10)
	if x.loadScore() <= y.loadScore() {
		t.Fatal("scheduler ignored unsent upload backlog")
	}
	x.resume.outstanding.Store(0)
	first, body := []byte("first"), bytes.Repeat([]byte{0xa5}, 64<<10)
	for _, block := range [][]byte{first, body, first} {
		if _, err := tx.Write(block); err != nil {
			t.Fatal(err)
		}
	}
	tx.CloseWrite()
	rx.SetReadDeadline(time.Now().Add(2 * time.Second))
	got, err := io.ReadAll(rx)
	if err != nil || !bytes.Equal(got, bytes.Join([][]byte{first, body, first}, nil)) {
		t.Fatalf("stream reordered or truncated: length %d, error %v", len(got), err)
	}
}

func BenchmarkResumeTransfer(b *testing.B) {
	_, _, tx, rx := pipeLane(b)
	block := make([]byte, 1<<20)
	rand.Read(block)
	done := make(chan error, 1)
	go func() {
		_, err := io.CopyN(io.Discard, rx, int64(len(block))*int64(b.N))
		done <- err
	}()
	b.ReportAllocs()
	b.SetBytes(int64(len(block)))
	b.ResetTimer()
	for range b.N {
		if _, err := tx.Write(block); err != nil {
			b.Fatal(err)
		}
	}
	if err := <-done; err != nil {
		b.Fatal(err)
	}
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
