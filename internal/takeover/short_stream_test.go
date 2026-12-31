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
