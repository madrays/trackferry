package api

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/store"
)

type delayedPlaybackBody struct {
	*strings.Reader
	beforeRead func()
}

func (b *delayedPlaybackBody) Read(p []byte) (int, error) {
	if b.beforeRead != nil {
		b.beforeRead()
		b.beforeRead = nil
	}
	return b.Reader.Read(p)
}

func TestSleepTimerPlaybackUsesArrivalTime(t *testing.T) {
	for _, kind := range []string{"ha", "track", "next", "last", "online", "play-next", "play-last", "play-online"} {
		t.Run(kind, func(t *testing.T) {
			s, _, _, _, _ := haServer(t)
			if _, err := s.Store.SetDeviceMode(t.Context(), "d1", store.ModeTakeover); err != nil {
				t.Fatal(err)
			}
			song := s.Library.AllTracks()[0]
			synctest.Test(t, func(t *testing.T) {
				ctx := withPrincipal(t.Context(), Principal{Kind: PrincipalSystem})
				d := s.Dispatcher
				if err := s.Engine.StartSleepTimers(ctx, d, nil); err != nil {
					t.Fatal(err)
				}
				if err := d.SetVoiceSleepTimer(ctx, "d1", 1); err != nil {
					t.Fatal(err)
				}
				played := false
				s.Played = func(string, string, string, int64) { played = true }
				body, handle := `{"text":"灯塔"}`, s.haPlay
				switch kind {
				case "track":
					body, handle = fmt.Sprintf(`{"source":"track","track_id":%d}`, song.ID), s.takeoverTest
				case "next", "last":
					body = fmt.Sprintf(`{"id":"track?track=%d","%s":true}`, song.ID, kind)
				case "play-next", "play-last":
					body, handle = fmt.Sprintf(`{"source":"track","track_id":%d,"%s":true}`, song.ID, strings.TrimPrefix(kind, "play-")), s.play
				case "play-online":
					body, handle = `{"source":"online","id":"demo","title":"interlude","next":true}`, s.play
				case "online":
					body = `{"id":"online:demo?title=interlude","next":true}`
				}
				delayed := &delayedPlaybackBody{strings.NewReader(body), func() {
					time.Sleep(65 * time.Second)
					if state, err := s.Engine.SleepTimer(ctx, "d1"); err != nil || state.State != "idle" {
						t.Fatal(state, err)
					}
					d.After("d1", "LX06", 77, nil, true)
					if !d.QueueTrack("d1", 78, true) {
						t.Fatal("missing new queue")
					}
				}}
				r := httptest.NewRequestWithContext(ctx, http.MethodPost, "/", delayed)
				r.SetPathValue("id", "d1")
				rec := httptest.NewRecorder()
				handle(rec, r)
				var failure struct{ Message string }
				if err := json.Unmarshal(rec.Body.Bytes(), &failure); err != nil || failure.Message != store.ErrSleepConflict.Error() {
					t.Fatalf("expected sleep conflict, got %d %q (%v)", rec.Code, failure.Message, err)
				}
				if q := d.Queue("d1"); rec.Code != http.StatusConflict || played || q == nil || q.Total != 2 || q.At != 1 || len(q.Next) != 0 || s.Engine.Playing("d1") {
					t.Fatalf("status=%d played=%v queue=%+v", rec.Code, played, q)
				}
				if kind == "next" || kind == "last" || kind == "online" || strings.HasPrefix(kind, "play-") {
					fresh := httptest.NewRequestWithContext(ctx, http.MethodPost, "/", strings.NewReader(body))
					fresh.SetPathValue("id", "d1")
					rec = httptest.NewRecorder()
					handle(rec, fresh)
					if q := d.Queue("d1"); rec.Code != http.StatusOK || q == nil || q.Total+len(q.Next) != 3 || q.At != 1 {
						t.Fatalf("fresh edit: status=%d queue=%+v", rec.Code, q)
					}
				}
			})
		})
	}
}
