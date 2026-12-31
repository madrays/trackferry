package takeover

import (
	"bytes"
	"context"
	"errors"
	"strconv"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/intent"
	"trackferry/internal/live"
	"trackferry/internal/store"
	"trackferry/internal/xiaomi"
)

// Pushing the next slice also signals a fetch, just as the initial push did.
func resumableSleepSong(sp *fakeSpeaker, length time.Duration) Request {
	r := req(sp)
	r.Kind, r.Track.Length, r.Track.Seekable = "push", length, true
	r.Track.Resume = func(_ context.Context, at time.Duration) (Track, time.Duration, error) {
		return Track{URL: "http://music.example.com/part", Fetched: sp.fetch}, at, nil
	}
	return r
}

func TestSleepTimerVoiceResumeDuringReadback(t *testing.T) {
	for _, status := range []int{xiaomi.PlayPaused, xiaomi.PlayStopped} {
		t.Run(strconv.Itoa(status), func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				ctx := t.Context()
				_, sp, st := setup(t)
				timerDevices(t, st)
				waiting, release := make(chan struct{}, 1), make(chan struct{})
				deadline := time.Now().Add(time.Minute)
				s := &sleepReadSpeaker{&sleepSpeaker{fakeSpeaker: sp}, func(p *xiaomi.PlayStatus) {
					if !time.Now().Before(deadline) && p.Status == xiaomi.PlayPaused {
						p.Status = status
						select {
						case waiting <- struct{}{}:
						default:
						}
						<-release
					}
				}}
				e, d := startTimerTest(t, ctx, st, s)
				d.Live, d.Allowed = live.New(), func(string) bool { return true }
				if _, err := e.SetSleepTimer(ctx, "d1", 1, "", nil); err != nil {
					t.Fatal(err)
				}
				run, err := e.Start(ctx, resumableSleepSong(sp, time.Hour))
				if err != nil {
					t.Fatal(err)
				}
				resume := func(at int64) {
					d.OnCommand(ctx, store.Command{DeviceID: "d1", Query: "继续播放", UpstreamMS: at, SeenMS: time.Now().UnixMilli(),
						IntentKind: intent.KindControl, IntentControl: "resume"}, "LX06", store.ModeTakeover)
				}
				select {
				case <-waiting:
				case <-time.After(65 * time.Second):
					close(release)
					t.Fatal("no pause readback")
				}
				resume(deadline.UnixMilli() - 1)
				close(release)
				time.Sleep(8 * time.Second)
				resume(deadline.UnixMilli())
				e.Hear("d1", Heard{Answer: 2})
				time.Sleep(8 * time.Second)
				if p, err := e.SleepTimer(ctx, "d1"); err != nil || p.State != "idle" || len(sp.urls()) != 1 || !e.Playing("d1") {
					t.Errorf("old resume escaped pause: %+v %v pushes=%v", p, err, sp.urls())
				}
				resume(time.Now().UnixMilli())
				time.Sleep(8 * time.Second)
				if len(sp.urls()) != 2 {
					t.Errorf("new resume failed: %v", sp.urls())
				}
				e.CancelRun("d1", run.ID)
				<-e.device("d1").runDone
			})
		})
	}
}

func TestSleepTimerVoiceOrderAcrossControllers(t *testing.T) {
	ctx := t.Context()
	_, sp, st := setup(t)
	timerDevices(t, st)
	e, d := startTimerTest(t, ctx, st, sp)
	now := time.Now()
	e.now = func() time.Time { return now }
	d.Live, d.Allowed = live.New(), func(string) bool { return true }
	if _, err := st.SaveStereoPair(ctx, store.StereoPair{LeadDeviceID: "d1", PeerDeviceID: "d2", PlayAPI: xiaomi.PlayAPIURL, Verified: true}, now); err != nil {
		t.Fatal(err)
	}
	at := now.UnixMilli()
	write := func(minutes int, expected string) SleepTimer {
		t.Helper()
		now = now.Add(time.Second)
		p, err := e.SetSleepTimer(ctx, "d1", minutes, "", &expected)
		if err != nil {
			t.Fatal(err)
		}
		return p
	}
	check := func(want SleepTimer) {
		t.Helper()
		if p, err := e.SleepTimer(ctx, "d1"); err != nil || p.State != want.State || p.DeadlineMS != want.DeadlineMS || p.Revision != want.Revision {
			t.Fatalf("current=%+v err=%v want=%+v", p, err, want)
		}
	}
	first := write(15, "0")
	cancelled := write(0, first.Revision)
	row, route := dispatchVoiceSleep(t, d, "d2", store.ModeTakeover, "半小时后关音乐", at+1500, false)
	if row.Stage != store.StageSkipped || !route.Preview {
		t.Error("late peer recreated a cancelled timer")
	}
	check(cancelled)
	again := write(15, "0")
	changed := write(45, again.Revision)
	row, route = dispatchVoiceSleep(t, d, "d1", store.ModeTakeover, "取消睡眠定时", at+3500, false)
	if row.Stage != store.StageSkipped || !route.Preview {
		t.Error("late cancellation replaced a newer duration")
	}
	check(changed)
	now = now.Add(time.Second)
	if _, err := e.SetSleepTimer(ctx, "d1", 0, "", &again.Revision); !errors.Is(err, store.ErrSleepConflict) {
		t.Fatal(err)
	}
	d.Allowed = func(id string) bool { return id != "d2" }
	dispatchVoiceSleep(t, d, "d2", store.ModeTakeover, "取消睡眠定时", at+4900, false)
	d.Allowed = func(string) bool { return true }
	// Failed writes and unauthorized commands must not block a valid later-than-commit utterance.
	row, route = dispatchVoiceSleep(t, d, "d2", store.ModeTakeover, "半小时后关音乐", at+4500, false)
	latest, err := e.SleepTimer(ctx, "d1")
	if err != nil || latest.DeadlineMS != now.Add(30*time.Minute).UnixMilli() || row.Stage != store.StageNative || route.Preview {
		t.Fatal(latest, err, row.Stage, route)
	}
	d.OnCommand(ctx, row, "LX06", store.ModeTakeover)
	check(latest)
	if rows, err := st.Commands(ctx, "d2", 0, 1); err != nil || len(rows) != 1 || rows[0].Stage != store.StageNative || !bytes.Equal(rows[0].Route, row.Route) {
		t.Fatal("duplicate callback overwrote the successful command", err)
	}
	if p, err := e.SleepTimer(ctx, "d2"); err != nil || p.State != "idle" || len(sp.calls) != 0 {
		t.Fatal("peer acquired its own timer or playback was interrupted", p, err)
	}
}

func TestSleepTimerRestartPlaybackClock(t *testing.T) {
	for _, tc := range []struct {
		name               string
		start, seek        time.Duration
		pause              bool
		duration, position time.Duration
		wantPause          bool
	}{
		{name: "seek back", start: 3 * time.Minute, seek: 5 * time.Second, wantPause: true},
		{name: "seek forward past remaining time", seek: 230 * time.Second},
		{name: "resume after five minutes", pause: true, wantPause: true},
		{name: "same cover different duration", duration: time.Hour},
		{name: "same cover impossible progress", position: 225 * time.Second},
		{name: "same duration restarted elsewhere", duration: 4 * time.Minute, position: 12 * time.Second},
		{name: "matching sliced stream", seek: time.Minute, duration: 3 * time.Minute, position: 105 * time.Second, wantPause: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				_, sp, st := setup(t)
				timerDevices(t, st)
				ctx, shutdown := context.WithCancel(t.Context())
				defer shutdown()
				s := &sleepSpeaker{fakeSpeaker: sp}
				e, _ := startTimerTest(t, ctx, st, s)
				minutes := 2
				if tc.pause {
					minutes = 6
				}
				plan, err := e.SetSleepTimer(ctx, "d1", minutes, "", nil)
				if err != nil {
					t.Fatal(err)
				}
				r := resumableSleepSong(sp, 4*time.Minute)
				r.StartAt = tc.start
				run, err := e.Start(ctx, r)
				if err != nil {
					t.Fatal(err)
				}
				time.Sleep(15 * time.Second)
				if tc.seek != 0 {
					if err := e.Seek(ctx, "d1", tc.seek, run.ID); err != nil {
						t.Fatal(err)
					}
				}
				if tc.pause {
					if err := e.Press(ctx, "d1", ControlPause); err != nil {
						t.Fatal(err)
					}
					time.Sleep(5 * time.Minute)
					if err := e.Press(ctx, "d1", ControlPlay); err != nil {
						t.Fatal(err)
					}
				}
				time.Sleep(5 * time.Second)
				shutdown()
				e.CancelRun("d1", run.ID)
				<-e.device("d1").runDone
				ctx = t.Context()
				sp.mu.Lock()
				sp.calls = nil
				sp.mu.Unlock()
				// Restart without the runner. All cases still report the same cover ID.
				e, _ = startTimerTest(t, ctx, st, &sleepReadSpeaker{s, func(p *xiaomi.PlayStatus) {
					p.Duration = tc.duration.Milliseconds()
					if tc.position > 0 {
						p.Position = tc.position.Milliseconds()
					}
				}})
				if got, err := e.SleepTimer(ctx, "d1"); err != nil || got.DeadlineMS != plan.DeadlineMS || got.Revision != plan.Revision {
					t.Fatal("playback movement changed the plan", got, err)
				}
				time.Sleep(time.Until(time.UnixMilli(plan.DeadlineMS)) + 5*time.Second)
				got, err := e.SleepTimer(ctx, "d1")
				sp.mu.Lock()
				defer sp.mu.Unlock()
				if err != nil || tc.wantPause && (got.State != "idle" || !s.paused) || !tc.wantPause && (got.State != "failed" || got.Message == "" || s.paused) {
					t.Errorf("after restart: %+v err=%v calls=%v", got, err, sp.calls)
				}
				if !tc.wantPause {
					for _, op := range sp.calls {
						if op != "status" {
							t.Errorf("interfered with other audio: %s", op)
						}
					}
				}
			})
		})
	}
}

// Conversation recovery remains automatic. Fetching a replacement slice
// alone must not renew the old stream's restart evidence.
func TestSleepTimerConversationRecovery(t *testing.T) {
	for _, active := range []bool{false, true} {
		t.Run(strconv.FormatBool(active), func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				ctx := t.Context()
				_, sp, st := setup(t)
				timerDevices(t, st)
				e, _ := startTimerTest(t, ctx, st, sp)
				if active {
					if _, err := e.SetSleepTimer(ctx, "d1", 15, "", nil); err != nil {
						t.Fatal(err)
					}
				}
				run, err := e.Start(ctx, resumableSleepSong(sp, time.Hour))
				if err != nil {
					t.Fatal(err)
				}
				time.Sleep(40 * time.Second)
				read := func() store.SpeakerSleep {
					t.Helper()
					p, err := st.SpeakerSleep(ctx, "d1")
					if err != nil {
						t.Fatal(err)
					}
					return p
				}
				before := read()
				sp.mu.Lock()
				sp.playing = ""
				sp.playHook = func() { sp.statusOK = false }
				sp.mu.Unlock()
				e.Hear("d1", Heard{Answer: 2})
				time.Sleep(8 * time.Second)
				if p := read(); len(sp.urls()) != 2 || p.AudioID != "" || p.UntilMS != 0 {
					t.Errorf("unexpected recovery before confirmation: %+v pushes=%v", p, sp.urls())
				}
				sp.mu.Lock()
				sp.statusOK = true
				sp.mu.Unlock()
				time.Sleep(5 * time.Second)
				after := read()
				if active && (before.AudioID == "" || after.AudioID != before.AudioID || after.UntilMS <= before.UntilMS || after.DeadlineMS != before.DeadlineMS || after.Revision != before.Revision) {
					t.Errorf("conversation recovery: before=%+v after=%+v", before, after)
				}
				if !active && after.State != "idle" || len(sp.urls()) != 2 {
					t.Errorf("unexpected timer or replay: %+v pushes=%v", after, sp.urls())
				}
				e.CancelRun("d1", run.ID)
				<-e.device("d1").runDone
			})
		})
	}
}
