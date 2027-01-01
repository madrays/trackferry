package takeover

import (
	"context"
	"errors"
	"slices"
	"testing"
	"time"
	"trackferry/internal/intent"
	"trackferry/internal/routing"
	"trackferry/internal/store"
	"trackferry/internal/stream"
)

type extendedStreams struct {
	*wmaStreams
	*stream.Server
}

func (s extendedStreams) SongMP3(ctx context.Context, p, l string, d time.Duration) (*stream.Handle, error) {
	return s.wmaStreams.SongMP3(ctx, p, l, d)
}
func (s extendedStreams) Song(p, l string, d time.Duration) (*stream.Handle, error) {
	return s.wmaStreams.Song(p, l, d)
}
func (s extendedStreams) Proxy(o stream.Opener, l string, d time.Duration) (*stream.Handle, error) {
	return s.Server.Proxy(o, l, d)
}
func (s extendedStreams) WarmMP3(p string) { s.wmaStreams.WarmMP3(p) }
func (s extendedStreams) SongContext(ctx context.Context, p, l string, d time.Duration) (*stream.Handle, error) {
	return s.wmaStreams.SongContext(ctx, p, l, d)
}

func TestMixedPushKeepsLocalQueueAndPosition(t *testing.T) {
	d, sp, f, dev, _ := wmaSetup(t)
	ctx := t.Context()
	lib := d.Router.(*routing.Router).Library
	s := stream.New("", t.TempDir())
	s.MP3 = stream.NewMP3("", t.TempDir(), 0)
	d.Streams = extendedStreams{f, s}
	d.MP3 = nil
	rows := []store.TrackRow{{Title: "岸边", Artist: "风帆", Path: "a.ape", Format: "ape", DurationMS: 90000}, {Title: "岸边", Artist: "风帆", Path: "b.mp3", Format: "mp3", DurationMS: 90000}}
	if err := d.Store.SaveTracks(ctx, 2, rows, nil); err != nil {
		t.Fatal(err)
	}
	if err := lib.Load(ctx); err != nil {
		t.Fatal(err)
	}
	a, _ := lib.ByPath("a.ape")
	b, _ := lib.ByPath("b.mp3")
	items := []Item{{ID: 2}}
	for range 48 {
		items = append(items, Item{ID: a.ID})
	}
	items = append(items, Item{ID: b.ID})
	if _, err := d.ReceiveContinuation(ctx, dev, items, 0, 0, Continuation{Mode: ModeOrder}); err != nil {
		t.Fatal(err)
	}
	if _, err := d.Receive(ctx, dev, items, 1, 0); !errors.Is(err, stream.ErrUnsupported) || len(sp.started) != 1 {
		t.Fatal(err, len(sp.started))
	}
	sp.last().Ended(EndPlayed)
	if sp.last().Song.TrackID != b.ID {
		t.Fatal(sp.last().Song)
	}
	back, index := d.Snapshot(dev.DeviceID, Item{ID: b.ID})
	if index != len(items)-1 || len(back) != len(items) || back[1].ID != a.ID {
		t.Fatal(index, back)
	}
	if _, err := d.PlayCollection(ctx, dev, "顺序", items, 1, 3000, Continuation{Resumed: true, Mode: ModeOrder}); err != nil || sp.last().Song.TrackID != b.ID {
		t.Fatal(err)
	}
	if _, err := d.PlayList(ctx, dev, "列表", []int64{a.ID, a.ID}, 0); !errors.Is(err, stream.ErrUnsupported) {
		t.Fatal(err)
	}
	if got := d.SpeakerRouter(ctx, dev.DeviceID, d.Router.(*routing.Router)).Decide(ctx, intent.Intent{Kind: intent.KindSong, Title: a.Title, Artist: a.Artist}, a.Title); got.TrackID != b.ID {
		t.Fatal(got)
	}
	s.MP3.FFmpeg = "available"
	f.warmed = nil
	if _, err := d.PlayList(ctx, dev, "列表", []int64{2, a.ID}, 2); err != nil || !slices.Contains(f.warmed, a.Path) {
		t.Fatal(err, f.warmed)
	}
	sp.last().Ended(EndPlayed)
	if !sp.last().Song.MP3 || sp.last().Song.TrackID != a.ID {
		t.Fatal(sp.last().Song)
	}
	f.fail = errors.New("failed")
	n := len(sp.started)
	if _, err := d.Receive(ctx, dev, items, 1, 0); !errors.Is(err, stream.ErrConversion) || len(sp.started) != n {
		t.Fatal(err)
	}
}
