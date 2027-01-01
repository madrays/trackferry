package takeover

import (
	"context"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/intent"
	"trackferry/internal/library"
	"trackferry/internal/live"
	"trackferry/internal/media"
	"trackferry/internal/routing"
	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/xiaomi"
)

type wmaStreams struct {
	Streams
	opened, warmed []string
	fail           error
}

func (s *wmaStreams) Song(rel, label string, length time.Duration) (*stream.Handle, error) {
	s.opened = append(s.opened, "song "+rel)
	return &stream.Handle{URL: "http://music.example.com/stream/song.wma", Label: label, Duration: length}, nil
}

func (s *wmaStreams) SongContext(ctx context.Context, rel, label string, length time.Duration) (*stream.Handle, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	return s.Song(rel, label, length)
}

func (s *wmaStreams) SongMP3(_ context.Context, rel, label string, length time.Duration) (*stream.Handle, error) {
	s.opened = append(s.opened, "mp3 "+rel)
	if s.fail != nil {
		return nil, s.fail
	}
	return &stream.Handle{URL: "http://music.example.com/stream/song.mp3", Label: label, Duration: length}, nil
}

func (s *wmaStreams) WarmMP3(rel string) { s.warmed = append(s.warmed, rel) }

func wmaSetup(t *testing.T) (*Dispatcher, *queueStarter, *wmaStreams, store.Device, store.Device) {
	t.Helper()
	ctx := t.Context()
	d, sp, _, _ := queueSetup(t)
	_, err := d.Store.SyncDevices(ctx, []store.DiscoveredDevice{
		{DeviceID: "d1", Hardware: "L05C"}, {DeviceID: "d2", Hardware: "L05C"},
	}, time.Now())
	if err != nil {
		t.Fatal(err)
	}
	a, err := d.Store.Device(ctx, "d1")
	if err != nil {
		t.Fatal(err)
	}
	b, err := d.Store.SetDeviceMode(ctx, "d2", store.ModeTakeover)
	if err != nil {
		t.Fatal(err)
	}
	if err := d.Store.SaveTracks(ctx, 1, []store.TrackRow{
		{Path: "fn:river", GUID: "river", Title: "河边微风", Format: "wma", DurationMS: 90000},
		{Path: "fn:lake", GUID: "lake", Title: "清晨湖畔", Format: "flac", DurationMS: 90000},
	}, nil); err != nil {
		t.Fatal(err)
	}
	lib := library.New(t.TempDir(), d.Store, d.Log)
	if err := lib.Load(ctx); err != nil {
		t.Fatal(err)
	}
	router := &routing.Router{Library: lib, Log: d.Log}
	streams := &wmaStreams{}
	d.Router, d.Next, d.Streams = router, router.Next, streams
	d.MP3 = func(id string) bool {
		dev, err := d.Store.Device(ctx, id)
		if err != nil {
			t.Fatal(err)
		}
		return xiaomi.WantsMP3(dev.Hardware, dev.MP3, dev.MP3Off)
	}
	return d, sp, streams, a, b
}

func TestWMAChoiceIsIndependentOfLossless(t *testing.T) {
	d, sp, s, a, b := wmaSetup(t)
	ctx := t.Context()
	for _, legacy := range []string{"default", "on", "off"} {
		if legacy != "default" {
			if err := d.Store.SetDeviceMP3(ctx, a.DeviceID, legacy == "on"); err != nil {
				t.Fatal(err)
			}
		}
		for _, on := range []bool{false, true, false} {
			if err := d.Store.SetDeviceWMAMP3(ctx, a.DeviceID, on); err != nil {
				t.Fatal(err)
			}
			for _, dev := range []store.Device{a, b} {
				rt, ok := d.Next(1, "")
				if !ok {
					t.Fatal("missing WMA")
				}
				s.opened = nil
				if _, err := d.Push(ctx, dev, rt); err != nil {
					t.Fatal(err)
				}
				wantMP3 := on && dev.DeviceID == a.DeviceID
				want := "song fn:river"
				if wantMP3 {
					want = "mp3 fn:river"
				}
				r := sp.last()
				if !slices.Equal(s.opened, []string{want}) || !r.Track.WMA || r.Track.MP3 != wantMP3 || r.Song.MP3 != wantMP3 || r.Song.TrackID != 1 {
					t.Fatal(legacy, on, dev.DeviceID, s.opened, r.Song)
				}
			}
		}
	}
	// Older implementations of Streams have only Song.
	d.Streams = struct{ Streams }{s}
	s.opened = nil
	rt, _ := d.Next(1, "")
	if _, ok, err := d.TrackOf(b.DeviceID, rt, nil); !ok || err != nil || !slices.Equal(s.opened, []string{"song fn:river"}) {
		t.Fatal(ok, err, s.opened)
	}
}

func TestWMAQueueWarmAndVoiceUseTargetPreference(t *testing.T) {
	d, sp, s, a, b := wmaSetup(t)
	ctx := t.Context()
	if err := d.Store.SetDeviceMP3(ctx, a.DeviceID, false); err != nil {
		t.Fatal(err)
	}
	if err := d.Store.SetDeviceWMAMP3(ctx, a.DeviceID, true); err != nil {
		t.Fatal(err)
	}
	for _, dev := range []store.Device{a, b} {
		if _, err := d.PlayList(ctx, dev, "测试", []int64{2, 1}, 2); err != nil {
			t.Fatal(err)
		}
		sp.last().Ended(EndPlayed)
	}
	if !slices.Equal(s.opened, []string{"song fn:lake", "mp3 fn:river", "mp3 fn:lake", "song fn:river"}) ||
		!slices.Equal(s.warmed, []string{"fn:river", "fn:lake"}) {
		t.Fatal(s.opened, s.warmed)
	}
	s.opened = nil
	for _, dev := range []store.Device{a, b} {
		d.OnCommand(ctx, store.Command{DeviceID: dev.DeviceID, Query: "播放河边微风", IntentKind: intent.KindSong, IntentTitle: "河边微风"}, dev.Hardware, dev.Mode)
	}
	if !slices.Equal(s.opened, []string{"mp3 fn:river", "song fn:river"}) {
		t.Fatal(s.opened)
	}
}

func TestFolderWMAChoiceForPlaybackAndWarmup(t *testing.T) {
	d, _, s, a, b := wmaSetup(t)
	ctx := t.Context()
	const file, pointer = "晨雾.WMA", "现场/溪水.wma.STRM"
	if err := d.Store.SaveTracks(ctx, 2, []store.TrackRow{
		{Path: file, Title: "晨雾", Format: "wma"},
		{Path: pointer, Title: "溪水", Format: "wma"},
	}, nil); err != nil {
		t.Fatal(err)
	}
	lib := d.Router.(*routing.Router).Library
	if err := lib.Load(ctx); err != nil {
		t.Fatal(err)
	}
	if err := d.Store.SetDeviceMP3(ctx, a.DeviceID, false); err != nil {
		t.Fatal(err)
	}
	if err := d.Store.SetDeviceWMAMP3(ctx, a.DeviceID, true); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		dev, path string
		wma, mp3  bool
	}{
		{a.DeviceID, file, true, true},
		{b.DeviceID, file, true, false},
		{a.DeviceID, pointer, false, false},
	} {
		row, ok := lib.ByPath(tc.path)
		if !ok {
			t.Fatal(tc.path)
		}
		s.opened, s.warmed = nil, nil
		d.warm(&queue{dev: tc.dev, ids: []int64{2, row.ID}})
		rt, ok := d.Next(row.ID, "")
		if !ok {
			t.Fatal(tc.path)
		}
		got, ok, err := d.TrackOf(tc.dev, rt, nil)
		want := "song " + tc.path
		var warm []string
		if tc.mp3 {
			want, warm = "mp3 "+tc.path, []string{tc.path}
		}
		if !ok || err != nil || got.WMA != tc.wma || got.MP3 != tc.mp3 ||
			!slices.Equal(s.opened, []string{want}) || !slices.Equal(s.warmed, warm) {
			t.Fatal(tc, err, got.WMA, got.MP3, s.opened, s.warmed)
		}
	}
}

func TestWMAJumpAndHandoffReadLatestPreference(t *testing.T) {
	d, sp, s, a, b := wmaSetup(t)
	ctx := t.Context()
	if err := d.Store.SetDeviceWMAMP3(ctx, a.DeviceID, true); err != nil {
		t.Fatal(err)
	}
	if _, err := d.PlayList(ctx, a, "测试", []int64{2, 1}, 2); err != nil {
		t.Fatal(err)
	}
	if !slices.Equal(s.warmed, []string{"fn:river"}) {
		t.Fatal(s.warmed)
	}
	if err := d.Store.SetDeviceWMAMP3(ctx, a.DeviceID, false); err != nil {
		t.Fatal(err)
	}
	if err := d.Jump(ctx, a.DeviceID, Pick{Slot: Slot{At: 1, ID: 1}}); err != nil || sp.last().Track.MP3 {
		t.Fatal(err, s.opened)
	}
	if err := d.Store.SetDeviceWMAMP3(ctx, b.DeviceID, true); err != nil {
		t.Fatal(err)
	}
	if _, err := d.Receive(ctx, b, []Item{{ID: 1}}, 0, 0); err != nil || !sp.last().Track.MP3 {
		t.Fatal(err, s.opened)
	}
	if !slices.Equal(s.opened, []string{"mp3 fn:lake", "song fn:river", "mp3 fn:river"}) {
		t.Fatal(s.opened)
	}
}

// Playback order is A, B, C (the WMA), D.
func wmaJumpQueue(t *testing.T) (*Dispatcher, *queueStarter, *wmaStreams, store.Device) {
	t.Helper()
	d, sp, streams, dev, _ := wmaSetup(t)
	ctx := t.Context()
	if err := d.Store.SaveTracks(ctx, 2, []store.TrackRow{
		{Path: "fn:shore", GUID: "shore", Title: "岸边", Format: "mp3"},
		{Path: "fn:peak", GUID: "peak", Title: "山顶", Format: "mp3"},
	}, nil); err != nil {
		t.Fatal(err)
	}
	if err := d.Router.(*routing.Router).Library.Load(ctx); err != nil {
		t.Fatal(err)
	}
	d.MP3 = nil
	if err := d.Store.SetDeviceWMAMP3(ctx, dev.DeviceID, true); err != nil {
		t.Fatal(err)
	}
	if _, err := d.PlayList(ctx, dev, "顺序", []int64{2, 3, 1, 4}, 2); err != nil {
		t.Fatal(err)
	}
	return d, sp, streams, dev
}

func TestFailedWMAJumpKeepsPlayingAndFollowsInOrder(t *testing.T) {
	d, sp, streams, dev := wmaJumpQueue(t)
	streams.fail = stream.ErrNoConverter
	err := d.Jump(t.Context(), dev.DeviceID, Pick{Slot: Slot{At: 2, ID: 1}})
	if q := d.Queue(dev.DeviceID); !errors.Is(err, errWMAMP3) || len(sp.started) != 1 || sp.last().Song.TrackID != 2 || q == nil || q.At != 1 {
		t.Fatal(err, len(sp.started), q)
	}
	sp.last().Ended(EndPlayed)
	if q := d.Queue(dev.DeviceID); len(sp.started) != 2 || sp.last().Song.TrackID != 3 || q == nil || q.At != 2 ||
		!slices.Equal(streams.opened, []string{"song fn:lake", "mp3 fn:river", "song fn:shore"}) {
		t.Fatal(sp.last().Song, q, streams.opened)
	}
}

type waitingWMA struct {
	Streams
	entered, release chan struct{}
}

func (s waitingWMA) SongMP3(ctx context.Context, rel, label string, length time.Duration) (*stream.Handle, error) {
	close(s.entered)
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case <-s.release:
		return s.Streams.SongMP3(ctx, rel, label, length)
	}
}

func TestPendingWMAJumpYieldsToNewPlayback(t *testing.T) {
	for _, action := range []string{"jump", "advance", "replace"} {
		t.Run(action, func(t *testing.T) {
			d, sp, streams, dev := wmaJumpQueue(t)
			ctx, cancel := context.WithTimeout(t.Context(), 3*time.Second)
			defer cancel()
			wait := waitingWMA{streams, make(chan struct{}), make(chan struct{})}
			d.Streams = wait
			done := make(chan error, 1)
			go func() { done <- d.Jump(ctx, dev.DeviceID, Pick{Slot: Slot{At: 2, ID: 1}}) }()
			select {
			case <-wait.entered:
			case <-ctx.Done():
				t.Fatal("conversion did not start")
			}
			if q := d.Queue(dev.DeviceID); q == nil || q.At != 1 {
				t.Fatal("moved before conversion finished", q)
			}
			want, at, failure := int64(4), 4, ErrMoved
			switch action {
			case "jump":
				if err := d.Jump(ctx, dev.DeviceID, Pick{Slot: Slot{At: 3, ID: 4}}); err != nil {
					t.Fatal(err)
				}
			case "advance":
				sp.last().Ended(EndPlayed)
				want, at = 3, 2
			case "replace":
				streams.fail = stream.ErrNoConverter
				if _, err := d.PlayList(ctx, dev, "新列表", []int64{4, 3}, 4); err != nil {
					t.Fatal(err)
				}
				at, failure = 1, errWMAMP3
			}
			close(wait.release)
			err := <-done
			if q := d.Queue(dev.DeviceID); !errors.Is(err, failure) || len(sp.started) != 2 || sp.last().Song.TrackID != want || q == nil || q.At != at {
				t.Fatal(err, len(sp.started), sp.last().Song, q)
			}
		})
	}
}

func TestWMAConversionFailureNeverSendsOriginal(t *testing.T) {
	d, sp, s, a, _ := wmaSetup(t)
	ctx := t.Context()
	if err := d.Store.SetDeviceWMAMP3(ctx, a.DeviceID, true); err != nil {
		t.Fatal(err)
	}
	for _, failure := range []error{stream.ErrNotLossless, stream.ErrNoConverter, context.DeadlineExceeded} {
		s.fail, s.opened = failure, nil
		_, err := d.PlayList(ctx, a, "测试", []int64{2, 1}, 1)
		if !errors.Is(err, failure) || !errors.Is(err, errWMAMP3) || len(sp.started) != 0 || !slices.Equal(s.opened, []string{"mp3 fn:river"}) {
			t.Fatal(err, s.opened, sp.started)
		}
	}
	// Lossless conversion still falls back to the original.
	s.opened = nil
	if _, err := d.PlayList(ctx, a, "测试", []int64{2}, 2); err != nil || !slices.Equal(s.opened, []string{"mp3 fn:lake", "song fn:lake"}) {
		t.Fatal(err, s.opened)
	}
	// A spoken skip reports the failure without pushing a second song.
	d.Live = live.New()
	s.opened = nil
	if !d.QueueTrack(a.DeviceID, 1, true) {
		t.Fatal("missing queue")
	}
	d.OnCommand(ctx, store.Command{DeviceID: a.DeviceID, Query: "下一首", IntentKind: intent.KindControl, IntentControl: "next"}, a.Hardware, a.Mode)
	flows := d.Live.Flows()
	if len(flows) != 1 || flows[0].Note != errWMAMP3.Error() || len(sp.started) != 1 || !slices.Equal(s.opened, []string{"mp3 fn:river"}) {
		t.Fatal(flows, s.opened)
	}
}

func TestWMASettingDoesNotOverrideVerifiedAudio(t *testing.T) {
	d, _, _, a, _ := wmaSetup(t)
	if err := d.Store.SetDeviceWMAMP3(t.Context(), a.DeviceID, true); err != nil {
		t.Fatal(err)
	}
	s := stream.New("http://music.example.com", t.TempDir())
	d.Streams = s
	s.RemotePrefixes = []string{"fn:"}
	s.Remote = func(string) (stream.Opener, string) {
		t.Fatal("attempted to send the source file")
		return nil, ""
	}
	var unavailable error
	s.Media = func(string) *media.Representation {
		return &media.Representation{Format: "mp3", Version: "audio", Duration: time.Minute, Size: 3, Open: func(context.Context) (media.Reader, error) {
			if unavailable != nil {
				return nil, unavailable
			}
			data := strings.NewReader("ID3")
			return struct {
				io.ReaderAt
				io.Closer
			}{data, io.NopCloser(data)}, nil
		}}
	}
	for _, source := range []media.CueSource{{Format: "flac"}, {Format: "wma"}, {DTS: true}} {
		rt, _ := d.Next(1, "")
		rt.Match().Cue = &media.Cue{Source: source, CacheID: "verified", Version: "audio"}
		rt.Match().Size = 3
		unavailable = nil
		got, ok, err := d.TrackOf(a.DeviceID, rt, nil)
		if err != nil || !ok || got.WMA || got.MP3 || !strings.HasSuffix(got.URL, ".mp3") {
			t.Fatal(source, err, got)
		}
		unavailable = errors.New("verified track unavailable")
		if _, ok, err := d.TrackOf(a.DeviceID, rt, nil); ok || !errors.Is(err, unavailable) {
			t.Fatal(source, ok, err)
		}
	}
}

type wmaSpeaker struct{ *fakeSpeaker }

func (sp wmaSpeaker) PlayURLWithAPI(_ context.Context, _, _, url, _ string) error {
	sp.mu.Lock()
	defer sp.mu.Unlock()
	sp.pushed = append(sp.pushed, url)
	return sp.playErr
}

type wmaStatusSpeaker struct {
	*fakeSpeaker
	reportsPlaying func() bool
}

func (sp wmaStatusSpeaker) PlayStatus(context.Context, string) (xiaomi.PlayStatus, error) {
	if sp.reportsPlaying != nil && sp.reportsPlaying() {
		return xiaomi.PlayStatus{Status: xiaomi.PlayPlaying, AudioID: xiaomi.OurAudioID, Volume: 40, Position: -1}, nil
	}
	return xiaomi.PlayStatus{Status: xiaomi.PlayPaused, Volume: 40, Position: -1}, nil
}

func (sp wmaStatusSpeaker) PlayerOp(context.Context, string, string) error {
	return errors.New("no reply")
}

func TestShortWMAHeadDoesNotRepeat(t *testing.T) {
	ctx := t.Context()
	d, starts, _, dev, _ := wmaSetup(t)
	if err := d.SetPlayMode(ctx, dev.DeviceID, ModeOne); err != nil {
		t.Fatal(err)
	}
	srv := stream.New("http://music.example.com", t.TempDir())
	srv.RemotePrefixes = []string{"fn:"}
	srv.Remote = func(string) (stream.Opener, string) {
		return func(context.Context, string) (*http.Response, error) {
			return &http.Response{StatusCode: 200, ContentLength: 32, Body: io.NopCloser(strings.NewReader(strings.Repeat("\x00", 32)))}, nil
		}, ".wma"
	}
	d.Streams = srv
	rt, _ := d.Next(1, "")
	rt.DurationMS = 5000
	if _, err := d.Push(ctx, dev, rt); err != nil {
		t.Fatal(err)
	}
	// Run the first request on the fake speaker. Keep subsequent starts in
	// the recorder so even a broken single-song loop ends deterministically.
	req := starts.last()
	sp := wmaStatusSpeaker{fakeSpeaker: newSpeaker()}
	sp.playHook = func() {
		w := httptest.NewRecorder()
		srv.ServeHTTP(w, httptest.NewRequest(http.MethodHead, req.Track.URL, nil))
		if w.Code != 200 || w.Body.Len() != 0 || w.Header().Get("Content-Type") != "audio/x-ms-wma" {
			t.Error(w.Code, w.Header(), w.Body.Len())
		}
	}
	timing := fast
	timing.Guard, timing.MaxWatch = 60*time.Millisecond, 120*time.Millisecond
	timing.Look, timing.LookClose = 5*time.Millisecond, 5*time.Millisecond
	engine := New(sp, d.Store, d.Log, timing)
	ended, done := req.Ended, make(chan End, 1)
	req.Ended = func(how End) {
		ended(how)
		done <- how
	}
	req.PlaybackEvent = func(event PlaybackEvent) { t.Error("unconfirmed playback", event) }
	req.Progress = func(int64, bool) { t.Error("unconfirmed position") }
	run, err := engine.Start(ctx, req)
	if err != nil {
		t.Fatal(err)
	}
	select {
	case how := <-done:
		if how != EndOther || len(starts.started) != 1 || len(sp.urls()) != 1 {
			t.Fatal(how, len(starts.started), len(sp.urls()))
		}
	case <-time.After(3 * time.Second):
		t.Fatal("watch did not finish")
	}
	saved, err := d.Store.Run(ctx, run.ID)
	if err != nil || saved.Outcome != store.OutcomeFetched || strings.Contains(steps(saved), StepEnded) {
		t.Fatal(err, saved.Outcome, steps(saved))
	}
}

func TestWMAWatchAcceptsLatePlaybackButNotFailedStop(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		for _, stuck := range []bool{false, true} {
			start := time.Now()
			sp := wmaStatusSpeaker{fakeSpeaker: newSpeaker(), reportsPlaying: func() bool {
				elapsed := time.Since(start)
				return elapsed >= 3*time.Second && (stuck || elapsed < 8*time.Second)
			}}
			e := New(sp, nil, nil, Timing{Look: time.Second, LookClose: time.Second, MaxWatch: time.Minute})
			r := runner{e: e, ctx: t.Context(), start: start, run: &store.TakeoverRun{}, closed: true,
				req: Request{DeviceID: "d1", Track: Track{WMA: true, Length: 5 * time.Second}}}
			want := EndPlayed
			if stuck {
				want = EndOther
			}
			if how := r.watch(start, false, nil, nil); how != want || time.Since(start) < 8*time.Second {
				t.Fatal(stuck, how, time.Since(start))
			}
		}
	})
}

func TestWMADoesNotResendOrLearnFromPlayerSignals(t *testing.T) {
	for _, tc := range []struct {
		name         string
		mp3, fetched bool
		playing      string
		err          error
	}{
		{name: "no fetch"},
		{name: "paused after fetch", fetched: true},
		{name: "foreign playback", fetched: true, playing: "other"},
		{name: "device refusal", err: &xiaomi.DeviceError{Code: 3012}},
		{name: "lost reply", err: context.DeadlineExceeded},
		{name: "compatible MP3 paused after fetch", mp3: true, fetched: true},
		{name: "compatible MP3 refused", mp3: true, err: &xiaomi.DeviceError{Code: 3012}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ctx := t.Context()
			e, sp, st := setup(t)
			if _, err := st.SyncDevices(ctx, []store.DiscoveredDevice{{DeviceID: "d1", Hardware: "L05C"}}, time.Now()); err != nil {
				t.Fatal(err)
			}
			if err := st.SetDeviceWMAMP3(ctx, "d1", tc.mp3); err != nil {
				t.Fatal(err)
			}
			if err := st.SetDeviceRouteLearned(ctx, "d1", store.RouteHome, 1); err != nil {
				t.Fatal(err)
			}
			if err := st.SetDevicePlayAPILearned(ctx, "d1", store.PlayAPIMusic, 1); err != nil {
				t.Fatal(err)
			}
			e.sp = prompt{wmaSpeaker{sp}}
			e.timing.Guard, e.timing.MaxWatch = 60*time.Millisecond, 120*time.Millisecond
			e.timing.Look, e.timing.LookClose = 5*time.Millisecond, 5*time.Millisecond
			sp.playErr, sp.playing = tc.err, tc.playing
			if tc.fetched {
				close(sp.fetch)
			}
			ext := ".wma"
			if tc.mp3 {
				ext = ".mp3"
			}
			tr := Track{
				URL: "http://192.168.1.10/stream/song" + ext, Route: store.RouteHome,
				AltURL: "https://music.example.com/stream/song" + ext, AltRoute: store.RouteAway,
				WMA: true, MP3: tc.mp3, Fetched: sp.fetch, Length: time.Minute,
				Resume: func(context.Context, time.Duration) (Track, time.Duration, error) {
					t.Error("unexpected automatic restart")
					return Track{}, 0, ErrCannotSeek
				},
			}
			done := make(chan End, 1)
			_, err := e.Start(ctx, Request{DeviceID: "d1", Hardware: "L05C", Kind: "push", Follows: true, Track: tr, Ended: func(h End) { done <- h }})
			if err != nil {
				t.Fatal(err)
			}
			select {
			case how := <-done:
				if how != EndOther || !slices.Equal(sp.urls(), []string{tr.URL}) {
					t.Fatal(how, sp.urls())
				}
			case <-time.After(3 * time.Second):
				t.Fatal("speaker did not finish")
			}
			dev, err := st.Device(ctx, "d1")
			if err != nil || dev.WMAMP3 != tc.mp3 || dev.RouteStreak != 1 || dev.PlayAPIStreak != 1 ||
				dev.RouteLearned != store.RouteHome || dev.PlayAPILearned != store.PlayAPIMusic {
				t.Fatal(dev, err)
			}
		})
	}
}
