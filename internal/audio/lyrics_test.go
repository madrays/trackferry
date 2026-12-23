package audio_test

import (
	"fmt"
	"os"
	"strings"
	"testing"

	"trackferry/internal/audio"
	"trackferry/internal/home"
)

func TestNormalizedLyrics(t *testing.T) {
	data, err := os.ReadFile("../../native-core/testdata/lyrics_normalized.tsv")
	if err != nil {
		t.Fatal(err)
	}
	unescape := strings.NewReplacer("\\n", "\n", "\\r", "\r", "\\uFEFF", "\ufeff")
	for _, row := range strings.Split(strings.TrimSpace(string(data)), "\n") {
		fields := strings.Split(row, "\t")
		if len(fields) != 3 && len(fields) != 4 {
			t.Fatalf("歌词用例列数有误 %q", row)
		}
		raw := unescape.Replace(fields[0])
		normalized := audio.NormalizeLyrics(raw)
		if want := unescape.Replace(fields[1]); normalized != want {
			t.Errorf("%q 整理为 %q，期望 %q", raw, normalized, want)
		}
		if again := audio.NormalizeLyrics(normalized); again != normalized {
			t.Errorf("%q 再次整理变成 %q", normalized, again)
		}
		synced, lines := home.Lyrics(normalized)
		if audio.HasTimedLyrics(raw) != synced {
			t.Errorf("%q 时间判断不一致", raw)
		}
		var shown []string
		for _, line := range lines {
			ms := int64(-1)
			if line.T != nil {
				ms = *line.T
			}
			first, _, _ := strings.Cut(line.Text, "\n")
			shown = append(shown, fmt.Sprintf("%d:%s", ms, first))
		}
		if got := strings.Join(shown, "|"); got != fields[2] {
			t.Errorf("HA %q 显示 %q，期望 %q", raw, got, fields[2])
		}
	}
}

func TestLyricsKeepUnknownText(t *testing.T) {
	for _, raw := range []string{
		"1. 从前 (x2) [Live] <3 12:30",
		"00:01:02,000 --> 损坏\n原文",
		"一行足够长的正文不能截掉[00:01]末尾",
		"保留文字[00:01]",
		"[1,2]正文(3,4)\n另一句(5,6)",
		"[00:78]坏时间\n[00:01.000]好时间",
	} {
		if got := audio.NormalizeLyrics(raw); got != raw {
			t.Errorf("%q 被改为 %q", raw, got)
		}
	}
	if got := audio.NormalizeLyrics("[0:2]句\n[offset: + 250 ]"); got != "[00:01.750]句" {
		t.Error(got)
	}
	if audio.HasTimedLyrics("[00:03]\n纯文本") {
		t.Error("空时间行不能代替同步歌词")
	}
}
