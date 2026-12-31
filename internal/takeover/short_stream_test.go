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

// A speaker can report playback from the first probe and fetch the rest
// much later. Keep following the queue through that gap.
func TestShortPlaylistStaleStatus(t *testing.T) {
	for _, tc := range []struct {
		name  string
		delay time.Duration
	}{
		{"byte probe", 0}, {"download", time.Second}, {"no ID download", time.Second},
		{"body after 10s", 10 * time.Second}, {"body after 20s", 20 * time.Second},
		{"early stop", 0}, {"late HEAD", time.Second}, {"late byte", time.Second},
	} {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				ctx := t.Context()
				d, _, q, _ := queueSetup(t)
				sp := newSpeaker()
				pushed := make(chan string, 4)
				sp.playHook = func() { pushed <- sp.pushed[len(sp.pushed)-1] }
				e := New(&sleepReadSpeaker{&sleepSpeaker{fakeSpeaker: sp}, func(p *xiaomi.PlayStatus) {
					if tc.name == "no ID download" {
						p.AudioID = ""
					}
				}}, d.Store, d.Log, DefaultTiming)
				e.checks = nil
				d.Engine = e
				root := t.TempDir()
				srv := stream.New("http://music.example.com", root)
				const length = 2 * time.Minute
				if err := os.WriteFile(filepath.Join(root, "episode.mp3"), make([]byte, 4096), 0600); err != nil {
					t.Fatal(err)
				}
				h, err := srv.Song("episode.mp3", "episode", length)
				if err != nil {
					t.Fatal(err)
				}
				fetch := func(method, rng string, want int) {
					t.Helper()
					w := httptest.NewRecorder()
					req := httptest.NewRequest(method, h.URL, nil)
					if rng != "" {
						req.Header.Set("Range", rng)
					}
					srv.ServeHTTP(w, req)
					if w.Code != 200 && w.Code != 206 || w.Body.Len() != want {
						t.Fatal(w.Code, w.Body.Len())
					}
				}
				r := resumableSleepSong(sp, length)
				r.Follows = true
				h.HoldReplays()
				if tc.name == "no ID download" {
					r.ForcePlayAPI = xiaomi.PlayAPIURL
				}
				r.Track.Fetched, r.Track.Lost, r.Track.Restarted = h.Fetched(), h.Lost, h.Restarted()
				ApplyTrackRoute(&r.Track, h, store.Device{}, srv)
				events := make(chan PlaybackEvent, 4)
				r.PlaybackEvent = func(ev PlaybackEvent) { events <- ev }
				r.Ended = d.turn(q)
				run, err := e.Start(ctx, r)
				if err != nil {
					t.Fatal(err)
				}
				defer func() {
					dev := e.device(q.dev)
					e.CancelRun(q.dev, dev.runID)
					<-dev.runDone
				}()
				if <-pushed != h.URL {
					t.Fatal("wrong first track")
				}
				start := time.Now()
				fetch("GET", "bytes=0-0", 1)
				if tc.name == "early stop" {
					time.Sleep(time.Second)
					sp.mu.Lock()
					sp.playing = ""
					sp.mu.Unlock()
					select {
					case url := <-pushed:
						if url != "http://music.example.com/part" {
							t.Fatal("expected resume", url)
						}
					case <-time.After(30 * time.Second):
						t.Fatal("missing automatic resume")
					}
				} else {
					time.Sleep(tc.delay)
					if tc.delay > 0 {
						fetch("GET", "", 4096)
					}
				}
				time.Sleep(time.Until(start.Add(21 * time.Second)))
				if !e.IsRun(q.dev, run.ID) || d.queued(q.dev) != q || len(events) != 1 || <-events != PlaybackConfirmed {
					t.Fatal("lost queue or missing start event")
				}
				time.Sleep(time.Until(start.Add(110 * time.Second)))
				switch tc.name {
				case "late HEAD":
					fetch("HEAD", "", 0)
				case "late byte":
					fetch("GET", "bytes=0-0", 1)
				}
				select {
				case <-h.Restarted():
					t.Fatal("probe signalled a replay")
				default:
				}
				if len(pushed) != 0 || len(events) != 0 {
					t.Fatal("extra push or premature finish")
				}
				select {
				case <-pushed:
					if next := d.Queue(q.dev); time.Since(start) < length || next == nil || next.At != 2 {
						t.Fatal("did not advance once at the end")
					}
					if len(events) != 1 || <-events != PlaybackFinished {
						t.Fatal("missing finish event")
					}
				case <-time.After(time.Minute):
					t.Fatal("did not advance")
				}
			})
		})
	}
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
