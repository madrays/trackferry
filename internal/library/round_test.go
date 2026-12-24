package library

import (
	"fmt"
	"slices"
	"testing"

	"trackferry/internal/listrules"
	"trackferry/internal/store"
)

func TestRound(t *testing.T) {
	var rows []store.TrackRow
	for i := range 300 {
		r := store.TrackRow{ID: int64(i + 1), Path: fmt.Sprint(i), Title: fmt.Sprint("歌", i), Artist: fmt.Sprint("歌手", i%20), Cover: "c", DurationMS: 200000, Tagged: true}
		switch i % 10 {
		case 7:
			r.Cover = ""
		case 8:
			r.Title += " (Live)"
		case 9:
			r.DurationMS = 5000
		}
		rows = append(rows, r)
	}
	lib := &Library{idx: newIndex(rows)}
	lib.SetRandomExcluded(map[string]bool{"0": true})
	one := lib.Round(5)
	if s := slices.Compact(slices.Sorted(slices.Values(one))); len(s) != 269 || len(one) != 269 || slices.Contains(one, 1) || !slices.Equal(one, lib.Round(5)) || slices.Equal(one, lib.Round(6)) {
		t.Fatal(len(s), len(one))
	}
	stage, last := map[string]bool{}, 0
	for i, id := range one {
		r := rows[id-1]
		at := map[int64]int{7: 1, 8: 2}[(id-1)%10]
		if at < last || r.DurationMS == 5000 {
			t.Fatal("先后不对", i, r)
		}
		last = at
		if i < 14 && stage[r.Artist] { // 有封面原版的歌手有 14 位，先一人一首
			t.Fatal("歌手重复", r)
		}
		stage[r.Artist] = true
	}
	// 新来一位歌手的一首歌，其余的先后不变。
	more := &Library{idx: newIndex(append(slices.Clone(rows), store.TrackRow{ID: 999, Path: "new", Title: "新歌", Artist: "新人", Cover: "c", DurationMS: 200000, Tagged: true}))}
	more.SetRandomExcluded(map[string]bool{"0": true})
	if got := slices.DeleteFunc(more.Round(5), func(id int64) bool { return id == 999 }); !slices.Equal(got, one) {
		t.Fatal("多一首歌就全变了")
	}
	// 只有不合适的歌时照样能放；全被排除就没有。
	short := &Library{idx: newIndex(rows[9:10])}
	if len(short.Round(1)) != 1 {
		t.Fatal("一首都没有")
	}
	short.SetRandomExcluded(map[string]bool{"9": true})
	if len(short.Round(1)) != 0 || !short.RandomExcluded(10) || short.RandomExcluded(1) {
		t.Fatal("排除的又放了")
	}
}

func TestFindRowsHasNoLimit(t *testing.T) {
	var rows []store.TrackRow
	for i := range listrules.LibraryPage * 3 {
		rows = append(rows, store.TrackRow{ID: int64(i + 1), Path: fmt.Sprint(i), Title: fmt.Sprint("晴天", i), Artist: "示例歌手", Tagged: true})
	}
	lib := &Library{idx: newIndex(rows)}
	for q, want := range map[string]int{"晴天": len(rows), "歌手 晴天1": 0, "没有": 0, "": 0} {
		var got []int64
		for r := range lib.Snapshot().FindRows(q) {
			got = append(got, r.ID)
		}
		var some []int64
		for _, r := range lib.Find(q, 50) {
			some = append(some, r.ID)
		}
		if want > 0 && len(got) != want || len(got) < len(some) || !slices.Equal(got[:len(some)], some) {
			t.Fatal(q, len(got), len(some))
		}
	}
}
