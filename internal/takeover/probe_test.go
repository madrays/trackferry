package takeover

import (
	"net/http/httptest"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/store"
	"trackferry/internal/stream"
)

func TestLateProbeKeepsPlaying(t *testing.T) {
	for _, method := range []string{"HEAD", "GET"} {
		t.Run(method, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				d, _, q, _ := queueSetup(t)
				sp := newSpeaker()
				e := New(sp, d.Store, d.Log, DefaultTiming)
				e.checks = nil
				d.Engine = e
				defer finishSleepRun(e, q.dev)
				srv := d.Streams.(*stream.Server)
				h, err := srv.Tone()
				if err != nil {
					t.Fatal(err)
				}
				const length = 2 * time.Minute
				h.Duration = length
				h.HoldReplays()
				r := resumableSleepSong(sp, length)
				r.Follows, r.Ended = true, d.turn(q)
				r.Track.Fetched, r.Track.Lost = h.Fetched(), h.Lost
				r.Track.Restarted, r.Track.Release = h.Restarted(), h.Release
				ApplyTrackRoute(&r.Track, h, store.Device{}, srv)
				run, err := e.Start(t.Context(), r)
				if err != nil {
					t.Fatal(err)
				}
				<-sp.fetch
				srv.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", h.URL, nil))
				before := h.Served()
				if before.Total == 0 || before.Bytes != before.Total {
					t.Fatal(before)
				}
				time.Sleep(110 * time.Second)
				start := time.Now()
				req := httptest.NewRequest(method, h.URL, nil)
				want := 0
				if method == "GET" {
					req.Header.Set("Range", "bytes=0-0")
					want = 1
				}
				w := httptest.NewRecorder()
				srv.ServeHTTP(w, req)
				if w.Body.Len() != want || time.Since(start) != 0 || h.Lost() || h.Served() != before {
					t.Errorf("probe took %v, body %d, served %+v, lost %v", time.Since(start), w.Body.Len(), h.Served(), h.Lost())
				}
				time.Sleep(time.Second)
				if !e.IsRun(q.dev, run.ID) || d.queued(q.dev) != q || len(sp.urls()) != 1 {
					t.Fatal("probe ended playback or changed queue")
				}
				time.Sleep(20 * time.Second)
				if next := d.Queue(q.dev); next == nil || next.At != 2 || len(sp.urls()) != 2 {
					t.Fatal("did not advance once at the end")
				}
			})
		})
	}
}
