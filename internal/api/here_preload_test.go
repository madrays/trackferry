package api

import (
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"strings"
	"testing"
	"time"

	"trackferry/internal/online"
	"trackferry/internal/routing"
	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/takeover"
)

func TestHereMediaPolicy(t *testing.T) {
	t.Parallel()
	w := httptest.NewRecorder()
	securityHeaders(http.NotFoundHandler()).ServeHTTP(w, httptest.NewRequest("GET", "/", nil))
	policy := w.Header().Get("Content-Security-Policy")
	want := "default-src 'self'; media-src 'self' blob:; img-src 'self' data:; style-src 'self' 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'"
	if policy != want {
		t.Fatalf("unexpected policy %q", policy)
	}
}

type preloadSource struct {
	searches int
	resolved []string
}

func (*preloadSource) Name() string { return "test" }

func (s *preloadSource) Search(context.Context, string) ([]online.Candidate, error) {
	s.searches++
	return []online.Candidate{
		{Source: "test", ID: "1", Title: "晨雾"},
		{Source: "test", ID: "2", Title: "夜渡", Restricted: true},
		{Source: "test", ID: "3", Title: "雨点"},
	}, nil
}

func (s *preloadSource) Resolve(_ context.Context, c online.Candidate) (string, error) {
	s.resolved = append(s.resolved, c.ID)
	return "", online.ErrNoAudio
}

func TestHerePreloadAsMember(t *testing.T) {
	t.Parallel()
	s, _, _ := setupClientTestServer(t)
	ctx := t.Context()
	cred, err := clientAdminCredential()
	if err != nil {
		t.Fatal(err)
	}
	member, err := s.Store.CreateMemberWithPolicy(ctx, "listener", "听众", cred, store.LocalOnly)
	if err != nil {
		t.Fatal(err)
	}
	if err := s.Store.CreateSessionForUser(ctx, member.ID, "test-listen", time.Now().Add(time.Hour), "网页"); err != nil {
		t.Fatal(err)
	}
	server, err := s.Store.ServerID(ctx)
	if err != nil {
		t.Fatal(err)
	}
	source := new(preloadSource)
	svc := online.New(s.Log, nil, source)
	svc.SetQuality(online.Standard)
	svc.Search(ctx, "虚构")
	s.Router.Online = svc
	s.Router.CachedKey = func(key string) *online.Found {
		if key != "test:1" {
			return nil
		}
		return online.Saved{Source: "test", ID: "1", Title: "晨雾"}.Found()
	}
	opens := 0
	s.Dispatcher = &takeover.Dispatcher{Open: func(rt *routing.Route, p online.Player) stream.Opener {
		if !p.Browser || rt.Found().Candidate.ID != "1" {
			t.Fatal("unexpected player or song")
		}
		return func(_ context.Context, rng string) (*http.Response, error) {
			opens++
			if rng != "bytes=0-99" {
				t.Errorf("unexpected range %q", rng)
			}
			return &http.Response{
				StatusCode: 206, Header: http.Header{"Content-Range": {"bytes 0-2/3"}, "Content-Length": {"3"}},
				ContentLength: 3, Body: io.NopCloser(strings.NewReader("mp3")),
			}, nil
		}
	}}
	h := s.Handler()
	owner := server + ":" + strconv.FormatInt(member.ID, 10)
	get := func(query, scope string) *httptest.ResponseRecorder {
		headers := map[string]string{"Cookie": sessionCookie + "=test-listen", "X-TrackFerry-Preload": scope, "Range": "bytes=0-99"}
		return clientCall(h, "GET", "/api/here/audio?"+query, "", "", headers, "")
	}
	guest := clientCall(h, "GET", "/api/here/audio?track=1", "", "", map[string]string{"X-TrackFerry-Preload": owner}, "")
	if guest.Code != 401 {
		t.Fatalf("guest got %d", guest.Code)
	}
	for _, wrong := range []string{server + ":1", "another:" + strconv.FormatInt(member.ID, 10)} {
		if r := get("track=1", wrong); r.Code != 204 || r.Body.Len() != 0 {
			t.Fatal("different owner received audio")
		}
	}
	if r := get("track=1", owner); r.Code != 206 || r.Body.Len() != 36 || r.Header().Get("X-TrackFerry-Preload") != "1" {
		t.Fatalf("library response %d, %d bytes", r.Code, r.Body.Len())
	}
	if r := get("preload_online=test:1", owner); r.Code != 206 || r.Body.String() != "mp3" || opens != 1 {
		t.Fatalf("online response %d, %d bytes, opened %d times", r.Code, r.Body.Len(), opens)
	}
	for _, key := range []string{"test:2", "test:3", "test:missing", online.NameKey("未指定版本", "甲")} {
		if r := get("preload_online="+url.QueryEscape(key), owner); r.Code != 204 {
			t.Fatalf("unexpected %d for %q", r.Code, key)
		}
	}
	svc.SetEnabled("test", false)
	if r := get("preload_online=test:1", owner); r.Code != 204 || opens != 1 {
		t.Fatal("disabled source still opened")
	}
	if svc.DeadRevision() != 0 || source.searches != 1 || strings.Join(source.resolved, ",") != "3" {
		t.Fatalf("preload changed availability, searched again or resolved a restricted song: %d %d %v", svc.DeadRevision(), source.searches, source.resolved)
	}
}

type recalledPreloadSource struct {
	name, base string
	resolved   []string
}

func (s *recalledPreloadSource) Name() string { return s.name }

func (s *recalledPreloadSource) Search(context.Context, string) ([]online.Candidate, error) {
	return []online.Candidate{{Source: s.name, ID: "1", Title: "晨雾", Artist: "甲"}}, nil
}

func (s *recalledPreloadSource) Resolve(_ context.Context, c online.Candidate) (string, error) {
	s.resolved = append(s.resolved, c.ID)
	return s.base + "/" + s.name + "/" + c.ID, nil
}

func (*recalledPreloadSource) Trust(_ context.Context, u string, _ online.Candidate) (online.Stream, bool) {
	return online.Stream{URL: u}, true
}

func TestHerePreloadAfterRecall(t *testing.T) {
	t.Parallel()
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "audio/mpeg")
		io.WriteString(w, "ID3"+r.URL.Path)
	}))
	defer up.Close()
	original := &recalledPreloadSource{name: "first", base: up.URL}
	other := &recalledPreloadSource{name: "other", base: up.URL}
	svc := online.New(slog.New(slog.DiscardHandler), up.Client(), original, other)
	restricted, err := json.Marshal(online.Save(&online.Found{Candidate: online.Candidate{
		Source: "first", ID: "2", Title: "夜渡", Restricted: true,
	}}))
	if err != nil {
		t.Fatal(err)
	}
	rows := map[string][]byte{
		"first:1": []byte(`{"source":"first","id":"1","title":"晨雾","artist":"甲"}`),
		"first:2": restricted,
	}
	svc.Recall = func(key string) (online.Saved, bool) {
		var song online.Saved
		err := json.Unmarshal(rows[key], &song)
		return song, err == nil
	}
	s := &Server{}
	s.Router = &routing.Router{Online: svc}
	s.Stream = stream.New("", t.TempDir())
	s.Dispatcher = &takeover.Dispatcher{Open: func(rt *routing.Route, p online.Player) stream.Opener {
		return svc.OpenerFor(rt.Found(), p)
	}}
	preload := func(key string) *httptest.ResponseRecorder {
		w := httptest.NewRecorder()
		w.Header().Set("X-TrackFerry-Preload", "1")
		r := httptest.NewRequest(http.MethodGet, "/api/here/audio?preload_online="+key, nil)
		r.Header.Set("Range", "bytes=0-99")
		s.preloadOnline(w, r, key)
		return w
	}
	if w := preload("first:2"); w.Code != 204 || len(original.resolved) != 0 {
		t.Fatalf("restricted song was resolved in advance: %d %v", w.Code, original.resolved)
	}

	// 旧存档没有受限字段。原来源恢复后可预取原版，但上一次实际代放的仍是另一份。
	svc.SetEnabled("first", false)
	if f, err := svc.TakeOr(t.Context(), "first:1", "", ""); err != nil || f == nil || f.Candidate.Source != "other" {
		t.Fatalf("could not set up previous playback: %v %v", f, err)
	}
	svc.SetEnabled("first", true)
	if w := preload("first:1"); w.Code != 200 || w.Body.String() != "ID3/first/1" {
		t.Fatalf("legacy song: %d %q", w.Code, w.Body)
	}
	if c, ok := svc.PlayedAs("first:1"); !ok || c.Source != "other" || svc.DeadRevision() != 0 {
		t.Fatalf("preload changed playback or availability: %+v, revision %d", c, svc.DeadRevision())
	}
	// 正式点播仍向来源核对当前权限。
	w := httptest.NewRecorder()
	s.hereAudio(w, httptest.NewRequest(http.MethodGet, "/api/here/audio?online=first:2", nil))
	if w.Code != 200 || w.Body.String() != "ID3/first/2" || strings.Join(original.resolved, ",") != "1,2" {
		t.Fatalf("playback after recall: %d %q %v", w.Code, w.Body, original.resolved)
	}
}
