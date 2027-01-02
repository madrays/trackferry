package audio

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"testing"
)

func TestReplayGainTags(t *testing.T) {
	t.Parallel()
	var g ReplayGain
	for key, v := range map[string]string{"REPLAYGAIN_TRACK_GAIN": "NaN", "REPLAYGAIN_ALBUM_GAIN": "101 dB", "REPLAYGAIN_TRACK_PEAK": "0", "REPLAYGAIN_ALBUM_PEAK": "+Inf"} {
		g.Tag(key, v)
	}
	if b, _ := json.Marshal(g); string(b) != "{}" {
		t.Fatal(string(b))
	}
	g.Tag("Replaygain_Track_Gain", " 0.00 dB ")
	g.Tag("REPLAYGAIN_TRACK_PEAK", "1.13")
	if g.TrackGain == nil || *g.TrackGain != 0 || g.TrackPeak == nil || *g.TrackPeak != 1.13 {
		t.Fatal(g)
	}
}

func TestReplayGainReaders(t *testing.T) {
	t.Parallel()
	const gain = "replaygain_track_gain"
	const peak = "REPLAYGAIN_TRACK_PEAK"
	check := func(m Meta) {
		t.Helper()
		if m.TrackGain == nil || *m.TrackGain != -3.5 || m.TrackPeak == nil || *m.TrackPeak != .8 {
			t.Fatal(m)
		}
	}
	// FLAC、Vorbis 和 Opus 共用的注释块
	data := binary.LittleEndian.AppendUint32(make([]byte, 4), 2)
	for _, tag := range []string{gain + "=-3.5 dB", peak + "=0.8"} {
		data = append(binary.LittleEndian.AppendUint32(data, uint32(len(tag))), tag...)
	}
	flac := append(minimalFLAC(false)[:42:42], 0x84, 0, 0, byte(len(data)))
	flac[4] = 0
	m, err := readFLAC(bytes.NewReader(append(flac, data...)))
	if err != nil {
		t.Fatal(err)
	}
	check(m)
	var id3 []byte
	for _, tag := range []string{gain + "\x00-3.5 dB", peak + "\x000.8"} {
		frame := append([]byte("TXXX\x00\x00\x00"), byte(len(tag)+1), 0, 0, 3)
		id3 = append(id3, append(frame, tag...)...)
	}
	m = Meta{}
	id3v2(3, 0, id3, &m)
	check(m)
	box := func(name, text string) string {
		return string(binary.BigEndian.AppendUint32(nil, uint32(8+len(text)))) + name + text
	}
	atom := func(name, value string) string {
		return box("----", box("name", string(make([]byte, 4))+name)+box("data", string(make([]byte, 8))+value))
	}
	atoms := atom(gain, "-3.5 DB") + atom(peak, ".8")
	m = Meta{}
	if err := mp4Walk(bytes.NewReader([]byte(atoms)), 0, int64(len(atoms)), &m, 0); err != nil {
		t.Fatal(err)
	}
	check(m)
}
