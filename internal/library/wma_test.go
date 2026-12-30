package library

import (
	"errors"
	"io"
	"testing"

	"trackferry/internal/feiniu"
	"trackferry/internal/media"
	"trackferry/internal/store"
)

func TestFeiniuWMARecognition(t *testing.T) {
	for _, tc := range []struct {
		file, format, container, codec string
	}{
		{" 风铃.WmA  ", "asf", "", ""},
		{"风铃.WMA", "mp3", "", ""},
		{"风铃", " Wma ", "", ""},
		{"风铃", "", " wMA\t", ""},
		{"风铃.asf", "asf", "", " WMA "},
		{"风铃.asf", "", "", "wmav1"},
		{"风铃.wav", "wav", "", " WMAv2 "},
		{"风铃", "wav", "", "wmaPRO"},
		{"风铃.flac", "flac", "", "WmaLossless"},
		{"风铃", "", "asf", "wmavoice"},
	} {
		s := song(1, "", "海岸", tc.file)
		s.Audio.Format, s.Audio.Container, s.Audio.Codec = tc.format, tc.container, tc.codec
		s.Audio.SampleRate, s.Audio.Bits = 96000, 24
		row, why := remoteRow(s)
		if !s.WMA() || why != "" || row.Cue != nil || row.Format != "wma" || row.Title != "风铃" ||
			row.SampleRate != 96000 || row.Bits != 24 || FormatCategory(row) != FormatAACOGG {
			t.Errorf("%+v: %+v %q", tc, row, why)
		}
	}
	for _, ext := range []string{"wam", "asf", "ape", "dsf", "dff", "aiff", "wma.bak"} {
		s := song(1, "风铃", "海岸", "风铃."+ext)
		s.Audio.Format, s.Audio.Container, s.Audio.Codec = ext, "asf", "not-wmav2"
		if _, why := remoteRow(s); s.WMA() || why != "format" {
			t.Errorf("%s: %q", ext, why)
		}
	}
	if isScannableExt(".wma") || localSkipReason(".wma") != "format" {
		t.Fatal("folder accepted WMA originals")
	}
	conflict := song(1, "风铃", "海岸", "风铃.wma")
	conflict.Audio.Format = " DTS "
	if row, why := remoteRow(conflict); why != "" || row.Cue == nil || !row.Cue.Source.DTS || row.Format != "mp3" {
		t.Fatal(row, why)
	}
}

func TestFeiniuWMAUpgradeKeepsNumberAndFavorites(t *testing.T) {
	ctx := t.Context()
	l, _ := newLib(t, nil)
	songs := []feiniu.Song{song(1, "清风", "海岸", "清风.WMA"), song(2, "云朵", "海岸", "云朵.flac")}
	songs[0].Audio.Format, songs[1].Audio.Codec = "mp3", "wmav2"
	l.Servers = []Server{Feiniu{&fakeRemote{linked: true, songs: songs, total: len(songs)}}}
	l.CueCache = &fakeCueCache{}
	// Older rows can carry a conflicting format tag or a verified MP3.
	var old []store.TrackRow
	for i := range songs {
		s := &songs[i]
		s.Duration, s.Favorite, s.Audio.Size = 3960, true, 999999
		old = append(old, store.TrackRow{Path: "fn:" + s.GUID, GUID: s.GUID, FilePath: s.Audio.Path, Format: "mp3", Title: s.Title, Favorite: true})
	}
	old[1].Cue = &media.Cue{Source: media.CueSource{Scope: l.CueCache.Scope(), Format: "wma"}, CacheID: "old", Version: "old"}
	if err := l.st.SaveTracks(ctx, 1, old, nil); err != nil {
		t.Fatal(err)
	}
	if err := l.Load(ctx); err != nil || l.Size() != len(old) {
		t.Fatal(err, l.Size())
	}
	fav, err := l.st.Favorites(ctx)
	if err != nil {
		t.Fatal(err)
	}
	var items []store.ListItem
	for i, row := range old {
		before, ok := l.ByPath(row.Path)
		if !ok || before.ID == 0 {
			t.Fatal(row.Path, before)
		}
		old[i] = before
		items = append(items, store.ListItem{Ref: "lib:" + row.Path})
	}
	if _, err = l.st.AddListItems(ctx, fav.ID, items); err != nil {
		t.Fatal(err)
	}
	for _, added := range []int{2, 0} {
		if r := finishCueScan(t, l, 0); r.Added != added || r.Removed != 0 || r.Skipped != 0 {
			t.Fatal(r)
		}
		for _, before := range old {
			got, ok := l.Track(before.ID)
			if !ok || got.Path != before.Path || got.GUID != before.GUID || !got.Favorite || got.Cue != nil ||
				got.Format != "wma" || got.DurationMS != 3960 || got.Size != 999999 || l.IsCue(got.GUID) {
				t.Fatal(before, got)
			}
		}
	}
	saved, err := l.st.ListItems(ctx, fav.ID)
	if err != nil || len(saved) != 2 || saved[0].Ref != items[0].Ref || saved[1].Ref != items[1].Ref {
		t.Fatal(err, saved)
	}
}

func TestFeiniuWMAAfterRejectedCut(t *testing.T) {
	ctx := t.Context()
	l, _ := newLib(t, nil)
	s := song(1, "芦苇", "海岸", "芦苇.wma")
	s.Duration, s.Cue = 3960, true
	f := &fakeRemote{linked: true, songs: []feiniu.Song{s}, total: 1}
	cache := &fakeCueCache{failures: map[string]error{s.GUID: feiniu.ErrCueLength}}
	l.Servers, l.CueCache = []Server{Feiniu{f}}, cache
	if r := finishCueScan(t, l, 1); r.SkippedBy[cueBadLength] != 1 || l.Size() != 0 {
		t.Fatal(r)
	}
	f.songs[0].Cue = false
	if r := finishCueScan(t, l, 0); r.Skipped != 0 || cache.verified != 1 {
		t.Fatal(r, cache.verified)
	}
	if row, ok := l.ByPath("fn:g1"); !ok || row.Cue != nil || row.Format != "wma" {
		t.Fatal(row)
	}
	if rejected, err := l.st.CueRejections(ctx); err != nil || len(rejected) != 0 {
		t.Fatal(err, rejected)
	}
}

func TestFeiniuWMAOriginalWithoutConverter(t *testing.T) {
	f := newRecoveryNAS(t, nil)
	f.CueCache = nil
	songs := []feiniu.Song{song(1, "纸船", "晴空", "纸船.wma"), song(2, "远岛", "晴空", "远岛.asf")}
	songs[0].Duration, songs[1].Audio.Codec = 3960, "wmav2"
	f.heads = map[string][]byte{"g1": {1}, "g2": {2}}
	for i := range songs {
		songs[i].Audio.Size, songs[i].Audio.SampleRate, songs[i].Audio.Bits = 999999, 44100, 16
	}
	f.sync(t, songs)
	if r := f.Status().Last; f.Size() != 2 || r.Skipped != 0 || r.CuePending != 0 || f.probes.Load() != 0 || f.writes.Load() != 0 {
		t.Fatal(r, f.probes.Load(), f.writes.Load())
	}
	for _, s := range songs {
		row, ok := f.ByPath("fn:" + s.GUID)
		if !ok || row.GUID != s.GUID || row.StreamGUID != "" || row.Format != "wma" || row.Cue != nil ||
			row.DurationMS != int64(s.Duration) || row.Size != s.Audio.Size || row.SampleRate != 44100 || row.Bits != 16 ||
			f.IsCue(s.GUID) || f.OriginalOnly(row.Path) || f.Media(row.Path) != nil {
			t.Fatal(row)
		}
		if ref, cut := f.FeiniuListRef(row.Path); cut || ref != row.Path {
			t.Fatal(ref, cut)
		}
		resp, err := f.ServerOf(row.Path).Open(t.Context(), row.AudioGUID(), "bytes=0-32767")
		if err != nil {
			t.Fatal(err)
		}
		b, err := io.ReadAll(resp.Body)
		resp.Body.Close()
		if err != nil || len(b) != 32768 || b[0] != f.heads[s.GUID][0] {
			t.Fatal(err, len(b))
		}
	}
}

func TestFeiniuWMAKeepsSongIdentityAndCuePriority(t *testing.T) {
	// A WMA codec in a listed FLAC must never invite a probe for a leftover sheet.
	f := newRecoveryNAS(t, flacHead("原曲", 3960))
	songs := []feiniu.Song{
		song(1, "海湾", "风帆", "海湾.wma"),
		song(2, "海港", "风帆", "合辑.flac"),
		song(3, "岛屿", "风帆", "合辑.flac"),
		song(4, "云山", "风帆", "云山.wav"),
		song(5, "晨星", "风帆", "晨星.wav"),
		song(6, "水色", "风帆", "水色.flac"),
	}
	for i := range songs {
		songs[i].Duration, songs[i].Audio.Size = 3960, 999999
		songs[i].Audio.SampleRate, songs[i].Audio.Bits = 48000, 16
	}
	songs[0].Favorite = true
	for i := 1; i <= 2; i++ {
		songs[i].Cue, songs[i].TrackNo, songs[i].Audio.Codec = true, i, "wmav2"
	}
	songs[3].Audio.Codec = "DTS"
	f.sync(t, songs)
	if r := f.Status().Last; f.Size() != 3 || r.CuePending != 3 || r.Skipped != 0 || f.probes.Load() != 0 {
		t.Fatal(r, f.Size(), f.probes.Load())
	}
	for p, format := range map[string]string{"fn:g1": "wma", "fn:g5": "wav", "fn:g6": "flac"} {
		row, ok := f.ByPath(p)
		if !ok || row.Cue != nil || row.Format != format || row.Size != 999999 || row.DurationMS != 3960 || row.Bits != 16 || row.SampleRate != 48000 {
			t.Fatal(row)
		}
		resp, err := f.manager.Open(t.Context(), row.GUID, "")
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
	}
	wma, _ := f.ByPath("fn:g1")
	if err := f.verifyCues(t.Context(), <-f.cueJobs); err != nil {
		t.Fatal(err)
	}
	for _, s := range songs[1:4] {
		row, ok := f.ByPath("fn:" + s.GUID)
		if !ok || row.Cue == nil || row.Cue.Source.DTS != s.DTS() || row.Format != "mp3" || row.Size != 120000 ||
			row.DurationMS != 3000 || row.Cue.Source.DeclaredMS != 3960 || (s.Cue && row.Cue.Source.Format != "wma") {
			t.Fatal(row)
		}
		if _, err := f.manager.Open(t.Context(), s.GUID, ""); !errors.Is(err, feiniu.ErrCue) {
			t.Fatal(s.GUID, err)
		}
	}
	f.sync(t, songs)
	if row, ok := f.ByPath(wma.Path); !ok || row.ID != wma.ID || !row.Favorite || f.Status().Last.CuePending != 0 || f.probes.Load() != 0 {
		t.Fatal(row, f.Status().Last)
	}
}

func TestFeiniuWMADuplicateGUID(t *testing.T) {
	wma := song(1, "清风", "海岸", "清风.wma")
	wma.Duration, wma.Favorite = 3960, true
	wav := wma
	wav.Audio.Path = "清风.wav"
	cut, dts := wma, wav
	cut.Cue, dts.Audio.Codec = true, "dts"
	pad := song(2, "白云", "海岸", "白云.flac")
	for _, tc := range []struct {
		name          string
		first, second feiniu.Song
		format        string
	}{
		{"wma then wav", wma, wav, "wma"},
		{"wav then wma", wav, wma, "wav"},
		{"wma then cut", wma, cut, ""},
		{"cut then wma", cut, wma, ""},
		{"wma then dts", wma, dts, ""},
		{"dts then wma", dts, wma, ""},
	} {
		for name, page := range map[string][]feiniu.Song{
			"same": {tc.first, tc.second, pad},
			"next": {tc.first, pad, tc.second},
		} {
			t.Run(tc.name+"/"+name, func(t *testing.T) {
				f := newRecoveryNAS(t, nil)
				if name == "next" {
					f.sync(t, []feiniu.Song{wma, pad})
				}
				f.sync(t, page)
				row, ok := f.ByPath("fn:g1")
				resp, err := f.manager.Open(t.Context(), "g1", "")
				if resp != nil {
					resp.Body.Close()
				}
				if tc.format != "" {
					if !ok || row.Format != tc.format || row.Cue != nil || !row.Favorite || f.Size() != 2 || f.Status().Last.CuePending != 0 || err != nil {
						t.Fatal(row, err, f.Status().Last)
					}
					return
				}
				if ok && row.Cue == nil || !errors.Is(err, feiniu.ErrCue) || f.Status().Last.CuePending != 0 {
					t.Fatal("unverified original for a protected GUID", row, err)
				}
				f.sync(t, []feiniu.Song{pad, song(3, "海浪", "海岸", "海浪.wav"), wma})
				row, ok = f.ByPath("fn:g1")
				resp, err = f.manager.Open(t.Context(), "g1", "")
				if resp != nil {
					resp.Body.Close()
				}
				if !ok || row.Cue != nil || row.Format != "wma" || err != nil {
					t.Fatal("protection outlived the conflicting listing", row, err)
				}
			})
		}
	}
}

func TestFeiniuWMAConflictKeepsVerifiedCutUntilNextListing(t *testing.T) {
	ctx := t.Context()
	f := newRecoveryNAS(t, nil)
	cut := song(1, "云海", "海岸", "云海.wma")
	cut.Cue, cut.Duration, cut.Favorite = true, 3960, true
	f.list.Store([]feiniu.Song{cut})
	if r := finishCueScan(t, f.Library, 1); r.Added != 1 {
		t.Fatal(r)
	}
	before, ok := f.ByPath("fn:g1")
	if !ok || before.Cue == nil {
		t.Fatal(before)
	}
	plain := cut
	plain.Cue = false
	pad := song(2, "海浪", "海岸", "海浪.wav")
	f.sync(t, []feiniu.Song{plain, pad, cut})
	if err := f.Load(ctx); err != nil {
		t.Fatal(err)
	}
	got, ok := f.Track(before.ID)
	if !ok || got.Cue == nil || got.Cue.Version != before.Cue.Version || !got.Favorite || f.Status().Last.Removed != 0 {
		t.Fatal(got, f.Status().Last)
	}
	f.list.Store([]feiniu.Song{plain})
	if _, err := f.manager.RecentSongs(ctx, 1); err != nil {
		t.Fatal(err)
	}
	if _, err := f.manager.Open(ctx, plain.GUID, ""); !errors.Is(err, feiniu.ErrCue) {
		t.Fatal(err)
	}
	f.sync(t, []feiniu.Song{plain, pad})
	if got, ok := f.Track(before.ID); !ok || got.Cue != nil || got.Format != "wma" || !got.Favorite {
		t.Fatal(got)
	}
	resp, err := f.manager.Open(ctx, plain.GUID, "")
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
}
