package takeover

import (
	"context"
	"errors"
	"io"
	"net/http"
	"slices"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/library"
	"trackferry/internal/logx"
	"trackferry/internal/routing"
	"trackferry/internal/store"
	"trackferry/internal/stream"
)

func TestFollowProbe(t *testing.T) {
	for _, tc := range []struct {
		name, mode string
		want       []string
		track      int64
	}{
		{"slow repeat", ModeOne, []string{"em:a"}, 1},
		{"missing", ModeOrder, []string{"em:b", "em:c"}, 3},
		{"one stalled", ModeLoop, []string{"em:b", "em:c"}, 3},
		{"all stalled", ModeShuffle, []string{"em:b", "em:c"}, 0},
		{"offline", ModeLoop, []string{"em:b", "em:c"}, 0},
		{"server error", ModeOrder, []string{"em:b", "em:c", "em:d"}, 0},
		{"sleep", ModeLoop, []string{"em:b"}, 0},
	} {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				d, sp, q, _ := queueSetup(t)
				ctx := t.Context()
				q.mode = tc.mode
				ring := logx.NewRing(10, "")
				d.Log = logx.NewWithRing(io.Discard, "", false, ring)
				lib := library.New(t.TempDir(), d.Store, d.Log)
				var rows []store.TrackRow
				for _, id := range []string{"a", "b", "c", "d"} {
					rows = append(rows, store.TrackRow{Path: "em:" + id, GUID: id, Title: "歌" + id, Format: "mp3"})
				}
				if err := d.Store.SaveTracks(ctx, 1, rows, nil); err != nil {
					t.Fatal(err)
				}
				if err := lib.Load(ctx); err != nil {
					t.Fatal(err)
				}
				s := d.Streams.(*stream.Server)
				router := &routing.Router{Library: lib, Openable: s.Openable}
				d.Router, d.Next = router, router.Next
				s.RemotePrefixes = []string{"em:"}
				var tried []string
				var offline bool
				open := func(path string) stream.Opener {
					return func(ctx context.Context, _ string) (*http.Response, error) {
						tried = append(tried, path)
						switch {
						case tc.name == "slow repeat":
							time.Sleep(5 * time.Second)
						case tc.name == "server error" || tc.name == "missing" && path == "em:b":
							return nil, errors.New("HTTP 404 https://secret.invalid/path")
						case tc.name == "offline":
							offline = true
							return nil, errors.New("offline")
						case tc.name == "all stalled" || tc.name == "sleep" || tc.name == "one stalled" && path == "em:b":
							<-ctx.Done()
							offline = true
							return nil, ctx.Err()
						}
						offline = false
						return &http.Response{Body: http.NoBody}, nil
					}
				}
				s.Remote = func(path string) (stream.Opener, string) {
					if offline {
						return nil, ""
					}
					return open(path), ".mp3"
				}
				s.RetryRemote = open
				if tc.name == "sleep" {
					e := New(newSpeaker(), d.Store, d.Log, DefaultTiming)
					d.Engine = e
					if err := e.StartSleepTimers(ctx, d, nil); err != nil {
						t.Fatal(err)
					}
					if err := d.SetVoiceSleepTimer(ctx, q.dev, 1); err != nil {
						t.Fatal(err)
					}
					time.Sleep(59 * time.Second)
				}
				start := time.Now()
				d.turn(q)(EndPlayed)
				elapsed := time.Since(start)
				if !slices.Equal(tried, tc.want) || elapsed > 8*time.Second {
					t.Fatal(tried, elapsed)
				}
				if tc.track != 0 {
					if len(sp.started) != 1 || sp.last().Song.TrackID != tc.track || q.ids[q.pos] != tc.track {
						t.Fatal("wrong continuation", sp.started, q.pos)
					}
					return
				}
				if len(sp.started) != 0 || d.Queue(q.dev) != nil {
					t.Fatal("queue did not stop")
				}
				entries := ring.Query("", "连播", "", 10)
				if tc.name == "sleep" {
					if elapsed >= 6*time.Second || len(entries) != 0 {
						t.Fatal("timer did not cancel probe", elapsed, entries)
					}
					return
				}
				if len(entries) != 1 {
					t.Fatal(entries)
				}
				a := entries[0].Attrs
				if a["曲目编号"] != "2" || a["模式"] != tc.mode || !strings.Contains(a["说明"], "歌b") || strings.Contains(a["说明"], "secret.invalid") {
					t.Fatal(a)
				}
				if tc.name == "all stalled" && (a["用时ms"] != "8000" || !strings.Contains(a["说明"], "6000")) ||
					tc.name == "server error" && !strings.Contains(a["说明"], "404") {
					t.Fatal(a)
				}
			})
		})
	}
}
