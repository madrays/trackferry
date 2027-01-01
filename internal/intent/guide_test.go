package intent

import (
	"slices"
	"testing"
)

func TestGuideTellsTheTruth(t *testing.T) {
	t.Parallel()
	for _, l := range [][]Example{yes, no} {
		for _, e := range l {
			if got := Parse(e.Say); got.Kind != e.Kind {
				t.Errorf("%s is %q, the guide says %q", e.Say, got.Kind, e.Kind)
			}
		}
	}
	for k := range TheGuide().Controls {
		if k == "" {
			t.Error("a listed control is not understood")
		}
	}
	if r := Explain("播放新闻"); r.Why != "not_music" || r.Word != "新闻" || r.Verb != "播放" {
		t.Errorf("%+v", r)
	}
	if r := Explain("今天天气怎么样"); r.Why != "no_verb" {
		t.Errorf("%+v", r)
	}
	if !Silences("别唱了") || Silences("今天几号") {
		t.Error("silences")
	}
}

func TestAnotherVersion(t *testing.T) {
	t.Parallel()
	for q, artist := range map[string]string{"放等什么君的": "等什么君", "播放等什么君唱的": "等什么君", "换等什么君的": "等什么君", "换成等什么君的版本": "等什么君",
		"不是这个，放等什么君的": "等什么君", "不是这个版本，我要等什么君的": "等什么君", "我想听等什么君的": "等什么君", "换个版本": "", "不是这个版本": ""} {
		if in := Parse(q); in.Kind != KindVersion || in.Artist != artist {
			t.Errorf("%s: %+v", q, in)
		}
	}
	for _, q := range []string{"不是这个", "错了", "要不要出门", "听说今天下雨", "换一首", "我要睡觉了", "播放你的背包"} {
		if in := Parse(q); in.Kind == KindVersion {
			t.Errorf("%s: %+v", q, in)
		}
	}
}

func TestCustomNonMusicWords(t *testing.T) {
	t.Parallel()
	t.Cleanup(defaultWords.Apply)
	words := NewNonMusicWords([]string{" 米小圈 ", "小猪佩奇", "故事", "米小圈", "Peppa Pig", ""}, nil)
	words.Apply()
	got := words.Custom
	if len(got) != 3 || got[0] != "米小圈" || got[1] != "小猪佩奇" || got[2] != "Peppa Pig" {
		t.Fatalf("unexpected normalized words: %v", got)
	}
	if in := Parse("播放米小圈上学记"); in.Kind != KindNone {
		t.Fatalf("expected KindNone for custom word, got %+v", in)
	}
	if r := Explain("我想听小猪佩奇"); r.Why != "not_music" || r.Word != "小猪佩奇" {
		t.Fatalf("unexpected explain: %+v", r)
	}
	if in := Parse("播放 peppa pig 第三集"); in.Kind != KindNone {
		t.Fatalf("expected case-insensitive match, got %+v", in)
	}
	if in := Parse("播放周杰伦的晴天"); in.Kind != KindSong {
		t.Fatalf("unrelated song should still parse: %+v", in)
	}
	if g := TheGuide(); len(g.CustomNotMusic) != 3 {
		t.Fatalf("guide missing custom_not_music: %+v", g.CustomNotMusic)
	}
}

func TestEnoughStopsOnlyWhenSpoken(t *testing.T) {
	t.Parallel()
	for _, q := range []string{"关机", "小爱同学，闭嘴", "闭嘴吧", "安静", "别唱了", "不听了", "晚安", "停"} {
		if in := Spoken(q); in.Kind != KindControl || in.Control != "stop" {
			t.Errorf("%s: %+v", q, in)
		}
	}
	for _, q := range []string{"停一下", "停车场在哪", "关机按钮在哪", "电脑怎么关机", "晚安是什么意思", "不要停"} {
		if in := Spoken(q); in.Kind != KindNone {
			t.Errorf("%s: %+v", q, in)
		}
	}
	if in := Spoken("暂停"); in.Control != "pause" {
		t.Errorf("%+v", in)
	}
	if in := Spoken("播放安静"); in.Kind != KindSong || in.Title != "安静" {
		t.Errorf("%+v", in)
	}
	if in := Parse("安静"); in.Kind != KindNone { // typed, it is a song's name
		t.Errorf("%+v", in)
	}
}

func TestNonMusicPresetSwitches(t *testing.T) {
	t.Cleanup(defaultWords.Apply)
	if got := Explain("我想听故事"); got.Word != "故事" || got.Music() {
		t.Fatal(got)
	}
	words := NewNonMusicWords([]string{"晚间", "相声"}, []string{" 相声", "故事", "故事", "未知"})
	words.Apply()
	if !slices.Equal(words.Off, []string{"故事"}) || !slices.Equal(words.Custom, []string{"晚间"}) {
		t.Fatal(words)
	}
	for q, want := range map[string]string{"我想听故事": "", "播放光阴的故事": "", "播放睡前故事": "睡前", "播放相声": "相声", "播放晚间故事": "晚间"} {
		r := Explain(q)
		if r.Word != want || (want == "" && r.Kind != KindSong) || (want != "" && r.Why != "not_music") || Spoken(q) != r.Intent {
			t.Errorf("%s: %+v", q, r)
		}
	}
	g := TheGuide()
	if slices.Contains(g.NotMusic, "故事") || !slices.Contains(g.NotMusic, "睡前") || len(g.NotMusic) != len(nonMusic)-1 {
		t.Fatal(g.NotMusic)
	}
	for _, example := range append(g.Yes, g.No...) {
		if Spoken(example.Say).Kind != example.Kind {
			t.Error(example)
		}
	}
	NewNonMusicWords(nil, nonMusic).Apply()
	if g := TheGuide(); g.NotMusic == nil || len(g.NotMusic) != 0 || !Spoken("播放新闻").Music() {
		t.Fatalf("all disabled: %+v", g.NotMusic)
	}
}
