package api

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"

	"trackferry/internal/feiniu"
	"trackferry/internal/online"
)

func TestTechLabels(t *testing.T) {
	t.Parallel()
	for _, c := range []struct {
		in          online.Tech
		tier, label string
	}{
		{online.Tech{Format: "flac", Bits: 24, SampleRate: 96000}, "hires", "FLAC 24bit 96kHz"},
		{online.Tech{Format: "flac", Bits: 16, SampleRate: 44100}, "lossless", "FLAC 16bit 44.1kHz"},
		{online.Tech{Format: "mp3", Kbps: 320}, "high", "MP3 320k"},
		{online.Tech{Format: "mp3", Kbps: 128}, "standard", "MP3 128k"},
		{online.Tech{Format: "mp3"}, "", "MP3"},
	} {
		if v := viewOf(c.in, true); v.Tier != c.tier || v.Label != c.label {
			t.Errorf("%+v: %s %q", c.in, v.Tier, v.Label)
		}
	}
}

func TestTechReplayGain(t *testing.T) {
	t.Parallel()
	s := sourceServer(t)
	s.Feiniu = &feiniu.Manager{}
	handler := s.Handler()
	row, _ := s.Library.Track(1)
	path := s.Library.File(row.Path)
	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		t.Fatal(err)
	}
	var frames []byte
	for _, tag := range []string{"REPLAYGAIN_TRACK_GAIN\x00-4 dB", "REPLAYGAIN_TRACK_PEAK\x000.92", "REPLAYGAIN_ALBUM_GAIN\x000 dB"} {
		f := append([]byte("TXXX\x00\x00\x00"), byte(len(tag)+1), 0, 0, 3)
		frames = append(frames, append(f, tag...)...)
	}
	header := append([]byte("ID3\x03\x00\x00\x00\x00\x00"), byte(len(frames)))
	if err := os.WriteFile(path, append(header, frames...), 0600); err != nil {
		t.Fatal(err)
	}
	read := func(id string) map[string]any {
		w, _ := doJSONReq(t, handler, "GET", "/api/tech?gain=1&track="+id, nil, s.web.ck, "")
		var v map[string]any
		if err := json.Unmarshal(w.Body.Bytes(), &v); err != nil || w.Code != 200 {
			t.Fatal(w.Body.String())
		}
		return v
	}
	if v := read("1"); v["replay_gain_db"] != -4.0 || v["replay_peak"] != .92 || v["replay_album_gain_db"] != 0.0 || v["replay_album_peak"] != nil {
		t.Fatal(v)
	}
	if v := read("2"); v["replay_gain_db"] != nil || v["replay_peak"] != nil {
		t.Fatal(v)
	}
}
