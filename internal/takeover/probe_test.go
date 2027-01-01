package takeover

import (
	"net/http/httptest"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/live"
	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/xiaomi"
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

// A paused WMA player may report playing well before it takes any audio.
func TestHeadBeforeDelayedAudioKeepsClockPaused(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		d, _, q, _ := queueSetup(t)
		sp := newSpeaker()
		start := time.Now()
		e := New(&sleepReadSpeaker{&sleepSpeaker{fakeSpeaker: sp}, func(p *xiaomi.PlayStatus) {
			if time.Since(start) < 2*time.Minute {
				p.Status = xiaomi.PlayPaused
			}
		}}, d.Store, d.Log, DefaultTiming)
		e.checks = nil
		d.Engine = e
		defer finishSleepRun(e, q.dev)
		srv := d.Streams.(*stream.Server)
		h, err := srv.Tone()
		if err != nil {
			t.Fatal(err)
		}
		h.Duration = 3 * time.Minute
		r := resumableSleepSong(sp, h.Duration)
		hub := live.New()
		r.Trace = hub.Begin(live.Flow{DeviceID: q.dev, Kind: "push"})
		r.Follows, r.Ended = true, d.turn(q)
		r.Track.WMA, r.Track.Fetched, r.Track.Lost, r.Track.Restarted = true, h.Fetched(), h.Lost, h.Restarted()
		ApplyTrackRoute(&r.Track, h, store.Device{}, srv)
		run, err := e.Start(t.Context(), r)
		if err != nil {
			t.Fatal(err)
		}
		<-sp.fetch
		srv.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("HEAD", h.URL, nil))
		time.Sleep(140 * time.Second)
		if p := hub.Flows()[0].Player; !h.Lost() || p == nil || !p.Held || p.Elapsed != 0 {
			t.Errorf("HEAD and playing status advanced the clock: %+v", p)
		}
		srv.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", h.URL, nil))
		time.Sleep(h.Duration - time.Second)
		if !e.IsRun(q.dev, run.ID) || len(sp.urls()) != 1 {
			t.Error("started counting at the early playing status")
		}
		time.Sleep(25 * time.Second)
		if next := d.Queue(q.dev); next == nil || next.At != 2 || len(sp.urls()) != 2 {
			t.Fatal("did not advance after actual playback")
		}
	})
}
