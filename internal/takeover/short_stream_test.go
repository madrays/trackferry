package takeover

import (
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/library"
	"trackferry/internal/routing"
	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/xiaomi"
)

type slowAudioWriter struct {
	*httptest.ResponseRecorder
	release <-chan struct{}
}

func (w slowAudioWriter) Write(p []byte) (int, error) {
	if w.Body.Len() > 0 {
		<-w.release
	}
	return w.ResponseRecorder.Write(p)
}

func TestSleepTimerAlternateMP3(t *testing.T) {
	d, _, _, _ := queueSetup(t)
	root := t.TempDir()
	ctx := t.Context()
	if err := os.WriteFile(filepath.Join(root, "a.flac"), []byte("sample"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := d.Store.SaveTracks(ctx, 1, []store.TrackRow{{Title: "样例", Path: "a.flac", Format: "flac", DurationMS: 120000}}, nil); err != nil {
		t.Fatal(err)
	}
	lib := library.New(root, d.Store, d.Log)
	if err := lib.Load(ctx); err != nil {
		t.Fatal(err)
	}
	router := &routing.Router{Library: lib, Log: d.Log}
	rt, ok := router.Next(lib.AllTracks()[0].ID, "")
	if !ok {
		t.Fatal("missing song")
	}
	srv := stream.New("http://music.example.com", root)
	srv.SetBases("http://music.example.com", "https://away.example.com", "")
	converter := filepath.Join(t.TempDir(), "ffmpeg")
	if err := os.WriteFile(converter, []byte("#!/bin/sh\nfor out; do :; done\ndd if=/dev/zero of=\"$out\" bs=1024 count=128 2>/dev/null\n"), 0700); err != nil {
		t.Fatal(err)
	}
	srv.MP3 = stream.NewMP3(converter, t.TempDir(), 1<<20)
	d.Streams = srv
	track, ok, err := d.TrackOf("d1", rt, nil)
	if !ok || err != nil || track.AltPrepare == nil {
		t.Fatal("missing alternate", err)
	}
	_, ok = track.AltPrepare(ctx) // warm the fake conversion before entering virtual time
	if !ok {
		t.Fatal("conversion failed")
	}
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		alt, ok := track.AltPrepare(ctx)
		if !ok {
			t.Fatal("missing cached conversion")
		}
		sp := newSpeaker()
		s := &sleepReadSpeaker{&sleepSpeaker{fakeSpeaker: sp}, func(p *xiaomi.PlayStatus) { p.AudioID = "" }}
		e, dispatcher := startTimerTest(t, ctx, d.Store, s)
		if err := dispatcher.SetVoiceSleepTimer(ctx, "d1", 1); err != nil {
			t.Fatal(err)
		}
		release := make(chan struct{})
		defer close(release)
		go func() {
			<-sp.fetch
			w := slowAudioWriter{httptest.NewRecorder(), release}
			srv.ServeHTTP(w, httptest.NewRequest("GET", alt.URL, nil))
			if w.Code != 200 || w.Body.Len() != 128<<10 {
				t.Errorf("transfer: %d %d", w.Code, w.Body.Len())
			}
		}()
		r := req(sp)
		r.Kind, r.ForcePlayAPI = "push", xiaomi.PlayAPIURL
		r.Track = alt
		run, err := e.Start(ctx, r)
		if err != nil {
			t.Fatal(err)
		}
		time.Sleep(68 * time.Second)
		if p, err := e.SleepTimer(ctx, "d1"); err != nil || p.State != "idle" || !s.paused {
			t.Errorf("state=%+v paused=%v err=%v", p, s.paused, err)
		}
		e.CancelRun("d1", run.ID)
		<-e.device("d1").runDone
	})
}

// The speaker accepts a push but stays stopped until its GET succeeds.
func TestSleepTimerPendingFetch(t *testing.T) {
	for _, delay := range []time.Duration{400 * time.Millisecond, 2 * time.Second, 5 * time.Second, 0} {
		t.Run(delay.String(), func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				ctx := t.Context()
				d, _, q, _ := queueSetup(t)
				sp := newSpeaker()
				sp.playing = ""
				s := &sleepSpeaker{fakeSpeaker: sp}
				e := New(s, d.Store, d.Log, DefaultTiming)
				d.Engine = e
				if err := e.StartSleepTimers(ctx, d, nil); err != nil {
					t.Fatal(err)
				}
				plan, err := e.SetSleepTimer(ctx, q.dev, 1, "", nil)
				if err != nil {
					t.Fatal(err)
				}
				srv := d.Streams.(*stream.Server)
				h, err := srv.Tone()
				if err != nil {
					t.Fatal(err)
				}
				fetch := func(rng string) *httptest.ResponseRecorder {
					w := httptest.NewRecorder()
					r := httptest.NewRequest("GET", h.URL, nil)
					r.Header.Set("Range", rng)
					srv.ServeHTTP(w, r)
					return w
				}
				lead := 100 * time.Millisecond
				if delay == 0 {
					lead = 10 * time.Second
				}
				time.Sleep(time.Until(time.UnixMilli(plan.DeadlineMS).Add(-lead)))
				r := req(sp)
				r.Kind, r.Follows, r.Ended = "push", true, d.turn(q)
				r.Track.Length, r.Track.Fetched = time.Hour, h.Fetched()
				ApplyTrackRoute(&r.Track, h, store.Device{}, srv)
				run, err := e.Start(ctx, r)
				if err != nil {
					t.Fatal(err)
				}
				defer func() {
					e.CancelRun(q.dev, run.ID)
					<-e.device(q.dev).runDone
				}()
				<-sp.fetch
				if len(sp.urls()) != 1 || sp.urls()[0] != h.URL || plan.DeadlineMS-time.Now().UnixMilli() != lead.Milliseconds() {
					t.Fatal("wrong push or timing")
				}
				sp.mu.Lock()
				sp.playing = ""
				sp.mu.Unlock()
				time.Sleep(delay)
				w := fetch("")
				if w.Body.Len() > 0 {
					sp.mu.Lock()
					sp.playing = xiaomi.OurAudioID
					sp.mu.Unlock()
				}
				time.Sleep(time.Until(time.UnixMilli(plan.DeadlineMS).Add(7 * time.Second)))
				p, err := e.SleepTimer(ctx, q.dev)
				status, _ := s.PlayStatus(ctx, q.dev)
				if err != nil || p.State != "idle" || status.Playing() || len(sp.urls()) != 1 {
					t.Errorf("timer=%+v err=%v player=%d pushes=%d", p, err, status.Status, len(sp.urls()))
				}
				if delay != 0 {
					if w.Code != 410 || w.Body.Len() != 0 || fetch("bytes=256-").Code != 410 {
						t.Errorf("late GET: %d, %d bytes", w.Code, w.Body.Len())
					}
					return
				}
				if w.Code != 200 || status.Status != xiaomi.PlayPaused || !e.IsRun(q.dev, run.ID) {
					t.Fatal("confirmed song was discarded")
				}
				if err := e.Press(ctx, q.dev, ControlPlay); err != nil {
					t.Fatal(err)
				}
				part := fetch("bytes=256-")
				if status, _ := s.PlayStatus(ctx, q.dev); !status.Playing() || part.Code != 206 || part.Body.Len() != w.Body.Len()-256 {
					t.Fatal("cannot resume original stream")
				}
			})
		})
	}
}
