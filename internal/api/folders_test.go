package api

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"maps"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"trackferry/internal/library"
	"trackferry/internal/lists"
	"trackferry/internal/routing"
	"trackferry/internal/store"
	"trackferry/internal/stream"
)

func TestFoldersAPIAndInheritanceAndPlayback(t *testing.T) {
	t.Parallel()
	s, tok := newServer(t)
	ctx := context.Background()
	rows := []store.TrackRow{
		{Path: "有声书/三体/02_第二章.flac", Root: "有声书", Title: "第二章", Artist: "演播", DurationMS: 180000, Format: "flac", Tagged: true},
		{Path: "有声书/三体/10_第十章.flac", Root: "有声书", Title: "第十章", Artist: "演播", DurationMS: 180000, Format: "flac", Tagged: true},
		{Path: "流行/晴天.flac", Root: "流行", Title: "晴天", Artist: "周杰伦", DurationMS: 240000, Format: "flac", Tagged: true},
	}
	if err := s.Store.SaveTracks(ctx, 1, rows, nil); err != nil {
		t.Fatal(err)
	}
	musicDir := t.TempDir()
	s.Library = library.New(musicDir, s.Store, s.Log)
	if err := s.Library.Load(ctx); err != nil {
		t.Fatal(err)
	}
	s.Router = &routing.Router{Library: s.Library}
	s.Stream = stream.New("http://nas", musicDir)
	s.Lists = &lists.Service{Lib: s.Library, St: s.Store, Log: s.Log}

	h := s.Handler()
	reqJSON := func(method, url string, body any) *httptest.ResponseRecorder {
		var buf bytes.Buffer
		if body != nil {
			_ = json.NewEncoder(&buf).Encode(body)
		}
		r := httptest.NewRequest(method, url, &buf)
		r.Header.Set("Authorization", "Bearer "+tok)
		if body != nil {
			r.Header.Set("Content-Type", "application/json")
			r.Header.Set("X-Requested-With", "trackferry")
		}
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		return w
	}

	// 1. 拉取目录树
	w := reqJSON(http.MethodGet, "/api/library/folders/tree", nil)
	if w.Code != http.StatusOK {
		t.Fatalf("tree status=%d body=%s", w.Code, w.Body.String())
	}
	var tree struct {
		Enabled   bool                 `json:"enabled"`
		Available bool                 `json:"available"`
		RootID    string               `json:"root_id"`
		Nodes     []folderTreeNodeView `json:"nodes"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &tree); err != nil {
		t.Fatal(err)
	}
	if !tree.Enabled || !tree.Available || len(tree.Nodes) < 4 {
		t.Fatalf("unexpected tree: %+v", tree)
	}

	parentID := library.FolderID(library.SourceFiles, "有声书")
	childID := library.FolderID(library.SourceFiles, "有声书/三体")

	// 2. 在父目录开启「排除随机」，子目录自动继承；在子目录单独开启「顺序播一次 + 记住进度」
	w = reqJSON(http.MethodPut, "/api/lists/"+lists.FolderKey(parentID)+"/random-exclusion", map[string]bool{"exclude": true})
	if w.Code != http.StatusOK {
		t.Fatalf("random-exclusion status=%d body=%s", w.Code, w.Body.String())
	}
	w = reqJSON(http.MethodPut, "/api/lists/"+lists.FolderKey(childID)+"/listening", lists.Listening{Ordered: true, Remember: true})
	if w.Code != http.StatusOK {
		t.Fatalf("listening status=%d body=%s", w.Code, w.Body.String())
	}

	// 写入断点，验证目录详情返回继承关系与续播信息
	_, childTracks, _ := s.Library.FolderTracks(childID, false, "")
	now := time.Now().UnixMilli()
	if err := s.Lists.RecordPlaylistProgress(ctx, lists.FolderKey(childID), store.PlaylistProgress{
		TrackID: childTracks[1].ID, Position: 15000, SessionMS: now - 50, SampleMS: now,
	}); err != nil {
		t.Fatal(err)
	}

	w = reqJSON(http.MethodGet, "/api/library/folders/"+childID, nil)
	if w.Code != http.StatusOK {
		t.Fatalf("detail status=%d body=%s", w.Code, w.Body.String())
	}
	var detail struct {
		Folder        folderTreeNodeView        `json:"folder"`
		Tracks        []store.TrackRow          `json:"tracks"`
		RandomSelf    bool                      `json:"random_excluded"`
		InheritedFrom *library.FolderBreadcrumb `json:"inherited_random_excluded_from"`
		Listening     lists.Listening           `json:"listening"`
		Resume        *lists.Resume             `json:"resume"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &detail); err != nil {
		t.Fatal(err)
	}
	if detail.RandomSelf || detail.InheritedFrom == nil || detail.InheritedFrom.ID != parentID {
		t.Fatalf("expected inherited random exclusion from %s, got self=%v from=%+v", parentID, detail.RandomSelf, detail.InheritedFrom)
	}
	if !detail.Listening.Ordered || !detail.Listening.Remember || detail.Resume == nil || detail.Resume.Position != 15000 {
		t.Fatalf("expected listening & resume, got %+v %+v", detail.Listening, detail.Resume)
	}

	// 3. 智能播放：纯分类父目录自动递归播放全部子目录；直属子目录播放直属曲目并带上续播起点
	w = reqJSON(http.MethodGet, "/api/here?source=folder&id="+parentID, nil)
	if w.Code != http.StatusOK {
		t.Fatalf("here parent status=%d body=%s", w.Code, w.Body.String())
	}
	var hereParent struct {
		Songs []struct {
			Title string `json:"title"`
		} `json:"songs"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &hereParent); err != nil {
		t.Fatal(err)
	}
	if len(hereParent.Songs) != 2 || hereParent.Songs[0].Title != "第二章" {
		t.Fatalf("smart recursive playback failed: %+v", hereParent.Songs)
	}

	// A mixed folder must remember the chosen scope even on its last direct track.
	if err := s.Store.SaveTracks(ctx, 2, []store.TrackRow{{Path: "有声书/开篇.mp3", Root: "有声书", Title: "开篇", Format: "mp3"}}, nil); err != nil {
		t.Fatal(err)
	}
	if err := s.Library.Load(ctx); err != nil {
		t.Fatal(err)
	}
	if err := s.Lists.SetPlaylistListening(ctx, lists.FolderKey(parentID), lists.Listening{Remember: true}); err != nil {
		t.Fatal(err)
	}
	_, all, _ := s.Library.FolderTracks(parentID, true, "")
	if len(all) != 3 {
		t.Fatal(len(all))
	}
	for i, sample := range []struct {
		at                  int
		recursive, finished bool
		want                int
	}{{1, false, false, 1}, {0, true, true, 1}, {0, false, false, 0}} {
		key := lists.FolderPlaybackKey(parentID, sample.recursive)
		stamp := now + int64(i)
		if err := s.Lists.RecordPlaylistProgress(ctx, key, store.PlaylistProgress{TrackID: all[sample.at].ID, Position: 1234, SessionMS: stamp, SampleMS: stamp, Finished: sample.finished}); err != nil {
			t.Fatal(err)
		}
		w = reqJSON("GET", "/api/library/folders/"+parentID, nil)
		detail.Resume = nil
		if err := json.Unmarshal(w.Body.Bytes(), &detail); err != nil || detail.Resume == nil || detail.Resume.TrackID != all[sample.want].ID || detail.Resume.Recursive != (i != 2) || len(detail.Tracks) != 1 {
			t.Fatalf("scope %d: %s", i, w.Body)
		}
		// Progress reported with the playback_id given goes to the scope the latest session plays.
		var scope struct {
			PlaybackID string `json:"playback_id"`
		}
		if err := json.Unmarshal(w.Body.Bytes(), &scope); err != nil || scope.PlaybackID != lists.FolderPlaybackKey(parentID, i != 2) {
			t.Fatalf("scope %d playback_id: %s", i, scope.PlaybackID)
		}
	}
	w = reqJSON("GET", "/api/library/folders/"+parentID+"?only=recursive", nil)
	var recursive struct {
		PlaybackID string           `json:"playback_id"`
		Tracks     []store.TrackRow `json:"tracks"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &recursive); err != nil || recursive.PlaybackID != lists.FolderPlaybackKey(parentID, true) || len(recursive.Tracks) != 3 {
		t.Fatal(w.Body.String())
	}

	// 4. 管理员关闭文件夹视图开关，并验证 ping 能力位联动
	w = reqJSON(http.MethodPut, "/api/library/folders/setting", map[string]bool{"enabled": false})
	if w.Code != http.StatusOK {
		t.Fatalf("setting status=%d body=%s", w.Code, w.Body.String())
	}
	w = reqJSON(http.MethodGet, "/api/client/v1/ping", nil)
	var ping struct {
		Capabilities map[string]bool `json:"capabilities"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &ping); err != nil {
		t.Fatal(err)
	}
	if ping.Capabilities["folders"] {
		t.Fatal("expected capabilities.folders=false after disabling")
	}

	// 5. 飞牛商店版热切换音乐文件夹路径（拒绝系统目录，接受合法目录）
	w = reqJSON(http.MethodPut, "/api/library/folder/dir", map[string]string{"dir": "/etc"})
	if w.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for /etc, got %d", w.Code)
	}
	w = reqJSON("PUT", "/api/library/folder/dir", map[string]string{"dir": t.TempDir() + "/missing"})
	if w.Code != 400 || s.Library.Dir() != musicDir || s.Stream.MusicDir() != musicDir || s.Library.Size() != 4 {
		t.Fatal("invalid switch changed live music root")
	}
	newDir := t.TempDir()
	w = reqJSON(http.MethodPut, "/api/library/folder/dir", map[string]string{"dir": newDir})
	if w.Code != http.StatusOK {
		t.Fatalf("set folder dir status=%d body=%s", w.Code, w.Body.String())
	}
	if s.Library.Size() != 0 || s.Library.FoldersAvailable() {
		t.Fatal("stale index")
	}
	if err := s.Library.Load(ctx); err != nil || s.Library.Size() != 0 {
		t.Fatal("stale persisted rows", err)
	}
	s.ready.Store(true)
	s.Config.DataDir = t.TempDir()
	s.Packaged = true
	if w = reqJSON("GET", "/healthz/ready", nil); w.Code != 200 {
		t.Fatal(w.Body.String())
	}
	s.Packaged = false
	if w = reqJSON("GET", "/healthz/ready", nil); w.Code != 503 {
		t.Fatal("Docker must still check read-only mount")
	}
	if s.Library.Dir() != newDir || s.Stream.MusicDir() != newDir {
		t.Fatalf("dir not hot updated: lib=%q stream=%q want=%q", s.Library.Dir(), s.Stream.MusicDir(), newDir)
	}
}

func TestFeiniuFolderDisplayKeepsRulesAndProgress(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	s, _ := newServer(t)
	s.Library = library.New(t.TempDir(), s.Store, s.Log)
	s.Library.Servers = []library.Server{library.Feiniu{FeiniuAPI: &tvTestLists{}}}
	s.Lists = &lists.Service{St: s.Store, Lib: s.Library, Log: s.Log}
	rows := []store.TrackRow{
		{Path: "fn:a", GUID: "a", Title: "清晨", Root: "晨间", FilePath: "/vol1/1000/晨间/01.mp3"},
		{Path: "fn:b", GUID: "b", Title: "晚风", Root: "夜间", FilePath: "/vol20000000077/demo-user/夜间/小集/02.mp3"},
		{Path: "fn:c", GUID: "c", Title: "星光", Root: "", FilePath: "/vol20000000077/demo-user/夜间/小集/03.mp3"},
		{Path: "fn:d", GUID: "d", Title: "远山", Root: "private-user", FilePath: "/vol3/homes/private-user/04.mp3"},
	}
	publish := func(scan int64, rows []store.TrackRow) {
		t.Helper()
		if err := s.Store.SaveTracks(ctx, scan, rows, nil); err != nil {
			t.Fatal(err)
		}
		if err := s.Library.Load(ctx); err != nil {
			t.Fatal(err)
		}
	}
	publish(1, rows)
	parent := library.FolderID(library.KindFeiniu, "媒体库 2")
	child := library.FolderID(library.KindFeiniu, "媒体库 2/小集")
	before := s.Library.Snapshot()
	if node, ok := before.FolderNode(parent); !ok || node.Name != "媒体库 2" {
		t.Fatal("ambiguous mount", node)
	}
	if err := s.Lists.SetRandomExcluded(ctx, lists.FolderKey(parent), true); err != nil {
		t.Fatal(err)
	}
	if err := s.Lists.SetPlaylistListening(ctx, lists.FolderKey(child), lists.Listening{Remember: true}); err != nil {
		t.Fatal(err)
	}
	track, _ := s.Library.ByPath("fn:c")
	key := lists.FolderPlaybackKey(child, false)
	now := time.Now().UnixMilli()
	if err := s.Lists.RecordPlaylistProgress(ctx, key, store.PlaylistProgress{
		TrackID: track.ID, Position: 1234, SessionMS: now, SampleMS: now,
	}); err != nil {
		t.Fatal(err)
	}

	// 只补齐缺失的共享名，已经打开的快照与书签仍能使用。
	rows[2].Root = "夜间"
	publish(2, rows[2:3])
	if old, _ := before.FolderNode(parent); old.Name != "媒体库 2" || len(s.Library.RandomIDs(10)) != 2 {
		t.Fatal("snapshot or random exclusion changed", old)
	}
	read := func(handler http.HandlerFunc, id string) []byte {
		t.Helper()
		req := httptest.NewRequest("GET", "/folders/"+id, nil)
		req.SetPathValue("id", id)
		w := httptest.NewRecorder()
		handler(w, req)
		if w.Code != 200 || strings.Contains(w.Body.String(), "private-user") || strings.Contains(w.Body.String(), "demo-user") ||
			strings.Contains(w.Body.String(), "vol200") || strings.Contains(w.Body.String(), "/homes/") {
			t.Fatalf("unsafe or unavailable folder %s (%d)", id, w.Code)
		}
		return w.Body.Bytes()
	}
	for _, handler := range []http.HandlerFunc{s.libraryFolderDetail, s.tvFolderDetail, s.clientFolderDetail} {
		var root struct {
			About    listAbout
			Children []library.FolderNode
		}
		if err := json.Unmarshal(read(handler, "root"), &root); err != nil || !strings.Contains(strings.Join(root.About.Points, "\n"), "晨间") ||
			len(root.Children) != 2 || root.Children[0].Name != "夜间" || root.Children[0].ID != parent {
			t.Fatal(root, err)
		}
		var d struct {
			Folder      folderTreeNodeView         `json:"folder"`
			Breadcrumbs []library.FolderBreadcrumb `json:"breadcrumbs"`
			From        *library.FolderBreadcrumb  `json:"inherited_random_excluded_from"`
			About       listAbout                  `json:"about"`
			PlaybackID  string                     `json:"playback_id"`
			Resume      *lists.Resume              `json:"resume"`
		}
		if err := json.Unmarshal(read(handler, child), &d); err != nil || d.Folder.ID != child || d.Folder.RelPath != "媒体库 2/小集" ||
			len(d.Breadcrumbs) != 3 || d.Breadcrumbs[1].Name != "夜间" || d.From == nil || *d.From != d.Breadcrumbs[1] ||
			!strings.Contains(strings.Join(d.About.Points, "\n"), "夜间/小集") || d.PlaybackID != key ||
			d.Resume == nil || d.Resume.TrackID != track.ID || d.Resume.Position != 1234 {
			t.Fatalf("display or saved rules changed: %+v, %v", d, err)
		}
		var untrusted struct{ Folder library.FolderNode }
		if err := json.Unmarshal(read(handler, library.FolderID(library.KindFeiniu, "媒体库 3")), &untrusted); err != nil || untrusted.Folder.Name != "媒体库 3" {
			t.Fatal(untrusted, err)
		}
	}
}

func TestFolderSwitchRoundTrip(t *testing.T) {
	t.Parallel()
	s, _, _ := setupClientTestServer(t)
	ctx := t.Context()
	a, b := s.Library.Dir(), t.TempDir()
	key := lists.FolderKey(library.FolderID("files", "虚构专辑"))
	list, err := s.Lists.CreateLocal(ctx, "测试歌单")
	if err != nil {
		t.Fatal(err)
	}
	old, _ := s.Library.Track(1)
	if n, err := s.Lists.Add(ctx, list.ID, []lists.Song{{Track: 1}}); err != nil || n != 1 {
		t.Fatal(n, err)
	}
	if _, err = s.Lists.SetFavorite(ctx, lists.Song{Track: 1}, true); err != nil {
		t.Fatal(err)
	}
	if err = s.Lists.SetRandomExcluded(ctx, key, true); err != nil {
		t.Fatal(err)
	}
	rules := lists.Listening{Ordered: true, Remember: true}
	if err = s.Lists.SetPlaylistListening(ctx, key, rules); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UnixMilli()
	if err = s.Lists.RecordPlaylistProgress(ctx, key, store.PlaylistProgress{TrackID: 1, Position: 12345, SessionMS: now, SampleMS: now}); err != nil {
		t.Fatal(err)
	}
	load := func(dir string, row store.TrackRow) store.TrackRow {
		t.Helper()
		if err := s.Library.SwitchDir(ctx, dir, dir, s.Stream.SetMusicDir); err != nil {
			t.Fatal(err)
		}
		if err := s.Store.SaveTracks(ctx, 42, []store.TrackRow{row}, nil); err != nil {
			t.Fatal(err)
		}
		if err := s.Library.Load(ctx); err != nil {
			t.Fatal(err)
		}
		item, ok := s.Library.ByPath(row.Path)
		if !ok {
			t.Fatal("missing row")
		}
		return item
	}
	other := load(b, store.TrackRow{Path: old.Path, Title: "另一首歌", Artist: "演播员", Format: "wav"})
	if other.Favorite || s.Lists.RandomExcluded(ctx, key) || s.Lists.PlaylistListening(ctx, key) != (lists.Listening{}) || len(s.Library.RandomIDs(3)) != 1 {
		t.Fatal("inherited old rules or favorite")
	}
	_, entries, err := s.Lists.Playlist(ctx, list.ID)
	if err != nil || len(entries) != 1 || entries[0].Track != nil {
		t.Fatalf("old playlist attached to unrelated track: %+v %v", entries, err)
	}
	// Same title and artist in another root must not activate name fallback.
	load(b, old)
	_, entries, err = s.Lists.Playlist(ctx, list.ID)
	if err != nil || len(entries) != 1 || entries[0].Track != nil {
		t.Fatal("namesake in another root attached to playlist")
	}
	if err = s.Lists.SetPlaylistListening(ctx, key, lists.Listening{ByTitle: true}); err != nil {
		t.Fatal(err)
	}
	back := load(a, old)
	if !back.Favorite || !s.Lists.RandomExcluded(ctx, key) || s.Lists.PlaylistListening(ctx, key) != rules || len(s.Library.RandomIDs(3)) != 0 {
		t.Fatal("old root's rules or favorites lost")
	}
	_, entries, err = s.Lists.Playlist(ctx, list.ID)
	if err != nil || len(entries) != 1 || entries[0].Track == nil || entries[0].Track.ID != back.ID {
		t.Fatalf("old playlist did not recover: %+v %v", entries, err)
	}
	if resume := s.Lists.ResumePlaylist(ctx, key, entries); resume == nil || resume.Position != 12345 || resume.TrackID != back.ID {
		t.Fatalf("lost progress %+v", resume)
	}
}

func TestFolderMovePreservesOnlyExplicitIdentity(t *testing.T) {
	t.Parallel()
	s, _, _ := setupClientTestServer(t)
	ctx := t.Context()
	old, _ := s.Library.Track(1)
	key := lists.FolderKey(library.FolderID("files", "虚构专辑"))
	if err := s.Lists.SetPlaylistListening(ctx, key, lists.Listening{Ordered: true}); err != nil {
		t.Fatal(err)
	}
	dst := t.TempDir()
	if err := s.Library.ChangeMusicDir(ctx, dst, dst, true, nil); err != nil {
		t.Fatal(err)
	}
	if err := s.Store.SaveTracks(ctx, 8, []store.TrackRow{old}, nil); err != nil {
		t.Fatal(err)
	}
	if err := s.Library.Load(ctx); err != nil {
		t.Fatal(err)
	}
	if !s.Lists.PlaylistListening(ctx, key).Ordered {
		t.Fatal("lost rules after move")
	}
	if row, ok := s.Library.ByListPath(old.ListPath()); !ok || row.Title != old.Title {
		t.Fatal("lost moved reference")
	}
	second := t.TempDir()
	if err := s.Library.SwitchDir(ctx, second, second, nil); err != nil {
		t.Fatal(err)
	}
	if err := s.Library.ChangeMusicDir(ctx, dst, dst, true, nil); err == nil || s.Library.Dir() != second {
		t.Fatal("move overwrote existing identity")
	}
}

func TestFolderSettingsRequireExplicitValues(t *testing.T) {
	t.Parallel()
	s, _, _ := setupClientTestServer(t)
	h := s.Handler()
	tok := issueTestClientToken(t, h)
	ctx := t.Context()
	root := s.Library.Dir()
	put := func(path, body string, want int) {
		t.Helper()
		w := clientCall(h, "PUT", "/api/library/"+path, tok, body, map[string]string{csrfHeader: csrfValue}, "")
		if w.Code != want {
			t.Fatalf("%s %s = %d, want %d", path, body, w.Code, want)
		}
	}
	for _, body := range []string{"{}", "null", `{"dir":null}`, `{"dir":"   "}`} {
		put("folder/dir", body, 400)
	}
	for _, body := range []string{"{}", "null", `{"enabled":null}`} {
		put("folders/setting", body, 400)
	}
	if s.Library.Dir() != root || s.Library.Size() != 2 || !s.Library.FoldersEnabled(ctx) {
		t.Fatal("invalid request changed settings")
	}
	put("folders/setting", `{"enabled":false}`, 200)
	put("folder/dir", `{"dir":""}`, 200)
	if s.Library.FoldersEnabled(ctx) || s.Library.Dir() != s.Config.MusicDir {
		t.Fatal("explicit reset failed")
	}
}

func TestFolderSyncPublishesFeiniuNamesOnLastPage(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	s, _ := newServer(t)
	s.Library = library.New(t.TempDir(), s.Store, s.Log)
	s.Library.Servers = []library.Server{library.Feiniu{FeiniuAPI: &tvTestLists{}}}
	rows := []store.TrackRow{
		{Path: "fn:a", GUID: "a", Title: "清晨", Root: "唱片", FilePath: "/vol9/demo-a/唱片/回声/1.mp3"},
		{Path: "fn:b", GUID: "b", Title: "潮汐", Root: "回声", FilePath: "/vol9/demo-b/回声/2.mp3"},
		{Path: "fn:c", GUID: "c", Title: "海风", Root: "回声", FilePath: "/vol9/demo-c/回声/3.mp3"},
		{Path: "fn:d", GUID: "d", Title: "晚霞", Root: "未知挂载", FilePath: "/mnt/demo-d/未知挂载/4.mp3"},
	}
	publish := func(scan int64, tracks []store.TrackRow) {
		t.Helper()
		if err := s.Store.SaveTracks(ctx, scan, tracks, nil); err != nil {
			t.Fatal(err)
		}
		if err := s.Library.Load(ctx); err != nil {
			t.Fatal(err)
		}
	}
	type page struct {
		Version int64             `json:"version"`
		Latest  int64             `json:"latest_version"`
		Cursor  int64             `json:"next_cursor"`
		More    bool              `json:"has_more"`
		Full    bool              `json:"full_sync"`
		Tracks  []clientTrack     `json:"tracks"`
		Names   map[string]string `json:"feiniu_folder_names"`
	}
	read := func(query string) page {
		t.Helper()
		w := httptest.NewRecorder()
		s.clientLibrarySync(w, httptest.NewRequest("GET", clientAPI+"/library/sync?"+query, nil))
		var p page
		if err := json.Unmarshal(w.Body.Bytes(), &p); err != nil || w.Code != 200 {
			t.Fatal(w.Code, err)
		}
		for _, hidden := range []string{"vol9", "demo-", "唱片", "未知挂载"} {
			if strings.Contains(w.Body.String(), hidden) {
				t.Fatal("unexpected root in sync", hidden)
			}
		}
		return p
	}
	publish(1, rows)
	first := read("limit=2")
	if !first.More || first.Names != nil || len(first.Tracks) != 2 || first.Tracks[1].FolderRel != "媒体库 2/2.mp3" {
		t.Fatal(first)
	}
	second := library.FolderID(library.KindFeiniu, "媒体库 2")
	third := library.FolderID(library.KindFeiniu, "媒体库 3")
	want := map[string]string{second: "回声（2）", third: "回声（3）"}
	last := read(fmt.Sprintf("cursor=%d", first.Cursor))
	if last.More || last.Latest != last.Version || !maps.Equal(last.Names, want) {
		t.Fatal(last)
	}
	since := fmt.Sprintf("since=%d", last.Version)
	if p := read(since); p.Full || len(p.Tracks) != 0 || !maps.Equal(p.Names, want) {
		t.Fatal("unchanged mirror cannot pick up the names", p)
	}
	// 同一挂载有一首缺少来源信息，只撤下该挂载的名称。
	publish(2, []store.TrackRow{{Path: "fn:e", GUID: "e", Title: "星光", FilePath: "/vol9/demo-b/回声/5.mp3"}})
	if p := read(since); p.Full || len(p.Names) != 1 || p.Names[third] != "回声（2）" {
		t.Fatal(p)
	}
	if err := s.Library.SetFoldersEnabled(ctx, false); err != nil {
		t.Fatal(err)
	}
	if p := read(since); len(p.Names) != 0 {
		t.Fatal("hidden folders exposed mount names", p)
	}
}

func TestFolderSyncWaitsForPublishedRows(t *testing.T) {
	t.Parallel()
	s, _, _ := setupClientTestServer(t)
	ctx := t.Context()
	h := s.Handler()
	token := issueTestClientToken(t, h)
	type delta struct {
		Version int64         `json:"version"`
		Tracks  []clientTrack `json:"tracks"`
		Deleted []int64       `json:"deleted_track_ids"`
	}
	get := func() delta {
		t.Helper()
		w := clientCall(h, "GET", clientAPI+"/library/sync?since=2", token, "", nil, "")
		var page delta
		if err := json.Unmarshal(w.Body.Bytes(), &page); err != nil || w.Code != 200 {
			t.Fatal(w.Body.String())
		}
		return page
	}
	old := s.Library.Snapshot()
	if err := s.Store.SaveTracks(ctx, 2, []store.TrackRow{{Path: "虚构专辑/song3.wav", Title: "新歌", Format: "wav"}}, nil); err != nil {
		t.Fatal(err)
	}
	if p := get(); p.Version != 2 || len(p.Tracks)+len(p.Deleted) != 0 {
		t.Fatal(p)
	}
	if err := s.Library.Load(ctx); err != nil {
		t.Fatal(err)
	}
	if p := get(); p.Version != 3 || len(p.Deleted) != 0 || len(p.Tracks) != 1 || p.Tracks[0].Title != "新歌" {
		t.Fatal(p)
	}
	if rows, more := old.Page(1, 1); len(rows) != 1 || more || rows[0].ID != 2 {
		t.Fatal("published page changed")
	}
}

func TestFolderQueueLimit(t *testing.T) {
	t.Parallel()
	for _, n := range []int{19999, 20000, 20001} {
		node := library.FolderNode{DirectTracks: 1, TotalTracks: n}
		w := httptest.NewRecorder()
		if !checkFolderQueue(w, node, false) || checkFolderQueue(w, node, true) != (n <= 20000) {
			t.Fatal(n, w.Code)
		}
	}
}

func TestFolderExplicitScope(t *testing.T) {
	t.Parallel()
	s, _, _ := setupClientTestServer(t)
	ctx := t.Context()
	if err := s.Store.SaveTracks(ctx, 2, []store.TrackRow{{Path: "虚构专辑/编外/3.wav", Title: "附录", Format: "wav"}}, nil); err != nil {
		t.Fatal(err)
	}
	if err := s.Library.Load(ctx); err != nil {
		t.Fatal(err)
	}
	id := library.FolderID("files", "虚构专辑")
	k := lists.FolderKey(id)
	if err := s.Lists.SetPlaylistListening(ctx, k, lists.Listening{Remember: true}); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UnixMilli()
	for _, p := range []struct {
		recursive        bool
		track, pos, sess int64
	}{{true, 3, 12000, now - 100}, {false, 1, 1000, now}} {
		if err := s.Lists.RecordPlaylistProgress(ctx, lists.FolderPlaybackKey(id, p.recursive), store.PlaylistProgress{TrackID: p.track, Position: p.pos, SessionMS: p.sess, SampleMS: p.sess}); err != nil {
			t.Fatal(err)
		}
	}
	h := s.Handler()
	tok := issueTestClientToken(t, h)
	for _, u := range []string{clientAPI + "/folders/" + id + "?only=recursive", "/api/here?source=folder&id=" + id + "&only=recursive"} {
		w := clientCall(h, "GET", u, tok, "", nil, "")
		var r map[string]any
		if err := json.Unmarshal(w.Body.Bytes(), &r); err != nil {
			t.Fatal(err)
		}
		if w.Code != 200 {
			t.Fatal(w.Code)
		}
		if resume, ok := r["resume"].(map[string]any); !ok || resume["track_id"] != float64(3) {
			t.Errorf("expected recursive track 3, got %v", r["resume"])
		}
	}
	for _, only := range []string{"", "direct"} {
		w := clientCall(h, "GET", clientAPI+"/folders/"+id+"?only="+only, tok, "", nil, "")
		var r struct {
			Resume lists.Resume `json:"resume"`
		}
		if err := json.Unmarshal(w.Body.Bytes(), &r); err != nil || r.Resume.TrackID != 1 || r.Resume.Recursive || r.Resume.Position != 1000 {
			t.Fatal(w.Body.String())
		}
	}
	w := clientCall(h, "GET", clientAPI+"/folders/tree?summary=1", tok, "", nil, "")
	if w.Code != 200 || bytes.Contains(w.Body.Bytes(), []byte("nodes")) || !bytes.Contains(w.Body.Bytes(), []byte("available")) {
		t.Fatal(w.Body.String())
	}
}

func TestLargeFolderSendsFirstTracksBeforeMappingTheRest(t *testing.T) {
	s, _ := newServer(t)
	rows := make([]store.TrackRow, 4451)
	for i := range rows {
		title := fmt.Sprintf("山谷 <晨光> %05d", i)
		rows[i] = store.TrackRow{Path: "山川/" + title + ".flac", Root: "山川", Title: title, Artist: "云朵", DurationMS: 180000, Format: "flac", Tagged: true}
	}
	if err := s.Store.SaveTracks(t.Context(), 1, rows, nil); err != nil {
		t.Fatal(err)
	}
	s.Library = library.New(t.TempDir(), s.Store, s.Log)
	if err := s.Library.Load(t.Context()); err != nil {
		t.Fatal(err)
	}
	r := httptest.NewRequest("GET", "/folders/id?sort=title", nil)
	r.SetPathValue("id", library.FolderID(library.SourceFiles, "山川"))
	w := httptest.NewRecorder()
	early := false
	s.writeFolderDetail(w, r, func(_ library.SyncSnapshot, batch []store.TrackRow) any {
		if bytes.Contains(w.Body.Bytes(), []byte("00000")) {
			early = w.Flushed
		}
		return tvTracks(batch)
	})
	if !early {
		t.Error("整份映射完才开始发送")
	}
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	batches := 0
	s.writeFolderDetail(httptest.NewRecorder(), r.WithContext(ctx), func(_ library.SyncSnapshot, batch []store.TrackRow) any {
		batches++
		cancel()
		return tvTracks(batch)
	})
	if batches != 1 {
		t.Errorf("断开后仍映射了 %d 批", batches-1)
	}
	var obj map[string]json.RawMessage
	if err := json.Unmarshal(w.Body.Bytes(), &obj); err != nil {
		t.Fatal(err)
	}
	detail, _ := s.Library.Folder(r.PathValue("id"), "", "title")
	want, err := json.Marshal(tvTracks(detail.Tracks))
	if err != nil {
		t.Fatal(err)
	}
	obj["tracks"] = want
	var old bytes.Buffer
	if err := json.NewEncoder(&old).Encode(obj); err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(w.Body.Bytes(), old.Bytes()) {
		t.Fatal("分段写出的内容与原接口不同")
	}
}

func TestFolderDetailVideos(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	f := newMV(t)
	f.Router = &routing.Router{Library: f.Library}
	track, _ := f.Library.Track(f.song)
	track.Cover = "cover-demo"
	if err := f.Store.SaveTracks(ctx, 2, []store.TrackRow{track}, nil); err != nil {
		t.Fatal(err)
	}
	if err := f.Store.SaveVideos(ctx, []store.VideoRow{
		{Path: "录像10.mp4", Container: "mp4", Size: 123},
		{Path: "录像2.mp4", Container: "mp4", Size: 456},
		{Path: "子目录/下一场.mp4", Root: "子目录", Container: "mp4", Size: 789},
	}); err != nil {
		t.Fatal(err)
	}
	if err := f.Library.Load(ctx); err != nil {
		t.Fatal(err)
	}
	h := f.Handler()
	doors := f.doors()
	for _, d := range []mvDoor{
		{"网页", "/api/library/folders/", doors[0].auth},
		{"原生端", clientAPI + "/folders/", doors[1].auth},
		{"电视", tvAPI + "/folders/", doors[2].auth},
		{"电视短路径", "/api/tv/folders/", doors[2].auth},
	} {
		w := mvCall(h, "GET", d.base+"tree", d.auth, "")
		var tree library.FolderTreeView
		if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &tree) != nil || len(tree.Nodes) != 2 || tree.Nodes[0].DirectMVs != 4 || tree.Nodes[0].TotalMVs != 5 || tree.Nodes[0].TotalTracks != 2 {
			t.Fatal(d.name, w.Code, w.Body)
		}
		w = mvCall(h, "GET", d.base+"root?sort=title", d.auth, "")
		var out struct {
			Videos []folderVideoView `json:"videos"`
			Tracks []json.RawMessage `json:"tracks"`
		}
		if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &out) != nil || len(out.Tracks) != 2 || len(out.Videos) != 4 || bytes.Contains(w.Body.Bytes(), []byte(f.root)) {
			t.Fatal(d.name, w.Code, w.Body)
		}
		var names []string
		for _, video := range out.Videos {
			if video.ID == f.video {
				if video.TrackID != f.song || video.Cover != track.Cover || video.Size != mvSize {
					t.Fatal(d.name, video)
				}
			} else if video.TrackID != 0 || video.Cover != "" {
				t.Fatal(d.name, video)
			}
			if video.Name == "录像2" || video.Name == "录像10" {
				names = append(names, video.Name)
			}
		}
		if len(names) != 2 || names[0] != "录像2" || names[1] != "录像10" || bytes.Contains(w.Body.Bytes(), []byte("下一场")) {
			t.Fatal(d.name, out.Videos)
		}
		for _, only := range []string{"direct", "recursive"} {
			w = mvCall(h, "GET", d.base+"root?only="+only, d.auth, "")
			if w.Code != 200 || bytes.Contains(w.Body.Bytes(), []byte(`"videos"`)) || json.Unmarshal(w.Body.Bytes(), &out) != nil || len(out.Tracks) != 2 {
				t.Fatal(d.name, only, w.Code, w.Body)
			}
			w = mvCall(h, "GET", d.base+tree.Nodes[1].ID+"?only="+only, d.auth, "")
			if w.Code != 200 || bytes.Contains(w.Body.Bytes(), []byte(`"videos"`)) || json.Unmarshal(w.Body.Bytes(), &out) != nil || len(out.Tracks) != 0 {
				t.Fatal(d.name, only, w.Code, w.Body)
			}
		}
	}
}

func TestFolderBatchesKeepVideosInHeader(t *testing.T) {
	s, _ := newServer(t)
	ctx := t.Context()
	rows := make([]store.TrackRow, folderBatchSize+1)
	for i := range rows {
		title := fmt.Sprintf("曲目%d", i+1)
		rows[i] = store.TrackRow{Title: title, Path: title + ".mp3", Format: "mp3"}
	}
	if err := s.Store.SaveTracks(ctx, 1, rows, nil); err != nil {
		t.Fatal(err)
	}
	if err := s.Store.SaveVideos(ctx, []store.VideoRow{{Path: "预告.mp4", Container: "mp4", Size: 123}}); err != nil {
		t.Fatal(err)
	}
	s.Library = library.New(t.TempDir(), s.Store, s.Log)
	if err := s.Library.Load(ctx); err != nil {
		t.Fatal(err)
	}
	r := httptest.NewRequest("GET", "/folders/root", nil)
	w := httptest.NewRecorder()
	s.writeFolderDetail(w, r, func(_ library.SyncSnapshot, batch []store.TrackRow) any {
		if !bytes.Contains(w.Body.Bytes(), []byte("预告")) || !bytes.Contains(w.Body.Bytes(), []byte(`"tracks":[`)) {
			t.Fatal("映射歌曲前没有写入视频")
		}
		return tvTracks(batch)
	})
	var res struct {
		Videos []folderVideoView `json:"videos"`
		Tracks []tvTrack         `json:"tracks"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &res); err != nil || !w.Flushed || len(res.Videos) != 1 || len(res.Tracks) != len(rows) {
		t.Fatal(err, w.Code, len(res.Videos), len(res.Tracks))
	}
}
