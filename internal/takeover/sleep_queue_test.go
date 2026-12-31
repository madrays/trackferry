package takeover

import (
	"context"
	"errors"
	"slices"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/intent"
	"trackferry/internal/online"
	"trackferry/internal/routing"
	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/xiaomi"
)

// Leave a confirmed song on the speaker with one second until sleep.
func sleepQueuePlaying(t *testing.T) (*Dispatcher, *queue, *sleepSpeaker) {
	return sleepQueueWithClock(t, time.Now)
}

func sleepQueueWithClock(t *testing.T, now func() time.Time) (*Dispatcher, *queue, *sleepSpeaker) {
	t.Helper()
	d, _, q, _ := queueSetup(t)
	q.order = slices.Clone(q.ids)
	sp := &sleepSpeaker{fakeSpeaker: newSpeaker()}
	e := New(sp, d.Store, d.Log, DefaultTiming)
	e.now = now
	e.checks = nil // volume retry timers are outside this queue and sleep-timer test
	d.Engine = e
	ctx := t.Context()
	if err := e.StartSleepTimers(ctx, d, nil); err != nil {
		t.Fatal(err)
	}
	r := req(sp.fakeSpeaker)
	r.Kind, r.Track.Length, r.Ended = "push", time.Hour, d.turn(q)
	if _, err := e.Start(ctx, r); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		dev := e.device(q.dev)
		e.CancelRun(q.dev, dev.runID)
		<-dev.runDone
	})
	d.Remember(q.dev, "原曲", "歌手", 1, "")
	time.Sleep(10 * time.Second)
	if err := d.SetVoiceSleepTimer(ctx, q.dev, 1); err != nil {
		t.Fatal(err)
	}
	time.Sleep(59 * time.Second)
	return d, q, sp
}

func TestSleepTimerSkipKeepsPlayingSlot(t *testing.T) {
	for _, action := range []string{"next", "remove", "voice", "shuffle", "inserted"} {
		t.Run(action, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				d, q, sp := sleepQueuePlaying(t)
				ctx := t.Context()
				if action == "shuffle" {
					q.pos, q.mode = len(q.ids)-1, ModeShuffle
				}
				if action == "inserted" && !d.QueueTrack(q.dev, 8, true) {
					t.Fatal("missing queue")
				}
				ids, pos := slices.Clone(q.ids), q.pos
				open := d.Open
				d.Open = func(rt *routing.Route, p online.Player) stream.Opener {
					if got := d.Queue(q.dev); got == nil || got.At != pos+1 {
						t.Errorf("advanced during preparation: %+v", got)
					}
					time.Sleep(6 * time.Second)
					return open(rt, p)
				}
				var err error
				switch action {
				case "voice":
					d.OnCommand(ctx, store.Command{DeviceID: q.dev, Query: "下一首", IntentKind: intent.KindControl, IntentControl: "next", UpstreamMS: time.Now().UnixMilli()}, q.hardware, store.ModeTakeover)
				case "remove":
					err = d.RemoveCurrent(ctx, q.dev)
				default:
					err = d.Skip(ctx, q.dev, 1)
				}
				if action != "voice" && !errors.Is(err, store.ErrSleepConflict) {
					t.Fatal(err)
				}
				if status, _ := sp.PlayStatus(ctx, q.dev); status.Status != xiaomi.PlayPaused || len(sp.urls()) != 1 {
					t.Fatalf("status=%d pushes=%d", status.Status, len(sp.urls()))
				}
				if d.queued(q.dev) != q || q.pos != pos || !slices.Equal(q.ids, ids) || q.aside || action == "inserted" && !q.inserted[8] {
					t.Fatalf("queue after sleep: %v at %d", q.ids, q.pos)
				}
				if action == "next" {
					if err := d.Engine.(*Engine).Press(ctx, q.dev, ControlPlay); err != nil {
						t.Fatal(err)
					}
					time.Sleep(time.Second)
					d.Open = open
					if err := d.Skip(ctx, q.dev, 1); err != nil || q.ids[q.pos] != 2 {
						t.Fatalf("skip after resume: %v at %d", err, q.pos)
					}
					dev := d.Engine.(*Engine).device(q.dev)
					d.Engine.(*Engine).CancelRun(q.dev, dev.runID)
					<-dev.runDone
				}
			})
		})
	}
}

func TestSleepTimerSkipPreservesWishesAndEdits(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		d, q, _ := sleepQueuePlaying(t)
		w := wishOf("先点", nil)
		resolve := w.Route
		w.Route = func(ctx context.Context) (*routing.Route, error) {
			time.Sleep(6 * time.Second)
			if ok, err := d.Want(q.dev, wishOf("后点", nil)); err != nil || !ok {
				t.Fatal(err)
			}
			if !d.QueueTrack(q.dev, 9, true) {
				t.Fatal("missing queue")
			}
			return resolve(ctx)
		}
		if ok, err := d.Want(q.dev, w); err != nil || !ok {
			t.Fatal(err)
		}
		if err := d.Skip(t.Context(), q.dev, 1); !errors.Is(err, store.ErrSleepConflict) {
			t.Fatal(err)
		}
		if got := d.Queue(q.dev); got == nil || !slices.Equal(got.Next, []string{"后点", "先点"}) || q.aside || !slices.Equal(q.ids, []int64{1, 9, 2, 3, 4}) {
			t.Fatalf("after sleep: %+v ids=%v", got, q.ids)
		}
	})
}

func TestSkipCommitsOnlyItsOwnSelection(t *testing.T) {
	for _, edit := range []string{"insert wish", "remove wish", "remove slot"} {
		t.Run(edit, func(t *testing.T) {
			d, sp, q, _ := queueSetup(t)
			if edit != "remove slot" {
				if ok, err := d.Want(q.dev, wishOf("原插播", nil)); err != nil || !ok {
					t.Fatal(err)
				}
			}
			d.Open = func(*routing.Route, online.Player) stream.Opener {
				switch edit {
				case "insert wish":
					if ok, err := d.Want(q.dev, wishOf("新插播", nil)); err != nil || !ok {
						t.Fatal(err)
					}
				case "remove wish":
					if len(q.wishes) != 1 {
						t.Fatal("wish already consumed")
					}
					if err := d.Remove(t.Context(), q.dev, Pick{Wish: q.wishes[0].ID}); err != nil {
						t.Fatal(err)
					}
				case "remove slot":
					if err := d.Remove(t.Context(), q.dev, Pick{Slot: Slot{1, 2}}); err != nil {
						t.Fatal(err)
					}
				}
				return nil
			}
			err := d.Skip(t.Context(), q.dev, 1)
			if edit == "insert wish" {
				if err != nil || len(sp.started) != 1 || sp.last().Song.Title != "原插播" || !slices.Equal(d.Queue(q.dev).Next, []string{"新插播"}) {
					t.Fatal(err, d.Queue(q.dev))
				}
			} else if !errors.Is(err, ErrMoved) || len(sp.started) != 0 || q.pos != 0 || len(q.wishes) != 0 || edit == "remove slot" && slices.Contains(q.ids, 2) {
				t.Fatal(err, d.Queue(q.dev))
			}
		})
	}
}

func TestSleepTimerLatePlaybackLeavesNewQueue(t *testing.T) {
	for _, kind := range []string{"ask", "link", "voice skip", "voice song", "skip"} {
		t.Run(kind, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				d, q, sp := sleepQueuePlaying(t)
				ctx := t.Context()
				dev, err := d.Store.Device(ctx, q.dev)
				if err != nil {
					t.Fatal(err)
				}
				d.Router = &fakeDecider{found: true}
				var fresh *queue
				replace := func() {
					time.Sleep(6 * time.Second)
					fresh = &queue{dev: q.dev, ids: []int64{8, 9}, list: "新列表"}
					d.follow(fresh)
					d.Remember(q.dev, "新曲", "歌手", 8, "")
				}
				switch kind {
				case "ask", "skip":
					d.Open = func(*routing.Route, online.Player) stream.Opener { replace(); return nil }
					if kind == "ask" {
						_, err = d.Ask(ctx, dev, "播放晚潮")
					} else {
						err = d.Skip(ctx, q.dev, 1)
					}
				case "link":
					old := PlaybackRequest(ctx)
					replace()
					h, e := d.Streams.Proxy(nil, "电台", time.Hour)
					if e != nil {
						t.Fatal(e)
					}
					_, err = d.PlayLink(old, dev, "电台", h)
				case "voice song":
					heard := time.Now().UnixMilli()
					replace()
					d.OnCommand(ctx, store.Command{DeviceID: q.dev, Query: "播放晚潮", IntentKind: intent.KindSong, IntentTitle: "晚潮", UpstreamMS: heard}, q.hardware, store.ModeTakeover)
				case "voice skip":
					heard := time.Now().UnixMilli()
					replace()
					d.OnCommand(ctx, store.Command{DeviceID: q.dev, Query: "下一首", IntentKind: intent.KindControl, IntentControl: "next", UpstreamMS: heard}, q.hardware, store.ModeTakeover)
				}
				if kind != "voice skip" && kind != "voice song" && !errors.Is(err, store.ErrSleepConflict) {
					t.Fatal(err)
				}
				if last, ok := d.previous(q.dev); !ok || last.Track != 8 || fresh == nil || d.queued(q.dev) != fresh || fresh.pos != 0 || len(sp.urls()) != 1 {
					t.Fatalf("late request changed playback: %+v queue=%+v", last, d.Queue(q.dev))
				}
				if kind == "voice skip" {
					d.OnCommand(ctx, store.Command{DeviceID: q.dev, Query: "下一首", IntentKind: intent.KindControl, IntentControl: "next", UpstreamMS: time.Now().UnixMilli()}, q.hardware, store.ModeTakeover)
					if fresh.pos != 1 || d.queued(q.dev) != fresh {
						t.Fatal("fresh voice skip failed", d.Queue(q.dev))
					}
				}
				if kind == "ask" {
					d.Open = func(*routing.Route, online.Player) stream.Opener { return nil }
					if _, err := d.Ask(ctx, dev, "播放晚潮"); err != nil || d.queued(q.dev) == fresh {
						t.Fatal("fresh request refused", err)
					}
				}
			})
		})
	}
}

// The deadline can pass between the first check and the engine's final
// admission, even with no other goroutine taking the start lock.
func TestSleepTimerSkipAtCommit(t *testing.T) {
	for _, kind := range []string{"next", "wish", "voice"} {
		t.Run(kind, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				var reads atomic.Int32
				d, q, sp := sleepQueueWithClock(t, func() time.Time {
					now := time.Now()
					if reads.Load() > 0 && reads.Add(1) > 2 {
						return now.Add(2 * time.Second)
					}
					return now
				})
				if kind != "next" {
					if ok, err := d.Want(q.dev, wishOf("插播", nil)); !ok || err != nil {
						t.Fatal(err)
					}
				}
				now := time.Now()
				reads.Store(1)
				if kind == "voice" {
					d.OnCommand(t.Context(), store.Command{DeviceID: q.dev, Query: "下一首", IntentKind: intent.KindControl, IntentControl: "next", UpstreamMS: now.UnixMilli()}, q.hardware, store.ModeTakeover)
				} else if err := d.Skip(t.Context(), q.dev, 1); !errors.Is(err, store.ErrSleepConflict) {
					t.Errorf("skip: %v", err)
				}
				last, ok := d.previous(q.dev)
				if !ok || last.Track != 1 || d.queued(q.dev) != q || q.pos != 0 || q.aside || kind != "next" && len(q.wishes) != 1 || len(sp.urls()) != 1 {
					t.Fatalf("queue=%+v last=%+v wishes=%d pushes=%d", d.Queue(q.dev), last, len(q.wishes), len(sp.urls()))
				}
				time.Sleep(5 * time.Second)
				if p, _ := sp.PlayStatus(t.Context(), q.dev); p.Status != xiaomi.PlayPaused {
					t.Fatal(p)
				}
			})
		})
	}
}

func TestSleepTimerVoiceStopUsesRecognitionTime(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		d, q, sp := sleepQueuePlaying(t)
		e := d.Engine.(*Engine)
		ctx := t.Context()
		old := time.Now().UnixMilli()
		time.Sleep(6 * time.Second)
		r := resumableSleepSong(sp.fakeSpeaker, time.Hour)
		r.Ended = d.After(q.dev, q.hardware, 8, nil, true)
		run, err := e.Start(ctx, r)
		if err != nil {
			t.Fatal(err)
		}
		time.Sleep(10 * time.Second)
		stop := func(at int64) {
			d.OnCommand(ctx, store.Command{DeviceID: q.dev, Query: "别唱了", IntentKind: intent.KindControl, IntentControl: "stop", UpstreamMS: at}, q.hardware, store.ModeTakeover)
			time.Sleep(3 * time.Second)
		}
		d.Remember(q.dev, "新曲", "歌手", 8, "")
		d.OnOther(ctx, q.dev, old, Heard{Audio: true})
		if last, ok := d.previous(q.dev); !ok || last.Track != 8 {
			t.Fatal("late native audio displaced new song")
		}
		stop(old)
		if !e.IsRun(q.dev, run.ID) || d.Queue(q.dev) == nil {
			t.Fatal("late stop cleared new song")
		}
		stop(time.Now().UnixMilli())
		if e.Playing(q.dev) || d.Queue(q.dev) != nil {
			t.Fatal("fresh stop ignored")
		}
	})
}
