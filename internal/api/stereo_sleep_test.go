package api

import (
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/takeover"
)

type stereoReceiver struct {
	*house
	srv *stream.Server
}

func (s stereoReceiver) PlayURL(ctx context.Context, id, hardware, url string) error {
	w := httptest.NewRecorder()
	s.srv.ServeHTTP(w, httptest.NewRequest("GET", url, nil))
	s.mu.Lock()
	s.got[id] = w.Body.Bytes()
	s.mu.Unlock()
	return s.PlayerOp(ctx, id, "play")
}

func TestStereoToneAcrossSleep(t *testing.T) {
	for _, scenario := range []string{"delayed", "delayed-tone", "running", "fresh"} {
		t.Run(scenario, func(t *testing.T) {
			s, sp, _, _ := announceServer(t)
			s.Live = s.Dispatcher.Live
			if _, err := s.Store.SetDeviceMode(t.Context(), "d1", store.ModeTakeover); err != nil {
				t.Fatal(err)
			}
			synctest.Test(t, func(t *testing.T) {
				ctx := t.Context()
				defer time.Sleep(30 * time.Second)
				e := takeover.New(stereoReceiver{sp, s.Stream}, s.Store, s.Log, takeover.DefaultTiming)
				s.Engine, s.Dispatcher.Engine = e, e
				if err := e.StartSleepTimers(ctx, s.Dispatcher, nil); err != nil {
					t.Fatal(err)
				}
				if _, err := e.SetSleepTimer(ctx, "d1", 1, "", nil); err != nil {
					t.Fatal(err)
				}
				time.Sleep(55 * time.Second)
				if scenario == "fresh" {
					time.Sleep(8 * time.Second)
				}
				payload, handle := `{"device_id":"d1","play_api":"url","source":"stereo_tone"}`, s.stereoTest
				if scenario == "delayed-tone" {
					payload, handle = `{"source":"tone"}`, s.takeoverTest
				}
				delayed := scenario == "delayed" || scenario == "delayed-tone"
				body := &delayedPlaybackBody{strings.NewReader(payload), func() {
					if delayed {
						time.Sleep(8 * time.Second)
					}
				}}
				w := httptest.NewRecorder()
				r := httptest.NewRequestWithContext(withPrincipal(ctx, Principal{Kind: PrincipalSystem}), "POST", "/", body)
				r.SetPathValue("id", "d1")
				handle(w, r)
				time.Sleep(7 * time.Second)
				p, err := e.SleepTimer(ctx, "d1")
				status, _ := sp.PlayStatus(ctx, "d1")
				sp.mu.Lock()
				size := len(sp.got["d1"])
				sp.mu.Unlock()
				if err != nil {
					t.Fatal(err)
				}
				if delayed {
					if flows := s.Live.Flows(); len(flows) != 1 || !flows[0].Done || flows[0].Note == "" {
						t.Errorf("rejected test left an unfinished flow: %+v", flows)
					}
					if p.State != "idle" || w.Code < 400 || size != 0 || status.Playing() {
						t.Fatalf("old test started: timer=%s HTTP %d, %d bytes", p.State, w.Code, size)
					}
					return
				}
				if w.Code != http.StatusAccepted || size == 0 || !status.Playing() {
					t.Fatalf("test interrupted: timer=%s HTTP %d, %d bytes", p.State, w.Code, size)
				}
				if scenario == "running" && p.State != "failed" || scenario == "fresh" && p.State != "idle" {
					t.Fatal(p)
				}
				time.Sleep(20 * time.Second)
				if e.Playing("d1") {
					t.Fatal("tone did not end")
				}
			})
		})
	}
}
