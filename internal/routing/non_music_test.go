package routing

import (
	"log/slog"
	"path/filepath"
	"testing"

	"trackferry/internal/intent"
	"trackferry/internal/library"
	"trackferry/internal/lists"
	"trackferry/internal/store"
)

func TestDisabledPresetsResolveNamedCollectionsAndSongs(t *testing.T) {
	ctx := t.Context()
	st, err := store.Open(ctx, filepath.Join(t.TempDir(), "t.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	if err := st.SaveTracks(ctx, 1, []store.TrackRow{
		{Path: "故事/一.mp3", Title: "第一集", Album: "相声", AlbumID: "a", Tagged: true},
		{Path: "故事/二.mp3", Title: "第二集", Album: "相声", AlbumID: "a", Tagged: true},
		{Path: "其他/三.mp3", Title: "光阴的故事", Artist: "示例歌手", Tagged: true},
		{Path: "晚间新闻/四.mp3", Title: "白噪音", Album: "今日新闻", AlbumID: "b", Tagged: true},
	}, nil); err != nil {
		t.Fatal(err)
	}
	log := slog.New(slog.DiscardHandler)
	lib := library.New("", st, log)
	if err := lib.Load(ctx); err != nil {
		t.Fatal(err)
	}
	shelf := &lists.Service{Lib: lib, St: st, Log: log}
	r := &Router{Library: lib, Lists: shelf, Log: log}
	ask := func(q string) *Route { return r.Decide(ctx, intent.Spoken(q), q) }
	if rt := ask("我想听故事"); rt.Decision != Native {
		t.Fatal(rt)
	}
	if rt := ask("播放故事文件夹"); rt.Decision != Local || len(rt.Queue()) != 2 {
		t.Fatalf("explicit folder: %+v", rt)
	}
	intent.NewNonMusicWords(nil, []string{"故事", "相声", "白噪音", "新闻"}).Apply()
	t.Cleanup(intent.NewNonMusicWords(nil, nil).Apply)
	for q, list := range map[string]string{"我想听故事": "文件夹“故事”", "播放相声": "专辑“相声”"} {
		rt := ask(q)
		if rt.Decision != Local || rt.List != list || len(rt.Queue()) != 2 || rt.Queue()[0] != rt.TrackID || rt.Folder != (q == "我想听故事") {
			t.Fatalf("%s: %+v", q, rt)
		}
	}
	for _, title := range []string{"白噪音", "光阴的故事"} {
		rt := ask("播放" + title)
		if rt.Title != title || rt.Decision != Local || rt.List != "" {
			t.Fatalf("%s: %+v", title, rt)
		}
	}
	if err := lib.SetFoldersEnabled(ctx, false); err != nil {
		t.Fatal(err)
	}
	if rt := ask("播放故事"); rt.Decision != Native {
		t.Fatalf("disabled folder: %+v", rt)
	}
	if err := lib.SetFoldersEnabled(ctx, true); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"故事", "早间新闻", "其他"} {
		p, err := shelf.CreateLocal(ctx, name)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := shelf.Add(ctx, p.ID, []lists.Song{{Track: lib.Song("白噪音", "", "").Matches[0].ID}}); err != nil {
			t.Fatal(err)
		}
	}
	if rt := ask("我想听故事"); rt.List != "歌单“故事”" || rt.Title != "白噪音" || len(rt.Queue()) != 1 {
		t.Fatalf("explicit playlist wins: %+v", rt)
	}
	for _, q := range []string{"播放新闻", "播放睡前故事", "播放其他", "播放郭德纲的相声"} {
		if rt := ask(q); rt.Decision != Native || len(rt.Queue()) != 0 {
			t.Fatalf("unexpected match for %s: %+v", q, rt)
		}
	}
}
