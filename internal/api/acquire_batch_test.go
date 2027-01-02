package api

import (
	"crypto/sha256"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"trackferry/internal/acquire"
	"trackferry/internal/lists"
	"trackferry/internal/online"
	"trackferry/internal/store"
	"trackferry/internal/subsonic"
	"trackferry/internal/tv"
)

func TestAcquireBatchSourcesAndProgress(t *testing.T) {
	ctx := t.Context()
	s, _, admin := listServer(t, 1)
	s.Lists = &lists.Service{St: s.Store, Lib: s.Library, Log: s.Log}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		fmt.Fprint(w, `{"subsonic-response":{"status":"ok","version":"1.16.1","searchResult3":{}}}`)
	}))
	defer srv.Close()
	on := online.New(s.Log, srv.Client())
	sub, err := subsonic.Open(filepath.Join(t.TempDir(), "servers.json"), on)
	if err != nil {
		t.Fatal(err)
	}
	if _, _, err = sub.Save(ctx, "", subsonic.Draft{Name: "演示", URL: srv.URL, User: "demo", Password: "demo"}); err != nil {
		t.Fatal(err)
	}
	s.Acquire = acquire.New(t.TempDir(), nil, s.Library, on, sub, s.Log)
	s.Acquire.Start(ctx)
	m, err := s.Store.CreateMirror(ctx, "netease", "demo", "", "示例", "")
	if err != nil {
		t.Fatal(err)
	}
	items := []store.ListItem{{Ref: "lib:1", Title: "虚构歌曲000001", Artist: "虚构歌手0"}}
	for i := range 517 {
		items = append(items, store.ListItem{Ref: fmt.Sprintf("on:demo:%d", i), Title: fmt.Sprintf("海浪%d", i)})
	}
	if err := s.Store.SetMirror(ctx, m.ID, m.Name, "", items); err != nil {
		t.Fatal(err)
	}
	s.TV = tv.NewPairer(strings.Repeat("ab", 32), "演示", s.Store)
	token := strings.Repeat("cd", 32)
	hash := sha256.Sum256([]byte(token))
	if _, err := s.Store.AddTV(ctx, "demo", "TV", "2026", hash[:]); err != nil {
		t.Fatal(err)
	}
	h, screen := s.Handler(), s.TVHandler()
	const path = "/api/acquire/batches"
	const tvPath = tvAPI + "/acquire/batches"
	for _, x := range []struct {
		h           http.Handler
		path, token string
	}{{h, "/api/acquire", admin}, {screen, tvAPI + "/acquire", token}} {
		if _, v := do(t, x.h, x.path, x.token); v["batch_supported"] != true {
			t.Fatal(v)
		}
	}
	if w := call(screen, "POST", tvPath, "", `{"missing":true}`); w.Code != 401 {
		t.Fatal(w)
	}
	if w := call(screen, "POST", tvPath, token, `{"missing":true}`); w.Code != 403 {
		t.Fatal(w)
	}
	if w := call(h, "POST", path, admin, `{"missing":true,"songs":[]}`); w.Code != 400 {
		t.Fatal(w)
	}
	rec, v := doJSON(t, screen, "POST", tvPath, token, map[string]string{"playlist_id": fmt.Sprint("mirror:", m.ID)})
	if rec.Code != 202 || v["submitted"] != 517.0 || v["existing"] != 1.0 {
		t.Fatal(rec.Code, v)
	}
	id := v["batch_id"].(string)
	deadline := time.Now().Add(15 * time.Second)
	for b, _ := s.Acquire.Batch(id, ""); !b.Finished; b, _ = s.Acquire.Batch(id, "") {
		if time.Now().After(deadline) {
			t.Fatal(b.Failed)
		}
		time.Sleep(10 * time.Millisecond)
	}
	rec, v = do(t, screen, tvPath+"/"+id, token)
	if v["failed"] != 517.0 || len(v["tasks"].([]any)) != 517 || strings.Contains(rec.Body.String(), "saved_path") {
		t.Fatal(v["failed"])
	}
	_, v = doJSON(t, h, "POST", path, admin, map[string]bool{"missing": true})
	if v["total"] != 517.0 || v["submitted"] != 517.0 {
		t.Fatal(v)
	}
	if w := call(screen, "GET", tvPath+"/"+v["batch_id"].(string), token, ""); w.Code != 404 {
		t.Fatal(w.Code)
	}
	_, v = doJSON(t, h, "POST", path, admin, map[string]any{"songs": []acquire.SongReq{{Title: "云"}, {Title: "雲"}, {Title: "云 (Live)"}, {Title: "虚构歌曲000001", Artist: "虚构歌手0"}}})
	if v["submitted"] != 2.0 || v["existing"] != 1.0 || v["duplicates"] != 1.0 {
		t.Fatal(v)
	}
}
