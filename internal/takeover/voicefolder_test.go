package takeover

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"testing"

	"trackferry/internal/library"
	"trackferry/internal/lists"
	"trackferry/internal/routing"
	"trackferry/internal/store"
	"trackferry/internal/stream"
)

// A folder asked for by voice goes on as the speaker is set to: mixed in shuffle, as one put on
// from the page, and in its own order otherwise or when the words ask for that.
func TestVoiceFolderFollowsThePlayMode(t *testing.T) {
	const n = 60
	d, sp, _, _ := queueSetup(t)
	ctx := context.Background()
	dir := t.TempDir()
	if err := os.MkdirAll(filepath.Join(dir, "华语", "故事"), 0o755); err != nil {
		t.Fatal(err)
	}
	rows := make([]store.TrackRow, n)
	for i := range rows {
		path := fmt.Sprintf("华语/%03d.mp3", i+1)
		if i >= n/2 {
			path = fmt.Sprintf("华语/故事/%03d.mp3", i+1)
		}
		rows[i] = store.TrackRow{Path: path, Title: fmt.Sprintf("虚构歌曲%03d", i+1), Format: "mp3", DurationMS: 200000}
		if err := os.WriteFile(filepath.Join(dir, filepath.FromSlash(path)), []byte{0xff, 0xfb, 0x90, 0x64}, 0o644); err != nil {
			t.Fatal(err)
		}
	}
	if err := d.Store.SaveTracks(ctx, 1, rows, nil); err != nil {
		t.Fatal(err)
	}
	lib := library.New(dir, d.Store, d.Log)
	if err := lib.Load(ctx); err != nil {
		t.Fatal(err)
	}
	shelf := &lists.Service{Lib: lib, St: d.Store, Log: d.Log}
	router := &routing.Router{Library: lib, Lists: shelf, Log: d.Log, Openable: func(string) bool { return true }}
	d.Router, d.Next, d.Streams = router, router.Next, stream.New("http://nas", dir)
	node := lib.Snapshot().FindFolders("华语")[0]
	// Left out of random music: that is about songs picked by themselves. A folder that is asked
	// for plays whole, here as from the page.
	if err := shelf.SetRandomExcluded(ctx, lists.FolderKey(lib.Snapshot().FindFolders("故事")[0].ID), true); err != nil {
		t.Fatal(err)
	}
	var order []int64
	for tr := range lib.Snapshot().FolderRows(node.ID, true, "source") {
		order = append(order, tr.ID)
	}
	if len(order) != n {
		t.Fatal(len(order))
	}
	dev, err := d.Store.Device(ctx, "d1")
	if err != nil {
		t.Fatal(err)
	}
	// round is what plays, from the song that is on until the list has been through.
	round := func(t *testing.T, mode, say string) (got []int64) {
		t.Helper()
		if err := d.Store.SetSetting(ctx, settingMode+"d1", mode); err != nil {
			t.Fatal(err)
		}
		if _, err := d.Ask(ctx, dev, say); err != nil {
			t.Fatal(err)
		}
		q := d.queued("d1")
		if !slices.Equal(q.order, order) {
			t.Fatal("原来的顺序没有留下", q.order)
		}
		got = append(got, sp.last().Song.TrackID)
		if q.ids[q.pos] != got[0] {
			t.Fatal("列表指的不是正在放的那首")
		}
		for len(got) < n {
			rt, ok := d.step(q, 1, false)
			if !ok {
				break
			}
			got = append(got, rt.TrackID)
		}
		return got
	}
	from := func(at int) []int64 { return append(slices.Clone(order[at:]), order[:at]...) }
	mixed := func(t *testing.T, got []int64, at int) {
		t.Helper()
		if got[0] != order[at] {
			t.Fatal("第一首变了", got[0], order[at])
		}
		if slices.Equal(got, from(at)) {
			t.Fatal("随机时仍按目录顺序放")
		}
		sorted, all := slices.Sorted(slices.Values(got)), slices.Sorted(slices.Values(order))
		if !slices.Equal(sorted, all) {
			t.Fatal("一轮里有重复或漏掉的", got)
		}
	}

	t.Run("随机", func(t *testing.T) {
		mixed(t, round(t, ModeShuffle, "播放华语文件夹"), 0)
		mixed(t, round(t, ModeShuffle, "随机播放华语文件夹"), 0)
	})
	t.Run("其他方式和说了顺序的不变", func(t *testing.T) {
		for _, c := range [][2]string{{ModeLoop, "播放华语文件夹"}, {ModeOrder, "播放华语文件夹"}, {ModeOne, "播放华语文件夹"},
			{ModeShuffle, "顺序播放华语文件夹"}, {ModeShuffle, "循环播放华语文件夹"}} {
			if got := round(t, c[0], c[1]); !slices.Equal(got, order) {
				t.Fatal(c, got)
			}
		}
	})
	// Remembered: the song it was left at comes first.
	remember := func(ordered bool) {
		t.Helper()
		if err := shelf.SetPlaylistListening(ctx, lists.FolderKey(node.ID), lists.Listening{Remember: true, Ordered: ordered}); err != nil {
			t.Fatal(err)
		}
		if err := shelf.RecordPlaylistProgress(ctx, lists.FolderPlaybackKey(node.ID, true), store.PlaylistProgress{TrackID: order[40], Position: 42000, SessionMS: 1, SampleMS: 1}); err != nil {
			t.Fatal(err)
		}
	}
	t.Run("续播", func(t *testing.T) {
		remember(false)
		mixed(t, round(t, ModeShuffle, "播放华语文件夹"), 40)
		if got := round(t, ModeLoop, "播放华语文件夹"); !slices.Equal(got, from(40)) {
			t.Fatal(got)
		}
	})
	t.Run("文件夹设了按顺序放", func(t *testing.T) {
		remember(true)
		if got := round(t, ModeShuffle, "播放华语文件夹"); !slices.Equal(got, order[40:]) {
			t.Fatal(got)
		}
	})
}
