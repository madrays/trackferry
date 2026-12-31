package takeover

import (
	"context"
	"crypto/rand"
	"errors"
	"strings"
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

// The control mutex protects the alarm and cutoff. The runner publishes its
// playback evidence under Engine.mu, never waiting on its own control mutex.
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
		if voice.atMS <= max(d.sleepWriteMS, d.cutoffMS) {
			return SleepTimer{}, errSleepSuperseded
		}
		target, allowed := e.timers.dispatcher.voiceSleepTarget(ctx, voice.source, store.ModeTakeover)
		if !allowed || target != id {
			return SleepTimer{}, store.ErrSleepDevice
		}
		requested = time.UnixMilli(voice.atMS)
	}
	d.proofMu.Lock()
	defer d.proofMu.Unlock()
	now := e.now()
	p := store.SpeakerSleep{DeviceID: id, State: "idle", Revision: "0"}
	if minutes > 0 {
		p.LinkedMS = e.linkEpoch()
		if p.LinkedMS < 0 {
			return SleepTimer{}, store.ErrSleepDevice
		}
		p.State, p.Revision, p.DeadlineMS = "active", rand.Text(), now.Add(time.Duration(minutes)*time.Minute).UnixMilli()
		e.mu.Lock()
		if d.cancel != nil && d.music {
			p.SleepPlayback = d.proof
		} else if d.gen == 0 && current.State == "active" && p.LinkedMS == current.LinkedMS {
			p.SleepPlayback = current.SleepPlayback
		}
		e.mu.Unlock()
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
	d.persistProof = minutes > 0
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

func (r *runner) clearSleepProof() {
	if r.e.timers != nil {
		r.e.recordSleepProof(r.req.DeviceID, store.SleepPlayback{RunID: r.run.ID})
	}
}

// Both default and custom covers are shared. Only confirmed music
// pushes survive a restart. A URL push needs a live body transfer.
const confirmedMusicPrefix = "music:"

func (ev sleepEvidence) owns(actual, expected string) bool {
	if !ev.confirmed || actual != "" && actual != expected {
		return false
	}
	if !ev.url {
		return actual != ""
	}
	return (actual != "" || !ev.sawID) && ev.streaming != nil && ev.streaming()
}

// Remember only a fetched, confirmed stream.
func (r *runner) confirmSleep(p xiaomi.PlayStatus, anchor time.Time, base, sliceStart time.Duration) {
	e := r.e
	if e.timers == nil {
		return
	}
	proof := store.SleepPlayback{RunID: r.run.ID}
	length := r.req.Track.Length
	if p.Playing() && p.AudioID == xiaomi.EffectiveAudioID(r.req.AudioID) && length > base && base >= sliceStart {
		proof.LengthMS = length.Milliseconds()
		proof.SliceMS = (length - sliceStart).Milliseconds()
		if r.usesMusicAPI() {
			proof.AudioID = confirmedMusicPrefix + p.AudioID
		}
		proof.UntilMS = anchor.Add(length - base).UnixMilli()
		if sleepClockMismatch(proof, p, e.now()) {
			// Contradictory telemetry cannot authorize a later restart.
			proof.AudioID = ""
		}
	}
	e.recordSleepProof(r.req.DeviceID, proof)
}

// A cover may be shared with unrelated audio. Missing telemetry is common,
// but a different duration or impossible progress contradicts this run.
// Some players count from the start of the slice, others from the song.
func sleepClockMismatch(proof store.SleepPlayback, status xiaomi.PlayStatus, now time.Time) bool {
	if proof.LengthMS <= 0 {
		return false
	}
	const slack = 8000 // ms, same grace as watch at the end of a track
	remaining := proof.UntilMS - now.UnixMilli()
	matches := func(length int64) bool {
		if status.Duration > 0 && (status.Duration < length-slack || status.Duration > length+slack) {
			return false
		}
		// Players without a duration often report a fixed initial position.
		if status.Position <= 0 {
			return true
		}
		elapsed := length - remaining
		return status.Position <= elapsed+slack && (status.Duration <= 0 || status.Position >= elapsed-slack)
	}
	return !matches(proof.LengthMS) && !matches(proof.SliceMS)
}

func (e *Engine) recordSleepProof(id string, proof store.SleepPlayback) {
	d := e.device(id)
	d.proofMu.Lock()
	defer d.proofMu.Unlock()
	e.mu.Lock()
	if d.runID != proof.RunID || !d.music || d.proof == proof {
		e.mu.Unlock()
		return
	}
	d.proof = proof
	e.mu.Unlock()
	if !d.persistProof {
		return
	}
	ctx := e.timers.ctx
	if err := e.st.ConfirmSleepPlayback(ctx, id, proof); err != nil && ctx.Err() == nil {
		e.log.Warn("睡眠定时　未能记录当前播放")
	}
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

// Called with the dispatcher's start lock, before committing the prepared
// queue. Rejecting at Engine.Start alone would already have erased a new list.
func (d *Dispatcher) sleepOvertook(ctx context.Context, id string) bool {
	e, ok := d.Engine.(*Engine)
	if !ok || e.timers == nil {
		return false
	}
	at, ok := ctx.Value(playbackRequestTime{}).(time.Time)
	if !ok {
		return false
	}
	dev := e.device(id)
	dev.control.Lock()
	defer dev.control.Unlock()
	if at.UnixMilli() < dev.cutoffMS {
		return true
	}
	if a := dev.alarm; a != nil && at.Before(a.deadline) && !e.now().Before(a.deadline) {
		p, err := e.st.SpeakerSleep(ctx, id)
		return err != nil || p.Revision == a.revision && p.LinkedMS == e.linkEpoch()
	}
	return false
}

// A user action that got the speaker before a late callback wins. An automatic
// advance, on the other hand, must never enter the next guard past the deadline.
func (e *Engine) beforeSleepStart(ctx context.Context, d *device, req Request) error {
	run, automatic := ctx.Value(mvReturnRun{}).(int64)
	if automatic && (run <= 0 || d.pausedRun != run || !e.IsRun(req.DeviceID, run)) {
		return store.ErrSleepConflict
	}
	at, _ := ctx.Value(playbackRequestTime{}).(time.Time)
	if d.cutoffMS > 0 && (!at.IsZero() && at.UnixMilli() < d.cutoffMS || req.UpstreamMS > 0 && req.UpstreamMS <= d.cutoffMS) {
		return store.ErrSleepConflict
	}
	if d.alarm == nil || e.now().Before(d.alarm.deadline) {
		return nil
	}
	current, err := e.st.SpeakerSleep(ctx, req.DeviceID)
	if err != nil {
		return err
	}
	if current.Revision != d.alarm.revision || current.LinkedMS != e.linkEpoch() {
		d.disarm()
		return nil
	}
	if automatic || req.Follows || !at.IsZero() && at.Before(d.alarm.deadline) || req.UpstreamMS > 0 && req.UpstreamMS <= d.alarm.deadline.UnixMilli() {
		return store.ErrSleepConflict
	}
	p := store.SpeakerSleep{DeviceID: req.DeviceID, State: "active", Revision: d.alarm.revision}
	err = e.st.MoveSleep(ctx, &p, "failed", "到点后已有新操作，未执行暂停")
	if err != nil && !errors.Is(err, store.ErrSleepConflict) {
		return err
	}
	d.cutoffMS = d.alarm.deadline.UnixMilli()
	d.disarm()
	e.log.Warn("睡眠定时　未确认")
	return nil
}

// sleepHold rendezvous with watch between actions. Receiving a hold means
// neither a seek nor an automatic re-push can be in flight on that runner.
type sleepHold struct {
	deadlineMS int64
	result     chan sleepResult
	ready      chan sleepEvidence
	applied    chan struct{}
}
type sleepEvidence struct {
	confirmed, url, sawID bool
	streaming             func() bool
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
	// The plan is stopping. No more playback evidence can be attached to it.
	d.proofMu.Lock()
	d.persistProof = false
	d.proofMu.Unlock()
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
	proof, expected := d.proof, d.audioID
	generation := d.gen
	if running && music && watching {
		d.handOver()
	}
	e.mu.Unlock()
	if running && (!music || p.RunID != proof.RunID) {
		return sleepUnknown
	}
	// The start and control locks keep prepared work from committing while the
	// watch is parked. Do not discard it until the authority check after I/O.
	dispatcher := e.timers.dispatcher
	var result sleepResult
	apply := func() {
		result.apply = true
		d.cutoffMS = p.DeadlineMS
		d.pausedRun = 0
		dispatcher.mu.Lock()
		if g := dispatcher.gens[id]; g != nil {
			g.n++
			if g.cancel != nil {
				g.cancel()
			}
		}
		dispatcher.mu.Unlock()
	}
	var evidence sleepEvidence
	parked := false
	if running && watching {
		h := sleepHold{deadlineMS: p.DeadlineMS, result: make(chan sleepResult, 1), ready: make(chan sleepEvidence, 1), applied: make(chan struct{})}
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
			select {
			case evidence = <-h.ready:
				// A seek may have completed while we waited for watch to park.
				e.mu.Lock()
				proof = d.proof
				e.mu.Unlock()
			case <-done:
				return sleepUnconfirmed
			case <-ctx.Done():
				return sleepUnconfirmed
			}
		case <-done:
		case <-timer.C:
		case <-ctx.Done():
			return sleepUnconfirmed
		}
	}
	if !running && generation == 0 {
		proof = p.SleepPlayback
		expected, evidence.confirmed = strings.CutPrefix(proof.AudioID, confirmedMusicPrefix)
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
		if !running {
			// After a restart neither a generic cover nor an old in-memory run
			// number alone establishes ownership of the stream still sounding.
			if generation != 0 || proof.RunID == 0 || proof.AudioID == "" || proof.LengthMS <= 0 || e.now().UnixMilli() > proof.UntilMS ||
				e.now().Sub(time.UnixMilli(p.DeadlineMS)) > time.Minute {
				return sleepUnknown
			}
		}
		if !evidence.owns(status.AudioID, expected) || sleepClockMismatch(proof, status, e.now()) {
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
