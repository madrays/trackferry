package online

import (
	"context"
	"testing"
	"testing/synctest"
)

type metadataStub struct {
	Source
	name string
	call func(context.Context)
}

func (p metadataStub) Name() string { return p.name }
func (p metadataStub) Search(ctx context.Context, _ string) ([]Candidate, error) {
	if p.call != nil {
		p.call(ctx)
	}
	return []Candidate{{Source: p.name, ID: "1", Title: "山", Artist: "海"}}, ctx.Err()
}
func (p metadataStub) Lyrics(ctx context.Context, _ Candidate) (string, error) {
	if p.call != nil {
		p.call(ctx)
	}
	return "歌词", ctx.Err()
}

func TestMetadataIndependentOfPlaybackSlots(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s := New(nil, nil, metadataStub{name: "甲"})
		for range cap(s.sem) {
			s.sem <- struct{}{}
		}
		if _, ok := s.MetadataLookup(t.Context(), "山", "海", 0, nil, nil); !ok {
			t.Fatal("播放并发已满时仍应能补封面")
		}
		if hits, _ := s.MetadataSearch(t.Context(), "山 海", nil); len(hits) != 1 {
			t.Fatalf("播放并发已满时仍应能搜歌词：%+v", hits)
		}
	})
}

func TestMetadataRechecksRegistrationAfterWaiting(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		calls := 0
		src := metadataStub{name: "甲", call: func(context.Context) { calls++ }}
		s := New(nil, nil, src)
		for range cap(s.metadataSem) {
			s.metadataSem <- struct{}{}
		}
		done := make(chan bool, 1)
		go func() {
			_, ok := s.MetadataLookup(t.Context(), "山", "海", 0, nil, nil)
			done <- ok
		}()
		synctest.Wait()
		s.Put(src)
		<-s.metadataSem
		if <-done || calls != 0 {
			t.Fatalf("等待期间同名替换后不应再查询旧来源，调用了 %d 次", calls)
		}
	})
}

func TestMetadataRechecksCompletedSources(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s := New(nil, nil, metadataStub{name: "甲"}, metadataStub{name: "乙"}, metadataStub{name: "丙"},
			metadataStub{name: "慢", call: func(ctx context.Context) { <-ctx.Done() }})
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		var hits []Candidate
		var outs []Outcome
		go func() { hits, outs = s.MetadataSearch(ctx, "山 海", nil) }()
		synctest.Wait()
		s.Put(metadataStub{name: "甲"})
		for range breakAfter {
			s.record(s.all()[1], 0, ErrLimited)
		}
		s.SetEnabled("丙", false)
		cancel()
		synctest.Wait()
		if len(hits) != 1 || hits[0].Source != "丙" || len(outs) != 4 || outs[0].Found != 0 || outs[1].State != StateOpen {
			t.Fatalf("慢源取消后只保留仍可用的结果：%+v %+v", hits, outs)
		}
	})
}

func TestMetadataRejectsStaleSongAndLyrics(t *testing.T) {
	s := New(nil, nil, metadataStub{name: "甲"})
	c, ok := s.MetadataLookup(t.Context(), "山", "海", 0, nil, nil)
	if !ok {
		t.Fatal("缺少候选")
	}
	s.Put(metadataStub{name: "甲"})
	if text, err := s.MetadataLyricsOf(t.Context(), c); err == nil || text != "" {
		t.Fatalf("不能把旧候选交给同名新来源：%q %v", text, err)
	}
	s.Put(metadataStub{name: "乙", call: func(context.Context) { s.Drop("乙") }})
	if text, err := s.MetadataLyricsOf(t.Context(), Candidate{Source: "乙", ID: "1"}); err == nil || text != "" {
		t.Fatalf("取词期间来源被移除：%q %v", text, err)
	}
}
