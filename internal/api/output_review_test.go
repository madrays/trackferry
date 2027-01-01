package api

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"trackferry/internal/intent"
	"trackferry/internal/library"
	"trackferry/internal/media"
	"trackferry/internal/store"
	"trackferry/internal/takeover"
	"trackferry/internal/tv"
)

func TestOutputUsesPlayableTwin(t *testing.T) {
	ctx := t.Context()
	s, _, dir := setupClientTestServer(t)
	s.Library.Servers = []library.Server{library.Feiniu{FeiniuAPI: recoveredServer{}}}
	s.Library.CueCache = recoveredCache{}
	s.Stream.Media = s.Library.Media
	s.Stream.SetBase("http://music.example.com")
	if err := s.Store.SetSetting(ctx, library.SettingOrder, "feiniu,files"); err != nil {
		t.Fatal(err)
	}
	row := store.TrackRow{Path: "fn:cut", GUID: "cut", Title: "小桥", Artist: "甲", Format: "mp3", DurationMS: 120000, Favorite: true, Cue: &media.Cue{CacheID: "pending", Source: media.CueSource{Scope: "fixture", DeclaredMS: 120000}}}
	twin := row
	twin.Path, twin.GUID, twin.Cue, twin.Favorite = "song.mp3", "", nil, false
	if err := os.WriteFile(filepath.Join(dir, twin.Path), []byte("playable twin"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := s.Store.SaveTracks(ctx, 1, []store.TrackRow{row, twin}, nil); err != nil {
		t.Fatal(err)
	}
	if err := s.Library.Load(ctx); err != nil {
		t.Fatal(err)
	}
	shown, ok := s.Library.ByPath(twin.Path)
	if !ok || shown.Path != row.Path || !shown.Favorite || len(s.Library.Copies(shown.ID)) != 2 {
		t.Fatal(shown)
	}
	if c := s.clientTrackFrom(shown); c.CanPush == nil || !*c.CanPush {
		t.Error("playable twin hidden from clients")
	}
	sp := &wmaQueueSpeaker{}
	s.Dispatcher = &takeover.Dispatcher{Store: s.Store, Streams: s.Stream, Engine: sp, Router: s.Router, Next: s.Router.Next, Log: s.Log}
	s.Router.Openable = s.Stream.Openable
	d, err := s.Store.SetDeviceMode(ctx, "d1", store.ModeTakeover)
	if err != nil {
		t.Fatal(err)
	}
	out := httptest.NewRecorder()
	s.playOn(out, httptest.NewRequest("POST", "/", nil), d, playRequest{Source: "track", Track: shown.ID})
	if out.Code != 202 || len(sp.sent) != 1 || sp.sent[0].Song.TrackID != shown.ID {
		t.Errorf("push %d %s", out.Code, out.Body)
	}
	r := s.Dispatcher.SpeakerRouter(ctx, d.DeviceID, s.Router)
	rt := r.Decide(ctx, intent.Intent{Kind: intent.KindSong, Title: row.Title, Artist: row.Artist}, row.Title)
	if rt.TrackID != shown.ID || rt.Path != twin.Path {
		t.Errorf("voice chose %d %q", rt.TrackID, rt.Path)
	}
	if again, _ := s.Library.Track(shown.ID); again != shown {
		t.Fatal("display changed", again)
	}
}

func TestMixedHandoffStartsAtPlayableEntry(t *testing.T) {
	s, h, token := listServer(t, 3)
	s.Remote = tv.NewRemote()
	s.Dispatcher.Router = s.Router
	s.Dispatcher.Next = s.Router.Next
	s.Stream.SetBase("http://music.example.com")
	s.Dispatcher.Streams = s.Stream
	s.Stream.Place = s.Library.Place
	sp := &wmaQueueSpeaker{}
	s.Dispatcher.Engine = sp
	for i := 1; i <= 3; i++ {
		row, _ := s.Library.Track(int64(i))
		if i == 1 {
			row.Format = "ape"
		}
		if err := s.Store.SaveTracks(t.Context(), 1, []store.TrackRow{row}, nil); err != nil {
			t.Fatal(err)
		}
		if i > 1 {
			p := s.Library.File(row.Path)
			os.MkdirAll(filepath.Dir(p), 0700)
			if err := os.WriteFile(p, []byte("data"), 0600); err != nil {
				t.Fatal(err)
			}
		}
	}
	if err := s.Library.Load(t.Context()); err != nil {
		t.Fatal(err)
	}
	h = s.Handler()
	const items = `"items":[{"id":1},{"id":2},{"id":3}],"mode":"order","index":0,"position_ms":1234`
	for _, target := range []string{"speaker", "dlna-demo", "cast-demo"} {
		id, kind := target, "tv"
		if target == "speaker" {
			id, kind = "d1", "speaker"
		} else {
			s.Remote.Sync(id, tv.Heartbeat{Epoch: "e", Sequence: 1})
		}
		req := fmt.Sprintf(`{"target_type":%q,"target_id":%q,%s}`, kind, id, items)
		explicit := httptest.NewRecorder()
		s.clientHandoff(explicit, httptest.NewRequestWithContext(withPrincipal(t.Context(), Principal{Kind: PrincipalSystem}), http.MethodPost, "/?picked=1", strings.NewReader(req)))
		if explicit.Code != 409 || !strings.Contains(explicit.Body.String(), "cannot_push") {
			t.Error("picked", target, explicit.Code, explicit.Body)
		}
		w := httptest.NewRecorder()
		s.clientHandoff(w, httptest.NewRequestWithContext(withPrincipal(t.Context(), Principal{Kind: PrincipalSystem}), http.MethodPost, "/", strings.NewReader(req)))
		if w.Code != 202 || skippedCount(w) != 1 {
			t.Errorf("%s %d %s", target, w.Code, w.Body)
			continue
		}
		if kind == "tv" {
			cmd := s.Remote.Sync(id, tv.Heartbeat{Epoch: "e", Sequence: 2}).Command
			if cmd == nil || cmd.Index != 1 || cmd.Position != 0 || len(cmd.Items) != 3 || cmd.Items[0].ID != 1 {
				t.Error(cmd)
			}
		} else if len(sp.sent) != 1 || sp.sent[0].Song.TrackID != 2 {
			t.Error("wrong speaker item")
		}
	}
	for _, p := range []string{"/api/devices/d1/handoff", "/api/tv/outputs/dlna-demo/commands"} {
		body := "{" + items + "}"
		if strings.Contains(p, "outputs") {
			body = `{"action":"load",` + items + "}"
		}
		w := call(h, "POST", p, token, body)
		if w.Header().Get("X-TrackFerry-Skipped") != "1" || strings.Contains(w.Body.String(), "cannot_push") {
			t.Error(p, w.Code, w.Body)
		}
	}
}
