package takeover

import (
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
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

// The receiver fetched an earlier song, then probes the next two-minute
// episode while still reporting the old player's status.
func TestShortPlaylistStaleStatus(t *testing.T) {
	for _, kind := range []string{"byte probe", "late HEAD", "late byte", "head tail", "head timeout", "head seek", "head no ID", "head URL", "download", "no ID download"} {
		t.Run(kind, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				ctx := t.Context()
				d, _, q, _ := queueSetup(t)
				sp := newSpeaker()
				s := &sleepSpeaker{fakeSpeaker: sp}
				noID := kind == "head no ID" || kind == "no ID download"
				e := New(&sleepReadSpeaker{s, func(p *xiaomi.PlayStatus) {
					if noID {
						p.AudioID = ""
					}
				}}, d.Store, d.Log, DefaultTiming)
				e.checks = nil
				d.Engine = e
				root := t.TempDir()
				srv := stream.New("http://music.example.com", root)
				const length = 2 * time.Minute
				song := func(path string) *stream.Handle {
					if err := os.WriteFile(filepath.Join(root, path), make([]byte, 4096), 0600); err != nil {
						t.Fatal(err)
					}
					h, err := srv.Song(path, path, length)
					if err != nil {
						t.Fatal(err)
					}
					return h
				}
				fetch := func(method string, h *stream.Handle) {
					w := httptest.NewRecorder()
					srv.ServeHTTP(w, httptest.NewRequest(method, h.URL, nil))
					if w.Code != 200 || (w.Body.Len() > 0) != (method == "GET") {
						t.Fatal(method, w.Code, w.Body.Len())
					}
				}
				fetch("GET", song("old.mp3"))
				h := song("episode.mp3")
				if kind == "head seek" {
					// A proxy without Content-Length cannot report a lost connection.
					var err error
					h, err = srv.Proxy(func(context.Context, string) (*http.Response, error) {
						return &http.Response{StatusCode: 200, Header: http.Header{}, Body: io.NopCloser(strings.NewReader("sample"))}, nil
					}, "episode", length)
					if err != nil {
						t.Fatal(err)
					}
				}
				r := resumableSleepSong(sp, length)
				r.Follows = true
				if noID || kind == "head URL" {
					r.ForcePlayAPI = xiaomi.PlayAPIURL
				}
				r.Track.Fetched, r.Track.Lost, r.Track.Restarted = h.Fetched(), h.Lost, h.Restarted()
				ApplyTrackRoute(&r.Track, h, store.Device{}, srv)
				var events []PlaybackEvent
				r.PlaybackEvent = func(ev PlaybackEvent) { events = append(events, ev) }
				var ends []End
				advance := d.turn(q)
				r.Ended = func(how End) { ends = append(ends, how); advance(how) }
				run, err := e.Start(ctx, r)
				if err != nil {
					t.Fatal(err)
				}
				<-sp.fetch
				probe := func() {
					w := httptest.NewRecorder()
					request := httptest.NewRequest("GET", h.URL, nil)
					request.Header.Set("Range", "bytes=0-0")
					srv.ServeHTTP(w, request)
					if w.Code != 206 || w.Body.Len() != 1 {
						t.Fatal(w.Code, w.Body.Len())
					}
				}
				if kind == "byte probe" {
					probe()
				} else {
					fetch("HEAD", h)
				}
				late := strings.HasPrefix(kind, "late ")
				download := late || kind == "download" || kind == "no ID download"
				if download {
					time.Sleep(time.Second)
					fetch("GET", h)
				}
				if kind == "head seek" {
					time.Sleep(10 * time.Second)
					if err := e.Press(ctx, "d1", ControlPause); err != nil {
						t.Fatal(err)
					}
					time.Sleep(2 * time.Second)
					if err := e.Seek(ctx, "d1", time.Minute, run.ID); err != nil {
						t.Fatal(err)
					}
					s.mu.Lock()
					s.paused = false
					s.mu.Unlock()
					time.Sleep(5 * time.Second)
				} else {
					if late {
						time.Sleep(108 * time.Second)
						if kind == "late HEAD" {
							fetch("HEAD", h)
						} else {
							probe()
						}
						time.Sleep(7 * time.Second)
						synctest.Wait()
						if len(ends) > 0 || len(sp.urls()) != 1 {
							t.Errorf("probe advanced before end: %v", ends)
						}
					} else {
						time.Sleep(116 * time.Second)
					}
					if kind != "head timeout" {
						sp.mu.Lock()
						sp.playing = ""
						sp.mu.Unlock()
					}
					time.Sleep(15 * time.Second)
				}
				synctest.Wait()
				played := slices.Contains(ends, EndPlayed)
				if slices.Contains(events, PlaybackConfirmed) != download || played != download || slices.Contains(events, PlaybackFinished) != download || !download && len(sp.urls()) != 1 {
					t.Errorf("events=%v ends=%v pushes=%d", events, ends, len(sp.urls()))
				}
				if e.Playing(q.dev) {
					e.CancelRun(q.dev, e.device(q.dev).runID)
					<-e.device(q.dev).runDone
				}
			})
		})
	}
}
