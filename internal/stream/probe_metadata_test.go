package stream

import (
	"os/exec"
	"path/filepath"
	"testing"
	"time"
)

func TestInspectRequiresAudioButAllowsMetadataWithoutPackets(t *testing.T) {
	ff := FindFFmpeg("")
	if ff == "" {
		t.Skip("integration test requires ffmpeg")
	}
	reader := NewMP3(ff, t.TempDir(), 0)
	for _, empty := range []bool{false, true} {
		path := filepath.Join(t.TempDir(), "tagged.wav")
		args := []string{"-loglevel", "error", "-f", "lavfi", "-i", "sine=duration=1:sample_rate=48000", "-metadata", "title=水滴"}
		if empty {
			args = append(args, "-frames:a", "0")
		}
		if out, err := exec.CommandContext(t.Context(), ff, append(args, path)...).CombinedOutput(); err != nil {
			t.Fatal(err, string(out))
		}
		m, _, err := reader.Inspect(t.Context(), path)
		if empty {
			if err == nil {
				t.Error("accepted a tag without any audio frames")
			}
		} else if err != nil || m.Title != "水滴" || m.Duration != time.Second || m.SampleRate != 48000 {
			t.Errorf("valid audio with metadata: %+v, %v", m, err)
		}
	}
}
