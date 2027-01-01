package cast

import (
	"context"
	"errors"
	"log/slog"
	"slices"
	"testing"

	"trackferry/internal/tv"
)

func TestMixedReceiverQueue(t *testing.T) {
	fast(t)
	for _, id := range []string{"dlna-demo", "cast-demo"} {
		r := &fakeRenderer{}
		p := newPlayer(id, "测试", r, tv.NewRemote(), func(ctx context.Context, ref tv.Ref) (Media, error) {
			if ref.ID == 9 {
				return Media{}, errors.New("failed conversion")
			}
			if ref.ID == 2 {
				t.Fatal("blocked song reached renderer")
			}
			return Media{Title: ref.Title, URL: "test"}, nil
		}, slog.Default())
		p.check = func(ref tv.Ref) error {
			if ref.ID == 2 {
				return errors.New("blocked")
			}
			return nil
		}
		q := []tv.Ref{{ID: 1, Title: "一"}, {ID: 2}, {ID: 2}, {ID: 2}, {ID: 2}, {ID: 3, Title: "三"}}
		ctx := t.Context()
		load := func(queue []tv.Ref, mode string) error {
			return p.do(ctx, tv.Command{Action: "load", Items: queue, Mode: mode, Position: 5000})
		}
		if err := load(q, "order"); err != nil {
			t.Fatal(err)
		}
		p.ended(ctx)
		if p.index != 5 || !slices.Equal(p.queue, q) {
			t.Fatal(p.index, p.queue)
		}
		if err := p.do(ctx, tv.Command{Action: "previous"}); err != nil || p.index != 0 {
			t.Fatal(p.index, err)
		}
		for _, n := range []int64{2, 9} {
			if err := load([]tv.Ref{{ID: n}}, "order"); err == nil || !slices.Equal(p.queue, q) || p.index != 0 {
				t.Fatal(p.index, err)
			}
		}
		if err := load(q, "shuffle"); err != nil {
			t.Fatal(err)
		}
		p.ended(ctx)
		if p.queue[p.index].ID != 3 {
			t.Fatal(p.queue, p.index)
		}
		if err := p.do(ctx, tv.Command{Action: "mode", Mode: "loop"}); err != nil || !slices.Equal(p.queue, q) {
			t.Fatal(err, p.queue)
		}
		p.ended(ctx)
		if p.index != 0 {
			t.Fatal(p.index)
		}
	}
}

func TestShufflePinsPlayingSongAcrossBlockedTail(t *testing.T) {
	for range 32 {
		p := &player{mode: "shuffle", index: 1, queue: []tv.Ref{{ID: 1}, {ID: 2}, {ID: 3}}, check: func(ref tv.Ref) error {
			if ref.ID == 3 {
				return errors.New("pending")
			}
			return nil
		}}
		at, ok := p.nextAllowed(1, 1, true)
		if !ok || p.queue[at].ID != 1 || p.queue[0].ID != 2 {
			t.Fatal("played 2, blocked 3", p.queue, at)
		}
	}
}
