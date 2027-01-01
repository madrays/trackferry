package cast

import (
	"context"
	"errors"
	"log/slog"
	"slices"
	"testing"
	"time"

	"trackferry/internal/tv"
)

func TestFailedPreparationKeepsPlaying(t *testing.T) {
	fast(t)
	r := &fakeRenderer{}
	p := newPlayer("dlna-test", "test", r, tv.NewRemote(), func(_ context.Context, ref tv.Ref) (Media, error) {
		if ref.ID == 2 {
			return Media{}, errors.New("conversion failed")
		}
		return Media{Title: ref.Title, URL: ref.Title}, nil
	}, slog.Default())
	load := func(id int64) error {
		return p.do(t.Context(), tv.Command{Action: "load", Items: []tv.Ref{{ID: id, Title: "old"}}})
	}
	if load(1) != nil || load(2) == nil || p.queue[0].ID != 1 || len(r.titles()) != 1 {
		t.Fatal(p.queue, r.titles())
	}
}

func TestEndDuringPreparationCannotAdvanceTheReplacement(t *testing.T) {
	fast(t)
	r := &fakeRenderer{}
	var p *player
	p = newPlayer("cast-test", "test", r, tv.NewRemote(), func(_ context.Context, ref tv.Ref) (Media, error) {
		if ref.ID == 2 {
			p.mu.Lock()
			p.observe(Status{State: Finished})
			p.mu.Unlock()
		}
		return Media{Title: ref.Title, URL: ref.Title}, nil
	}, slog.Default())
	ctx := t.Context()
	if err := p.do(ctx, tv.Command{Action: "load", Items: []tv.Ref{{ID: 1, Title: "old"}}}); err != nil {
		t.Fatal(err)
	}
	if err := p.do(ctx, tv.Command{Action: "load", Mode: "order", Items: []tv.Ref{{ID: 2, Title: "new"}, {ID: 3, Title: "later"}}}); err != nil {
		t.Fatal(err)
	}
	p.jobs <- job{cmd: &tv.Command{ID: "barrier", Action: "mode", Mode: "order"}}
	go p.work(ctx)
	deadline := time.Now().Add(2 * time.Second)
	for {
		p.mu.Lock()
		done := p.result != nil && p.result.ID == "barrier"
		p.mu.Unlock()
		if done {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("command timed out")
		}
		time.Sleep(time.Millisecond)
	}
	if got := r.titles(); !slices.Equal(got, []string{"old", "new"}) {
		t.Fatal(got)
	}
	p.ended(ctx)
	p.ended(ctx)
	if !p.finished || !slices.Equal(r.titles(), []string{"old", "new", "later"}) {
		t.Fatal(p.finished, r.titles())
	}
}
