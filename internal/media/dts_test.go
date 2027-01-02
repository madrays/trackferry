package media

import (
	"encoding/hex"
	"os"
	"strconv"
	"strings"
	"testing"
)

func TestDTSWaveDetection(t *testing.T) {
	data, err := os.ReadFile("../../native-core/testdata/dts-wave.tsv")
	if err != nil {
		t.Fatal(err)
	}
	decode := func(s string) []byte {
		if s == "-" {
			return nil
		}
		v, err := hex.DecodeString(s)
		if err != nil {
			t.Fatal(err)
		}
		return v
	}
	for _, line := range strings.Split(strings.TrimSpace(string(data)), "\n")[1:] {
		v := strings.Fields(line)
		off, err := strconv.Atoi(v[3])
		if err != nil {
			t.Fatal(err)
		}
		pcm := make([]byte, 8192)
		copy(pcm, decode(v[2]))
		copy(pcm[off:], decode(v[4]))
		if (DTSWaveOffset(decode(v[1]), pcm, int64(len(pcm))) >= 0) != (v[5] == "1") {
			t.Error(v[0])
		}
	}
}
