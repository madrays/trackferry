package api

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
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

func TestListImportCommitAcquireMissing(t *testing.T) {
	ctx := t.Context()
	s, _, admin := listServer(t, 2)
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
	if _, _, err = sub.Save(ctx, "", subsonic.Draft{Name: "演示音源", URL: srv.URL, User: "demo", Password: "demo"}); err != nil {
		t.Fatal(err)
	}
	s.Acquire = acquire.New(t.TempDir(), nil, s.Library, on, sub, s.Log)
	s.Acquire.Start(ctx)
	h := s.Handler()

	// 用真实 QQ 音乐红心导出格式（多歌手、带括号版本、曲库已有、重复行、无效行）走 preview -> commit。
	qqText := strings.Join([]string{
		"虚构歌手0 - 虚构歌曲000001",
		"徐良 / 刘丹萌 - 抽离",
		"周杰伦 - 晴天 (Live)",
		"徐良 / 刘丹萌 - 抽离",
		" - ",
	}, "\n")
	rec, prev := doJSON(t, h, "POST", "/api/lists/import/preview", admin, map[string]any{
		"filename":      "QQMusic-红心.txt",
		"content":       qqText,
		"playlist_name": "QQ红心",
	})
	if rec.Code != http.StatusOK {
		t.Fatalf("preview: %d %s", rec.Code, rec.Body.String())
	}
	rawPls, ok := prev["playlists"].([]any)
	if !ok || len(rawPls) != 1 {
		t.Fatalf("preview playlists: %#v", prev)
	}
	pl0 := rawPls[0].(map[string]any)
	rawItems := pl0["items"].([]any)
	commitItems := make([]map[string]any, 0, len(rawItems)+1)
	for _, x := range rawItems {
		m := x.(map[string]any)
		item := map[string]any{
			"title":  m["raw_title"],
			"artist": m["raw_artist"],
		}
		if tid, ok := m["track_id"].(float64); ok && tid > 0 {
			item["track_id"] = int64(tid)
			item["title"] = m["matched_title"]
			item["artist"] = m["matched_artist"]
		}
		commitItems = append(commitItems, item)
	}
	// 追加一条标题为空、无法匹配的条目，应被跳过且不提交转存。
	commitItems = append(commitItems, map[string]any{"title": "", "artist": "无歌名"})

	commitBody := map[string]any{
		"conflict":         "merge",
		"include_fallback": true,
		"acquire_missing":  true,
		"playlists": []map[string]any{{
			"name":  "QQ红心",
			"items": commitItems,
		}},
	}

	// 1. 普通成员禁止勾选自动转存（403），且不会写库。
	callSession := func(cookie string, payload any) *httptest.ResponseRecorder {
		raw, err := json.Marshal(payload)
		if err != nil {
			t.Fatal(err)
		}
		req := httptest.NewRequest(http.MethodPost, "/api/lists/import/commit", bytes.NewReader(raw))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set(csrfHeader, csrfValue)
		req.AddCookie(&http.Cookie{Name: sessionCookie, Value: cookie})
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		return rec
	}
	if err := s.Store.SetAdminCredential(ctx, store.AdminCredential{Salt: []byte("a"), Hash: []byte("b")}, true); err != nil {
		t.Fatal(err)
	}
	adminUser, err := s.Store.AdminUser(ctx)
	if err != nil {
		t.Fatal(err)
	}
	member, err := s.Store.CreateMember(ctx, "member1", "成员甲", store.AdminCredential{Salt: []byte("s"), Hash: []byte("h")})
	if err != nil {
		t.Fatal(err)
	}
	if err := s.Store.CreateSessionForUser(ctx, member.ID, "member-tok", time.Now().Add(time.Hour), "网页"); err != nil {
		t.Fatal(err)
	}
	if w := callSession("member-tok", commitBody); w.Code != http.StatusForbidden {
		t.Fatalf("member commit acquire expected 403, got %d %s", w.Code, w.Body.String())
	}

	// 2. 纯听模式管理员同样禁止自动转存（403 local_only）。
	if err := s.Store.CreateSessionForUser(ctx, adminUser.ID, "local-admin-tok", time.Now().Add(time.Hour), "网页"); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Store.SetSessionExperienceMode(ctx, adminUser.ID, "local-admin-tok", store.LocalPlayer); err != nil {
		t.Fatal(err)
	}
	if w := callSession("local-admin-tok", commitBody); w.Code != http.StatusForbidden || !strings.Contains(w.Body.String(), "local_only") {
		t.Fatalf("local_player admin commit acquire expected 403 local_only, got %d %s", w.Code, w.Body.String())
	}

	// 3. 管理员正常提交自动转存：库里已有、重复行、无标题行都不提交，仅提交 2 首不在曲库的歌。
	rec, res := doJSON(t, h, "POST", "/api/lists/import/commit", admin, commitBody)
	if rec.Code != http.StatusOK {
		t.Fatalf("admin commit acquire: %d %s", rec.Code, rec.Body.String())
	}
	if res["acquire_requested"] != true || res["acquire_submitted"] != 2.0 || res["acquire_existing"] != 1.0 {
		t.Fatalf("unexpected acquire commit result: %#v", res)
	}
	batchID, _ := res["acquire_batch_id"].(string)
	if batchID == "" || res["acquire_batch_name"] != "QQ红心" {
		t.Fatalf("expected batch id and playlist name, got %#v", res)
	}
	rec, batch := do(t, h, "/api/acquire/batches/"+batchID, admin)
	if rec.Code != http.StatusOK || batch["submitted"] != 2.0 || batch["existing"] != 1.0 {
		t.Fatalf("batch detail mismatch: %d %#v", rec.Code, batch)
	}
	tasks := batch["tasks"].([]any)
	titles := []string{tasks[0].(map[string]any)["title"].(string), tasks[1].(map[string]any)["title"].(string)}
	if titles[0] != "抽离" || titles[1] != "晴天 (Live)" {
		t.Fatalf("unexpected submitted titles: %#v", titles)
	}
	if tasks[0].(map[string]any)["artist"] != "徐良 / 刘丹萌" {
		t.Fatalf("unexpected collaboration artist: %#v", tasks[0])
	}

	// 4. 合并到同名歌单（新增 1 首新歌 + 重复歌），合并后歌单中所有待转存曲目去重提交。
	rec, res = doJSON(t, h, "POST", "/api/lists/import/commit", admin, map[string]any{
		"conflict":         "merge",
		"include_fallback": true,
		"acquire_missing":  true,
		"playlists": []map[string]any{{
			"name": "QQ红心",
			"items": []map[string]any{
				{"title": "抽离", "artist": "徐良 / 刘丹萌"},
				{"title": "修炼爱情 (Remix)", "artist": "林俊杰"},
			},
		}},
	})
	if rec.Code != http.StatusOK {
		t.Fatalf("merge commit acquire: %d %s", rec.Code, rec.Body.String())
	}
	if res["acquire_batch_id"] == "" || res["acquire_submitted"].(float64) < 1 {
		t.Fatalf("expected merge acquire batch, got %#v", res)
	}

	// 5. 全部歌曲都已在曲库时，不创建新批次，acquire_submitted 为 0。
	rec, res = doJSON(t, h, "POST", "/api/lists/import/commit", admin, map[string]any{
		"conflict":         "copy",
		"include_fallback": true,
		"acquire_missing":  true,
		"playlists": []map[string]any{{
			"name": "全在库歌单",
			"items": []map[string]any{
				{"track_id": 1, "title": "虚构歌曲000001", "artist": "虚构歌手0"},
			},
		}},
	})
	if rec.Code != http.StatusOK {
		t.Fatalf("all-in-library commit: %d %s", rec.Code, rec.Body.String())
	}
	if res["acquire_requested"] != true || res["acquire_batch_id"] != nil || res["acquire_submitted"] != nil {
		t.Fatalf("expected no batch when all in library, got %#v", res)
	}

	// 6. 旧客户端不传 acquire_missing 时，不发起转存。
	rec, res = doJSON(t, h, "POST", "/api/lists/import/commit", admin, map[string]any{
		"conflict":         "copy",
		"include_fallback": true,
		"playlists": []map[string]any{{
			"name":  "不转存歌单",
			"items": []map[string]any{{"title": "夜曲", "artist": "周杰伦"}},
		}},
	})
	if rec.Code != http.StatusOK || res["acquire_requested"] != nil || res["acquire_batch_id"] != nil {
		t.Fatalf("legacy commit should not acquire: %d %#v", rec.Code, res)
	}

	// 7. /api/client/v1/playlists/import/commit 走客户端 Bearer Token 也支持自动转存。
	devTok := strings.Repeat("ef", 32)
	devHash := sha256.Sum256([]byte(devTok))
	if err := s.Store.CreateClientDevice(ctx, store.ClientDevice{
		ID:         "dev-import",
		UserID:     adminUser.ID,
		Name:       "测试手机",
		Platform:   "phone",
		OSVersion:  "Android",
		AppVersion: "1.36.0",
		PairedAt:   time.Now().UTC().Format(time.RFC3339),
	}, devHash[:]); err != nil {
		t.Fatal(err)
	}
	cliReq := httptest.NewRequest(http.MethodPost, clientAPI+"/playlists/import/commit", strings.NewReader(`{"conflict":"copy","include_fallback":true,"acquire_missing":true,"playlists":[{"name":"客户端导入","items":[{"title":"七里香","artist":"周杰伦"}]}]}`))
	cliReq.Header.Set("Authorization", "Bearer "+devTok)
	cliReq.Header.Set("Content-Type", "application/json")
	cliRec := httptest.NewRecorder()
	h.ServeHTTP(cliRec, cliReq)
	var cliRes map[string]any
	if err := json.Unmarshal(cliRec.Body.Bytes(), &cliRes); err != nil {
		t.Fatalf("client v1 decode: %v %s", err, cliRec.Body.String())
	}
	if cliRec.Code != http.StatusOK || cliRes["acquire_requested"] != true || cliRes["acquire_batch_id"] == "" || cliRes["acquire_submitted"] != 1.0 {
		t.Fatalf("client v1 import commit acquire: %d %s", cliRec.Code, cliRec.Body.String())
	}

	// 8. 下载目录未就绪时拒绝（409 acquire_unavailable）。
	s.Acquire = acquire.New("", nil, s.Library, on, sub, s.Log)
	if w, _ := doJSON(t, h, "POST", "/api/lists/import/commit", admin, commitBody); w.Code != http.StatusConflict {
		t.Fatalf("unready dir expected 409, got %d %s", w.Code, w.Body.String())
	}
}
