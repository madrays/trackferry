package takeover

import (
	"context"
	"errors"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/home"
	"trackferry/internal/live"
	"trackferry/internal/store"
	"trackferry/internal/xiaomi"
)

// This speaker gives the same report after stopping as it does on a real pause.
func TestHomeAfterPlayback(t *testing.T) {
	for _, scenario := range []string{"finished", "next", "next with cover", "pause", "yield", "timeout"} {
		t.Run(scenario, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				e, sp, _ := setup(t)
				e.timing = DefaultTiming
				hub := live.New()
				tr := home.New(home.Source{
					Hub: hub,
					Devices: func(context.Context) ([]store.Device, error) {
						return []store.Device{{DeviceID: "d1", InAccount: true, Mode: store.ModeTakeover}}, nil
					},
					Pending: func(context.Context) (map[string]int, error) { return nil, nil },
					Status: func(context.Context, string) (xiaomi.PlayStatus, error) {
						p := xiaomi.PlayStatus{Status: xiaomi.PlayPaused, Duration: 268667}
						if scenario == "next with cover" {
							p.AudioID = xiaomi.OurAudioID
						}
						return p, nil
					},
				}, e.log, home.DefaultCadence)
				e.Playback = tr
				tr.Stopped("d1", time.Now()) // hearing the next song play must clear this
				check := func(state string, active bool) {
					t.Helper()
					synctest.Wait()
					s := tr.Snapshot(t.Context()).Speakers[0]
					if s.State != state || (s.PlayID != nil) != active {
						t.Fatalf("want %s active=%v, got %+v", state, active, s)
					}
					if state == home.Idle && (s.DurationMS != nil || s.PositionMS != nil || s.PositionAt != nil) {
						t.Fatalf("residual progress: %+v", s)
					}
				}
				song := func() Request {
					r := req(sp)
					r.Trace = hub.Begin(live.Flow{DeviceID: "d1", Kind: "push"})
					r.Track.Length = time.Hour
					r.Follows = true
					return r
				}
				r := song()
				switch scenario {
				case "finished", "next", "next with cover":
					r.Track.Length = 20 * time.Second
				case "pause":
					r.Track.Resume = func(_ context.Context, at time.Duration) (Track, time.Duration, error) {
						return req(sp).Track, at, nil
					}
				case "timeout":
					e.timing.MaxWatch = time.Minute
				}
				if scenario == "next" || scenario == "next with cover" {
					r.Ended = func(how End) {
						if how != EndPlayed {
							t.Errorf("first song ended with %v", how)
							return
						}
						checkPause := tr.Snapshot(t.Context()).Speakers[0]
						if checkPause.State != home.Paused {
							t.Errorf("between songs: %+v", checkPause)
						}
						if _, err := e.Start(t.Context(), song()); err != nil {
							t.Error(err)
						}
					}
				}
				if _, err := e.Start(t.Context(), r); err != nil {
					t.Fatal(err)
				}
				time.Sleep(12 * time.Second)
				check(home.Playing, true)
				switch scenario {
				case "finished":
					time.Sleep(time.Minute)
					check(home.Idle, false)
					return
				case "pause":
					if err := e.Press(t.Context(), "d1", ControlPause); err != nil {
						t.Fatal(err)
					}
					time.Sleep(10 * time.Minute)
					check(home.Paused, true)
					if err := e.Press(t.Context(), "d1", ControlPlay); err != nil {
						t.Fatal(err)
					}
					time.Sleep(10 * time.Second)
					check(home.Playing, true)
					if err := e.Press(t.Context(), "d1", ControlPause); err != nil {
						t.Fatal(err)
					}
					time.Sleep(16 * time.Minute)
				case "next", "next with cover":
					time.Sleep(time.Minute)
					check(home.Playing, true)
					fallthrough
				case "yield":
					sp.mu.Lock()
					sp.playing = "native"
					sp.mu.Unlock()
					e.Hear("d1", Heard{Audio: true})
					time.Sleep(time.Minute)
				case "timeout":
					time.Sleep(time.Minute)
				}
				check(home.Paused, false)
			})
		})
	}
}

func TestNativePlaybackSeenWhileHAWasAway(t *testing.T) {
	e, _, _ := setup(t)
	tr := home.New(home.Source{}, e.log, home.DefaultCadence)
	e.Playback = tr
	d := store.Device{DeviceID: "d1"}
	tr.Stopped(d.DeviceID, time.Now())
	e.Prime(t.Context(), d.DeviceID) // the regular volume check sees Xiao AI playing
	p := xiaomi.PlayStatus{Status: xiaomi.PlayPaused, Duration: 268667, Position: 43000}
	if got := tr.PlayerState(d, p, false, time.Now()); got != home.Paused {
		t.Fatalf("native pause after background playback: %s", got)
	}
}

func TestFailedStartKeepsStoppedPauseIdle(t *testing.T) {
	e, sp, _ := setup(t)
	tracker := home.New(home.Source{}, e.log, home.DefaultCadence)
	e.Playback = tracker
	device := store.Device{DeviceID: "d1", CoverAudioID: xiaomi.OurAudioID}
	tracker.Stopped(device.DeviceID, time.Now())
	sp.playing = xiaomi.OurAudioID
	sp.playErr = errors.New("local fake push failure")
	e.sp = prompt{homePausedSpeaker{Speaker: sp}}
	r := req(sp)
	r.Kind = "push"
	if _, err := e.Start(t.Context(), r); err != nil {
		t.Fatal(err)
	}
	<-e.device("d1").runDone
	status, err := e.SpeakerStatus(t.Context(), "d1")
	if err != nil || status.Status != xiaomi.PlayPaused {
		t.Fatalf("speaker status=%+v err=%v", status, err)
	}
	if got := tracker.PlayerState(device, status, e.Playing("d1"), time.Now()); got != home.Idle {
		t.Fatalf("failed start erased stop state: %s", got)
	}
}

type homePausedSpeaker struct{ Speaker }

func (homePausedSpeaker) PlayStatus(context.Context, string) (xiaomi.PlayStatus, error) {
	return xiaomi.PlayStatus{Status: xiaomi.PlayPaused, AudioID: xiaomi.OurAudioID}, nil
}
