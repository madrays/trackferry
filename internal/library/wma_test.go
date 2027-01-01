package library

import (
	"context"
	"errors"
	"io"
	"net/http"
	"slices"
	"testing"
	"time"

	"trackferry/internal/feiniu"
	"trackferry/internal/media"
	"trackferry/internal/store"
)

func TestFeiniuLegacyWMAWithoutRescan(t *testing.T) {
	ctx := t.Context()
	f := newRecoveryNAS(t, nil)
	f.Servers = append(f.Servers, &fakeServer{linked: true, titles: []string{"清风"}})
	if err := f.st.SetSetting(ctx, SettingOrder, KindNavidrome+","+KindFeiniu); err != nil {
		t.Fatal(err)
	}
	legacy := store.TrackRow{Path: "fn:g1", GUID: "g1", Title: "清风", Artist: "乙", Favorite: true,
		FilePath: "合辑/清风.WmA  ", Format: "flac", DurationMS: 200000, Size: 999999, SampleRate: 96000, Bits: 24}
	other := legacy
	other.Path, other.GUID = "nd:a", "a"
	rows := []store.TrackRow{
		legacy, other,
		{Path: "fn:g2", GUID: "g2", Title: "远山", FilePath: "远山.wav", Format: "wav"},
		{Path: "fn:g3", GUID: "g3", Title: "月色", FilePath: "月色.wma.bak", Format: "flac"},
		{Path: "fn:g4", GUID: "g4", Title: "晚霞", FilePath: "晚霞.asf", Format: "mp3"},
		{Path: "fn:g5", GUID: "g5", Title: "潮声", FilePath: "潮声.wma", Format: "mp3",
			Cue: &media.Cue{Source: media.CueSource{Scope: f.CueCache.Scope(), Format: "wma"}, CacheID: "cut", Version: "verified"}},
	}
	if err := f.st.SaveTracks(ctx, 1, rows, nil); err != nil {
		t.Fatal(err)
	}
	saved, err := f.st.TracksAt(ctx, []string{legacy.Path})
	if err != nil || len(saved) != 1 {
		t.Fatal(err, saved)
	}
	f.list.Store([]feiniu.Song{song(6, "落日", "海岸", "落日.wav"), song(7, "小溪", "海岸", "小溪.wma"), song(1, "清风", "乙", "清风.wma")})
	f.interrupted.Store(true)
	check := func() {
		t.Helper()
		copies := f.CopiesAt(legacy.Path)
		if len(copies) != 2 || copies[1].Path != other.Path || copies[1].Format != "flac" {
			t.Fatal(copies)
		}
		got := copies[0]
		if got.ID != saved[0].ID || got.Path != legacy.Path || got.GUID != legacy.GUID || got.Cue != nil || !got.Favorite ||
			got.Format != "wma" || FormatCategory(got) != FormatAACOGG || got.Size != legacy.Size ||
			got.DurationMS != legacy.DurationMS || got.SampleRate != legacy.SampleRate || got.Bits != legacy.Bits {
			t.Fatal(got)
		}
		for _, row := range rows[2:] {
			if got, ok := f.ByPath(row.Path); !ok || got.Format != row.Format || f.IsCue(row.GUID) != (row.Cue != nil) {
				t.Fatal(row, got)
			}
		}
		for _, guid := range []string{legacy.GUID, "g2"} {
			resp, err := f.manager.Open(ctx, guid, "")
			if err != nil {
				t.Fatal(guid, err)
			}
			resp.Body.Close()
		}
		if _, err := f.manager.Open(ctx, "g5", ""); !errors.Is(err, feiniu.ErrCue) {
			t.Fatal(err)
		}
	}
	if err := f.Load(ctx); err != nil {
		t.Fatal(err)
	}
	check()
	if err := f.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	if parts := f.Status().Last.Parts; len(parts) != 2 || parts[0].Error != "" || parts[1].Error == "" {
		t.Fatal(parts)
	}
	check()
	// The manager has never seen g5 in a page. Only the persisted cue is known.
	if err := f.SetFeiniu(ctx, false); err != nil {
		t.Fatal(err)
	}
	if err := f.Load(ctx); err != nil {
		t.Fatal(err)
	}
	if _, ok := f.ByPath("fn:g5"); ok {
		t.Fatal("disabled song remained visible")
	}
	if _, err := f.manager.Open(ctx, "g5", ""); !errors.Is(err, feiniu.ErrCue) {
		t.Fatal(err)
	}
}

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
		want := "format"
		switch ext {
		case "ape", "dsf", "dff", "aiff":
			want = ""
		}
		if row, why := remoteRow(s); s.WMA() || why != want || (want == "" && row.Format != ext) {
			t.Errorf("%s: %q", ext, why)
		}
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
	if r := finishCueScan(t, l, 0); r.Skipped != 0 || l.Size() != 1 {
		t.Fatal(r)
	}
	if _, err := l.Media("fn:g1").Ready(ctx); !errors.Is(err, feiniu.ErrCueLength) {
		t.Fatal(err)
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
	if r := f.Status().Last; f.Size() != 6 || r.CuePending != 0 || r.Skipped != 0 || f.probes.Load() != 0 {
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
	measureCuts(t, f.Library, 3)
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

// Interrupt a listing after the manager has read the earlier pages.
type interruptedListing struct {
	*feiniu.Manager
	at     int
	before func() error
}

func (s interruptedListing) Songs(ctx context.Context, page, size int) ([]feiniu.Song, int, error) {
	if page == s.at {
		if s.before == nil {
			return nil, 0, nil // gap, also missing in reverse
		}
		if err := s.before(); err != nil {
			return nil, 0, err
		}
	}
	return s.Manager.Songs(ctx, page, size)
}

func (interruptedListing) SongsDesc(context.Context, int, int) ([]feiniu.Song, int, error) {
	return nil, 0, nil
}

func TestFeiniuPartialListingKeepsVerifiedAudio(t *testing.T) {
	ctx := t.Context()
	f := newRecoveryNAS(t, nil)
	cuts := []feiniu.Song{
		song(1, "云海", "海岸", "云海.wma"),
		song(2, "浮光", "海岸", "浮光.flac"),
		song(3, "晨星", "海岸", "晨星.wav"),
	}
	for i := range cuts {
		cuts[i].Cue, cuts[i].Duration, cuts[i].Favorite = i != 2, 3960, true
		cuts[i].Audio.Size = 999999
	}
	cuts[2].Audio.Codec = "dts"
	f.list.Store(cuts)
	finishCueScan(t, f.Library, len(cuts))
	before := f.AllTracks()
	if len(before) != len(cuts) || slices.ContainsFunc(before, func(row store.TrackRow) bool { return row.Cue == nil }) {
		t.Fatal(before)
	}
	refs := keep(t, f, cuts[0].GUID)
	plain := slices.Clone(cuts)
	for i := range plain {
		plain[i].Cue, plain[i].Audio.Codec, plain[i].Duration = false, "", 0
	}
	fresh := song(4, "海浪", "海岸", "海浪.wma")
	partial := append(slices.Clone(plain), fresh, cuts[0])
	f.list.Store(partial)

	blocked := func() {
		t.Helper()
		for _, old := range before {
			resp, err := f.manager.Open(ctx, old.GUID, "")
			if resp != nil {
				resp.Body.Close()
			}
			if !errors.Is(err, feiniu.ErrCue) {
				t.Fatal("opened a protected original", old.GUID, err)
			}
		}
	}
	check := func() {
		t.Helper()
		saved, err := f.st.ServerTracks(ctx, RemotePrefix, nil)
		if err != nil {
			t.Fatal(err)
		}
		for _, old := range before {
			got, ok := f.Track(old.ID)
			if !ok || !f.IsCue(old.GUID) {
				t.Fatal(old, got)
			}
			for _, row := range []store.TrackRow{got, saved.Get(old.Path)} {
				if row.ID != old.ID || row.GUID != old.GUID || row.Format != "mp3" || row.Cue == nil || *row.Cue != *old.Cue ||
					row.Size != old.Size || row.DurationMS != old.DurationMS || !row.Favorite {
					t.Fatal(old, row)
				}
			}
		}
		refs.check(t, f, 0, "fn:g1")
		blocked()
	}
	fail := &feiniu.HTTPError{Status: http.StatusInternalServerError}
	f.Servers[0] = Feiniu{interruptedListing{f.manager, 3, func() error {
		check() // even before the failed scan reloads the index
		return fail
	}}}
	if err := f.Scan(ctx); !errors.Is(err, fail) || ctx.Err() != nil {
		t.Fatal(err)
	}
	if row, ok := f.ByPath("fn:g4"); !ok || row.Cue != nil || row.Format != "wma" || f.Status().Last.Added != 1 {
		t.Fatal(row, f.Status().Last)
	}
	check()

	// Even a complete last page belongs to the old scan after switching off.
	f.list.Store(partial[:4])
	f.Servers[0] = Feiniu{interruptedListing{f.manager, 2, func() error {
		return f.SetFeiniu(ctx, false)
	}}}
	if err := f.Scan(ctx); !errors.Is(err, context.Canceled) {
		t.Fatal(err)
	}
	if err := f.Scan(ctx); err != nil || f.Size() != 0 {
		t.Fatal(err, f.Size())
	}
	blocked() // an old opener no longer has the visible index to protect it
	if err := f.SetFeiniu(ctx, true); err != nil {
		t.Fatal(err)
	}
	canceled, cancel := context.WithCancel(ctx)
	defer cancel()
	f.list.Store(partial)
	f.Servers[0] = Feiniu{interruptedListing{f.manager, 3, func() error {
		cancel()
		return canceled.Err()
	}}}
	if err := f.Scan(canceled); !errors.Is(err, context.Canceled) {
		t.Fatal(err)
	}
	if err := f.Load(ctx); err != nil {
		t.Fatal(err)
	}
	check()
	f.Servers[0] = Feiniu{interruptedListing{f.manager, 3, nil}}
	if err := f.Scan(ctx); err == nil {
		t.Fatal("accepted a missing page")
	}
	check()

	f.Servers[0] = Feiniu{f.manager}
	for _, listing := range [][]feiniu.Song{
		append(slices.Clone(plain), fresh, fresh), // the count is right, but a row was displaced
		slices.Concat(plain, cuts, []feiniu.Song{fresh}),
		slices.Concat(cuts, plain, []feiniu.Song{fresh}),
	} {
		f.sync(t, listing)
		if r := f.Status().Last; r.Added != 0 || r.Removed != 0 || r.CuePending != 0 {
			t.Fatal(r)
		}
		check()
	}
	// One stable listing can replace the cuts and DTS with real originals.
	f.sync(t, append(slices.Clone(plain), fresh))
	refs.check(t, f, 0, "fn:g1")
	for _, old := range before {
		got, ok := f.Track(old.ID)
		if !ok || got.Path != old.Path || got.GUID != old.GUID || got.Cue != nil || got.Format != old.Cue.Source.Format ||
			!got.Favorite || got.DurationMS != 0 || got.Size != old.Cue.Source.Size || f.IsCue(got.GUID) {
			t.Fatal(old, got)
		}
		resp, err := f.manager.Open(ctx, got.GUID, "")
		if err != nil {
			t.Fatal(got, err)
		}
		resp.Body.Close()
	}
	if r := f.Status().Last; r.CuePending != 0 || r.Removed != 0 || f.CueCache.(*fakeCueCache).verified != len(cuts) || f.probes.Load() != 0 {
		t.Fatal(r)
	}
	if files, err := f.st.FeiniuCueFiles(ctx, f.CueCache.Scope()); err != nil || len(files) != 0 {
		t.Fatal(err, files)
	}
}

func TestFeiniuRecentImportCannotReplaceVerifiedWMA(t *testing.T) {
	f := newRecoveryNAS(t, nil)
	s := song(1, "清风", "海岸", "清风.wma")
	s.Cue, s.Duration = true, 3960
	f.list.Store([]feiniu.Song{s})
	finishCueScan(t, f.Library, 1)
	before, ok := f.ByPath("fn:g1")
	if !ok || before.Cue == nil {
		t.Fatal(before)
	}
	s.Cue = false
	newSong := song(2, "小径", "海岸", "小径.wma")
	f.list.Store([]feiniu.Song{s, newSong})
	// The write can also arrive after verification committed but before Load.
	l := New(f.Dir(), f.st, f.log)
	l.Servers, l.CueCache = f.Servers, f.CueCache
	got, _, ok := l.AwaitImportedTrack(t.Context(), newSong.Title, "海岸", newSong.Audio.Path, []string{KindFeiniu}, 3*time.Second)
	if !ok || got.GUID != newSong.GUID || got.Format != "wma" {
		t.Fatal(got)
	}
	if err := f.Load(t.Context()); err != nil {
		t.Fatal(err)
	}
	if got, ok := f.Track(before.ID); !ok || got.Cue == nil || got.Cue.Version != before.Cue.Version || !f.IsCue(s.GUID) {
		t.Fatal(got)
	}
}
