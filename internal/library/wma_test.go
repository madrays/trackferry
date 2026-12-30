package library

import (
	"testing"

	"trackferry/internal/feiniu"
	"trackferry/internal/store"
)

func TestFeiniuWMARecognition(t *testing.T) {
	for _, tc := range []struct {
		file, format, container, codec string
	}{
		{" 风铃.WmA  ", "asf", "", ""},
		{"风铃", " Wma ", "", ""},
		{"风铃", "", " wMA\t", ""},
		{"风铃.asf", "asf", "", " WMA "},
		{"风铃.asf", "", "", "wmav1"},
		{"风铃.wav", "", "", " WMAv2 "},
		{"风铃", "wav", "", "wmaPRO"},
		{"风铃.flac", "", "", "WmaLossless"},
		{"风铃", "", "asf", "wmavoice"},
	} {
		s := song(1, "", "海岸", tc.file)
		s.Audio.Format, s.Audio.Container, s.Audio.Codec = tc.format, tc.container, tc.codec
		row, why := remoteRow(s)
		if why != "" || row.Cue == nil || !row.Cue.Source.WMA || row.Cue.Source.DTS ||
			row.Cue.Source.Format != "wma" || row.Format != "mp3" || row.Title != "风铃" {
			t.Errorf("%+v: %+v %q", tc, row, why)
		}
	}
	for _, ext := range []string{"wam", "asf", "ape", "dsf", "dff", "aiff", "wma.bak"} {
		s := song(1, "风铃", "海岸", "风铃."+ext)
		s.Audio.Format, s.Audio.Container, s.Audio.Codec = ext, "asf", "not-wmav2"
		if _, why := remoteRow(s); why != "format" {
			t.Errorf("%s: %q", ext, why)
		}
	}
	if isScannableExt(".wma") || localSkipReason(".wma") != "format" {
		t.Fatal("folder accepted WMA originals")
	}
	conflict := song(1, "风铃", "海岸", "风铃.wma")
	conflict.Audio.Format = " DTS "
	if row, why := remoteRow(conflict); why != "" || row.Cue == nil || !row.Cue.Source.DTS || row.Cue.Source.WMA {
		t.Fatal(row, why)
	}
}

func TestFeiniuWMAUpgradeHidesOldOriginal(t *testing.T) {
	ctx := t.Context()
	l, _ := newLib(t, nil)
	s := song(1, "清风", "海岸", "清风.WMA")
	s.Audio.Format, s.Duration, s.Favorite = "mp3", 3960, true
	l.Servers = []Server{Feiniu{&fakeRemote{linked: true, songs: []feiniu.Song{s}, total: 1}}}
	l.CueCache = &fakeCueCache{}
	old := store.TrackRow{Path: "fn:g1", GUID: s.GUID, FilePath: s.Audio.Path, Format: "mp3", Title: s.Title, Favorite: true}
	if err := l.st.SaveTracks(ctx, 1, []store.TrackRow{old}, nil); err != nil {
		t.Fatal(err)
	}
	if err := l.Load(ctx); err != nil || l.Size() != 0 {
		t.Fatal(err, l.Size())
	}
	if err := l.Scan(ctx); err != nil || l.Size() != 0 || l.Status().Last.CuePending != 1 {
		t.Fatal(err, l.Status().Last)
	}
	if err := l.verifyCues(ctx, <-l.cueJobs); err != nil {
		t.Fatal(err)
	}
	if got, ok := l.ByPath(old.Path); !ok || got.GUID != s.GUID || !got.Favorite || got.Cue == nil || !got.Cue.Source.WMA {
		t.Fatal(got)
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
	if r := f.Status().Last; f.Size() != 2 || r.CuePending != 4 || r.Skipped != 0 || f.probes.Load() != 0 {
		t.Fatal(r, f.Size(), f.probes.Load())
	}
	for _, p := range []string{"fn:g5", "fn:g6"} {
		if row, ok := f.ByPath(p); !ok || row.Cue != nil || row.Size != 999999 {
			t.Fatal(row)
		}
	}
	if err := f.verifyCues(t.Context(), <-f.cueJobs); err != nil {
		t.Fatal(err)
	}
	wma, ok := f.ByPath("fn:g1")
	if !ok || wma.Cue == nil || !wma.Cue.Source.WMA || wma.GUID != "g1" || wma.StreamGUID != "" ||
		!wma.Favorite || wma.Size != 120000 || wma.DurationMS != 3000 || wma.Bits != 0 ||
		wma.Cue.Source.Size != 999999 || wma.Cue.Source.DeclaredMS != 3960 {
		t.Fatal(wma)
	}
	if ref, cut := f.FeiniuListRef(wma.Path); cut || ref != wma.Path || f.OriginalOnly(wma.Path) {
		t.Fatal(ref, cut)
	}
	for _, p := range []string{"fn:g2", "fn:g3"} {
		if row, ok := f.ByPath(p); !ok || row.Cue == nil || row.Cue.Source.Standalone() || row.Cue.Source.Format != "wma" {
			t.Fatal(row)
		}
	}
	if row, ok := f.ByPath("fn:g4"); !ok || row.Cue == nil || !row.Cue.Source.DTS || row.Cue.Source.WMA {
		t.Fatal(row)
	}
	f.sync(t, songs)
	if row, ok := f.ByPath(wma.Path); !ok || row.ID != wma.ID || !row.Favorite || f.Status().Last.CuePending != 0 {
		t.Fatal(row, f.Status().Last)
	}
}

func TestFeiniuWMAFailuresAndRetry(t *testing.T) {
	ctx := t.Context()
	l, _ := newLib(t, nil)
	songs := []feiniu.Song{
		song(1, "纸船", "晴空", "纸船.wma"),
		song(2, "远岛", "晴空", "远岛.wma"),
		song(3, "小径", "晴空", "小径.wma"),
	}
	songs[0].Duration, songs[1].Duration = 3960, 3960
	l.Servers = []Server{Feiniu{&fakeRemote{linked: true, songs: songs, total: len(songs)}}}
	scan := func() *Report {
		t.Helper()
		if err := l.Scan(ctx); err != nil {
			t.Fatal(err)
		}
		if l.Status().Last.CuePending > 0 {
			if err := l.verifyCues(ctx, <-l.cueJobs); err != nil {
				t.Fatal(err)
			}
		}
		return l.Status().Last
	}
	if r := scan(); l.Size() != 0 || r.SkippedBy[wmaUnavailable] != 2 || r.SkippedBy[wmaNoDuration] != 1 {
		t.Fatal(r)
	}
	cache := &fakeCueCache{failures: map[string]error{"g1": feiniu.ErrCueStart, "g2": feiniu.ErrCueLength}}
	l.CueCache = cache
	if r := scan(); l.Size() != 0 || r.Skipped != 3 || r.SkippedBy[wmaUnavailable] != 1 ||
		r.SkippedBy[wmaBadLength] != 1 || r.SkippedBy[wmaNoDuration] != 1 {
		t.Fatal(r)
	}
	clear(cache.failures)
	songs[1].Audio.Size++
	songs[2].Duration = 3960
	if r := scan(); l.Size() != 3 || r.Skipped != 0 || r.CuePending != 0 {
		t.Fatal(r)
	}
}
