package takeover

import (
	"bytes"
	"context"
	"io"
	"log/slog"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/xiaomi"
)

type interruptedDownload struct{ *httptest.ResponseRecorder }

func (w interruptedDownload) Write(b []byte) (int, error) {
	n, _ := w.ResponseRecorder.Write(b[:min(len(b), 1024)])
	return n, io.ErrClosedPipe
}

func TestPlaylistReplacedStream(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		e, sp, st := setup(t)
		e.timing, e.checks = DefaultTiming, nil
		e.sp = prompt{&sleepReadSpeaker{&sleepSpeaker{fakeSpeaker: sp}, func(p *xiaomi.PlayStatus) {
			if len(sp.urls()) == 3 { // B was pushed but the player still reports the end of A
				p.Duration, p.Position = 120000, 110000
			}
		}}}
		root := t.TempDir()
		srv := stream.New("http://music.example.com", root)
		var log bytes.Buffer
		srv.Log = slog.New(slog.NewTextHandler(&log, nil))
		const size = 4096
		song := func(name string) *stream.Handle {
			if err := os.WriteFile(filepath.Join(root, name), bytes.Repeat([]byte{name[0]}, size), 0600); err != nil {
				t.Fatal(err)
			}
			h, err := srv.Song(name, name, 2*time.Minute)
			if err != nil {
				t.Fatal(err)
			}
			h.HoldReplays()
			return h
		}
		get := func(h *stream.Handle, rng string) *httptest.ResponseRecorder {
			w := httptest.NewRecorder()
			r := httptest.NewRequest("GET", h.URL, nil)
			if rng != "" {
				r.Header.Set("Range", rng)
			}
			srv.ServeHTTP(w, r)
			return w
		}
		check := func(h *stream.Handle, rng string, n int) {
			w := get(h, rng)
			if !bytes.Equal(w.Body.Bytes(), bytes.Repeat([]byte{h.Label[0]}, n)) || w.Code != 200 && w.Code != 206 {
				t.Fatalf("expected %d bytes, got %d HTTP %d", n, w.Body.Len(), w.Code)
			}
		}
		slice := song("slice.mp3")
		pushed := make(chan string, 4)
		sp.playHook = func() { pushed <- sp.pushed[len(sp.pushed)-1] }
		start := func(dev, list string, h *stream.Handle) int64 {
			r := req(sp)
			r.DeviceID, r.Kind, r.Song = dev, "push", &store.Song{Title: h.Label, List: list}
			r.Track = Track{Length: h.Duration, Fetched: h.Fetched(), Restarted: h.Restarted(), Release: h.Release, Lost: h.Lost}
			ApplyTrackRoute(&r.Track, h, store.Device{}, srv)
			r.Track.Seekable = true
			r.Track.Resume = func(_ context.Context, at time.Duration) (Track, time.Duration, error) {
				part := Track{Fetched: slice.Fetched(), Lost: slice.Lost}
				ApplyTrackRoute(&part, slice, store.Device{}, srv)
				return part, at, nil
			}
			finishSleepRun(e, dev)
			run, err := e.Start(ctx, r)
			if err != nil {
				t.Fatal(err)
			}
			if url := <-pushed; url != h.URL {
				t.Fatal("unexpected push")
			}
			return run.ID
		}
		runs := func() []store.TakeoverRun {
			got, err := st.DeviceRuns(ctx, "d1", 10)
			if err != nil {
				t.Fatal(err)
			}
			return got
		}
		other, a, b, next := song("o.mp3"), song("a.mp3"), song("b.mp3"), song("c.mp3")
		second := start("d2", "other", other)
		check(other, "", size)
		time.Sleep(10 * time.Second)
		e.CancelRun("d2", second)
		<-e.device("d2").runDone
		first := start("d1", "A", a)
		check(a, "", size)
		time.Sleep(110 * time.Second)
		if got := runs(); len(got) != 1 || got[0].Outcome != store.OutcomeConfirmed || got[0].ID != first {
			t.Fatal("missing A")
		}
		current := start("d1", "B", b)
		srv.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("HEAD", b.URL, nil))
		check(a, "bytes=512-", size-512) // B is only probing
		waiting := make(chan *httptest.ResponseRecorder, 1)
		go func() { waiting <- get(a, "") }()
		<-a.Restarted()
		short := interruptedDownload{httptest.NewRecorder()}
		srv.ServeHTTP(short, httptest.NewRequest("GET", b.URL, nil))
		if short.Body.Len() != 1024 || !b.Lost() {
			t.Fatal("expected interrupted B")
		}
		time.Sleep(10 * time.Second)
		before := runs()
		if len(before) != 2 || before[0].ID != current || before[0].Song.List != "B" || before[0].Outcome != store.OutcomeConfirmed {
			t.Fatal("missing B")
		}
		rejected := func(w *httptest.ResponseRecorder) {
			if w.Code != 410 || w.Body.Len() != 0 {
				t.Errorf("replaced URL: HTTP %d, %d bytes", w.Code, w.Body.Len())
			}
		}
		check(a, "bytes=128-", size-128)
		if w := <-waiting; w.Code != 200 || w.Body.Len() != size {
			t.Fatal("previous replay lost", w.Code, w.Body.Len())
		}
		if after := runs(); len(after) != len(before) || after[0].ID != current || !e.IsRun("d1", current) {
			t.Error("old fetch changed playback history")
		}
		check(other, "bytes=32-", size-32)
		check(b, "bytes=32-", size-32)
		check(next, "", size) // prepared independently, no push yet
		w := httptest.NewRecorder()
		if err := srv.SongHere(w, httptest.NewRequest("GET", "/", nil), "a.mp3", "A", false); err != nil || w.Body.Len() != size {
			t.Fatal("browser lost A", err)
		}
		// Seeking and reconnecting still belong to B.
		go func() {
			if <-pushed != slice.URL {
				t.Error("wrong seek URL")
			}
			if w := get(slice, ""); w.Body.Len() != size {
				t.Error("seek lost audio")
			}
		}()
		if err := e.Seek(ctx, "d1", time.Minute, current); err != nil {
			t.Fatal(err)
		}
		check(slice, "bytes=32-", size-32)
		check(b, "bytes=32-", size-32)
		// Pause, resume and an announcement all stay in the current run.
		if err := e.Press(ctx, "d1", ControlPause); err != nil {
			t.Fatal(err)
		}
		time.Sleep(10 * time.Minute)
		check(slice, "bytes=512-", size-512)
		if err := e.Press(ctx, "d1", ControlPlay); err != nil {
			t.Fatal(err)
		}
		time.Sleep(4 * time.Second)
		clip := clipFor(100*time.Millisecond, 0)
		result, err := e.Interject(ctx, "d1", "LX06", clip)
		if err != nil || !result.Resumed || <-pushed != clip.Track.URL || <-pushed != slice.URL {
			t.Fatal("did not resume after clip", result, err)
		}
		check(slice, "bytes=32-", size-32)
		check(a, "bytes=256-", size-256)
		// The second song of B retires A but keeps both URLs of B's first song.
		start("d1", "B", next)
		check(next, "bytes=32-", size-32)
		time.Sleep(10 * time.Second)
		log.Reset()
		rejected(get(a, ""))
		rejected(get(a, "bytes=128-"))
		token, _, _ := strings.Cut(strings.TrimPrefix(a.Path, "/stream/"), ".")
		if strings.Contains(log.String(), token) || !strings.Contains(log.String(), "已替换") {
			t.Error("missing or unsafe stale request log")
		}
		check(b, "bytes=64-", size-64)
		check(slice, "bytes=64-", size-64)
		check(other, "bytes=128-", size-128)
		// Same song with a fresh URL is still playable.
		go func() { waiting <- get(b, "") }()
		<-b.Restarted()
		again := song("c.mp3")
		repeated := start("d1", "B", again)
		srv.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("HEAD", again.URL, nil))
		time.Sleep(9 * time.Second) // HEAD plus playing confirms the repeated song
		rejected(get(b, "bytes=16-"))
		check(next, "bytes=16-", size-16)
		check(again, "", size)
		time.Sleep(10 * time.Second)
		rejected(<-waiting)
		rejected(get(b, ""))
		rejected(get(slice, "bytes=32-"))
		check(again, "bytes=0-", size)
		e.CancelRun("d1", repeated)
		check(next, "bytes=64-", size-64)
		<-e.device("d1").runDone
	})
}
