package lists

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"

	"trackferry/internal/library"
	"trackferry/internal/store"
)

type batchFakeServer struct {
	playlistLibrary
	mu    sync.Mutex
	have  map[string]bool
	added []string
}

func (f *batchFakeServer) Prefix() string { return "nd:" }

func (f *batchFakeServer) PutInPlaylist(_ context.Context, listGUID, songGUID string, on bool) (bool, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if !on {
		return false, nil
	}
	key := listGUID + ":" + songGUID
	if f.have[key] {
		return false, nil
	}
	f.have[key] = true
	f.added = append(f.added, songGUID)
	return true, nil
}

func TestWritePlaylistsBatchLocalAndRemote(t *testing.T) {
	ctx := t.Context()
	s := service(t, nil)
	root := s.Lib.Dir()
	for _, name := range []string{"b.flac", "c.mp3"} {
		if err := os.WriteFile(filepath.Join(root, name), []byte("x"), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	if err := s.St.SaveTracks(ctx, 2, []store.TrackRow{
		{Path: "a.flac", Title: "示例曲甲", Artist: "示例歌手", DurationMS: 200000},
		{Path: "b.flac", Title: "示例曲乙", Artist: "示例歌手", DurationMS: 210000},
		{Path: "c.mp3", Title: "示例曲丙", Artist: "示例歌手", DurationMS: 220000},
		{Path: "nd:r1", GUID: "r1", Title: "示例曲甲", Artist: "示例歌手", DurationMS: 200000},
		{Path: "nd:r2", GUID: "r2", Title: "示例曲乙", Artist: "示例歌手", DurationMS: 210000},
	}, nil); err != nil {
		t.Fatal(err)
	}
	remote := &batchFakeServer{
		playlistLibrary: playlistLibrary{kind: library.KindNavidrome},
		have:            map[string]bool{"pl1:r1": true},
	}
	s.Lib.Servers = []library.Server{remote}
	if err := s.St.SetSetting(ctx, library.SettingOrder, "files,navidrome"); err != nil {
		t.Fatal(err)
	}
	if err := s.Lib.Load(ctx); err != nil {
		t.Fatal(err)
	}
	t1, ok1 := s.Lib.ByPath("a.flac")
	t2, ok2 := s.Lib.ByPath("b.flac")
	t3, ok3 := s.Lib.ByPath("c.mp3")
	if !ok1 || !ok2 || !ok3 {
		t.Fatalf("missing test tracks: %v %v %v", ok1, ok2, ok3)
	}

	localList, err := s.CreateLocal(ctx, "通勤列表")
	if err != nil {
		t.Fatal(err)
	}

	// 1. 本地批量写入（含重复输入），自动去重并一次性写入
	res := s.WritePlaylistsBatch(ctx, []Song{
		{Track: t1.ID},
		{Track: t2.ID},
		{Track: t1.ID},
	}, []string{localList.ID})
	if len(res) != 1 || res[0].Status != "changed" || res[0].Added != 2 || res[0].Unchanged != 0 || res[0].Failed != 0 {
		t.Fatalf("first local batch: %+v", res)
	}

	// 2. 再次写入重叠曲目：1 首新加、1 首已在歌单中
	res = s.WritePlaylistsBatch(ctx, []Song{
		{Track: t2.ID},
		{Track: t3.ID},
	}, []string{localList.ID})
	if len(res) != 1 || res[0].Status != "changed" || res[0].Added != 1 || res[0].Unchanged != 1 || res[0].Failed != 0 {
		t.Fatalf("second local batch: %+v", res)
	}

	// 3. 全部已存在时返回 unchanged
	res = s.WritePlaylistsBatch(ctx, []Song{{Track: t1.ID}, {Track: t3.ID}}, []string{localList.ID})
	if len(res) != 1 || res[0].Status != "unchanged" || res[0].Added != 0 || res[0].Unchanged != 2 {
		t.Fatalf("unchanged local batch: %+v", res)
	}

	// 4. 同时写入本地 + 远端 + 只读目标：
	//    远端中 t1 已存在(unchanged)，t2 新加(added)，t3 远端没有(failed)；只读镜像失败；三者互不阻塞
	multi := s.WritePlaylistsBatch(ctx, []Song{
		{Track: t1.ID},
		{Track: t2.ID},
		{Track: t3.ID},
	}, []string{localList.ID, "navidrome~pl1", "mirror:9"})
	if len(multi) != 3 {
		t.Fatalf("expected 3 targets, got %+v", multi)
	}
	byID := map[string]BatchWriteTarget{}
	for _, r := range multi {
		byID[r.ID] = r
	}
	if got := byID[localList.ID]; got.Status != "unchanged" || got.Unchanged != 3 {
		t.Fatalf("local target in multi: %+v", got)
	}
	if got := byID["navidrome~pl1"]; got.Status != "failed" || got.Added != 1 || got.Unchanged != 1 || got.Failed != 1 || !strings.Contains(got.Message, "新增 1 首") {
		t.Fatalf("remote target in multi: %+v", got)
	}
	if got := byID["mirror:9"]; got.Status != "failed" || got.Failed != 3 {
		t.Fatalf("readonly target in multi: %+v", got)
	}
	if len(remote.added) != 1 || remote.added[0] != "r2" {
		t.Fatalf("remote added = %v, want [r2]", remote.added)
	}
}
