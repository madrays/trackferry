package aimode

import (
	"testing"
	"trackferry/internal/store"
	"trackferry/internal/stream"
)

func TestMusicRejectsIncompatibleOutput(t *testing.T) {
	m, _ := musicCatalog(t)
	if err := m.Store.SaveTracks(t.Context(), 2, []store.TrackRow{{Path: "song.ape", Format: "ape", Title: "测试曲目"}}, nil); err != nil {
		t.Fatal(err)
	}
	if err := m.Router.Library.Load(t.Context()); err != nil {
		t.Fatal(err)
	}
	row, _ := m.Router.Library.ByPath("song.ape")
	m.Streams = stream.New("", t.TempDir())
	for _, kind := range []string{"speaker", "dlna", "chromecast"} {
		for _, next := range []bool{false, true} {
			err := m.submit(t.Context(), musicAction{track: MusicTrack{id: row.ID}, output: musicOutput{kind: kind}, next: next})
			if err != stream.ErrUnsupported {
				t.Fatal(kind, next, err)
			}
		}
	}
}
