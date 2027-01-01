package main

import (
	"context"
	"encoding/json"
	"fmt"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"sync/atomic"
	"testing"
	"time"

	"trackferry/internal/feiniu"
	"trackferry/internal/library"
	"trackferry/internal/listrules"
	"trackferry/internal/mediasrv"
	"trackferry/internal/routing"
	"trackferry/internal/store"
	"trackferry/internal/store/storetest"
	"trackferry/internal/stream"
	"trackferry/internal/takeover"
)

type followSpeaker struct {
	takeover.Starter
	starts []takeover.Request
}

func (s *followSpeaker) Start(_ context.Context, r takeover.Request) (store.TakeoverRun, error) {
	s.starts = append(s.starts, r)
	return store.TakeoverRun{}, nil
}

// 从已入库的 STRM 随机续歌，走正式的 Emby 客户端、副本选择和音箱取流地址。
func TestFollowSlowEmby(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	var probes atomic.Int32
	preparing := make(chan struct{})
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Query().Get("Filters") == "IsFavorite" {
			<-r.Context().Done()
			return
		}
		if r.Header.Get("Range") == "bytes=0-0" {
			switch probes.Add(1) {
			case 1:
				select {
				case <-time.After(4250 * time.Millisecond):
				case <-r.Context().Done():
					return
				}
			case 3:
				close(preparing)
				<-r.Context().Done()
				return
			}
		}
		w.Header().Set("Content-Type", "audio/mpeg")
		fmt.Fprint(w, r.URL.Path)
	}))
	defer server.Close()
	dir := t.TempDir()
	raw, err := json.Marshal(mediasrv.Account{URL: server.URL, Token: "test", UserID: "test"})
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "emby.json"), raw, 0600); err != nil {
		t.Fatal(err)
	}
	emby, err := mediasrv.NewEmby(dir, "test")
	if err != nil {
		t.Fatal(err)
	}
	st := storetest.Open(t, dir)
	if _, err := st.SyncDevices(ctx, []store.DiscoveredDevice{{DeviceID: "speaker", Hardware: "LX06"}}, time.Now()); err != nil {
		t.Fatal(err)
	}
	dev, err := st.SetDeviceMode(ctx, "speaker", store.ModeTakeover)
	if err != nil {
		t.Fatal(err)
	}
	if err := st.SetSetting(ctx, library.SettingOrder, library.KindEmby); err != nil {
		t.Fatal(err)
	}
	// Cover the whole random draw without making every race run insert a full NAS library.
	rows := make([]store.TrackRow, 2000)
	for i := range rows {
		id := strconv.Itoa(i + 1)
		rows[i] = store.TrackRow{Path: "em:" + id, GUID: id, Title: "歌曲" + id, FilePath: id + ".mp3.strm", Format: "mp3", DurationMS: 180000}
	}
	if err := st.SaveTracks(ctx, 1, rows, nil); err != nil {
		t.Fatal(err)
	}
	log := slog.New(slog.DiscardHandler)
	lib := library.New(dir, st, log)
	lib.Servers = []library.Server{emby}
	streams := stream.New("http://speaker.invalid", dir)
	libraryStreams(lib, streams, &feiniu.Manager{}, log)
	if err := lib.Load(ctx); err != nil || lib.Size() != len(rows) {
		t.Fatal(err, lib.Size())
	}
	router := &routing.Router{Library: lib, Openable: streams.Openable}
	sp := &followSpeaker{}
	d := &takeover.Dispatcher{Engine: sp, Store: st, Router: router, Next: router.Next, Streams: streams, Log: log,
		Allowed: func(string) bool { return true },
		Random:  func(n int) []int64 { return takeover.Following(ctx, st, lib, n, streams.PushError) }}
	end := d.After(dev.DeviceID, dev.Hardware, 0, routing.ForTest("线上首曲", ""), false)
	list, ok := d.Listing(ctx, dev.DeviceID, 0, 2)
	if !ok || list.Total != listrules.Follow+1 || len(list.Songs) != 2 {
		t.Fatal("missing continuation", list.Total)
	}
	for i, slot := range list.Songs {
		if i == 1 {
			// 曲间另一次短请求超时，不能使这台服务器的所有歌曲都被跳过。
			c, cancel := context.WithTimeout(ctx, 50*time.Millisecond)
			_, err := emby.Favorites(c)
			cancel()
			if err == nil || emby.Ready() {
				t.Fatal("expected a temporary server failure", err)
			}
			if _, ok := router.Next(slot.ID, ""); ok || probes.Load() != 1 {
				t.Fatal("ordinary lookups must still respect cooldown")
			}
		}
		start := time.Now()
		end(takeover.EndPlayed)
		if len(sp.starts) != i+1 || sp.starts[i].Song.TrackID != slot.ID || !sp.starts[i].Follows {
			t.Fatalf("step %d: wait=%v probes=%d ready=%t starts=%d queue=%+v", i+1, time.Since(start), probes.Load(), emby.Ready(), len(sp.starts), d.Queue(dev.DeviceID))
		}
		req := sp.starts[i]
		w := httptest.NewRecorder()
		streams.ServeHTTP(w, httptest.NewRequest(http.MethodGet, req.Track.URL, nil))
		track, _ := lib.Track(slot.ID)
		if w.Code != http.StatusOK || w.Body.String() != "/Audio/"+track.GUID+"/stream" {
			t.Fatal(w.Code, w.Body.String())
		}
		end = req.Ended
	}
	// 停歌中断在途探测，下一次手动点播仍应能访问同一台服务器。
	done := make(chan struct{})
	go func() {
		defer close(done)
		end(takeover.EndPlayed)
	}()
	select {
	case <-preparing:
	case <-time.After(3 * time.Second):
		t.Fatal("next lookup did not start")
	}
	d.Halt(dev.DeviceID)
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("stopped lookup still running")
	}
	if len(sp.starts) != 2 || d.Queue(dev.DeviceID) != nil || !emby.Ready() {
		t.Fatal("playback or server state changed after stop", len(sp.starts), emby.Ready())
	}
}
