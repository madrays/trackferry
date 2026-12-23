package fill

import (
	"context"
	"testing"

	"trackferry/internal/online"
)

type lyricSource struct {
	online.Source
	name, text string
	cancel     context.CancelFunc
}

func (s lyricSource) Name() string { return s.name }
func (s lyricSource) Search(context.Context, string) ([]online.Candidate, error) {
	return []online.Candidate{{Source: s.name, ID: "test", Title: "山", Artist: "海"}}, nil
}
func (s lyricSource) Lyrics(context.Context, online.Candidate) (string, error) {
	if s.cancel != nil {
		s.cancel()
	}
	return s.text, nil
}

func TestLookLyrics(t *testing.T) {
	const timed = "[0:1,25]风"
	for _, tc := range []struct{ name, first, second, want, from string }{
		{"同步在前", timed, "云", timed, "甲"},
		{"同步在后", "云", timed, timed, "乙"},
		{"纯文本", "雨", "云", "雨", "甲"},
		{"无结果", "", "", "", ""},
		{"中途取消", "雨", timed, "雨", "甲"},
		{"无效时间", "[00:76]雨", timed, timed, "乙"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			t.Parallel()
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			a := lyricSource{name: "甲", text: tc.first}
			if tc.name == "中途取消" {
				a.cancel = cancel
			}
			f := Filler{Online: online.New(nil, nil, a, lyricSource{name: "乙", text: tc.second})}
			if got, from := f.LookLyrics(ctx, "山", "海", 0, ""); got != tc.want || from != tc.from {
				t.Errorf("得到 %q %s", got, from)
			}
		})
	}
}
