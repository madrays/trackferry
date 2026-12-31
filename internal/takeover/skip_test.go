package takeover

import (
	"context"
	"errors"
	"testing"
	"time"

	"trackferry/internal/stream"
)

func TestSkipPastFailedWMA(t *testing.T) {
	d, sp, streams, dev := wmaJumpQueue(t)
	ctx := t.Context()
	if err := d.Skip(ctx, dev.DeviceID, 1); err != nil {
		t.Fatal(err)
	}
	streams.fail = stream.ErrNoConverter
	if err := d.Skip(ctx, dev.DeviceID, 1); !errors.Is(err, errWMAMP3) || len(sp.started) != 2 {
		t.Fatal(err, len(sp.started))
	}
	if err := d.Skip(ctx, dev.DeviceID, 1); err != nil || len(sp.started) != 3 || sp.last().Song.TrackID != 4 {
		t.Fatal(err, sp.last().Song)
	}
}

func TestSkipWhileAddingToTail(t *testing.T) {
	d, sp, streams, dev := wmaJumpQueue(t)
	ctx, cancel := context.WithTimeout(t.Context(), 3*time.Second)
	defer cancel()
	if err := d.Skip(ctx, dev.DeviceID, 1); err != nil {
		t.Fatal(err)
	}
	wait := waitingWMA{streams, make(chan struct{}), make(chan struct{})}
	d.Streams = wait
	done := make(chan error, 1)
	go func() { done <- d.Skip(ctx, dev.DeviceID, 1) }()
	select {
	case <-wait.entered:
	case <-ctx.Done():
		t.Fatal("conversion did not start")
	}
	if !d.QueueTrack(dev.DeviceID, 5, false) {
		t.Fatal("queue disappeared")
	}
	close(wait.release)
	err := <-done
	q := d.queued(dev.DeviceID)
	if err != nil || len(sp.started) != 3 || sp.last().Song.TrackID != 1 || q == nil || q.ids[q.pos] != 1 || q.ids[len(q.ids)-1] != 5 {
		t.Fatal(err, sp.last().Song, d.Queue(dev.DeviceID))
	}
}
