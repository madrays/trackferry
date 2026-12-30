package feiniu

import (
	"bytes"
	"errors"
	"io"
	"os"
	"slices"
	"testing"

	"trackferry/internal/stream"
)

func TestWMAOriginalAndRequestedMP3(t *testing.T) {
	f := &converter{rate: 44100, pieces: []int{77, 76, 20}}
	m := f.serve(t)
	ctx := t.Context()
	s := Song{GUID: "song"}
	s.Audio.Path, s.Audio.Codec = "风铃.wav", " WMAv2 "
	m.markCue(m.cl, []Song{s})
	m.recordCues(m.cl, []Song{s}, false)
	resp, err := m.Open(ctx, s.GUID, "bytes=0-3")
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if f.originals != 1 || f.starts != 0 {
		t.Fatal(f.originals, f.starts)
	}
	var out bytes.Buffer
	if _, err := m.MP3(ctx, s.GUID, 320, f.rate, &out); err != nil || out.Len() != 173*len(frame(f.rate, 320)) ||
		!slices.Equal(f.startedGUIDs, []string{s.GUID}) || f.originals != 1 {
		t.Fatal(err, out.Len(), f.startedGUIDs, f.originals)
	}
}

func TestWMACueOriginalGuard(t *testing.T) {
	f := &converter{rate: 44100}
	m := f.serve(t)
	ctx := t.Context()
	s := Song{GUID: "song", Cue: true}
	s.Audio.Path, s.Audio.Codec = "风铃.wav", " WMAv2 "
	// An old recovered single can still be indexed when a playlist arrives.
	m.IndexedSingle = func(guid, key string) bool { return guid == s.GUID }
	for _, full := range []bool{false, true} {
		m.recordCues(m.cl, []Song{s}, full)
		m.recordCues(m.cl, []Song{{GUID: s.GUID}}, false)
		if _, err := m.Open(ctx, s.GUID, "bytes=0-3"); !errors.Is(err, ErrCue) {
			t.Fatal(err)
		}
		if _, err := m.CueHeader(ctx, s.GUID, "wav", 900000); !errors.Is(err, ErrCue) {
			t.Fatal(err)
		}
		if lyric, err := m.Lyrics(ctx, s.GUID); err != nil || lyric != "single lyric" {
			t.Fatal(lyric, err)
		}
	}
	m.IndexedSingle = nil
	if _, err := m.MP3(ctx, s.GUID, 128, f.rate, io.Discard); !errors.Is(err, ErrCue) {
		t.Fatal(err)
	}
	if f.originals != 0 || f.starts != 0 {
		t.Fatal(f.originals, f.starts)
	}
	s.Cue = false
	m.markCue(m.cl, []Song{s})
	if !m.isCue(s.GUID) {
		t.Fatal("an unfinished listing released the album")
	}
	m.recordCues(m.cl, []Song{{GUID: s.GUID, Cue: true}}, false)
	m.ConfirmOriginals(func(guid string) bool { return guid == s.GUID })
	if !m.isCue(s.GUID) {
		t.Fatal("ignored a conflicting cut from a partial listing")
	}
	m.markCue(m.cl, []Song{s})
	m.ConfirmOriginals(func(guid string) bool { return guid == s.GUID })
	if m.isCue(s.GUID) {
		t.Fatal("ordinary WMA still blocked after a fresh listing")
	}
}

func TestWMACueCacheRebuildWithoutFFmpeg(t *testing.T) {
	ctx := t.Context()
	f := &converter{rate: 44100, pieces: []int{77, 76, 20}}
	c, src := testCueCache(t, f, 4520)
	c.MP3 = stream.NewMP3("", t.TempDir(), 1<<20)
	src.Format = "wma"
	const guid = "wma-cut"
	cue, n, got, err := c.Verify(ctx, guid, src)
	want := bytes.Repeat(frame(44100, 320), 173)
	if err != nil || got.Duration.Milliseconds() != 4519 || got.SampleRate != 44100 || n != int64(len(want)) {
		t.Fatal(cue, n, got, err)
	}
	path, ok := c.MP3.Cached(cueKey(guid, cue))
	if !ok {
		t.Fatal("missing MP3")
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	h, err := c.Open(ctx, guid, cue, n)
	if err != nil {
		t.Fatal(err)
	}
	data, err := io.ReadAll(io.NewSectionReader(h, 1024, 456))
	h.Close()
	f.mu.Lock()
	started, originals := slices.Clone(f.startedGUIDs), f.originals
	f.mu.Unlock()
	if err != nil || !bytes.Equal(data, want[1024:1480]) || !slices.Equal(started, []string{guid, guid}) || originals != 0 {
		t.Fatal(err, started, originals)
	}
	c.Manager.mu.Lock()
	c.Manager.ses.User = "other"
	c.Manager.mu.Unlock()
	if _, err := c.Open(ctx, guid, cue, n); !errors.Is(err, ErrNotLinked) {
		t.Fatal("shared cached audio across accounts", err)
	}
}

func TestWMACueIncompleteConversionLeavesNoCache(t *testing.T) {
	f := &converter{rate: 44100, pieces: []int{77, 76, 20}, lost: map[int]bool{2: true}}
	c, src := testCueCache(t, f, 4520)
	src.Format = "wma"
	if _, _, _, err := c.Verify(t.Context(), "wma-cut", src); err == nil {
		t.Fatal("accepted a missing segment at 44.1 kHz")
	}
	if entries, err := os.ReadDir(c.MP3.Where()); err != nil || len(entries) != 0 || f.originals != 0 {
		t.Fatal(entries, err, f.originals)
	}
}
