package api

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/store"
	"trackferry/internal/takeover"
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
	for _, kind := range []string{"stop", "control", "handoff", "push", "ha", "track", "next", "last", "online", "play-next", "play-last", "play-online"} {
		t.Run(kind, func(t *testing.T) {
			s, _, h, tok, _ := haServer(t)
			var url string
			if kind == "push" {
				l, err := net.Listen("tcp", net.JoinHostPort(lan(t), "0"))
				if err != nil {
					t.Fatal(err)
				}
				clip := speech(500*time.Millisecond, 0.3)
				src := &httptest.Server{Listener: l, Config: &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
					w.Header().Set("Connection", "close")
					http.ServeContent(w, r, "a.wav", time.Time{}, bytes.NewReader(clip))
				})}}
				src.Start()
				defer src.Close()
				url = src.URL
				pushOn(t, h, tok, `{"enabled":true,"hosts":["`+l.Addr().String()+`"]}`)
			}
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
				case "stop":
					body, handle = `{"action":"stop"}`, s.control
				case "control":
					body, handle = `{"action":"play"}`, s.control
				case "handoff":
					body, handle = fmt.Sprintf(`{"target_type":"speaker","target_id":"d1","track_ids":[%d]}`, song.ID), s.clientHandoff
				case "push":
					body, handle = fmt.Sprintf(`{"speakers":["d1"],"url":"%s/a.wav","mode":"play"}`, url), s.push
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
				if kind == "push" {
					if q := d.Queue("d1"); rec.Code != http.StatusBadGateway || q == nil || q.Total != 2 || s.Engine.Playing("d1") || !strings.Contains(rec.Body.String(), "targets") {
						t.Fatalf("push result=%d %s queue=%+v", rec.Code, rec.Body, q)
					}
					return
				}
				var failure struct{ Message string }
				if err := json.Unmarshal(rec.Body.Bytes(), &failure); err != nil || failure.Message != store.ErrSleepConflict.Error() {
					t.Fatalf("expected sleep conflict, got %d %q (%v)", rec.Code, failure.Message, err)
				}
				if q := d.Queue("d1"); rec.Code != http.StatusConflict || played || q == nil || q.Total != 2 || q.At != 1 || len(q.Next) != 0 || s.Engine.Playing("d1") {
					t.Fatalf("status=%d played=%v queue=%+v", rec.Code, played, q)
				}
				if kind == "control" {
					fresh := httptest.NewRequestWithContext(ctx, http.MethodPost, "/", strings.NewReader(body))
					fresh.SetPathValue("id", "d1")
					rec = httptest.NewRecorder()
					handle(rec, fresh)
					if rec.Code != http.StatusNoContent {
						t.Fatal(rec.Code, rec.Body)
					}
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

// Keep the virtual clock independent of sockets: the receiver reports a
// fetched song, and the normal handoff pause leaves that same run on deck.
type mvReceiver struct{ *house }

func (m mvReceiver) PlayURL(ctx context.Context, id, hardware, url string) error {
	return m.PlayerOp(ctx, id, "play")
}

func TestMVReturnAfterSleep(t *testing.T) {
	for _, action := range []string{"play", "next"} {
		t.Run(action, func(t *testing.T) {
			s, sp, _, _, _ := haServer(t)
			if _, err := s.Store.SetDeviceMode(t.Context(), "d1", store.ModeTakeover); err != nil {
				t.Fatal(err)
			}
			synctest.Test(t, func(t *testing.T) {
				ctx := withPrincipal(t.Context(), Principal{Kind: PrincipalSystem})
				d := s.Dispatcher
				e := takeover.New(mvReceiver{sp}, s.Store, s.Log, takeover.DefaultTiming)
				s.Engine, d.Engine = e, e
				if err := e.StartSleepTimers(ctx, d, nil); err != nil {
					t.Fatal(err)
				}
				tracks := s.Library.AllTracks()
				fetched := make(chan struct{})
				close(fetched)
				run, err := e.Start(ctx, takeover.Request{DeviceID: "d1", Hardware: "LX06", Kind: "push", Track: takeover.Track{URL: "http://music.example.com/song", Length: time.Hour, Fetched: fetched},
					Ended: d.After("d1", "LX06", tracks[0].ID, nil, true)})
				if err != nil || !d.QueueTrack("d1", tracks[1].ID, true) {
					t.Fatal(err)
				}
				time.Sleep(10 * time.Second)
				if err := e.PauseRun(ctx, "d1", "LX06", run.ID); err != nil {
					t.Fatal(err)
				}
				if err := d.SetVoiceSleepTimer(ctx, "d1", 1); err != nil {
					t.Fatal(err)
				}
				time.Sleep(65 * time.Second)
				if state, err := e.SleepTimer(ctx, "d1"); err != nil || state.State != "idle" {
					t.Fatal(state, err)
				}
				control := func(body string) {
					r := httptest.NewRequestWithContext(ctx, http.MethodPost, "/", strings.NewReader(body))
					r.SetPathValue("id", "d1")
					rec := httptest.NewRecorder()
					s.control(rec, r)
					if rec.Code != 204 {
						t.Errorf("control %d %s", rec.Code, rec.Body)
					}
				}
				control(fmt.Sprintf(`{"action":"%s","run_id":%d}`, action, run.ID))
				time.Sleep(time.Second)
				if p, _ := sp.PlayStatus(ctx, "d1"); p.Playing() || !e.IsRun("d1", run.ID) || d.Queue("d1").At != 1 {
					t.Error("MV restarted the sleeping speaker")
				}
				control(`{"action":"play"}`)
				if p, _ := sp.PlayStatus(ctx, "d1"); !p.Playing() {
					t.Error("manual play refused")
				}
				time.Sleep(2 * time.Second)
				if err := e.PauseRun(ctx, "d1", "LX06", run.ID); err != nil {
					t.Fatal(err)
				}
				control(fmt.Sprintf(`{"action":"play","run_id":%d}`, run.ID))
				if p, _ := sp.PlayStatus(ctx, "d1"); !p.Playing() {
					t.Error("ordinary MV return refused")
				}
				if _, err := e.Yield(ctx, "d1"); err != nil {
					t.Fatal(err)
				}
				time.Sleep(10 * time.Second)
			})
		})
	}
}
