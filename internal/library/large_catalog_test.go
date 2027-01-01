package library

import (
	"fmt"
	"runtime"
	"slices"
	"testing"
	"weak"

	"trackferry/internal/listrules"
	"trackferry/internal/store"
)

func TestSearchLimitKeepsScoresAndFullSource(t *testing.T) {
	t.Parallel()
	var rows []store.TrackRow
	for i := range 600 {
		row := store.TrackRow{ID: int64(i + 1), Title: "海岸", Artist: "林舟", Album: "海岸", Format: "flac", Tagged: true}
		if i == 0 {
			row.Title, row.Bits = "海岸线", 24
		}
		if i == 1 {
			row.Artist = "林舟 / 林舟"
		}
		rows = append(rows, row)
	}
	lib := &Library{idx: newIndex(rows)}
	for _, limit := range []int{0, 50, 200} {
		got := lib.Find("海岸 林舟", limit)
		if len(got) != limit || got == nil {
			t.Fatalf("limit %d: %d", limit, len(got))
		}
		for i, m := range got {
			want := 1
			if i == 0 {
				want = 15
			}
			if i == 1 {
				want = 11
			}
			if m.ID != int64(i+1) || m.Score != want || m.Near {
				t.Fatalf("hit %d: %+v", i, m)
			}
		}
	}
	var ids []int64
	for row := range lib.Snapshot().FindRows("海岸 林舟") {
		ids = append(ids, row.ID)
	}
	if len(ids) != len(rows) || !slices.IsSorted(ids) {
		t.Fatal(ids)
	}
	if n := len(lib.ArtistTracks("林舟", 1000)); n != len(rows) {
		t.Fatalf("重名署名计了 %d 首", n)
	}
}

func TestCatalogCreditAndMatchPriority(t *testing.T) {
	t.Parallel()
	var rows []store.TrackRow
	for i := range 8 {
		row := store.TrackRow{ID: int64(i + 1), Title: fmt.Sprint(i), Artist: "青山 / 林舟", Album: "小路", AlbumID: fmt.Sprint(i), AddedMS: int64(8 - i), Tagged: true}
		switch i {
		case 1:
			row.Cover = "duet"
		case 4:
			row.Album = "青山路"
		case 5:
			row.Artist = "林舟"
		case 6:
			row.Artist = "林舟"
			row.Cover = "solo"
		case 7:
			row.Artist = "林舟"
			row.Cover = "later"
		}
		rows = append(rows, row)
	}
	lib := &Library{idx: newIndex(rows)}
	_, albums := lib.FindNamed("青山", 2)
	if len(albums) != 2 || albums[0].ID != "4" || albums[1].ID != "0" {
		t.Fatal(albums)
	}
	artists := lib.CatalogArtists(1, "tracks")
	if artists.Total != 2 || artists.Items[0].Cover != "solo" || artists.Items[1].Cover != "duet" {
		t.Fatal(artists)
	}
}

func TestFolderAliasesKeepFirstCopyInEachDirectory(t *testing.T) {
	t.Parallel()
	x := newIndex([]store.TrackRow{
		{ID: 1, Path: "书/上/3.wav"}, {ID: 2, Path: "书/上/2.wav"},
	})
	x.join(map[int64][]store.TrackRow{1: {
		{ID: 3, Path: "书/下/1.wav"},
		{ID: 4, Path: "书/./上/1.wav"},
	}})
	lib := &Library{idx: x}
	for dir, want := range map[string][]int64{"书/上": {2, 1}, "书/下": {1}} {
		n, rows, ok := lib.FolderTracks(FolderID(SourceFiles, dir), false, "")
		var got []int64
		for _, r := range rows {
			got = append(got, r.ID)
		}
		if !ok || n.DirectTracks != len(want) || !slices.Equal(got, want) {
			t.Fatal(dir, n, got)
		}
	}
}

func TestSearchUsesGroupedAlbumAfterTrackSort(t *testing.T) {
	t.Parallel()
	lib := &Library{idx: newIndex([]store.TrackRow{
		{ID: 1, AlbumID: "duet", Album: "遠行", Artist: "甲 / 乙", TrackNo: 3, Tagged: true},
		{ID: 2, AlbumID: "duet", Album: "异名", Artist: "乙 / 甲", TrackNo: 1, Tagged: true},
		{ID: 3, AlbumID: "duet", Album: "异名", Artist: "阿甲", TrackNo: 2, Tagged: true},
	})}
	for q, want := range map[string]int{"远行": 1, "行阿": 1, "远行 阿甲": 1, "异名": 0, "乙": 0} {
		_, got := lib.FindNamed(q, 1)
		if len(got) != want {
			t.Fatalf("%s: %v", q, got)
		}
	}
}

func TestRoundKeepsDrawOrderWithinArtistTurns(t *testing.T) {
	t.Parallel()
	var distinct, grouped []store.TrackRow
	for i := range 80 {
		row := store.TrackRow{ID: int64(i + 1), Title: "潮声", Artist: fmt.Sprint("歌手", i), Cover: "c", Tagged: true}
		distinct = append(distinct, row)
		row.Artist = fmt.Sprint("歌手", i%7)
		grouped = append(grouped, row)
	}
	draw := (&Library{idx: newIndex(distinct)}).Round(42)
	// 每遍都按原顺序让每位歌手出一首，唱完的歌手不再参加。
	var want []int64
	for len(draw) > 0 {
		seen := map[string]bool{}
		var rest []int64
		for _, id := range draw {
			artist := grouped[id-1].Artist
			if seen[artist] {
				rest = append(rest, id)
			} else {
				want = append(want, id)
				seen[artist] = true
			}
		}
		draw = rest
	}
	if got := (&Library{idx: newIndex(grouped)}).Round(42); !slices.Equal(got, want) {
		t.Fatalf("got %v, want %v", got, want)
	}
}

func TestRefreshMarksCopiesOnlyWhenHeartsChange(t *testing.T) {
	t.Parallel()
	lib := &Library{idx: newIndex([]store.TrackRow{
		{ID: 1, Path: "em:1", GUID: "1", Favorite: true},
		{ID: 2, Path: "em:2", GUID: "2"},
	})}
	before := lib.Snapshot()
	lib.SetCombinedMarks(map[string]bool{"em:1": true})
	if &before.x.rows[0] != &lib.idx.rows[0] {
		t.Fatal("刷新相同红心不应复制整个曲库")
	}
	lib.Mark("em:2", true)
	if before.x.rows[1].Favorite || !lib.idx.rows[1].Favorite {
		t.Fatal("新收藏应只出现在新快照")
	}
	changed := lib.Snapshot()
	lib.SetMarks(map[string]bool{})
	if !changed.x.rows[0].Favorite || !changed.x.rows[1].Favorite || lib.idx.rows[0].Favorite || lib.idx.rows[1].Favorite {
		t.Fatal("切换到本地收藏影响了旧快照或没有清空当前红心")
	}
	lib.SetMarks(nil)
	if !lib.idx.rows[0].Favorite || lib.idx.rows[1].Favorite {
		t.Fatal("没有恢复来源的原始收藏")
	}
}

// 未打开过的目录和排序不能把旧数组挂在新快照上。已排好的顺序只含下标，
// 改收藏后应继续复用，并从当前快照读取红心。
func TestMarksReleaseRowsAndReuseOrder(t *testing.T) {
	lib := &Library{idx: newIndex([]store.TrackRow{
		{ID: 1, Path: "a", Title: "歌2", Artist: "甲", AddedMS: 2},
		{ID: 2, Path: "b", Title: "歌1", Artist: "乙", AddedMS: 1},
	})}
	added := lib.idx.trackPositions("added")
	old := weak.Make(&lib.idx.rows[0])
	lib.SetMarks(map[string]bool{"b": true})
	runtime.GC()
	if old.Value() != nil {
		t.Fatal("首次改收藏后仍持有旧歌曲数组")
	}
	if &lib.idx.trackPositions("added")[0] != &added[0] {
		t.Fatal("重复按加入时间排序")
	}
	if first := lib.CatalogTracks(1, 0, "name").Items[0]; first.ID != 2 || !first.Favorite {
		t.Fatal(first)
	}

	byName := lib.idx.trackPositions("name")
	lib.RandomExcluded(1)
	old = weak.Make(&lib.idx.rows[0])
	lib.Mark("b", false)
	runtime.GC()
	if old.Value() != nil {
		t.Fatal("单曲取消收藏后仍持有旧歌曲数组")
	}
	if &lib.idx.trackPositions("name")[0] != &byName[0] {
		t.Fatal("重复按歌名排序")
	}
	if first := lib.CatalogTracks(1, 0, "name").Items[0]; first.ID != 2 || first.Favorite {
		t.Fatal(first)
	}
}

func TestLargeFolderReleasesRowsBeforeFirstTitleSort(t *testing.T) {
	rows := make([]store.TrackRow, listrules.MaxQueue+1)
	for i := range rows {
		rows[i] = store.TrackRow{ID: int64(i + 1), Path: fmt.Sprintf("%d.wav", i), Title: "B", Tagged: true}
	}
	rows[0].Title = "A"
	lib := &Library{idx: newIndex(rows)}
	root := lib.FolderTree().RootID
	old := weak.Make(&lib.idx.rows[0])
	lib.SetMarks(map[string]bool{"0.wav": true})
	runtime.GC()
	if old.Value() != nil {
		t.Fatal("未按歌名排过的大目录仍持有旧歌曲数组")
	}
	for row := range lib.Snapshot().FolderRows(root, false, "title") {
		if row.ID != 1 || !row.Favorite {
			t.Fatal(row)
		}
		return
	}
	t.Fatal("大目录没有返回歌曲")
}
