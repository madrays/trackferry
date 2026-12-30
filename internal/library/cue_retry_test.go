package library

import (
	"context"
	"encoding/json"
	"errors"
	"maps"
	"slices"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/feiniu"
	"trackferry/internal/media"
	"trackferry/internal/store"
)

type retryCueCache struct {
	fakeCueCache
	scope string
	calls []string
}

func (c *retryCueCache) Scope() string { return c.scope }

func (c *retryCueCache) Verify(ctx context.Context, guid string, src media.CueSource) (*media.Cue, int64, feiniu.CueResult, error) {
	c.calls = append(c.calls, guid)
	return c.fakeCueCache.Verify(ctx, guid, src)
}

func listedCueKey(s feiniu.Song, scope string) string {
	row, _ := remoteRow(s)
	row.Cue.Source.Scope = scope
	return cueFingerprint(row)
}

func scanCueBatch(t *testing.T, l *Library, want int) *cueBatch {
	t.Helper()
	if err := l.Scan(t.Context()); err != nil {
		t.Fatal(err)
	}
	if r := l.Status().Last; r.CuePending != want {
		t.Fatalf("want %d pending before verification, got %+v", want, r)
	}
	select {
	case b := <-l.cueJobs:
		if want == 0 {
			t.Fatal("unexpected verification job")
		}
		return b
	default:
		if want != 0 {
			t.Fatal("missing verification job")
		}
		return nil
	}
}

func finishCueScan(t *testing.T, l *Library, want int) *Report {
	t.Helper()
	b := scanCueBatch(t, l, want)
	before := l.Status().Last
	if b != nil {
		if err := l.verifyCues(t.Context(), b); err != nil {
			t.Fatal(err)
		}
	}
	r := l.Status().Last
	if before.CuePending != want || r.CuePending != 0 {
		t.Fatal(before, r)
	}
	return r
}

func TestCueLengthRetryAfterReopen(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		l, dir := newLib(t, nil)
		songs := []feiniu.Song{
			song(1, "夜航", "纸船", "合辑.ape"), song(2, "灯影", "纸船", "灯影.wav"),
			song(3, "风铃", "纸船", "风铃.wma"), song(4, "远山", "纸船", "合辑.ape"),
			song(5, "湖畔", "纸船", "湖畔.wma"), song(6, "晨光", "纸船", "晨光.mp3"),
		}
		for i := range songs[:4] {
			songs[i].Duration, songs[i].Audio.SampleRate = 3960, 48000
		}
		songs[0].Cue, songs[1].Audio.Codec, songs[3].Cue = true, "dts", true
		songs[2].Cue, songs[4].Cue = true, true // WMA cuts still require verification
		cache := &retryCueCache{scope: "one"}
		cache.failures = map[string]error{
			"g1": feiniu.ErrCueLength, "g2": feiniu.ErrCueLength, "g3": feiniu.ErrCueLength, "g4": feiniu.ErrCueStart,
		}
		l.CueCache = cache
		l.Servers = []Server{Feiniu{&fakeRemote{linked: true, songs: songs, total: len(songs)}}}
		if err := l.st.SetSetting(ctx, SettingOrder, "files,feiniu"); err != nil {
			t.Fatal(err)
		}
		first := finishCueScan(t, l, 4)
		if first.Added != 1 || first.Skipped != 5 || l.Size() != 1 || len(first.Parts) != 1 ||
			!maps.Equal(first.SkippedBy, map[string]int{cueBadLength: 2, dtsBadLength: 1, cueBadStart: 1, cueNoDuration: 1}) {
			t.Fatal(first)
		}
		if _, ok := l.ByPath("fn:g1"); ok {
			t.Fatal("unverified audio was indexed")
		}
		fav, err := l.st.Favorites(ctx)
		if err != nil {
			t.Fatal(err)
		}
		if _, err = l.st.AddListItems(ctx, fav.ID, []store.ListItem{{Ref: "lib:fn:g1"}}); err != nil {
			t.Fatal(err)
		}
		clear(cache.failures)
		l = New(dir, l.st, l.log)
		l.CueCache = cache
		l.Servers = []Server{Feiniu{&fakeRemote{linked: true, songs: songs, total: len(songs)}}}
		for _, wait := range []time.Duration{0, 5 * time.Minute, 24*time.Hour - 5*time.Minute - time.Millisecond} {
			time.Sleep(wait)
			if r := finishCueScan(t, l, 0); !maps.Equal(r.SkippedBy, first.SkippedBy) || r.Added != 0 || l.Size() != 1 {
				t.Fatal(r)
			}
		}
		time.Sleep(time.Millisecond)
		songs[0].Title, songs[0].Favorite = "归航", true
		r := finishCueScan(t, l, 3)
		if r.Added != 3 || r.Skipped != 2 || r.SkippedBy[cueBadStart] != 1 || r.SkippedBy[cueNoDuration] != 1 ||
			l.Size() != 4 || len(cache.calls) != 7 || first.Skipped != 5 || first.Parts[0].Added != 1 {
			t.Fatal(r, cache.calls, first)
		}
		raw, err := l.st.LastScan(ctx)
		var saved Report
		if err != nil || json.Unmarshal([]byte(raw), &saved) != nil || saved.CuePending != 0 || saved.Added != 3 ||
			len(saved.Parts) != 1 || saved.Parts[0].CuePending != 0 || saved.Parts[0].Added != 3 ||
			!maps.Equal(saved.Parts[0].SkippedBy, r.SkippedBy) || len(saved.Parts[0].Roots) != 1 || saved.Parts[0].Roots[0].Tracks != 4 {
			t.Fatal(err, saved)
		}
		left, err := l.st.CueRejections(ctx)
		if err != nil || len(left) != 1 || left[listedCueKey(songs[3], cache.scope)].Reason != cueBadStart {
			t.Fatal(err, left)
		}
		for i, s := range songs[:3] {
			row, ok := l.ByPath("fn:" + s.GUID)
			if !ok || row.GUID != s.GUID || row.Cue == nil || row.Cue.Source.DTS != (i == 1) || (row.Cue.Source.Format == "wma") != (i == 2) ||
				row.Title != s.Title || row.Favorite != s.Favorite || row.DurationMS != 3000 || row.Format != "mp3" || !l.IsCue(s.GUID) {
				t.Fatal(row)
			}
			if m := l.Media(row.Path); m == nil || m.Size != row.Size || m.Size == 0 || m.Version != row.Cue.Version {
				t.Fatal(m)
			}
			if ref, cut := l.FeiniuListRef(row.Path); cut || ref != row.Path {
				t.Fatal(ref, cut)
			}
		}
		items, err := l.st.ListItems(ctx, fav.ID)
		row, _ := l.ByPath("fn:g1")
		match := l.Song("归航", "纸船", "归航")
		if err != nil || len(items) != 1 || items[0].Ref != "lib:"+row.Path || len(match.Matches) != 1 || match.Matches[0].ID != row.ID {
			t.Fatal(err, items, match)
		}
		finishCueScan(t, l, 0)
		if got, ok := l.ByPath(row.Path); !ok || got.ID != row.ID || !got.Favorite {
			t.Fatal(got)
		}
	})
}

func TestCueRetryOldestFirstAlongsideNewSongs(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx := t.Context()
		l, _ := newLib(t, nil)
		cache := &retryCueCache{scope: "one"}
		cache.failures = map[string]error{}
		const old = 2 * cueRetryLimit
		const legacy = "CUE 分轨时长不符，请核对整轨文件"
		songs := makeSongs(old + 2)
		rejections := map[string]store.CueRejection{}
		for i := range songs {
			songs[i].Cue, songs[i].Duration, songs[i].Audio.SampleRate = true, 3960, 48000
			if i < old {
				rejections[listedCueKey(songs[i], cache.scope)] = store.CueRejection{Reason: legacy}
				cache.failures[songs[i].GUID] = feiniu.ErrCueLength
			}
		}
		if err := l.st.SaveCueChecks(ctx, 0, store.CueChecks{Reject: rejections}); err != nil {
			t.Fatal(err)
		}
		l.CueCache = cache
		l.Servers = []Server{Feiniu{&fakeRemote{linked: true, songs: songs, total: len(songs)}}}
		r := finishCueScan(t, l, cueRetryLimit+2)
		if r.Added != 2 || r.Skipped != old || r.SkippedBy[cueBadLength] != old || len(cache.calls) != cueRetryLimit+2 {
			t.Fatal(r, cache.calls)
		}
		_, firstOld := cache.failures[cache.calls[0]]
		_, secondOld := cache.failures[cache.calls[1]]
		if firstOld == secondOld {
			t.Fatal("new songs and retries did not both get a turn", cache.calls)
		}
		for _, s := range songs[:old] {
			if !slices.Contains(cache.calls, s.GUID) {
				delete(cache.failures, s.GUID)
			}
		}
		// The first batch is eligible again and still fails. The untouched
		// second half must go first even with infrequent scans.
		time.Sleep(48 * time.Hour)
		r = finishCueScan(t, l, cueRetryLimit)
		if r.Added != cueRetryLimit || r.SkippedBy[cueBadLength] != cueRetryLimit || l.Size() != cueRetryLimit+2 {
			t.Fatal(r)
		}
		finishCueScan(t, l, cueRetryLimit)
		r = finishCueScan(t, l, 0)
		left, err := l.st.CueRejections(ctx)
		if err != nil || len(left) != cueRetryLimit || r.Skipped != cueRetryLimit || r.SkippedBy[cueBadLength] != cueRetryLimit {
			t.Fatal(err, left, r)
		}
		for _, v := range left {
			if v.Reason != legacy {
				t.Fatal("the original rejection text changed", v)
			}
		}
	})
}

func TestCueRetryDuringShortRescans(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		l, _ := newLib(t, nil)
		cache := &retryCueCache{scope: "one"}
		cache.failures = map[string]error{"g0": feiniu.ErrCueLength}
		// Every second verification crosses a scan boundary.
		cache.onVerify = func(int) { time.Sleep(3 * time.Minute) }
		songs := makeSongs(4)
		legacy := map[string]store.CueRejection{}
		for i := range songs {
			songs[i].Cue, songs[i].Duration, songs[i].Audio.SampleRate = true, 3960, 48000
			if i < 2 {
				legacy[listedCueKey(songs[i], cache.scope)] = store.CueRejection{Reason: cueBadLength}
			}
		}
		if err := l.st.SaveCueChecks(ctx, 0, store.CueChecks{Reject: legacy}); err != nil {
			t.Fatal(err)
		}
		l.CueCache = cache
		l.Servers = []Server{Feiniu{&fakeRemote{linked: true, songs: songs, total: len(songs)}}}
		if err := l.SetEvery(ctx, 5); err != nil {
			t.Fatal(err)
		}
		go l.Run(ctx)
		synctest.Wait()
		time.Sleep(16 * time.Minute)
		synctest.Wait()
		r := l.Status().Last
		if r == nil || r.CuePending != 0 || r.SkippedBy[cueBadLength] != 1 || l.Size() != 3 || len(cache.calls) != 4 {
			t.Fatal(r, cache.calls)
		}
		if left, err := l.st.CueRejections(ctx); err != nil || len(left) != 1 || left[listedCueKey(songs[0], cache.scope)].Reason != cueBadLength {
			t.Fatal(err, left)
		}
	})
}

func TestCueRetryUncertainListingAndTransientFailure(t *testing.T) {
	ctx := t.Context()
	l, _ := newLib(t, nil)
	songs := makeSongs(5)
	for i := range songs {
		songs[i].Cue, songs[i].Duration, songs[i].Audio.SampleRate = i >= 2, 3960, 48000
	}
	songs[0].Audio.Codec, songs[1].Audio.Codec = "dts", "dts"
	cache := &retryCueCache{scope: "one"}
	key := func(i int) string { return listedCueKey(songs[i], cache.scope) }
	old := map[string]store.CueRejection{
		key(0): {Reason: dtsBadLength}, key(1): {Reason: dtsBadLength},
		key(2): {Reason: "CUE 分轨起点无效，请核对整轨文件"}, key(3): {Reason: cueBadLength},
	}
	if err := l.st.SaveCueChecks(ctx, 0, store.CueChecks{Reject: old}); err != nil {
		t.Fatal(err)
	}
	f := &fakeRemote{linked: true, songs: []feiniu.Song{songs[0], songs[1], songs[0]}, total: 3}
	l.Servers, l.CueCache = []Server{Feiniu{f}}, cache
	if r := finishCueScan(t, l, 0); r.SkippedBy[dtsBadLength] != 2 {
		t.Fatal(r)
	}
	f.songs, f.total = songs, len(songs)+1
	if err := l.Scan(ctx); err == nil {
		t.Fatal("accepted a partial listing")
	}
	if saved, err := l.st.CueRejections(ctx); err != nil || !maps.Equal(saved, old) {
		t.Fatal(err, saved)
	}
	f.total = len(songs)
	cache.failures = map[string]error{"g0": errors.New("offline"), "g3": feiniu.ErrCueStart, "g4": errors.New("offline")}
	r := finishCueScan(t, l, 4)
	if r.Added != 1 || r.SkippedBy[dtsUnavailable] != 1 || r.SkippedBy[cueUnavailable] != 1 || r.SkippedBy[cueBadStart] != 2 {
		t.Fatal(r)
	}
	saved, err := l.st.CueRejections(ctx)
	if err != nil || len(saved) != 3 || saved[key(0)].Reason != dtsBadLength || saved[key(2)] != old[key(2)] || saved[key(3)].Reason != cueBadStart {
		t.Fatal(err, saved)
	}
	clear(cache.failures)
	if r = finishCueScan(t, l, 2); r.SkippedBy[cueBadStart] != 2 || r.Added != 2 || l.Size() != 3 {
		t.Fatal(r)
	}
}

func TestCueRetryInterrupted(t *testing.T) {
	for _, stop := range []string{"cancel", "restart", "account", "superseded"} {
		t.Run(stop, func(t *testing.T) {
			ctx := t.Context()
			l, _ := newLib(t, nil)
			songs := makeSongs(2)
			songs[0].Cue, songs[0].Duration, songs[0].Audio.SampleRate = true, 3960, 48000
			songs[1].Favorite = true
			cache := &retryCueCache{scope: "one"}
			f := &fakeRemote{linked: true, songs: songs, total: len(songs)}
			l.Servers, l.CueCache = []Server{Feiniu{f}}, cache
			old := map[string]store.CueRejection{listedCueKey(songs[0], cache.scope): {Reason: cueBadLength}}
			if err := l.st.SaveCueChecks(ctx, 0, store.CueChecks{Reject: old}); err != nil {
				t.Fatal(err)
			}
			b := scanCueBatch(t, l, 1)
			if saved, err := l.st.CueRejections(ctx); err != nil || !maps.Equal(saved, old) {
				t.Fatal("queued rejection lost before verification", err, saved)
			}
			normal, _ := l.ByPath("fn:g1")
			job, cancel := context.WithCancel(ctx)
			defer cancel()
			cache.onVerify = func(int) {
				switch stop {
				case "cancel":
					cancel()
				case "restart":
					l.Restart()
				case "account":
					cache.scope = "two"
				case "superseded":
					songs[0].Cue = false
					finishCueScan(t, l, 0)
				}
			}
			want := map[string]error{"cancel": context.Canceled, "account": feiniu.ErrNotLinked}
			if err := l.verifyCues(job, b); !errors.Is(err, want[stop]) {
				t.Fatal(err)
			}
			if row, ok := l.ByPath(normal.Path); !ok || row.ID != normal.ID || !row.Favorite {
				t.Fatal("lost an unrelated song", row)
			}
			saved, err := l.st.CueRejections(ctx)
			if err != nil {
				t.Fatal(err)
			}
			row, ok := l.ByPath("fn:g0")
			if stop == "superseded" {
				if !ok || row.Cue != nil || len(saved) != 0 || l.Status().Last.CuePending != 0 {
					t.Fatal("stale result replaced the new listing", row, saved)
				}
				return
			}
			if ok || !maps.Equal(saved, old) {
				t.Fatal("interrupted verification changed the snapshot", row, saved)
			}
			cache.scope, cache.onVerify = "one", nil
			if r := finishCueScan(t, l, 1); r.Added != 1 || l.Size() != 2 {
				t.Fatal(r)
			}
		})
	}
}
