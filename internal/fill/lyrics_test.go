package fill

import (
	"context"
	"path/filepath"
	"testing"
	"time"

	"trackferry/internal/online"
	"trackferry/internal/store"
)

type lyricSource struct {
	online.Source
	name, text string
	result     online.Candidate
	searchErr  error
	lyricErr   error
	cancel     context.CancelFunc
}

func (s lyricSource) Name() string { return s.name }
func (s lyricSource) Search(context.Context, string) ([]online.Candidate, error) {
	if s.searchErr != nil {
		return nil, s.searchErr
	}
	if s.result.ID != "" {
		return []online.Candidate{s.result}, nil
	}
	return []online.Candidate{{Source: s.name, ID: "test", Title: "山", Artist: "海"}}, nil
}
func (s lyricSource) Lyrics(context.Context, online.Candidate) (string, error) {
	if s.lyricErr != nil {
		return "", s.lyricErr
	}
	if s.cancel != nil {
		s.cancel()
	}
	return s.text, nil
}

func TestLookLyricsChecksEveryAvailableMetadataSource(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	sources := []online.Source{
		lyricSource{name: "甲", searchErr: context.DeadlineExceeded},
		lyricSource{name: "乙", lyricErr: online.ErrNoLyrics},
		lyricSource{name: "丙", text: ""},
		lyricSource{name: "丁", text: "仅纯文本"},
		lyricSource{name: "戊", text: "[00:01.00]准确时间歌词"},
	}
	svc := online.New(nil, nil, sources...)
	for _, source := range []string{"甲", "乙", "丙", "丁", "戊"} {
		svc.SetEnabled(source, false)
	}
	f := Filler{Online: svc}
	got, from := f.LookLyrics(ctx, "山", "海", 0, "")
	if got != "[00:01.00]准确时间歌词" || from != "戊" {
		t.Fatalf("应遍历关闭的内置平台并优先返回时间歌词，实际 %q %q", got, from)
	}
	if hits, outs := svc.Search(ctx, "山 海"); len(hits) != 0 || len(outs) != len(sources) {
		t.Fatalf("补全不应改变普通搜歌开关，hits=%+v outcomes=%+v", hits, outs)
	}
	if found, outs := svc.Find(ctx, []online.Reading{{Title: "山", Artist: "海"}}, "山 海"); found != nil || len(outs) != len(sources) {
		t.Fatalf("补全不应改变播放查询开关，found=%+v outcomes=%+v", found, outs)
	}
	for _, health := range svc.Health() {
		if health.Enabled {
			t.Fatalf("补全不应切换来源设置：%+v", health)
		}
	}
}

func TestMetadataLyricsDoesNotUseDisabledOwnServer(t *testing.T) {
	t.Parallel()
	source := ownLyricSource{lyricSource: lyricSource{name: "subsonic-demo", text: "[00:01.00]来源歌词"}}
	svc := online.New(nil, nil, source)
	svc.SetEnabled(source.name, false)
	candidate := online.Candidate{Source: source.name, ID: "test"}
	if _, err := svc.MetadataLyricsOf(t.Context(), candidate); err == nil {
		t.Fatal("关闭的自有服务器不能作为补全候选")
	}
	if hits, outs := svc.Search(t.Context(), "山 海"); len(hits) != 0 || len(outs) != 1 || outs[0].State != online.StateDisabled {
		t.Fatalf("普通搜歌应继续跳过关闭的平台，hits=%+v outcomes=%+v", hits, outs)
	}
	if found, outs := svc.Find(t.Context(), []online.Reading{{Title: "山", Artist: "海"}}, "山 海"); found != nil || len(outs) != 1 || outs[0].State != online.StateDisabled {
		t.Fatalf("播放查找应继续跳过关闭的平台，found=%+v outcomes=%+v", found, outs)
	}
	removed := lyricSource{name: "已移除", text: "歌词"}
	removedSvc := online.New(nil, nil, removed)
	removedSvc.Drop(removed.name)
	if _, err := removedSvc.MetadataLyricsOf(t.Context(), online.Candidate{Source: removed.name, ID: "test"}); err == nil {
		t.Fatal("已移除来源不能作为补全候选")
	}
}

type ownLyricSource struct{ lyricSource }

func (s ownLyricSource) Label() string { return "示例服务器" }
func (s ownLyricSource) Kind() string  { return "subsonic" }
func (s ownLyricSource) Brand() string { return "subsonic" }

func TestLookLyricsRechecksPlainFallback(t *testing.T) {
	t.Parallel()
	own := ownLyricSource{lyricSource{name: "自建", text: "旧歌词"}}
	svc := online.New(nil, nil, own)
	svc.Put(lyricSource{name: "乙", text: "可用歌词", cancel: func() { svc.SetEnabled("自建", false) }})
	f := Filler{Online: svc}
	if got, from := f.LookLyrics(t.Context(), "山", "海", 0, ""); got != "可用歌词" || from != "乙" {
		t.Fatalf("寻找时间歌词期间关闭的自建来源不能用作回退：%q %q", got, from)
	}
}

type slowMetadataSource struct{ lyricSource }

func (s slowMetadataSource) SearchBudget() time.Duration { return 5 * time.Second }
func (s slowMetadataSource) Search(ctx context.Context, _ string) ([]online.Candidate, error) {
	<-ctx.Done()
	return nil, ctx.Err()
}

func TestMetadataSearchFastSourceSurvivesSlowSource(t *testing.T) {
	t.Parallel()
	slow := slowMetadataSource{lyricSource: lyricSource{name: "慢源"}}
	fast := lyricSource{name: "快源", result: online.Candidate{Source: "快源", ID: "fast", Title: "山", Artist: "海"}}
	svc := online.New(nil, nil, slow, fast)
	ctx, cancel := context.WithTimeout(t.Context(), 1800*time.Millisecond)
	defer cancel()
	hits, _ := svc.MetadataSearch(ctx, "山 海", nil)
	if len(hits) != 1 || hits[0].Source != "快源" {
		t.Fatalf("慢源不应挡住快速来源的候选，实际 %+v", hits)
	}
}

func TestMetadataSearchIncludesOnlyDisabledBuiltinsAfterEnabledSources(t *testing.T) {
	t.Parallel()
	enabled := lyricSource{name: "启用", result: online.Candidate{Source: "启用", ID: "on", Title: "山", Artist: "海"}}
	disabled := lyricSource{name: "关闭", result: online.Candidate{Source: "关闭", ID: "off", Title: "山", Artist: "海"}}
	private := ownLyricSource{lyricSource: lyricSource{name: "subsonic-demo", result: online.Candidate{Source: "subsonic-demo", ID: "private", Title: "山", Artist: "海"}}}
	svc := online.New(nil, nil, enabled, disabled, private)
	svc.SetEnabled("关闭", false)
	svc.SetEnabled(private.name, false)
	hits, outcomes := svc.MetadataSearch(t.Context(), "山 海", nil)
	if len(hits) != 2 || hits[0].Source != "启用" || hits[1].Source != "关闭" {
		t.Fatalf("元数据候选应先启用再关闭的内置平台，实际 %+v", hits)
	}
	if len(outcomes) != 3 || outcomes[2].State != online.StateDisabled {
		t.Fatalf("关闭的自有服务器应明确跳过，实际 %+v", outcomes)
	}
	if _, ok := svc.Song("关闭:off"); ok {
		t.Fatal("元数据候选不得登记为播放可选歌曲")
	}
	for _, health := range svc.Health() {
		if health.OK != 0 || health.Failed != 0 {
			t.Fatalf("元数据查询不得改变来源失败统计：%+v", health)
		}
	}
}

func TestCoverFillUsesDisabledBuiltinPlatform(t *testing.T) {
	t.Parallel()
	source := lyricSource{name: "关闭", result: online.Candidate{
		Source: "关闭", ID: "cover", Title: "山", Artist: "海", Album: "专辑", Cover: "cover-id",
	}}
	svc := online.New(nil, nil, source)
	svc.SetEnabled("关闭", false)
	f := Filler{Online: svc}
	if got := f.cover(t.Context(), store.TrackRow{Title: "山", Artist: "海", Album: "专辑"}); got != "cover-id" {
		t.Fatalf("封面补全应能查询关闭的内置平台，实际 %q", got)
	}
}

func TestFillerSettingOffSkipsAutomaticLyricsSearch(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	st, err := store.Open(ctx, filepath.Join(t.TempDir(), "fill-off.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	source := lyricSource{name: "启用", text: "[00:01.00]平台歌词"}
	f := New(nil, st, online.New(nil, nil, source), nil)
	if err := f.SetOn(ctx, false); err != nil {
		t.Fatal(err)
	}
	got, from := f.Lyrics(ctx, store.TrackRow{ID: 1, Title: "山", Artist: "海"})
	if got != "" || from != "" {
		t.Fatalf("总补全开关关闭时不应自动查歌词，实际 %q %q", got, from)
	}
	kept, err := st.TrackFill(ctx, 1)
	if err != nil || !kept.LyricsTried.IsZero() {
		t.Fatalf("总补全关闭时不应记录一次查询，实际 %+v %v", kept, err)
	}
}

func TestLookLyrics(t *testing.T) {
	t.Parallel()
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

func TestFillerLyricsTimeoutPlainNotStored(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	st, err := store.Open(ctx, filepath.Join(t.TempDir(), "t.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	if err := st.SaveTracks(ctx, 1, []store.TrackRow{
		{Path: "a.mp3", Title: "山", Artist: "海"},
		{Path: "b.mp3", Title: "山", Artist: "海"},
	}, nil); err != nil {
		t.Fatal(err)
	}

	// 1. 超时提前结束且只有纯文本：返回给用户但不存库，下次能查到同步歌词
	reqCtx, cancel := context.WithCancel(ctx)
	f := New(nil, st, online.New(nil, nil,
		lyricSource{name: "甲", text: "纯文本", cancel: cancel},
		lyricSource{name: "乙", text: "[00:01.00]同步歌词"},
	), nil)
	got, from := f.Lyrics(reqCtx, store.TrackRow{ID: 1, Title: "山", Artist: "海"})
	if got != "纯文本" || from != "甲" {
		t.Fatalf("超时拿到纯文本应返回给用户，实际 %q %q", got, from)
	}
	kept, err := st.TrackFill(ctx, 1)
	if err != nil {
		t.Fatal(err)
	}
	if kept.Lyrics != "" || !kept.LyricsTried.IsZero() {
		t.Fatalf("超时仅得纯文本不应存库，实际 %+v", kept)
	}
	// 下次不超时应查到同步歌词并存库
	f2 := New(nil, st, online.New(nil, nil,
		lyricSource{name: "甲", text: "纯文本"},
		lyricSource{name: "乙", text: "[00:01.00]同步歌词"},
	), nil)
	if got, from = f2.Lyrics(ctx, store.TrackRow{ID: 1, Title: "山", Artist: "海"}); got != "[00:01.00]同步歌词" || from != "乙" {
		t.Fatalf("下次应找到同步歌词，实际 %q %q", got, from)
	}

	// 2. 正常问完各家只有纯文本：照旧保存
	fPlain := New(nil, st, online.New(nil, nil,
		lyricSource{name: "甲", text: "纯文本甲"},
		lyricSource{name: "乙", text: "纯文本乙"},
	), nil)
	if got, from = fPlain.Lyrics(ctx, store.TrackRow{ID: 2, Title: "山", Artist: "海"}); got != "纯文本甲" || from != "甲" {
		t.Fatalf("正常问完纯文本得到 %q %q", got, from)
	}
	kept2, err := st.TrackFill(ctx, 2)
	if err != nil || kept2.Lyrics != "纯文本甲" {
		t.Fatalf("正常问完只有纯文本应照旧保存，实际 %+v %v", kept2, err)
	}
}
