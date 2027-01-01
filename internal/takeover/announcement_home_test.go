package takeover

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/home"
	"trackferry/internal/live"
	"trackferry/internal/store"
	"trackferry/internal/xiaomi"
)

// After a stop this speaker reports the very same pause as after a button press.
type residualSpeaker struct {
	*fakeSpeaker
	anonymous bool
}

func (sp *residualSpeaker) PlayStatus(ctx context.Context, id string) (xiaomi.PlayStatus, error) {
	p, err := sp.fakeSpeaker.PlayStatus(ctx, id)
	if sp.anonymous {
		p.AudioID, p.Position = "", -1
	}
	if err == nil && !p.Playing() {
		p.Status, p.Duration = xiaomi.PlayPaused, 268667
	}
	return p, err
}

func (sp *residualSpeaker) setPlaying(id string) {
	sp.mu.Lock()
	sp.playing = id
	sp.mu.Unlock()
}

func announcementHome(t *testing.T) (*Engine, *residualSpeaker, *home.Tracker, *live.Hub) {
	t.Helper()
	e, f, _ := setup(t)
	f.playing = ""
	sp := &residualSpeaker{fakeSpeaker: f}
	e.sp, e.timing = prompt{sp}, DefaultTiming
	hub := live.New()
	tr := home.New(home.Source{
		Hub: hub,
		Devices: func(context.Context) ([]store.Device, error) {
			return []store.Device{{DeviceID: "d1", InAccount: true, Mode: store.ModeTakeover}}, nil
		},
		Pending: func(context.Context) (map[string]int, error) { return nil, nil },
		Status:  sp.PlayStatus,
	}, e.log, home.DefaultCadence)
	e.Playback = tr
	tr.Stopped("d1", time.Now())
	return e, sp, tr, hub
}

func checkAnnouncementState(t *testing.T, e *Engine, tr *home.Tracker, want string) {
	t.Helper()
	synctest.Wait()
	s := tr.Snapshot(t.Context()).Speakers[0]
	p, _ := e.SpeakerStatus(t.Context(), "d1")
	control := tr.PlayerState(store.Device{DeviceID: "d1"}, p, e.Playing("d1"), time.Now())
	if control != want || s.State != want || want == home.Idle && (s.PlayID != nil || s.PositionMS != nil || s.DurationMS != nil || s.Queue != nil) {
		t.Errorf("want %s, control=%s HA=%+v", want, control, s)
	}
}

func TestHomeAfterStandaloneClip(t *testing.T) {
	for _, scenario := range []string{"subscriber", "background", "cancel", "voice", "button", "no fetch", "stray", "native"} {
		t.Run(scenario, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				e, sp, tr, _ := announcementHome(t)
				ctx, cancel := context.WithCancel(t.Context())
				defer cancel()
				var events <-chan []byte
				var unsubscribe func()
				c := clipFor(2*time.Second, 0)
				var started time.Time
				during := func() {
					started = time.Now()
					if scenario == "subscriber" {
						events, unsubscribe = tr.Subscribe(ctx)
						<-events // initial snapshot
						go tr.Run(ctx)
						if s := tr.Snapshot(ctx).Speakers[0]; s.State != home.Playing {
							t.Errorf("HA missed clip: %+v", s)
						}
					} else if p, err := e.SpeakerStatus(ctx, "d1"); err != nil || !p.Playing() {
						t.Error(p, err)
					}
					time.Sleep(time.Millisecond)
					switch scenario {
					case "cancel":
						cancel()
					case "voice":
						e.Hear("d1", Heard{Control: "stop", Stop: true})
					case "button":
						if err := e.Press(ctx, "d1", ControlStop); err != nil {
							t.Error(err)
						}
					case "native":
						sp.setPlaying("other")
						e.Hear("d1", Heard{Audio: true})
					}
				}
				c.Started = during
				var wantErr error
				switch scenario {
				case "no fetch":
					c.Track.Fetched = make(chan struct{})
					time.AfterFunc(time.Second, during)
					wantErr = ErrClipNoFetch
				case "cancel":
					wantErr = ErrClipCancelled
				case "button":
					wantErr = ErrClipStopped
				}
				res, err := e.Interject(ctx, "d1", "LX06", c)
				if unsubscribe != nil {
					defer unsubscribe()
					// Check the outgoing event before a fresh snapshot can
					// trigger a read on behalf of a reconnecting client.
					synctest.Wait()
					select {
					case msg := <-events:
						_, data, _ := bytes.Cut(msg, []byte("data: "))
						var update struct{ Speaker home.Speaker }
						if err := json.Unmarshal(data, &update); err != nil || update.Speaker.State != home.Idle || update.Speaker.PositionMS != nil {
							t.Errorf("unexpected HA event after announcement: %s", msg)
						}
					default:
						t.Error("subscriber received no end of playback")
					}
				}
				if !errors.Is(err, wantErr) || res.Resumed || started.IsZero() || e.Playing("d1") {
					t.Fatalf("got %+v err=%v, want %v", res, err, wantErr)
				}
				if scenario == "native" {
					if p, _ := sp.PlayStatus(ctx, "d1"); p.AudioID != "other" {
						t.Fatal("stopped Xiao AI's song")
					}
					sp.setPlaying("")
					checkAnnouncementState(t, e, tr, home.Paused)
					return
				}
				if scenario == "stray" {
					sp.setPlaying(xiaomi.OurAudioID)
					_, _ = e.SpeakerStatus(ctx, "d1")
					if !e.EndStray(ctx, "d1", "") {
						t.Fatal("did not stop replay")
					}
				}
				// A control read started during the clip only arrives after cleanup.
				if got := tr.PlayerState(store.Device{DeviceID: "d1"}, xiaomi.PlayStatus{Status: xiaomi.PlayPlaying}, false, started); got != home.Idle {
					t.Errorf("late control read restored %s", got)
				}
				checkAnnouncementState(t, e, tr, home.Idle)
				// The very next real playback, even one sharing our cover, must count.
				time.Sleep(time.Second)
				sp.setPlaying(xiaomi.OurAudioID)
				_, _ = e.SpeakerStatus(t.Context(), "d1")
				sp.setPlaying("")
				checkAnnouncementState(t, e, tr, home.Paused)
			})
		})
	}
}

func TestHomeClipOverSong(t *testing.T) {
	for _, scenario := range []string{"paused", "resumed", "resume failed", "voice stop"} {
		t.Run(scenario, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				e, sp, tr, hub := announcementHome(t)
				ctx := t.Context()
				r := req(sp.fakeSpeaker)
				r.Kind, r.Track.Length = "push", time.Hour
				r.Trace = hub.Begin(live.Flow{DeviceID: "d1", Kind: r.Kind})
				r.Track.Resume = func(_ context.Context, at time.Duration) (Track, time.Duration, error) {
					return req(sp.fakeSpeaker).Track, at, nil
				}
				run, err := e.Start(ctx, r)
				if err != nil {
					t.Fatal(err)
				}
				time.Sleep(12 * time.Second)
				defer func() {
					e.Press(ctx, "d1", ControlStop)
					time.Sleep(12 * time.Second)
				}()
				c := clipFor(time.Second, 0)
				switch scenario {
				case "paused":
					if err := e.Press(ctx, "d1", ControlPause); err != nil {
						t.Fatal(err)
					}
					time.Sleep(2 * time.Second)
				case "resume failed":
					c.Over = func() { sp.mu.Lock(); sp.playErr = errors.New("refused"); sp.mu.Unlock() }
				case "voice stop":
					c.Started = func() { e.Hear("d1", Heard{Control: "stop", Stop: true}) }
				}
				res, err := e.Interject(ctx, "d1", "LX06", c)
				if err != nil || res.Resumed != (scenario == "resumed") {
					t.Fatal(res, err)
				}
				time.Sleep(2 * time.Second)
				switch scenario {
				case "voice stop", "resume failed":
					checkAnnouncementState(t, e, tr, home.Idle)
					return
				case "paused":
					checkAnnouncementState(t, e, tr, home.Paused)
					if err := e.Press(ctx, "d1", ControlPlay); err != nil {
						t.Fatal(err)
					}
					time.Sleep(3 * time.Second)
				}
				if !e.IsRun("d1", run.ID) || len(sp.urls()) != 3 || sp.urls()[2] != r.Track.URL {
					t.Fatal("lost original song", sp.urls())
				}
				checkAnnouncementState(t, e, tr, home.Playing)
			})
		})
	}
}

// Native speech is submitted before it is heard. Anonymous playing reports
// can arrive after the successful reply and before the old pause comes back.
func TestHomeAfterNativeSpeech(t *testing.T) {
	for _, scenario := range []string{"control", "subscriber", "background", "early pause", "new song", "late song", "native pause", "failed"} {
		t.Run(scenario, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				e, sp, tr, _ := announcementHome(t)
				ctx := t.Context()
				d := store.Device{DeviceID: "d1"}
				if _, err := e.st.SyncDevices(ctx, []store.DiscoveredDevice{{DeviceID: "d1"}}, time.Now()); err != nil {
					t.Fatal(err)
				}
				want := home.Idle
				switch scenario {
				case "native pause":
					sp.setPlaying("station")
					_, _ = e.SpeakerStatus(ctx, "d1")
					sp.setPlaying("")
					checkAnnouncementState(t, e, tr, home.Paused)
					want = home.Paused
				case "new song", "late song":
					want = home.Paused
				case "failed":
					sp.speakErr = errors.New("refused")
					want = home.Paused
				}
				time.Sleep(time.Second)
				if err := e.SayText(ctx, "d1", "吃饭了"); !errors.Is(err, sp.speakErr) {
					t.Fatal(err)
				}
				if scenario == "early pause" {
					checkAnnouncementState(t, e, tr, home.Idle)
				}
				time.Sleep(100 * time.Millisecond)
				playing := xiaomi.PlayStatus{Status: xiaomi.PlayPlaying, Position: -1}
				switch scenario {
				case "subscriber", "background":
					sp.setPlaying(xiaomi.OurAudioID)
					sp.anonymous = true
					if scenario == "subscriber" {
						_, stop := tr.Subscribe(ctx)
						defer stop()
						if s := tr.Snapshot(ctx).Speakers[0]; s.State != home.Playing {
							t.Fatal(s)
						}
					} else {
						_, _ = e.SpeakerStatus(ctx, "d1")
					}
					sp.setPlaying("")
				default:
					if scenario == "new song" {
						playing.AudioID = "station"
					} else if scenario == "late song" {
						time.Sleep(time.Minute)
					}
					if got := tr.PlayerState(d, playing, false, time.Now()); got != home.Playing {
						t.Fatal(got)
					}
				}
				time.Sleep(6 * time.Second)
				checkAnnouncementState(t, e, tr, want)
			})
		})
	}
}

func TestHomeAfterSoundTestAndAlarm(t *testing.T) {
	for _, scenario := range []string{"tone", "stereo", "alarm", "dismiss", "no fetch", "voice stop", "paused tone"} {
		t.Run(scenario, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				e, sp, tr, hub := announcementHome(t)
				ctx := t.Context()
				r := req(sp.fakeSpeaker)
				r.Track.Duration = 20 * time.Second
				switch scenario {
				case "alarm", "dismiss":
					r.Kind = "alarm"
				case "stereo":
					r.ForcePlayAPI = "url"
				case "no fetch":
					sp.fetchOK = false
					e.timing.MaxReplays = 0
				}
				r.Trace = hub.Begin(live.Flow{DeviceID: "d1", Kind: r.Kind})
				if _, err := e.Start(ctx, r); err != nil {
					t.Fatal(err)
				}
				time.Sleep(4 * time.Second)
				if p, _ := e.SpeakerStatus(ctx, "d1"); !p.Playing() {
					t.Fatal("not started")
				}
				switch scenario {
				case "dismiss":
					e.StopAlarm(ctx, "d1")
					time.Sleep(2 * time.Second)
					if e.Playing("d1") {
						t.Fatal("dismissed alarm still active")
					}
				case "no fetch":
					sp.setPlaying("")
				case "voice stop":
					e.Hear("d1", Heard{Control: "stop", Stop: true})
				case "paused tone":
					time.Sleep(6 * time.Second)
					if err := e.Press(ctx, "d1", ControlPause); err != nil {
						t.Fatal(err)
					}
				}
				time.Sleep(30 * time.Second)
				checkAnnouncementState(t, e, tr, home.Idle)
			})
		})
	}
}

// A delayed reply to EndStray can still name the clip after a new song
// has taken the speaker. Neither that reply nor a late alarm dismissal
// should stop or mark the new song idle.
type delayedStrayStatus struct {
	Speaker
	entered, release chan struct{}
}

func (s delayedStrayStatus) PlayStatus(ctx context.Context, id string) (xiaomi.PlayStatus, error) {
	p, err := s.Speaker.PlayStatus(ctx, id)
	select {
	case s.entered <- struct{}{}:
		<-s.release
	default:
	}
	return p, err
}

func TestHomeStrayDoesNotStopReplacement(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		e, sp, tr, hub := announcementHome(t)
		ctx := t.Context()
		sp.setPlaying(xiaomi.OurAudioID)
		delay := delayedStrayStatus{sp, make(chan struct{}, 1), make(chan struct{})}
		e.sp = prompt{delay}
		done := make(chan bool, 1)
		go func() { done <- e.EndStray(ctx, "d1", "") }()
		synctest.Wait()
		r := req(sp.fakeSpeaker)
		r.Follows = true
		r.Kind, r.Track.Length = "push", time.Hour
		r.Trace = hub.Begin(live.Flow{DeviceID: "d1", Kind: r.Kind})
		if _, err := e.Start(ctx, r); err != nil {
			t.Fatal(err)
		}
		time.Sleep(400 * time.Millisecond)
		close(delay.release)
		if <-done {
			t.Error("late reply stopped the new run")
		}
		time.Sleep(12 * time.Second)
		e.StopAlarm(ctx, "d1")
		checkAnnouncementState(t, e, tr, home.Playing)
		e.Press(ctx, "d1", ControlStop)
		time.Sleep(12 * time.Second)
	})
}

func TestHomeStrayFindsNativeSongWhileHAIsAway(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		e, sp, tr, _ := announcementHome(t)
		sp.setPlaying("station")
		if e.EndStray(t.Context(), "d1", "") {
			t.Fatal("stopped another song")
		}
		sp.setPlaying("")
		checkAnnouncementState(t, e, tr, home.Paused)
	})
}
