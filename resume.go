package main

// Optional relay-resume-v1 extension inside the authenticated WebSocket.
// A lane keeps the application streams and their flow-control state when its
// TCP connection changes. Each binary message starts with two uint64 values:
// the sequence number (zero for ACK-only) and the last contiguous message
// received from the peer. Replaying a lost tail never repeats application I/O.
import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"sync"
	"sync/atomic"
	"time"
)

const (
	resumeProtocol = "relay-resume-v1"
	resumeWindow   = 8 << 20
	resumePackets  = 4096
	resumeGrace    = 25 * time.Second
	resumeBudget   = 20 * time.Second
)

var remoteLanes sync.Map // random session ID -> *resumeLane, only after REALITY and HTTP auth

func newSessionID() string {
	var id [32]byte
	rand.Read(id[:])
	return base64.RawURLEncoding.EncodeToString(id[:])
}

func validSessionID(s string) bool {
	if len(s) != 43 {
		return false
	}
	b, err := base64.RawURLEncoding.Strict().DecodeString(s)
	return err == nil && len(b) == 32
}

// A lease belongs to exactly one physical connection. Replacing it wakes all
// goroutines using the old socket, including a server's HTTP upgrade handler.
type laneSocket struct {
	conn   net.Conn
	reader *bufio.Reader
	wake   chan struct{}
	done   chan struct{}
	pong   chan []byte
}

func (w *laneSocket) notify() {
	select {
	case w.wake <- struct{}{}:
	default:
	}
}
func (w *laneSocket) close() {
	close(w.done)
	w.conn.SetDeadline(time.Now())
	w.conn.Close()
}

type resumeLane struct {
	owner           *muxSession
	id              string
	mu              sync.Mutex
	ready           *sync.Cond
	current         *laneSocket
	expires         *time.Timer
	closed          bool
	acked, received uint64
	pending         [][]byte
	buffered        int
	outstanding     atomic.Int64 // byte count for scheduling without taking the lane lock
	unansweredSince time.Time
	ackTimer        *time.Timer
	ackBytes        int
}

func newResumeLane(m *muxSession, id string) *resumeLane {
	r := &resumeLane{owner: m, id: id}
	r.ready = sync.NewCond(&r.mu)
	if !m.isClient {
		remoteLanes.Store(id, r)
	}
	return r
}

func (r *resumeLane) attach(c net.Conn, br *bufio.Reader) *laneSocket {
	w := &laneSocket{conn: c, reader: br, wake: make(chan struct{}, 1), done: make(chan struct{}), pong: make(chan []byte, 4)}
	r.mu.Lock()
	if r.closed || r.owner.closed.Load() {
		r.mu.Unlock()
		w.close()
		return nil
	}
	old := r.current
	if r.expires != nil {
		r.expires.Stop()
		r.expires = nil
	}
	r.current = w
	if len(r.pending) > 0 {
		r.unansweredSince = time.Now()
	}
	r.owner.lastRecv.Store(time.Now().UnixNano())
	r.owner.recvVersion.Add(1)
	r.owner.suspectUntil.Store(0)
	r.owner.offline.Store(false)
	r.ready.Broadcast()
	r.mu.Unlock()
	if old != nil {
		old.close()
	}
	if r.owner.isClient {
		notifyMuxChange()
	}
	go r.writeSocket(w)
	return w
}

func (r *resumeLane) close() {
	r.mu.Lock()
	r.closed = true
	w := r.current
	r.current = nil
	if r.expires != nil {
		r.expires.Stop()
	}
	if r.ackTimer != nil {
		r.ackTimer.Stop()
	}
	r.pending = nil
	r.buffered = 0
	r.outstanding.Store(0)
	r.ready.Broadcast()
	r.mu.Unlock()
	if !r.owner.isClient {
		remoteLanes.CompareAndDelete(r.id, r)
	}
	if w != nil {
		w.close()
	}
}

func (r *resumeLane) detach(w *laneSocket) {
	r.mu.Lock()
	if r.closed || r.current == nil || (w != nil && r.current != w) {
		r.mu.Unlock()
		return
	}
	old := r.current
	r.current = nil
	r.owner.offline.Store(true)
	if !r.owner.isClient {
		var expiry *time.Timer
		expiry = time.AfterFunc(resumeGrace, func() {
			r.mu.Lock()
			abandoned := r.current == nil && r.expires == expiry && !r.closed
			if abandoned {
				r.closed = true
			}
			r.mu.Unlock()
			if abandoned {
				r.owner.closeAll()
			}
		})
		r.expires = expiry
	}
	r.mu.Unlock()
	if r.owner.isClient {
		go r.redial()
	}
	old.close()
}

func (r *resumeLane) redial() {
	ctx, cancel := context.WithTimeout(context.Background(), resumeBudget)
	defer cancel()
	stop := context.AfterFunc(ctx, func() {
		if errors.Is(ctx.Err(), context.DeadlineExceeded) {
			r.owner.closeAll()
		}
	})
	defer stop()
	start := time.Now()
	for attempt := 0; ctx.Err() == nil && !r.owner.closed.Load(); attempt++ {
		if attempt > 0 {
			var jitter [1]byte
			rand.Read(jitter[:])
			delay := time.Duration(min(1200, 100<<min(4, attempt-1)))*time.Millisecond + time.Duration(jitter[0]%110)*time.Millisecond
			select {
			case <-ctx.Done():
				r.owner.closeAll()
				return
			case <-r.owner.doneCh:
				return
			case <-time.After(delay):
			}
		}
		deadline := 1700 * time.Millisecond
		if attempt >= 2 {
			deadline = 3500 * time.Millisecond
		}
		try, stopTry := context.WithTimeout(ctx, deadline)
		c, hostHdr, _, err := dialPinnedMuxTLS(try, cfg.Proxy)
		stopTry()
		if err != nil {
			continue
		}
		br, _, code, err := requestMuxUpgrade(c, cfg.Proxy, hostHdr, r.id)
		if err == nil && ctx.Err() == nil {
			if r.attach(c, br) != nil {
				diagLog("mux lane resumed in %dms", time.Since(start).Milliseconds())
			}
			return
		}
		c.Close()
		if code == 410 || code == 401 || code == 403 {
			break
		}
	}
	r.owner.closeAll()
}

// enqueue takes ownership of frame. Bound both retained bytes and packet count.
func (r *resumeLane) enqueue(frame []byte) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	for !r.closed && (r.buffered+len(frame) > resumeWindow || len(r.pending) >= resumePackets) {
		r.ready.Wait()
	}
	if r.closed {
		return io.ErrClosedPipe
	}
	if len(r.pending) == 0 {
		r.unansweredSince = time.Now()
	}
	r.pending = append(r.pending, frame)
	r.buffered += len(frame)
	r.outstanding.Store(int64(r.buffered))
	if r.current != nil {
		r.current.notify()
	}
	return nil
}

func (r *resumeLane) scheduleAckLocked(n int) {
	r.ackBytes += n
	if r.ackBytes >= 128<<10 {
		r.ackBytes = 0
		if r.current != nil {
			r.current.notify()
		}
	} else if r.ackTimer == nil {
		r.ackTimer = time.AfterFunc(25*time.Millisecond, func() {
			r.mu.Lock()
			r.ackTimer = nil
			r.ackBytes = 0
			if r.current != nil {
				r.current.notify()
			}
			r.mu.Unlock()
		})
	}
}

// One writer per physical socket. Only the logical queue is shared across
// reattachments. A late write or read from a replaced socket cannot detach it.
func (r *resumeLane) writeSocket(w *laneSocket) {
	defer r.detach(w)
	rng := newFastRng()
	bw := bufio.NewWriterSize(w.conn, 64<<10)
	var scratch, packet []byte
	var sent, reported uint64
	initial := true
	for {
		r.mu.Lock()
		if r.current != w || r.closed {
			r.mu.Unlock()
			return
		}
		if sent < r.acked {
			sent = r.acked
		}
		received := r.received
		count := min(4, len(r.pending)-int(sent-r.acked))
		var batch [4][]byte
		if count > 0 {
			copy(batch[:], r.pending[int(sent-r.acked):][:count])
		}
		r.mu.Unlock()
		var pong []byte
		if count == 0 && !initial && reported == received {
			select {
			case <-w.done:
				return
			case <-w.wake:
				continue
			case pong = <-w.pong:
			}
		}
		if err := w.conn.SetWriteDeadline(time.Now().Add(8 * time.Second)); err != nil {
			return
		}
		if pong != nil {
			if wsWriteFrameFast(bw, &rng, 0x0a, pong, r.owner.isClient, &scratch) != nil {
				return
			}
		} else {
			for i := 0; i < max(1, count); i++ {
				seq := uint64(0)
				if count > 0 {
					sent++
					seq = sent
				}
				need := 16 + len(batch[i])
				if cap(packet) < need {
					packet = make([]byte, need)
				}
				packet = packet[:need]
				binary.BigEndian.PutUint64(packet, seq)
				binary.BigEndian.PutUint64(packet[8:], received)
				copy(packet[16:], batch[i])
				if wsWriteFrameFast(bw, &rng, 2, packet, r.owner.isClient, &scratch) != nil {
					return
				}
			}
			reported = received
			initial = false
		}
		if bw.Flush() != nil {
			return
		}
	}
}

// The mux reader is the only consumer, even across a network handoff.
func (r *resumeLane) read() ([]byte, error) {
	for {
		r.mu.Lock()
		for r.current == nil && !r.closed {
			r.ready.Wait()
		}
		w := r.current
		closed := r.closed
		r.mu.Unlock()
		if closed {
			return nil, io.ErrClosedPipe
		}
		raw, err := wsReadBinary(w.reader, func(b []byte) {
			select {
			case w.pong <- b:
			default:
			}
		})
		if err != nil {
			r.detach(w)
			continue
		}
		r.mu.Lock()
		if r.current != w {
			r.mu.Unlock()
			continue
		}
		if len(raw) < 16 {
			r.mu.Unlock()
			return nil, errors.New("short resume frame")
		}
		seq, ack := binary.BigEndian.Uint64(raw), binary.BigEndian.Uint64(raw[8:])
		if ack > r.acked+uint64(len(r.pending)) || seq > r.received+1 || (seq == 0 && len(raw) != 16) {
			r.mu.Unlock()
			return nil, errors.New("invalid resume sequence")
		}
		if ack > r.acked {
			consumed := int(ack - r.acked)
			for i, b := range r.pending[:consumed] {
				r.buffered -= len(b)
				r.pending[i] = nil
			}
			r.pending = r.pending[consumed:]
			r.outstanding.Store(int64(r.buffered))
			r.acked = ack
			if len(r.pending) > 0 {
				r.unansweredSince = time.Now()
			}
			r.ready.Broadcast()
		}
		r.owner.lastRecv.Store(time.Now().UnixNano())
		r.owner.recvVersion.Add(1)
		if seq == 0 {
			r.mu.Unlock()
			continue
		}
		if seq <= r.received {
			w.notify()
			r.mu.Unlock()
			continue
		}
		r.received = seq
		r.scheduleAckLocked(len(raw))
		r.mu.Unlock()
		return raw[16:], nil
	}
}

// A stalled upload or established HTTP/2 session may have no new OPENs.
// Track unacknowledged frames, not the age of an idle connection.
func (r *resumeLane) stalledSocket(now time.Time) *laneSocket {
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.pending) != 0 && now.Sub(r.unansweredSince) >= 5*time.Second {
		return r.current
	}
	return nil
}

// Check progress and capture the socket together. A delayed timeout from a
// previous network must never tear down a newly attached socket.
func (m *muxSession) recoverSilent(version uint64) {
	if m.resume == nil {
		if m.recvVersion.Load() == version {
			m.closeAll()
		}
		return
	}
	r := m.resume
	r.mu.Lock()
	w := r.current
	stale := w != nil && m.recvVersion.Load() == version
	r.mu.Unlock()
	if stale {
		r.detach(w)
	}
}

// OS address notifications also fire for unrelated adapter changes. Probe each
// lane independently, coalescing bursts. Any ACK or payload proves liveness.
func (m *muxSession) probeNetwork() {
	if m.closed.Load() || m.offline.Load() || !m.probing.CompareAndSwap(false, true) {
		return
	}
	version := m.recvVersion.Load()
	go func() {
		defer m.probing.Store(false)
		for _, delay := range []time.Duration{900 * time.Millisecond, 1100 * time.Millisecond} {
			if m.sendFrame(muxPing, 0, nil, 0) != nil {
				return
			}
			select {
			case <-m.doneCh:
				return
			case <-time.After(delay):
			}
			if m.offline.Load() || m.recvVersion.Load() != version {
				return
			}
		}
		// A legacy session cannot replay streams. Leave it to the regular
		// keepalive instead of forcing an early, destructive reset.
		if m.resume != nil {
			m.recoverSilent(version)
		}
	}()
}

func refreshNetwork() {
	muxClientMu.Lock()
	lanes := append([]*muxSession(nil), muxLanes...)
	muxClientMu.Unlock()
	for _, m := range lanes {
		m.probeNetwork()
	}
}
