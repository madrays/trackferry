package takeover

import (
	"context"
	"crypto/rand"
	"errors"
	"time"

	"trackferry/internal/logx"
	"trackferry/internal/store"
	"trackferry/internal/xiaomi"
)

// SleepTimer is shared by all controllers of one speaker. Times are Unix milliseconds.
type SleepTimer struct {
	State       string `json:"state"`
	ServerNowMS int64  `json:"server_now_ms"`
	DeadlineMS  int64  `json:"deadline_ms"`
	Revision    string `json:"revision"`
	Message     string `json:"message,omitempty"`
}

var (
	ErrSleepMinutes     = errors.New("分钟数应为 0 到 1440 的整数")
	ErrSleepUnavailable = errors.New("睡眠定时服务未启动")
	errSleepSuperseded  = errors.New("已有更新的睡眠定时操作，已忽略这条口令")
)

type sleepService struct {
	ctx        context.Context
	dispatcher *Dispatcher
	linkedAt   func() time.Time
}

// The control mutex protects the alarm and serializes cutoff writes.
type sleepAlarm struct {
	revision string
	deadline time.Time
	stop     func()
	attempts int
}

func (d *device) disarm() {
	if d.alarm != nil {
		d.alarm.stop()
		d.alarm = nil
	}
}

func (e *Engine) linkEpoch() int64 {
	if e.timers.linkedAt == nil {
		return 0
	}
	now := e.timers.linkedAt()
	if now.IsZero() {
		return -1
	}
	return now.UnixMilli()
}

// StartSleepTimers runs once before accepting playback. Never replay a pause
// whose delivery was uncertain when the previous process went away.
func (e *Engine) StartSleepTimers(ctx context.Context, dispatcher *Dispatcher, linkedAt func() time.Time) error {
	pending, err := e.st.PendingSleeps(ctx)
	if err != nil {
		return err
	}
	e.timers = &sleepService{ctx, dispatcher, linkedAt}
	for _, p := range pending {
		if p.State == "stopping" || p.LinkedMS != e.linkEpoch() || e.now().Sub(time.UnixMilli(p.DeadlineMS)) > time.Minute {
			if err := e.st.MoveSleep(ctx, &p, "failed", "服务中断或音箱绑定已变，未确认暂停"); err != nil {
				return err
			}
			e.log.Warn("睡眠定时　未确认")
			continue
		}
		d := e.device(p.DeviceID)
		d.control.Lock()
		e.arm(d, p)
		d.control.Unlock()
	}
	return nil
}

func (e *Engine) arm(d *device, p store.SpeakerSleep) {
	d.disarm()
	if p.State != "active" {
		return
	}
	deadline := time.UnixMilli(p.DeadlineMS)
	e.scheduleSleep(d, p.DeviceID, &sleepAlarm{revision: p.Revision, deadline: deadline}, deadline.Sub(e.now()))
}

func (e *Engine) scheduleSleep(d *device, id string, a *sleepAlarm, delay time.Duration) {
	ctx := e.timers.ctx
	timer := time.AfterFunc(delay, func() {
		defer logx.Recover(e.log, "睡眠定时")
		e.fireSleep(ctx, id, a.revision)
	})
	detach := context.AfterFunc(ctx, func() { timer.Stop() })
	a.stop = func() { detach(); timer.Stop() }
	d.alarm = a
}

func (e *Engine) sleepTarget(ctx context.Context, id string) (store.Device, error) {
	if e.timers == nil || e.timers.ctx.Err() != nil {
		return store.Device{}, ErrSleepUnavailable
	}
	dev, err := e.st.Device(ctx, id)
	if err != nil {
		return dev, err
	}
	allowed := e.timers.dispatcher.Allowed
	if !dev.InAccount || dev.Mode != store.ModeTakeover || allowed != nil && !allowed(id) {
		return dev, store.ErrSleepDevice
	}
	return dev, nil
}

func sleepSnapshot(p store.SpeakerSleep, now time.Time) SleepTimer {
	return SleepTimer{p.State, now.UnixMilli(), p.DeadlineMS, p.Revision, p.Message}
}

func (e *Engine) SleepTimer(ctx context.Context, id string) (SleepTimer, error) {
	if _, err := e.sleepTarget(ctx, id); err != nil {
		return SleepTimer{}, err
	}
	p, err := e.readSleep(ctx, id)
	if err != nil {
		return SleepTimer{}, err
	}
	if p.State == "active" && p.LinkedMS != e.linkEpoch() {
		if err := e.st.MoveSleep(ctx, &p, "failed", "音箱绑定已变，未执行暂停"); err != nil {
			return SleepTimer{}, err
		}
	}
	return sleepSnapshot(p, e.now()), nil
}

type voiceSleepKey struct{}
type voiceSleepRequest struct {
	source string
	atMS   int64
}

// SetSleepTimer commits before acknowledging. The HTTP/voice request only
// bounds the write, never the lifetime of the scheduled action.
func (e *Engine) SetSleepTimer(ctx context.Context, id string, minutes int, owner string, expected *string) (SleepTimer, error) {
	if minutes < 0 || minutes > 1440 {
		return SleepTimer{}, ErrSleepMinutes
	}
	requested := e.now()
	dev, err := e.sleepTarget(ctx, id)
	if err != nil {
		return SleepTimer{}, err
	}
	current, err := e.readSleep(ctx, id)
	if err != nil {
		return SleepTimer{}, err
	}
	if current.State == "stopping" {
		return SleepTimer{}, store.ErrSleepConflict
	}
	d := e.device(id)
	d.control.Lock()
	defer d.control.Unlock()
	// The observer dispatches asynchronously. Compare recognition time with
	// successful writes on the lead, even when cancellation removed its row.
	if voice, ok := ctx.Value(voiceSleepKey{}).(voiceSleepRequest); ok {
		if voice.atMS <= max(d.sleepWriteMS, d.cutoffMS.Load()) {
			return SleepTimer{}, errSleepSuperseded
		}
		target, allowed := e.timers.dispatcher.voiceSleepTarget(ctx, voice.source, store.ModeTakeover)
		if !allowed || target != id {
			return SleepTimer{}, store.ErrSleepDevice
		}
		requested = time.UnixMilli(voice.atMS)
	}
	now := e.now()
	p := store.SpeakerSleep{DeviceID: id, State: "idle", Revision: "0"}
	if minutes > 0 {
		p.LinkedMS = e.linkEpoch()
		if p.LinkedMS < 0 {
			return SleepTimer{}, store.ErrSleepDevice
		}
		p.State, p.Revision, p.DeadlineMS = "active", rand.Text(), now.Add(time.Duration(minutes)*time.Minute).UnixMilli()
	}
	// A fresh voice command can still supersede a failed SQLite claim in
	// backoff. Never let an older request or an expired UI snapshot do so.
	var retryRevision string
	if a := d.alarm; a != nil && a.attempts > 0 && expected == nil && !requested.Before(a.deadline) {
		retryRevision = a.revision
	}
	if err := e.st.WriteSleep(ctx, dev, p, owner, expected, e.now, retryRevision); err != nil {
		return SleepTimer{}, err
	}
	d.sleepWriteMS = max(d.sleepWriteMS, requested.UnixMilli())
	e.arm(d, p)
	if minutes > 0 {
		e.log.Info("睡眠定时　设置", "分钟", minutes)
	} else {
		e.log.Info("睡眠定时　取消")
	}
	return sleepSnapshot(p, e.now()), nil
}

func (d *Dispatcher) SetVoiceSleepTimer(ctx context.Context, dev string, minutes int) error {
	service, ok := d.Engine.(interface {
		SetSleepTimer(context.Context, string, int, string, *string) (SleepTimer, error)
	})
	if !ok {
		return ErrSleepUnavailable
	}
	_, err := service.SetSleepTimer(ctx, dev, minutes, "", nil)
	return err
}

type playbackRequestTime struct{}
type mvReturnRun struct{}

// MVReturn ties automatic play/next to the pause that lent the MV the
// speaker. The timer can start and finish between two identical idle reads.
func MVReturn(ctx context.Context, run int64) context.Context {
	return context.WithValue(ctx, mvReturnRun{}, run)
}

// PlaybackRequest keeps the original request time through slow source lookup,
// transcoding and handoff preparation. New operations after sleep are allowed.
func PlaybackRequest(ctx context.Context) context.Context {
	if ctx.Value(playbackRequestTime{}) != nil {
		return ctx
	}
	return context.WithValue(ctx, playbackRequestTime{}, time.Now())
}

func voicePlaybackRequest(ctx context.Context, recognizedMS int64) context.Context {
	ctx = PlaybackRequest(ctx)
	// The speaker clock only resolves milliseconds. A tie belongs to the old command.
	if at := ctx.Value(playbackRequestTime{}).(time.Time); recognizedMS > 0 && recognizedMS <= at.UnixMilli() {
		return context.WithValue(ctx, playbackRequestTime{}, time.UnixMilli(recognizedMS).Add(-time.Nanosecond))
	}
	return ctx
}

// CheckPlayback rejects old requests before they edit the queue. The start
// path checks again after the potentially slow lookup or conversion.
func (d *Dispatcher) CheckPlayback(ctx context.Context, dev string) error {
	e, ok := d.Engine.(*Engine)
	if !ok {
		return nil
	}
	device, err := e.lockPlayback(ctx, dev, nil)
	if err == nil {
		device.control.Unlock()
	}
	return err
}

// lockPlayback admits every queue edit and player action under the device
// control lock. Only a new start may supersede a due timer. Check again after
// preparation because the deadline can pass while looking up a track.
func (e *Engine) lockPlayback(ctx context.Context, id string, start *Request) (*device, error) {
	d := e.device(id)
	d.control.Lock()
	if err := e.checkPlayback(ctx, d, id, start); err != nil {
		d.control.Unlock()
		return nil, err
	}
	return d, nil
}

func (e *Engine) checkPlayback(ctx context.Context, d *device, id string, start *Request) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	run, automatic := ctx.Value(mvReturnRun{}).(int64)
	if automatic && (run <= 0 || d.pausedRun != run || !e.IsRun(id, run)) {
		return store.ErrSleepConflict
	}
	at, _ := ctx.Value(playbackRequestTime{}).(time.Time)
	if !at.IsZero() && at.UnixMilli() < d.cutoffMS.Load() {
		return store.ErrSleepConflict
	}
	if d.alarm == nil || e.now().Before(d.alarm.deadline) {
		return nil
	}
	current, err := e.st.SpeakerSleep(ctx, id)
	if err != nil {
		return err
	}
	if current.Revision != d.alarm.revision || current.LinkedMS != e.linkEpoch() {
		d.disarm()
		return nil
	}
	if automatic || start != nil && start.Follows || !at.IsZero() && at.Before(d.alarm.deadline) {
		return store.ErrSleepConflict
	}
	if start == nil {
		return nil
	}
	err = e.st.MoveSleep(ctx, &current, "failed", "到点后已有新操作，未执行暂停")
	if err != nil && !errors.Is(err, store.ErrSleepConflict) {
		return err
	}
	d.cutoffMS.Store(d.alarm.deadline.UnixMilli())
	d.disarm()
	e.log.Warn("睡眠定时　未确认")
	return nil
}

// sleepHold rendezvous with watch between actions. Receiving a hold means
// neither a seek nor an automatic re-push can be in flight on that runner.
type sleepHold struct {
	result  chan sleepResult
	applied chan struct{}
}
type sleepResult struct{ apply, cut, confirmed bool }

func (e *Engine) fireSleep(parent context.Context, id, revision string) {
	dispatcher := e.timers.dispatcher
	unlock := dispatcher.lockStart(id)
	defer unlock()
	d := e.device(id)
	d.control.Lock()
	defer d.control.Unlock()
	if parent.Err() != nil || d.alarm == nil || d.alarm.revision != revision {
		return
	}
	a := d.alarm
	d.disarm()
	p, err := e.st.SpeakerSleep(parent, id)
	if err == nil {
		if p.Revision != revision || p.State != "active" {
			return
		}
		if e.now().UnixMilli() < p.DeadlineMS {
			e.arm(d, p)
			return
		}
		err = e.st.MoveSleep(parent, &p, "stopping", "")
	}
	if err != nil {
		if errors.Is(err, store.ErrSleepConflict) || parent.Err() != nil {
			return
		}
		// No speaker action has been taken. Drop both locks between attempts
		// so cancellation, replacement or a later manual start can still win.
		if a.attempts < len(sleepRetry) {
			delay := sleepRetry[a.attempts]
			a.attempts++
			e.scheduleSleep(d, id, a, delay)
			return
		}
		e.sleepWriteFailed(parent, d, store.SpeakerSleep{DeviceID: id, State: "active", Revision: revision})
		return
	}
	e.log.Info("睡眠定时　触发")
	ctx, cancel := context.WithTimeout(parent, 18*time.Second)
	defer cancel()
	msg := e.stopForSleep(ctx, d, p)
	state := "idle"
	if msg != "" {
		state = "failed"
	}
	// Retry only the result, never the action.
	err = e.st.MoveSleep(parent, &p, state, msg)
	for _, delay := range sleepRetry {
		if err == nil || errors.Is(err, store.ErrSleepConflict) || e.sleep(parent, delay) != nil {
			break
		}
		err = e.st.MoveSleep(parent, &p, state, msg)
	}
	if err != nil {
		e.sleepWriteFailed(parent, d, p)
		return
	}
	if msg != "" {
		e.log.Warn("睡眠定时　未确认")
	} else {
		e.log.Info("睡眠定时　确认")
	}
}

var sleepRetry = [...]time.Duration{250 * time.Millisecond, time.Second, 3 * time.Second}

const sleepStorageFailure = "无法保存定时执行结果，请检查音箱状态"

// A persistent write fault cannot be reported as success. Keep only the
// uncommitted revision so a later read/write can retire it without firing.
func (e *Engine) sleepWriteFailed(ctx context.Context, d *device, p store.SpeakerSleep) {
	e.log.Warn("睡眠定时　未确认")
	if err := e.st.MoveSleep(ctx, &p, "failed", sleepStorageFailure); err != nil && !errors.Is(err, store.ErrSleepConflict) {
		e.mu.Lock()
		d.failedSleep = p.Revision
		e.mu.Unlock()
	}
}

func (e *Engine) readSleep(ctx context.Context, id string) (store.SpeakerSleep, error) {
	p, err := e.st.SpeakerSleep(ctx, id)
	if err != nil {
		return p, err
	}
	e.mu.Lock()
	d := e.devs[id]
	pending := d != nil && d.failedSleep == p.Revision
	e.mu.Unlock()
	if pending {
		err = e.st.MoveSleep(ctx, &p, "failed", sleepStorageFailure)
		if errors.Is(err, store.ErrSleepConflict) {
			return e.st.SpeakerSleep(ctx, id)
		}
	}
	return p, err
}

func (e *Engine) sleepValid(ctx context.Context, p store.SpeakerSleep) bool {
	if ctx.Err() != nil || e.linkEpoch() != p.LinkedMS {
		return false
	}
	if _, err := e.sleepTarget(ctx, p.DeviceID); err != nil {
		return false
	}
	current, err := e.st.SpeakerSleep(ctx, p.DeviceID)
	return err == nil && current.State == "stopping" && current.Revision == p.Revision
}

const (
	sleepUnknown     = "无法确认是当前接管的歌曲，未操作音箱"
	sleepUnconfirmed = "未能确认音箱已暂停，请检查音箱状态"
)

func (e *Engine) stopForSleep(ctx context.Context, d *device, p store.SpeakerSleep) string {
	id := p.DeviceID
	if !e.sleepValid(ctx, p) {
		return sleepUnknown
	}
	e.mu.Lock()
	running, music, watching := d.cancel != nil, d.music, d.watching
	hold, done, cancel := d.holdSleep, d.runDone, d.cancel
	expected, runID := d.audioID, d.runID
	if running && music && watching {
		d.handOver()
	}
	e.mu.Unlock()
	if running && !music {
		return sleepUnknown
	}
	// The start and control locks keep prepared work from committing while the
	// watch is parked. Do not discard it until the authority check after I/O.
	dispatcher := e.timers.dispatcher
	var result sleepResult
	apply := func() {
		result.apply = true
		if music {
			d.playback.ExpirePending(runID)
		}
		d.cutoffMS.Store(p.DeadlineMS)
		d.pausedRun = 0
		dispatcher.mu.Lock()
		dispatcher.cancelPreparingLocked(id)
		dispatcher.mu.Unlock()
	}
	parked := false
	if running && watching {
		h := sleepHold{result: make(chan sleepResult, 1), applied: make(chan struct{})}
		timer := time.NewTimer(2 * time.Second)
		defer timer.Stop()
		select {
		case hold <- h:
			parked = true
			defer func() {
				// If we already attempted control, a late revocation must
				// not cause an automatic resume of a possibly paused song.
				if !result.apply && e.sleepValid(e.timers.ctx, p) {
					apply()
				}
				h.result <- result
				select {
				case <-h.applied:
				case <-done:
				case <-ctx.Done():
				}
			}()
		case <-done:
		case <-timer.C:
		case <-ctx.Done():
			return sleepUnconfirmed
		}
	}
	if !running {
		dev, err := e.sleepTarget(ctx, id)
		if err != nil {
			return sleepUnknown
		}
		expected = xiaomi.EffectiveAudioID(dev.CoverAudioID)
	}
	quiet, sent := false, 0
	for attempt := 0; attempt < 6 && ctx.Err() == nil; attempt++ {
		if attempt > 0 && e.sleep(ctx, pressed) != nil {
			break
		}
		status, err := e.sp.PlayStatus(ctx, id)
		if !e.sleepValid(ctx, p) {
			return sleepUnknown
		}
		if !parked && !result.apply {
			// Startup or a slow seek can prevent parking. The first status
			// read may outlive our authority, just as it can for a parked run.
			apply()
			dispatcher.Drop(id)
			if running {
				cancel(errStopped)
				select {
				case <-done:
					// The in-flight push could have changed the player.
					continue
				case <-ctx.Done():
					return sleepUnconfirmed
				}
			}
		}
		if err != nil {
			continue
		}
		switch status.Status {
		case xiaomi.PlayStopped, xiaomi.PlayPaused, xiaomi.PlayIdle3:
			if !quiet && attempt < 5 {
				quiet = true
				continue
			}
			result.confirmed = true
			result.cut = status.Status != xiaomi.PlayPaused
			return ""
		case xiaomi.PlayPlaying:
		default:
			continue
		}
		// Some speakers omit the ID or always return the shared cover.
		if status.AudioID != "" && status.AudioID != expected && status.AudioID != xiaomi.OurAudioID {
			if sent > 0 {
				return sleepUnconfirmed
			}
			return sleepUnknown
		}
		quiet = false
		if sent == 3 || attempt == 5 {
			break
		}
		action := ControlPause
		if sent == 2 {
			action = ControlStop
		}
		if !result.apply {
			apply()
		}
		sent++
		_ = e.sp.PlayerOp(ctx, id, action)
	}
	return sleepUnconfirmed
}
