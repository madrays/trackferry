package takeover

import (
	"context"
	"database/sql"
	"errors"
	"io"
	"log/slog"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/routing"
	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/xiaomi"
)

type sleepSpeaker struct {
	*fakeSpeaker
	paused bool
}

func (s *sleepSpeaker) PlayerOp(ctx context.Context, dev, op string) error {
	s.mu.Lock()
	s.paused = op == ControlPause
	s.mu.Unlock()
	return s.fakeSpeaker.PlayerOp(ctx, dev, op)
}

func (s *sleepSpeaker) PlayURL(ctx context.Context, dev, hardware, url string) error {
	s.mu.Lock()
	s.paused = false
	s.mu.Unlock()
	return s.fakeSpeaker.PlayURL(ctx, dev, hardware, url)
}

func (s *sleepSpeaker) PlayStatus(ctx context.Context, dev string) (xiaomi.PlayStatus, error) {
	p, err := s.fakeSpeaker.PlayStatus(ctx, dev)
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.paused && p.Playing() {
		p.Status = xiaomi.PlayPaused
	}
	return p, err
}

func TestSleepTimerPausesAcrossTrackChanges(t *testing.T) {
	for _, length := range []time.Duration{14 * time.Second, time.Minute} {
		t.Run(length.String(), func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				e, sp, st := setup(t)
				ctx := t.Context()
				s := &sleepSpeaker{fakeSpeaker: sp}
				e.sp = prompt{s}
				e.timing = DefaultTiming
				if _, err := st.SyncDevices(ctx, []store.DiscoveredDevice{{DeviceID: "d1", Hardware: "LX06"}}, time.Now()); err != nil {
					t.Fatal(err)
				}
				if _, err := st.SetDeviceMode(ctx, "d1", store.ModeTakeover); err != nil {
					t.Fatal(err)
				}
				d := &Dispatcher{Store: st, Engine: e}
				if err := e.StartSleepTimers(ctx, d, nil); err != nil {
					t.Fatal(err)
				}
				r := req(sp)
				r.Kind = "push"
				r.Track.Length = time.Hour
				if _, err := e.Start(ctx, r); err != nil {
					t.Fatal(err)
				}
				time.Sleep(10 * time.Second)
				phone, shutdown := context.WithCancel(ctx)
				plan, err := e.SetSleepTimer(phone, "d1", 1, "", nil)
				shutdown()
				if err != nil || plan.State != "active" || plan.DeadlineMS-plan.ServerNowMS != 60000 {
					t.Fatal(plan, err)
				}
				time.Sleep(50 * time.Second)
				// A real mutex wait is not a durable synctest wait. Let the previous
				// runner finish its final SQLite write before registering the next.
				e.CancelRun("d1", e.device("d1").runID)
				<-e.device("d1").runDone
				r.Track.Length = length
				r.Track.Resume = func(context.Context, time.Duration) (Track, time.Duration, error) {
					t.Error("automatic restart")
					return Track{}, 0, context.Canceled
				}
				ended := make(chan End, 1)
				r.Ended = func(how End) { ended <- how }
				if _, err := e.Start(ctx, r); err != nil {
					t.Fatal(err)
				}
				time.Sleep(25 * time.Second)
				state, err := e.SleepTimer(ctx, "d1")
				p, _ := s.PlayStatus(ctx, "d1")
				if err != nil || state.State != "idle" || p.Status != xiaomi.PlayPaused || len(sp.urls()) != 2 || len(ended) != 0 {
					t.Fatalf("timer=%+v err=%v status=%d pushes=%d ended=%v", state, err, p.Status, len(sp.urls()), len(ended))
				}
				if err := e.Press(ctx, "d1", ControlPlay); err != nil {
					t.Fatal(err)
				}
				time.Sleep(time.Second)
				if p, _ := s.PlayStatus(ctx, "d1"); !p.Playing() {
					t.Fatal("manual resume did not work")
				}
				e.CancelRun("d1", e.device("d1").runID)
				if how := <-ended; how != EndOther {
					t.Fatalf("unexpected end: %v", how)
				}
			})
		})
	}
}

func startTimerTest(t *testing.T, ctx context.Context, st *store.Store, s Speaker) (*Engine, *Dispatcher) {
	t.Helper()
	e := New(s, st, slog.New(slog.NewTextHandler(io.Discard, nil)), DefaultTiming)
	d := &Dispatcher{Engine: e, Store: st, Log: e.log}
	if err := e.StartSleepTimers(ctx, d, nil); err != nil {
		t.Fatal(err)
	}
	return e, d
}

func timerDevices(t *testing.T, st *store.Store) {
	t.Helper()
	ctx := t.Context()
	if _, err := st.SyncDevices(ctx, []store.DiscoveredDevice{{DeviceID: "d1", Hardware: "LX06"}, {DeviceID: "d2", Hardware: "LX06"}}, time.Now()); err != nil {
		t.Fatal(err)
	}
	for _, id := range []string{"d1", "d2"} {
		if _, err := st.SetDeviceMode(ctx, id, store.ModeTakeover); err != nil {
			t.Fatal(err)
		}
	}
}

func TestSleepTimerReopen(t *testing.T) {
	for _, tc := range []struct {
		name    string
		offline time.Duration
		other   bool
		want    string
	}{
		{"future", 20 * time.Second, false, "idle"},
		{"just missed", 65 * time.Second, false, "idle"},
		{"expired", 5 * time.Minute, false, "failed"},
		{"external", 65 * time.Second, true, "failed"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				path := filepath.Join(t.TempDir(), "test.db")
				ctx, shutdown := context.WithCancel(t.Context())
				st, err := store.Open(ctx, path)
				if err != nil {
					t.Fatal(err)
				}
				timerDevices(t, st)
				s := &sleepSpeaker{fakeSpeaker: newSpeaker()}
				e, d := startTimerTest(t, ctx, st, s)
				if err := d.SetVoiceSleepTimer(ctx, "d1", 1); err != nil {
					t.Fatal(err)
				}
				r := req(s.fakeSpeaker)
				r.Kind = "push"
				r.Track.Length = time.Hour
				run, err := e.Start(ctx, r)
				if err != nil {
					t.Fatal(err)
				}
				time.Sleep(10 * time.Second)
				before, err := e.SleepTimer(ctx, "d1")
				if err != nil {
					t.Fatal(err)
				}
				shutdown()
				e.CancelRun("d1", run.ID)
				<-e.device("d1").runDone
				if err := st.Close(); err != nil {
					t.Fatal(err)
				}
				if tc.other {
					s.playing = "foreign"
				}
				time.Sleep(tc.offline)
				ctx = t.Context()
				db, err := store.Open(ctx, path)
				if err != nil {
					t.Fatal(err)
				}
				defer db.Close()
				e, _ = startTimerTest(t, ctx, db, s)
				if tc.offline < time.Minute {
					state, err := e.SleepTimer(ctx, "d1")
					if err != nil || state.State != "active" || state.Revision != before.Revision || state.DeadlineMS != before.DeadlineMS {
						t.Fatal(state, err)
					}
				}
				time.Sleep(time.Minute)
				state, err := e.SleepTimer(ctx, "d1")
				if err != nil || state.State != tc.want || s.paused != (tc.want == "idle") || state.State == "failed" && state.Message == "" {
					t.Fatalf("after reopen: %+v paused=%v err=%v", state, s.paused, err)
				}
			})
		})
	}
}

func TestSleepTimerFencesAdvance(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		d, _, q, _ := queueSetup(t)
		sp := newSpeaker()
		sp.playing = ""
		ctx := t.Context()
		e := New(sp, d.Store, d.Log, DefaultTiming)
		d.Engine = e
		if err := e.StartSleepTimers(ctx, d, nil); err != nil {
			t.Fatal(err)
		}
		if err := d.SetVoiceSleepTimer(ctx, "d1", 1); err != nil {
			t.Fatal(err)
		}
		preparing, release, done := make(chan struct{}), make(chan struct{}), make(chan struct{})
		next := d.Next
		d.Next = func(id int64, list string) (*routing.Route, bool) {
			close(preparing)
			<-release
			return next(id, list)
		}
		ended := d.turn(q)
		time.Sleep(59 * time.Second)
		go func() { defer close(done); ended(EndPlayed) }()
		<-preparing
		time.Sleep(3 * time.Second)
		if state, err := e.SleepTimer(ctx, "d1"); err != nil || state.State != "idle" || d.queued("d1") != nil {
			t.Fatal(state, err)
		}
		close(release)
		<-done
		time.Sleep(time.Second)
		if len(sp.urls()) != 0 || e.Playing("d1") {
			t.Fatal("old queue started a new run")
		}
	})
}

func TestSleepTimerConditionalWrites(t *testing.T) {
	ctx := t.Context()
	_, sp, st := setup(t)
	timerDevices(t, st)
	e, d := startTimerTest(t, ctx, st, sp)
	if err := d.SetVoiceSleepTimer(ctx, "d1", 15); err != nil {
		t.Fatal(err)
	}
	first, err := e.SleepTimer(ctx, "d1")
	if err != nil {
		t.Fatal(err)
	}
	if err := d.SetVoiceSleepTimer(ctx, "d2", 30); err != nil {
		t.Fatal(err)
	}
	type write struct {
		plan SleepTimer
		err  error
	}
	done := make(chan write, 2)
	for _, m := range []int{0, 15} {
		go func() {
			p, err := e.SetSleepTimer(ctx, "d1", m, "", &first.Revision)
			done <- write{p, err}
		}()
	}
	a, b := <-done, <-done
	if a.err != nil {
		a, b = b, a
	}
	if a.err != nil || !errors.Is(b.err, store.ErrSleepConflict) || a.plan.Revision == first.Revision {
		t.Fatal(a, b)
	}
	newer, err := e.SetSleepTimer(ctx, "d1", 45, "", &a.plan.Revision)
	if err != nil {
		t.Fatal(err)
	}
	e.fireSleep(ctx, "d1", first.Revision)
	got, err := e.SleepTimer(ctx, "d1")
	if err != nil || got.Revision != newer.Revision || got.State != "active" || len(sp.calls) != 0 {
		t.Fatal(got, err)
	}
	if err := d.SetVoiceSleepTimer(ctx, "d1", 0); err != nil {
		t.Fatal(err)
	}
	e.fireSleep(ctx, "d1", newer.Revision)
	if got, err := e.SleepTimer(ctx, "d1"); err != nil || got.State != "idle" || len(sp.calls) != 0 {
		t.Fatal(got, err)
	}
	if got, err := e.SleepTimer(ctx, "d2"); err != nil || got.State != "active" {
		t.Fatal(got, err)
	}
}

func TestSleepTimerLosesBinding(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		_, sp, st := setup(t)
		timerDevices(t, st)
		e, d := startTimerTest(t, ctx, st, sp)
		for _, dev := range []string{"d1", "d2"} {
			if err := d.SetVoiceSleepTimer(ctx, dev, 1); err != nil {
				t.Fatal(err)
			}
		}
		// One speaker leaves and rejoins, the other changes accounts under the same ID.
		if _, err := st.SyncDevices(ctx, []store.DiscoveredDevice{{DeviceID: "d2", Hardware: "LX06", Account: "other"}}, time.Now()); err != nil {
			t.Fatal(err)
		}
		timerDevices(t, st)
		time.Sleep(2 * time.Minute)
		for _, dev := range []string{"d1", "d2"} {
			if got, err := e.SleepTimer(ctx, dev); err != nil || got.State != "idle" {
				t.Fatal(got, err)
			}
		}
		if len(sp.calls) != 0 {
			t.Fatal("stale plan touched rebound speaker")
		}
	})
}

func TestSleepTimerScopeAndRetries(t *testing.T) {
	for _, tc := range []struct {
		name, kind string
		failed     bool
		actions    []string
	}{
		{"already paused", "push", false, nil},
		{"offline", "push", true, nil},
		{"external", "push", true, nil},
		{"alarm", "alarm", true, nil},
		{"ignored pause", "push", false, []string{"pause", "pause", "stop"}},
		{"ignored all", "push", true, []string{"pause", "pause", "stop"}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				ctx := t.Context()
				_, sp, st := setup(t)
				timerDevices(t, st)
				e, d := startTimerTest(t, ctx, st, sp)
				r := req(sp)
				r.Kind = tc.kind
				r.Track.Length = time.Hour
				if err := d.SetVoiceSleepTimer(ctx, "d1", 1); err != nil {
					t.Fatal(err)
				}
				run, err := e.Start(ctx, r)
				if err != nil {
					t.Fatal(err)
				}
				time.Sleep(59 * time.Second)
				sp.mu.Lock()
				sp.calls = nil
				switch tc.name {
				case "already paused":
					sp.playing = ""
				case "offline":
					sp.statusOK = false
				case "external":
					sp.playing = "another-source"
				case "ignored all":
					sp.stubborn = 99
				}
				sp.mu.Unlock()
				time.Sleep(10 * time.Second)
				state, err := e.SleepTimer(ctx, "d1")
				if err != nil || tc.failed && (state.State != "failed" || state.Message == "") || !tc.failed && state.State != "idle" {
					t.Fatal(state, err)
				}
				sp.mu.Lock()
				var actions []string
				for _, op := range sp.calls {
					if op != "status" {
						actions = append(actions, op)
					}
				}
				sp.mu.Unlock()
				if !slices.Equal(actions, tc.actions) {
					t.Errorf("unexpected controls: %v", actions)
				}
				if tc.kind == "alarm" && !e.Playing("d1") {
					t.Error("alarm stopped")
				}
				e.CancelRun("d1", run.ID)
				<-e.device("d1").runDone
			})
		})
	}
}

// SQLite aborts a write before commit. Removing the trigger later must let
// the scheduler finish without sending another operation to the speaker.
func TestSleepTimerStoreRecovery(t *testing.T) {
	for _, stage := range []string{"read", "claim", "complete", "cancel", "replace", "prolonged"} {
		t.Run(stage, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				ctx := t.Context()
				path := filepath.Join(t.TempDir(), "sleep.db")
				st, err := store.Open(ctx, path)
				if err != nil {
					t.Fatal(err)
				}
				defer st.Close()
				timerDevices(t, st)
				sp := newSpeaker()
				sp.playing = ""
				e, d := startTimerTest(t, ctx, st, sp)
				if err := d.SetVoiceSleepTimer(ctx, "d1", 1); err != nil {
					t.Fatal(err)
				}
				db, err := sql.Open("sqlite", "file:"+path)
				if err != nil {
					t.Fatal(err)
				}
				defer db.Close()
				exec := func(query string) {
					t.Helper()
					if _, err := db.ExecContext(ctx, query); err != nil {
						t.Fatal(err)
					}
				}
				event := "UPDATE OF state"
				if stage == "complete" {
					event = "DELETE"
				}
				if stage == "read" {
					exec("ALTER TABLE speaker_sleep RENAME TO test_unavailable")
				} else {
					exec("CREATE TRIGGER fault BEFORE " + event + " ON speaker_sleep BEGIN SELECT RAISE(ABORT,'test fault'); END;")
				}
				time.Sleep(time.Minute + 100*time.Millisecond)
				synctest.Wait()
				if stage == "read" {
					exec("ALTER TABLE test_unavailable RENAME TO speaker_sleep")
				} else {
					if stage == "complete" {
						time.Sleep(350 * time.Millisecond)
						synctest.Wait()
					}
					if stage == "prolonged" {
						time.Sleep(20 * time.Second)
					}
					exec("DROP TRIGGER fault")
				}
				want := "idle"
				switch stage {
				case "replace":
					if err := d.SetVoiceSleepTimer(ctx, "d1", 5); err != nil {
						t.Fatal(err)
					}
					want = "active"
				case "cancel":
					if err := d.SetVoiceSleepTimer(ctx, "d1", 0); err != nil {
						t.Fatal(err)
					}
				case "prolonged":
					want = "failed"
				}
				time.Sleep(12 * time.Second)
				got, err := e.SleepTimer(ctx, "d1")
				if err != nil || got.State != want {
					t.Fatalf("after fault: %+v, err=%v", got, err)
				}
				sp.mu.Lock()
				defer sp.mu.Unlock()
				if stage == "replace" || stage == "cancel" || stage == "prolonged" {
					if len(sp.calls) != 0 {
						t.Fatalf("stale callback: %v", sp.calls)
					}
				} else if !slices.Equal(sp.calls, []string{"status", "status"}) {
					t.Fatalf("unexpected checks: %v", sp.calls)
				}
			})
		})
	}
}

func TestSleepTimerFencesManualPreparation(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		d, _, _, _ := queueSetup(t)
		sp := newSpeaker()
		sp.playing = ""
		ctx := t.Context()
		e := New(sp, d.Store, d.Log, DefaultTiming)
		d.Engine = e
		if err := e.StartSleepTimers(ctx, d, nil); err != nil {
			t.Fatal(err)
		}
		if err := d.SetVoiceSleepTimer(ctx, "d1", 1); err != nil {
			t.Fatal(err)
		}
		dev, err := d.Store.Device(ctx, "d1")
		if err != nil {
			t.Fatal(err)
		}
		next := d.Next
		d.Next = func(id int64, list string) (*routing.Route, bool) {
			time.Sleep(65 * time.Second)
			return next(id, list)
		}
		run, err := d.PlayList(ctx, dev, "列表", []int64{1}, 1)
		if err == nil {
			e.CancelRun("d1", run.ID)
			<-e.device("d1").runDone
			t.Fatal("a request prepared before the deadline started afterward")
		}
		if len(sp.urls()) != 0 {
			t.Fatal("late push")
		}
	})
}

func TestSleepTimerRetiresEndedStream(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		_, sp, st := setup(t)
		timerDevices(t, st)
		e, d := startTimerTest(t, ctx, st, sp)
		r := req(sp)
		r.Kind = "push"
		r.Track.Length = time.Hour
		run, err := e.Start(ctx, r)
		if err != nil {
			t.Fatal(err)
		}
		time.Sleep(15 * time.Second)
		if err := d.SetVoiceSleepTimer(ctx, "d1", 1); err != nil {
			t.Fatal(err)
		}
		p, err := st.SpeakerSleep(ctx, "d1")
		if err != nil || p.AudioID == "" {
			t.Fatal("missing recovery record", err)
		}
		e.CancelRun("d1", run.ID)
		<-e.device("d1").runDone
		p, err = st.SpeakerSleep(ctx, "d1")
		if err != nil || p.AudioID != "" || p.State != "active" {
			t.Fatal("ended playback still eligible after restart", err)
		}
	})
}

func TestSleepTimerLaterResumeWins(t *testing.T) {
	ctx := t.Context()
	_, sp, st := setup(t)
	timerDevices(t, st)
	e, _ := startTimerTest(t, ctx, st, sp)
	now := time.Now()
	e.now = func() time.Time { return now }
	p, err := e.SetSleepTimer(ctx, "d1", 1, "", nil)
	if err != nil {
		t.Fatal(err)
	}
	now = now.Add(2 * time.Minute)
	if err := e.Press(ctx, "d1", ControlPlay); err != nil {
		t.Fatal(err)
	}
	e.fireSleep(ctx, "d1", p.Revision)
	state, err := e.SleepTimer(ctx, "d1")
	if err != nil || state.State != "failed" || !slices.Equal(sp.calls, []string{"play"}) {
		t.Fatal(state, sp.calls, err)
	}
}

// A status read may return after the member who set the timer lost access.
type sleepReadSpeaker struct {
	*sleepSpeaker
	onRead func(*xiaomi.PlayStatus)
}

func (s *sleepReadSpeaker) PlayStatus(ctx context.Context, dev string) (xiaomi.PlayStatus, error) {
	p, err := s.sleepSpeaker.PlayStatus(ctx, dev)
	s.onRead(&p)
	return p, err
}

func TestSleepTimerRevokeWhileReading(t *testing.T) {
	for _, stage := range []string{"before control", "after control"} {
		t.Run(stage, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				sent := stage == "after control"
				ctx := t.Context()
				d, _, q, _ := queueSetup(t)
				member, err := d.Store.CreateMember(ctx, "sleep", "成员", store.AdminCredential{Hash: []byte{1}, Salt: []byte{1}, Iterations: 1})
				if err != nil {
					t.Fatal(err)
				}
				waiting, release := make(chan struct{}, 1), make(chan struct{})
				deadline := time.Now().Add(time.Minute)
				sp := newSpeaker()
				s := &sleepReadSpeaker{&sleepSpeaker{fakeSpeaker: sp}, func(p *xiaomi.PlayStatus) {
					if !time.Now().Before(deadline) && (!sent || p.Status == xiaomi.PlayPaused) {
						select {
						case waiting <- struct{}{}:
						default:
						}
						<-release
					}
				}}
				e := New(s, d.Store, d.Log, DefaultTiming)
				d.Engine = e
				if err := e.StartSleepTimers(ctx, d, nil); err != nil {
					t.Fatal(err)
				}
				if _, err := e.SetSleepTimer(ctx, "d1", 1, strconv.FormatInt(member.ID, 10), nil); err != nil {
					t.Fatal(err)
				}
				r := req(sp)
				r.Kind, r.Track.Length, r.Ended = "push", time.Hour, d.turn(q)
				run, err := e.Start(ctx, r)
				if err != nil {
					t.Fatal(err)
				}
				time.Sleep(59 * time.Second)
				prep, current, cancel := d.begin(ctx, "d1")
				defer cancel()
				sp.mu.Lock()
				sp.calls = nil
				sp.mu.Unlock()
				<-waiting
				if p, err := e.SleepTimer(ctx, "d1"); err != nil || p.State != "stopping" {
					t.Fatal(p, err)
				}
				if _, err := d.Store.UpdateUserWithPolicy(ctx, member.ID, nil, nil, nil, store.LocalOnly); err != nil {
					t.Fatal(err)
				}
				close(release)
				time.Sleep(5 * time.Second)
				if p, err := e.SleepTimer(ctx, "d1"); err != nil || p.State != "failed" || p.Message == "" {
					t.Fatal(p, err)
				}
				if current() == sent || (prep.Err() == nil) == sent {
					t.Error("pending request did not follow control attempt")
				}
				if e.Playing("d1") == sent || (d.queued("d1") == q) == sent {
					t.Error("watch or queue did not follow control attempt")
				}
				sp.mu.Lock()
				var ops []string
				for _, op := range sp.calls {
					if op != "status" {
						ops = append(ops, op)
					}
				}
				if sent && !slices.Equal(ops, []string{"pause"}) || !sent && len(ops) > 0 {
					t.Errorf("unexpected controls: %v", ops)
				}
				sp.mu.Unlock()
				e.CancelRun("d1", run.ID)
				<-e.device("d1").runDone
			})
		})
	}
}

func TestSleepTimerAudioOwnership(t *testing.T) {
	for _, tc := range []struct {
		name, api, transfer string
		blankAfter          time.Duration
		pause               bool
	}{
		{"slow start", xiaomi.PlayAPIMusic, "complete", 2 * time.Minute, true},
		{"custom cover HEAD", xiaomi.PlayAPIMusic, "head", 2 * time.Minute, false},
		{"custom cover URL complete", xiaomi.PlayAPIURL, "complete", 2 * time.Minute, false},
		{"custom cover music", xiaomi.PlayAPIMusic, "complete", 2 * time.Minute, true},
		{"music loses its ID", xiaomi.PlayAPIMusic, "open", 58 * time.Second, false},
		{"music retains its ID", xiaomi.PlayAPIMusic, "complete", 2 * time.Minute, true},
		{"URL HEAD only", xiaomi.PlayAPIURL, "head", 0, false},
		{"URL downloaded", xiaomi.PlayAPIURL, "complete", 0, false},
		{"URL still streaming", xiaomi.PlayAPIURL, "open", 0, true},
		{"URL shared cover streaming", xiaomi.PlayAPIURL, "open", 2 * time.Minute, true},
		{"URL shared cover complete", xiaomi.PlayAPIURL, "complete", 2 * time.Minute, false},
		{"music HEAD shared cover", xiaomi.PlayAPIMusic, "head", 2 * time.Minute, false},
		{"URL loses its ID", xiaomi.PlayAPIURL, "open", 58 * time.Second, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				ctx := t.Context()
				_, sp, st := setup(t)
				timerDevices(t, st)
				start := time.Now()
				custom := strings.HasPrefix(tc.name, "custom")
				blank := start.Add(tc.blankAfter)
				s := &sleepReadSpeaker{&sleepSpeaker{fakeSpeaker: sp}, func(p *xiaomi.PlayStatus) {
					if tc.name == "slow start" && time.Since(start) < 9*time.Second {
						p.Status = xiaomi.PlayStopped
					}
					if custom && p.Playing() {
						p.AudioID = "12345"
					}
					if !time.Now().Before(blank) {
						p.AudioID = ""
					}
				}}
				e, d := startTimerTest(t, ctx, st, s)
				if err := d.SetVoiceSleepTimer(ctx, "d1", 1); err != nil {
					t.Fatal(err)
				}
				r := req(sp)
				r.Kind, r.Track.Length, r.ForcePlayAPI = "push", time.Hour, tc.api
				if custom {
					r.AudioID = "12345"
				}
				root := t.TempDir()
				if err := os.WriteFile(filepath.Join(root, "sample.mp3"), make([]byte, 128<<10), 0600); err != nil {
					t.Fatal(err)
				}
				srv := stream.New("http://music.example.com", root)
				h, err := srv.Song("sample.mp3", "样例", time.Hour)
				if err != nil {
					t.Fatal(err)
				}
				r.Track.Fetched, r.Track.Lost = h.Fetched(), h.Lost
				ApplyTrackRoute(&r.Track, h, store.Device{}, srv)
				// The fake receiver can request just headers, finish the entire
				// download, or keep a body transfer in progress across expiry.
				release, done := make(chan struct{}), make(chan struct{})
				if tc.transfer == "open" {
					h.Watch(func(s stream.Served) {
						if s.Open && s.Bytes > 0 {
							<-release
						}
					})
				}
				method := "GET"
				if tc.transfer == "head" {
					method = "HEAD"
				}
				go func() {
					defer close(done)
					<-sp.fetch
					out := httptest.NewRecorder()
					srv.ServeHTTP(out, httptest.NewRequest(method, h.URL, nil))
					if out.Code != 200 || (out.Body.Len() == 0) != (method == "HEAD") {
						t.Error("unexpected audio response")
					}
				}()
				if custom && method == "HEAD" {
					time.Sleep(50 * time.Second)
				}
				run, err := e.Start(ctx, r)
				if err != nil {
					t.Fatal(err)
				}
				time.Sleep(time.Until(start.Add(59 * time.Second)))
				if tc.name == "slow start" {
					if plan, err := st.SpeakerSleep(ctx, "d1"); err != nil || plan.AudioID == "" || plan.UntilMS == 0 {
						t.Errorf("no playback proof: %+v %v", plan, err)
					}
				}
				sp.mu.Lock()
				sp.calls = nil
				sp.mu.Unlock()
				if s := h.Served(); s.Open != (tc.transfer == "open") || (s.Bytes == 0) != (tc.transfer == "head") {
					t.Errorf("wrong initial transfer: %+v", s)
				}
				time.Sleep(8 * time.Second)
				close(release)
				<-done
				p, err := e.SleepTimer(ctx, "d1")
				sp.mu.Lock()
				var ops []string
				for _, op := range sp.calls {
					if op != "status" {
						ops = append(ops, op)
					}
				}
				sp.mu.Unlock()
				if err != nil || tc.pause && (p.State != "idle" || !slices.Equal(ops, []string{"pause"})) ||
					!tc.pause && (p.State != "failed" || p.Message == "" || len(ops) != 0) {
					t.Errorf("result=%+v ops=%v err=%v", p, ops, err)
				}
				e.CancelRun("d1", run.ID)
				<-e.device("d1").runDone
			})
		})
	}
}

func TestSleepTimerDeadlineWins(t *testing.T) {
	ctx := t.Context()
	_, sp, st := setup(t)
	timerDevices(t, st)
	e, _ := startTimerTest(t, ctx, st, sp)
	now := time.Now()
	e.now = func() time.Time { return now }
	p, err := e.SetSleepTimer(ctx, "d1", 1, "", nil)
	if err != nil {
		t.Fatal(err)
	}
	now = time.UnixMilli(p.DeadlineMS)
	for _, m := range []int{0, 15} {
		for _, expected := range []*string{&p.Revision, nil} {
			if _, err := e.SetSleepTimer(ctx, "d1", m, "", expected); !errors.Is(err, store.ErrSleepConflict) {
				t.Errorf("overwrote due timer: %v", err)
			}
		}
	}
	if got, err := e.SleepTimer(ctx, "d1"); err != nil || got.Revision != p.Revision || got.State != "active" {
		t.Fatal(got, err)
	}
}

func TestSleepTimerPauseRun(t *testing.T) {
	for _, state := range []string{"idle", "active", "stopping", "failed", "ordinary handoff"} {
		t.Run(state, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				ctx := t.Context()
				_, sp, st := setup(t)
				timerDevices(t, st)
				e, _ := startTimerTest(t, ctx, st, &sleepSpeaker{fakeSpeaker: sp})
				r := req(sp)
				r.Kind, r.Track.Length = "push", time.Hour
				run, err := e.Start(ctx, r)
				if err != nil {
					t.Fatal(err)
				}
				defer func() { e.CancelRun("d1", run.ID); <-e.device("d1").runDone }()
				time.Sleep(12 * time.Second)
				if state != "idle" {
					if _, err := e.SetSleepTimer(ctx, "d1", 15, "", nil); err != nil {
						t.Fatal(err)
					}
				}
				p, err := st.SpeakerSleep(ctx, "d1")
				if err != nil {
					t.Fatal(err)
				}
				if state == "failed" || state == "stopping" {
					if err := st.MoveSleep(ctx, &p, state, ""); err != nil {
						t.Fatal(err)
					}
				}
				sp.mu.Lock()
				sp.calls = nil
				sp.mu.Unlock()
				stale := "obsolete"
				if err := e.PauseRunIfSleepUnchanged(ctx, "d1", "LX06", run.ID, &stale); !errors.Is(err, store.ErrSleepConflict) {
					t.Fatal(err)
				}
				if len(sp.calls) != 0 {
					t.Fatal("stale revision reached the speaker")
				}
				if state == "ordinary handoff" {
					err = e.PauseRun(ctx, "d1", "LX06", run.ID)
				} else {
					err = e.PauseRunIfSleepUnchanged(ctx, "d1", "LX06", run.ID, &p.Revision)
				}
				sp.mu.Lock()
				defer sp.mu.Unlock()
				if state == "active" || state == "stopping" {
					if !errors.Is(err, store.ErrSleepConflict) || len(sp.calls) != 0 {
						t.Fatal("conflict reached speaker", err, sp.calls)
					}
				} else if err != nil || !slices.Contains(sp.calls, ControlPause) || slices.Contains(sp.calls, ControlStop) {
					t.Fatal("handoff failed to pause", err, sp.calls)
				}
			})
		})
	}
}

func TestSleepTimerWriteClock(t *testing.T) {
	ctx := t.Context()
	_, sp, st := setup(t)
	timerDevices(t, st)
	e, _ := startTimerTest(t, ctx, st, sp)
	start := time.Now().Truncate(time.Millisecond)
	now := start
	e.now = func() time.Time { return now }
	// Binding lookup happens after the deadline has been computed. Advance
	// the fake clock here to simulate work between admission and persistence.
	e.timers.linkedAt = func() time.Time { now = now.Add(37 * time.Millisecond); return start }
	first, err := e.SetSleepTimer(ctx, "d1", 1440, "", nil)
	if err != nil || first.DeadlineMS != start.Add(24*time.Hour).UnixMilli() || first.ServerNowMS != now.UnixMilli() || first.ServerNowMS <= start.UnixMilli() {
		t.Fatal(first, err)
	}
	now = time.UnixMilli(first.DeadlineMS - 1)
	if _, err := e.SetSleepTimer(ctx, "d1", 15, "", &first.Revision); !errors.Is(err, store.ErrSleepConflict) {
		t.Fatal("write crossed the old deadline", err)
	}
	if p, err := st.SpeakerSleep(ctx, "d1"); err != nil || p.Revision != first.Revision {
		t.Fatal("old alarm lost", err)
	}
}

func TestSleepTimerRevokeBeforePark(t *testing.T) {
	for _, stage := range []string{"starting", "seek", "watch"} {
		t.Run(stage, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				ctx := t.Context()
				d, _, q, _ := queueSetup(t)
				member, err := d.Store.CreateMember(ctx, "sleep", "成员", store.AdminCredential{Hash: []byte{1}, Salt: []byte{1}, Iterations: 1})
				if err != nil {
					t.Fatal(err)
				}
				deadline := time.Now().Add(time.Minute)
				sp := newSpeaker()
				read, release := make(chan struct{}, 1), make(chan struct{})
				s := &sleepReadSpeaker{&sleepSpeaker{fakeSpeaker: sp}, func(p *xiaomi.PlayStatus) {
					if stage == "watch" && time.Until(deadline) < 3*time.Second && time.Now().Before(deadline.Add(2*time.Second)) {
						select {
						case <-release:
						case <-time.After(6 * time.Second):
						}
					} else if !time.Now().Before(deadline) {
						select {
						case read <- struct{}{}:
						default:
						}
						<-release
					}
				}}
				e := New(s, d.Store, d.Log, DefaultTiming)
				e.checks = nil
				d.Engine = e
				if err := e.StartSleepTimers(ctx, d, nil); err != nil {
					t.Fatal(err)
				}
				if _, err = e.SetSleepTimer(ctx, "d1", 1, strconv.FormatInt(member.ID, 10), nil); err != nil {
					t.Fatal(err)
				}
				r := resumableSleepSong(sp, time.Hour)
				r.Ended = d.turn(q)
				if stage == "starting" {
					time.Sleep(59 * time.Second)
					r.Follows, sp.fetchOK = true, false
				}
				if stage == "seek" {
					resume := r.Track.Resume
					r.Track.Resume = func(ctx context.Context, at time.Duration) (Track, time.Duration, error) {
						select {
						case <-release:
						case <-ctx.Done():
							return Track{}, 0, ctx.Err()
						}
						return resume(ctx, at)
					}
				}
				run, err := e.Start(ctx, r)
				if err != nil {
					t.Fatal(err)
				}
				time.Sleep(time.Until(deadline.Add(-500 * time.Millisecond)))
				prep, current, cancel := d.begin(ctx, "d1")
				defer cancel()
				if stage == "seek" {
					go e.Seek(ctx, "d1", time.Minute, run.ID)
				}
				select {
				case <-read:
				case <-time.After(8 * time.Second):
					close(release)
					t.Fatal("no timer read")
				}
				if p, err := e.SleepTimer(ctx, "d1"); err != nil || p.State != "stopping" {
					close(release)
					t.Fatal(p, err)
				}
				if _, err := d.Store.UpdateUserWithPolicy(ctx, member.ID, nil, nil, nil, store.LocalOnly); err != nil {
					t.Fatal(err)
				}
				close(release)
				if stage == "starting" {
					close(sp.fetch)
				}
				time.Sleep(5 * time.Second)
				if !current() || prep.Err() != nil || !e.Playing("d1") || d.queued("d1") != q || s.paused {
					t.Errorf("current=%v playing=%v queue=%v paused=%v", current(), e.Playing("d1"), d.Queue("d1"), s.paused)
				}
				e.CancelRun("d1", run.ID)
				<-e.device("d1").runDone
			})
		})
	}
}

func TestSleepTimerSeekLosesFirstID(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		_, sp, st := setup(t)
		timerDevices(t, st)
		var once atomic.Bool
		s := &sleepReadSpeaker{&sleepSpeaker{fakeSpeaker: sp}, func(p *xiaomi.PlayStatus) {
			if len(sp.urls()) != 2 || !once.CompareAndSwap(false, true) {
				p.AudioID = ""
			}
		}}
		e, d := startTimerTest(t, ctx, st, s)
		if err := d.SetVoiceSleepTimer(ctx, "d1", 1); err != nil {
			t.Fatal(err)
		}
		r := resumableSleepSong(sp, time.Hour)
		r.ForcePlayAPI = xiaomi.PlayAPIURL
		root := t.TempDir()
		if err := os.WriteFile(filepath.Join(root, "part.mp3"), make([]byte, 128<<10), 0600); err != nil {
			t.Fatal(err)
		}
		srv := stream.New("http://music.example.com", root)
		h, err := srv.Song("part.mp3", "片段", time.Hour-time.Minute)
		if err != nil {
			t.Fatal(err)
		}
		release := make(chan struct{})
		defer close(release)
		// Have audio ready on the first seek status, the only one with an ID.
		ready := make(chan struct{})
		h.Watch(func(s stream.Served) {
			if s.Body && s.Open && s.Bytes < s.Total {
				h.Watch(nil)
				close(ready)
				<-release
			}
		})
		r.Track.Resume = func(_ context.Context, at time.Duration) (Track, time.Duration, error) {
			go srv.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", h.URL, nil))
			<-ready
			return Track{URL: h.URL, Fetched: h.Fetched(), handle: h}, at, nil
		}
		run, err := e.Start(ctx, r)
		if err != nil {
			t.Fatal(err)
		}
		time.Sleep(10 * time.Second)
		if err = e.Seek(ctx, "d1", time.Minute, run.ID); err != nil {
			t.Fatal(err)
		}
		if !once.Load() {
			t.Fatal("no ID at seek")
		}
		time.Sleep(time.Minute)
		if p, err := e.SleepTimer(ctx, "d1"); err != nil || p.State != "failed" || s.paused {
			t.Errorf("state=%+v paused=%v err=%v", p, s.paused, err)
		}
		e.CancelRun("d1", run.ID)
		<-e.device("d1").runDone
	})
}

func TestSleepTimerSharedCover(t *testing.T) {
	for _, stage := range []string{"old proof", "guard", "url guard"} {
		t.Run(stage, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				ctx := t.Context()
				_, sp, st := setup(t)
				timerDevices(t, st)
				sp.pos = func() int64 { return 0 }
				s := &sleepSpeaker{fakeSpeaker: sp}
				first, shutdown := context.WithCancel(ctx)
				defer shutdown()
				e, d := startTimerTest(t, first, st, s)
				if err := d.SetVoiceSleepTimer(ctx, "d1", 1); err != nil {
					t.Fatal(err)
				}
				r := req(sp)
				r.Kind, r.Track.Length, r.Follows = "push", time.Hour, true
				if stage == "old proof" {
					// A pre-upgrade process persisted a matching shared cover.
					run := store.TakeoverRun{DeviceID: "d1", Kind: "push"}
					if err := st.StartRun(ctx, &run); err != nil {
						t.Fatal(err)
					}
					if err := st.ConfirmSleepPlayback(ctx, "d1", store.SleepPlayback{RunID: run.ID, AudioID: xiaomi.OurAudioID, UntilMS: time.Now().Add(time.Hour).UnixMilli(), LengthMS: 3600000, SliceMS: 3600000}); err != nil {
						t.Fatal(err)
					}
					shutdown()
					sp.playing = xiaomi.OurAudioID
					e, _ = startTimerTest(t, ctx, st, s)
				} else {
					time.Sleep(59 * time.Second)
					if stage == "url guard" {
						r.ForcePlayAPI = xiaomi.PlayAPIURL
					}
					sp.fetchOK = false
					if _, err := e.Start(ctx, r); err != nil {
						t.Fatal(err)
					}
				}
				time.Sleep(67 * time.Second)
				p, err := e.SleepTimer(ctx, "d1")
				if err != nil || p.State != "failed" || s.paused {
					t.Errorf("state=%+v paused=%v err=%v", p, s.paused, err)
				}
			})
		})
	}
}
