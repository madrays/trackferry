package api

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http/httptest"
	"runtime"
	"slices"
	"testing"

	"trackferry/internal/library"
	"trackferry/internal/listrules"
	"trackferry/internal/lists"
	"trackferry/internal/store"
	"trackferry/internal/tv"
)

func TestTVWindowSizes(t *testing.T) {
	for _, n := range []int{tv.MaxQueue, tv.MaxQueue + 1, 170000} {
		rows := make([]int, n)
		for i := range rows {
			rows[i] = i
		}
		for _, selected := range []int{0, n / 2, n - 1} {
			part, index := tvWindow(rows, selected, false)
			if len(part) != tv.MaxQueue || part[index] != selected || !slices.IsSorted(part) ||
				(n == 170000 && selected == n/2 && index != tv.MaxQueue/2) {
				t.Fatal(n, selected, len(part), index)
			}
			part, index = tvWindow(slices.Clone(rows), selected, true)
			if len(part) != tv.MaxQueue || part[index] != selected || n == tv.MaxQueue && !slices.Equal(part, rows) {
				t.Fatal(n, index)
			}
			slices.Sort(part)
			if len(slices.Compact(part)) != tv.MaxQueue || n == 170000 && (part[0] > 1000 || part[len(part)-1] < 169000) {
				t.Fatal(n, selected)
			}
		}
	}
}

func TestTVLongSources(t *testing.T) {
	const n = 170000
	s, _, _ := listServer(t, n)
	type reply struct {
		Index, Total, From int
		Tracks             []struct{ ID int64 }
		TrackTotal         int `json:"track_total"`
	}
	get := func(query string) reply {
		t.Helper()
		r := httptest.NewRequest("GET", "/?"+query, nil)
		w := httptest.NewRecorder()
		var before, after runtime.MemStats
		runtime.ReadMemStats(&before)
		if r.URL.Query().Has("track_from") {
			r.SetPathValue("id", library.FolderID("files", "长/大目录"))
			s.tvFolderDetail(w, r.WithContext(context.WithValue(r.Context(), tvDeviceKey{}, "paired")))
		} else {
			s.tvQueue(w, r)
		}
		runtime.ReadMemStats(&after)
		t.Logf("%s: %d bytes, allocated %.1f MiB", query, w.Body.Len(), float64(after.TotalAlloc-before.TotalAlloc)/(1<<20))
		var out reply
		if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &out) != nil {
			t.Fatalf("%d %.200s", w.Code, w.Body)
		}
		return out
	}
	var ids []int64
	for row := range s.Library.Snapshot().CatalogRows("name") {
		ids = append(ids, row.ID)
	}
	for _, at := range []int{0, n / 2, n - 1} {
		got := get(fmt.Sprintf("source=library&order=name&window=1&track_id=%d", ids[at]))
		if got.Total != n || len(got.Tracks) != tv.MaxQueue || got.Tracks[got.Index].ID != ids[at] {
			t.Fatal(at, got.Index)
		}
		for i, row := range got.Tracks {
			if row.ID != ids[at-got.Index+i] {
				t.Fatal(at, i, row.ID)
			}
		}
	}
	page := get("track_from=169500")
	if page.TrackTotal != n-5 || len(page.Tracks) != 495 || page.Tracks[494].ID != n {
		t.Fatal(page.TrackTotal, len(page.Tracks))
	}
	filtered := get("track_from=0&track_q=虚构歌曲000")
	if filtered.TrackTotal <= 500 || filtered.TrackTotal > 999 || len(filtered.Tracks) != windowMax {
		t.Fatal(filtered.TrackTotal)
	}
	s.Library.SetRandomExcludedFolders(map[string]bool{library.FolderID("files", "短"): true})
	random := get("source=library_random&window=1")
	if random.Total != n-5 || len(random.Tracks) != tv.MaxQueue {
		t.Fatal(random.Total, len(random.Tracks))
	}
	for _, row := range random.Tracks {
		if row.ID <= 5 {
			t.Fatal(row.ID)
		}
	}
	if got := get("source=library_random"); len(got.Tracks) != listrules.Follow {
		t.Fatal("旧电视随机长度变化")
	}
	s.Library.SetRandomExcludedFolders(map[string]bool{library.FolderID("files", "长"): true})
	for only, folder := range map[string]string{"direct": "长/大目录", "recursive": "长"} {
		src := "source=folder&only=" + only + "&id=" + library.FolderID("files", folder)
		got := get(src + "&window=1&track_id=170000")
		if got.Total != n-5 || len(got.Tracks) != tv.MaxQueue || got.Index != tv.MaxQueue-1 || got.Tracks[got.Index].ID != n {
			t.Fatal(only, got.Total, got.Index)
		}
		got = get(src + "&window=1&shuffle=1&track_id=170000")
		if len(got.Tracks) != tv.MaxQueue || got.Tracks[got.Index].ID != n || !slices.ContainsFunc(got.Tracks, func(x struct{ ID int64 }) bool { return x.ID < 20000 }) {
			t.Fatal(only)
		}
		for query, status := range map[string]int{src: 400, src + "&window=1&track_id=1": 409} {
			w := httptest.NewRecorder()
			s.tvQueue(w, httptest.NewRequest("GET", "/?"+query, nil))
			if w.Code != status {
				t.Fatal(query, w.Code)
			}
		}
	}
}

func TestTVQueueBoundaryAndResume(t *testing.T) {
	for _, n := range []int{tv.MaxQueue, tv.MaxQueue + 1} {
		s, id := folderSample(t, n)
		s.Lists = &lists.Service{Lib: s.Library, St: s.Store, Log: s.Log}
		rows := slices.Collect(s.Library.Snapshot().FolderRows(id, false, ""))
		key := lists.FolderKey(id)
		if err := s.Lists.SetPlaylistListening(t.Context(), key, lists.Listening{Remember: true}); err != nil {
			t.Fatal(err)
		}
		if err := s.Lists.RecordPlaylistProgress(t.Context(), key, store.PlaylistProgress{TrackID: rows[n-1].ID, Position: 4321, SessionMS: 100, SampleMS: 101}); err != nil {
			t.Fatal(err)
		}
		for _, query := range []string{"source=artist&name=云朵&browse=20000", "source=folder&id=" + id, "source=folder&id=" + id + "&from_start=1"} {
			w := httptest.NewRecorder()
			s.tvQueue(w, httptest.NewRequest("GET", "/?window=1&"+query, nil))
			var got struct {
				Total, Index, From int
				Tracks             []struct{ ID int }
				Resume             *lists.Resume
			}
			if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &got) != nil || got.Total != n {
				t.Fatalf("%d %.150s", w.Code, w.Body)
			}
			switch {
			case n == tv.MaxQueue:
				if len(got.Tracks) != n || got.Resume != nil && got.Tracks[0].ID != int(rows[0].ID) {
					t.Fatal(query, len(got.Tracks))
				}
			case query == "source=artist&name=云朵&browse=20000":
				if len(got.Tracks) != 1 || got.From != 20000 {
					t.Fatal(got.From, len(got.Tracks))
				}
			case query == "source=folder&id="+id:
				if got.Resume == nil || got.Resume.Position != 4321 || got.Tracks[got.Index].ID != int(rows[n-1].ID) || got.Index != tv.MaxQueue-1 {
					t.Fatal(got.Index, got.Resume)
				}
			default:
				if got.Index != 0 || got.Tracks[0].ID != int(rows[0].ID) {
					t.Fatal(got.Index)
				}
			}
		}
	}
}

func TestTVBrowseKeepsMissingAndRepeatedPositions(t *testing.T) {
	row := store.TrackRow{ID: 9, Title: "同一首"}
	got := tvBrowseRows([]lists.Entry{
		{State: lists.StateLibrary, Track: &row},
		{State: lists.StateMissing, Title: "失效", Key: "demo:x", Why: "已下架"},
		{State: lists.StateOnline, Key: "demo:y"},
		{State: lists.StateLibrary, Track: &row},
	})
	if len(got) != 4 || got[0].ID != 9 || got[1].Online != "" || got[1].Why == "" || got[1].Title != "失效" || got[2].Online != "demo:y" || got[3].ID != 9 {
		t.Fatal(got)
	}
}

func TestTVPlaylistBrowseIsOptIn(t *testing.T) {
	x := sourceServer(t)
	id := x.localList(t)
	get := func(id, extra string, status int) []tvTrack {
		t.Helper()
		w := httptest.NewRecorder()
		x.tvQueue(w, httptest.NewRequest("GET", "/?source=playlist&window=1&browse=0&id="+id+extra, nil))
		if w.Code != status {
			t.Fatalf("%d %s", w.Code, w.Body.String())
		}
		if status != 200 {
			return nil
		}
		var reply struct {
			Entries bool
			Tracks  []tvTrack
		}
		if err := json.Unmarshal(w.Body.Bytes(), &reply); err != nil || reply.Entries != (extra != "") {
			t.Fatal(reply, err)
		}
		return reply.Tracks
	}
	browse, old := get(id, "&entries=1", 200), get(id, "", 200)
	if len(browse) != 5 || len(old) != 5 || browse[1].State != lists.StateOnline || browse[0].ID != 9 || old[0].State != "" {
		t.Fatal(browse, old)
	}
	empty, err := x.Lists.CreateLocal(t.Context(), "未选歌曲")
	if err != nil {
		t.Fatal(err)
	}
	if rows := get(empty.ID, "&entries=1", 200); len(rows) != 0 {
		t.Fatal(rows)
	}
	get(empty.ID, "", 404)
}
