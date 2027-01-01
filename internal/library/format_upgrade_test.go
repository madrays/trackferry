package library

import (
	"testing"

	"trackferry/internal/feiniu"
	"trackferry/internal/store"
	"trackferry/internal/stream"
)

func TestPointerTargetWins(t *testing.T) {
	l, _ := newLib(t, map[string][]byte{"song.mp3.strm": []byte("record.APE"), "record.APE": []byte("MAC "), "cloud.mp3.strm": []byte("https://example.invalid/music.WV?k=1"), "web.ape.strm": []byte("https://example.invalid/file?k=.mp3")})
	s := stream.New("http://example.invalid", l.Dir())
	if err := l.Scan(t.Context()); err != nil {
		t.Fatal(err)
	}
	for name, format := range map[string]string{"song.mp3.strm": "ape", "cloud.mp3.strm": "wv", "web.ape.strm": "ape"} {
		row, ok := l.ByPath(name)
		if !ok || row.Format != format || s.PushError(row) != stream.ErrUnsupported {
			t.Errorf("%s: format=%s, push=%v", name, row.Format, s.PushError(row))
		}
	}
}

func TestDTSReservationOnRepeatedPage(t *testing.T) {
	ctx := t.Context()
	s := song(3, "河畔", "松风", "a.dts")
	s.Duration = 200000
	c := &fakeCueCache{}
	other := song(4, "月色", "松风", "b.dts")
	f := &fakeRemote{linked: true, songs: []feiniu.Song{s, s, other}, total: 3}
	l := legacyCueLibrary(t, map[string]store.CueRejection{listedCueKey(s, c.Scope()): {Reason: "时长不符", Scope: c.Scope(), TrackID: 203}})
	l.Servers, l.CueCache = []Server{Feiniu{f}}, c
	old, _ := remoteRow(s)
	old.ID = 203
	nas := &recoveryNAS{Library: l}
	refs := keepRow(t, nas, old)
	if err := l.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	if row, ok := l.ByPath(old.Path); !ok || row.ID != 203 {
		t.Errorf("duplicate listing assigned %d", row.ID)
	}
	if row, ok := l.ByPath("fn:g4"); !ok || row.Cue == nil || !row.Cue.Source.DTS {
		t.Error("unrelated new DTS missing after duplicate page")
	}
	f.songs, f.total = []feiniu.Song{s, other}, 2
	if err := l.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	if row, ok := l.ByPath(old.Path); !ok || row.ID != 203 {
		t.Fatalf("stable listing assigned %d", row.ID)
	}
	refs.check(t, nas, 0, old.Path)
}

func TestVerifiedAlbumUpgrade(t *testing.T) {
	ctx := t.Context()
	l, _ := newLib(t, nil)
	songs := cueListing(1, "album.flac", 0, 120000)
	songs[1].Duration = 150000
	l.Servers = []Server{Feiniu{&fakeRemote{linked: true, songs: songs, total: 2}}}
	c := &fakeCueCache{}
	l.CueCache = c
	for _, s := range songs {
		row, _ := remoteRow(s)
		row.Cue.Source.Scope = c.Scope()
		row.Cue.CacheID, row.Cue.Version, row.Size, row.SampleRate = s.GUID, "ready", 4800000, 44100
		if err := l.st.SaveTracks(ctx, 1, []store.TrackRow{row}, nil); err != nil {
			t.Fatal(err)
		}
	}
	if err := l.Load(ctx); err != nil {
		t.Fatal(err)
	}
	before, _ := l.ByPath("fn:g1")
	if err := l.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	after, ok := l.Track(before.ID)
	if !ok || after.Cue == nil || *after.Cue != *before.Cue || after.Size != before.Size || l.Status().Last.Added != 0 {
		t.Fatal("lost verified track", before.Cue, after.Cue, l.Status().Last)
	}
}
