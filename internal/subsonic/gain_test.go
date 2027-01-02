package subsonic

import (
	"encoding/json"
	"testing"
)

func TestOptionalReplayGain(t *testing.T) {
	var s Song
	if err := json.Unmarshal([]byte(`{"replayGain":{"trackGain":-4.5,"trackPeak":0.9,"albumGain":"0 dB","albumPeak":"not supplied"}}`), &s); err != nil {
		t.Fatal(err)
	}
	g := s.Gain()
	if g.TrackGain == nil || *g.TrackGain != -4.5 || g.TrackPeak == nil || *g.TrackPeak != .9 || g.AlbumGain == nil || *g.AlbumGain != 0 || g.AlbumPeak != nil {
		t.Fatal(g)
	}
}
