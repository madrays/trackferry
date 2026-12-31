package library

import (
	"cmp"
	"context"
	"encoding/json"
	"errors"
	"os"
	"slices"
	"strings"
	"time"

	"trackferry/internal/feiniu"
	"trackferry/internal/media"
	"trackferry/internal/store"
)

// Only verified tracks enter the index. The first scan after startup also
// picks up work interrupted before publication, without a second database.
type CueCache interface {
	Scope() string
	NeedsCheck(*media.Cue) bool
	Verify(context.Context, string, media.CueSource) (*media.Cue, int64, feiniu.CueResult, error)
	Open(context.Context, string, *media.Cue, int64) (media.Reader, error)
}

// Older clients display unfamiliar reasons verbatim.
const (
	cueNoDuration  = "飞牛没有给出这首歌的时长，请在飞牛音乐里重新扫描后再同步"
	cueBadStart    = "飞牛无法从这首歌的起点开始转码，请检查 CUE 起点是否超出音频结尾，再让飞牛重新扫描"
	cueBadLength   = "飞牛转出的单曲与标注时长不符，请检查 CUE 和音频是否配套，再让飞牛重新扫描"
	cueUnavailable = "飞牛未能提供完整的 CUE 单曲，下次同步重试"
	dtsNoDuration  = "飞牛没有给出这首 DTS 歌曲的时长，请在飞牛音乐里重新扫描后再同步"
	dtsBadLength   = "DTS 转成 MP3 后时长不符，请检查原文件是否完整，再让飞牛重新扫描"
	dtsUnavailable = "飞牛未能把 DTS 歌曲转成可播放的 MP3，下次同步重试"
)

func unavailableReason(t store.TrackRow) string {
	if t.Cue.Source.DTS {
		return dtsUnavailable
	}
	return cueUnavailable
}

// Older databases store the text shown at the time of rejection.
func currentCueReason(reason string) string {
	switch reason {
	case "CUE 分轨起点无效，请核对整轨文件":
		return cueBadStart
	case "CUE 分轨时长不符，请核对整轨文件":
		return cueBadLength
	}
	return reason
}

const (
	cueRetryDelay = 24 * time.Hour
	cueRetryLimit = 32
)

func cueLengthMismatch(reason string) bool {
	return reason == cueBadLength || reason == dtsBadLength
}

type cueBatch struct {
	scanID       int64
	generation   uint64
	report, part *Report
	tracks       []store.TrackRow
	retries      map[string]store.CueRejection // GUID -> rejection kept until verification
	// Only the single verification worker touches these results. A five-minute
	// rescan can supersede a batch just before its five-minute publication.
	pending []cueCheck
}

type cueRetry struct {
	track   *store.TrackRow
	prior   store.CueRejection
	attempt uint64
}

type cueAttempt struct {
	key   string
	order uint64
}

// A timeout can return after the next scan has already replaced this batch.
// Remember only the order, never publish a stale result or cache a network error.
func (l *Library) deferCue(t store.TrackRow) {
	key := t.CueFingerprint()
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.cueAttempts == nil {
		l.cueAttempts = make(map[string]cueAttempt)
	}
	l.cueAttemptSeq++
	l.cueAttempts[t.GUID] = cueAttempt{key, l.cueAttemptSeq}
}

// Called under mu. Limit the history to this listing's candidates, including
// retries beyond the cap. Untried songs with the oldest deadlines go first.
func (l *Library) queueCues(b *cueBatch, rep *Report, due []cueRetry) {
	if len(l.cueAttempts) > 0 {
		keep := make(map[string]cueAttempt)
		retain := func(t store.TrackRow) uint64 {
			if a, ok := l.cueAttempts[t.GUID]; ok && a.key == t.CueFingerprint() {
				keep[t.GUID] = a
				return a.order
			}
			return 0
		}
		for _, t := range b.tracks {
			retain(t)
		}
		for i := range due {
			due[i].attempt = retain(*due[i].track)
		}
		l.cueAttempts = keep
	}
	if len(due) == 0 {
		return
	}
	slices.SortStableFunc(due, func(a, b cueRetry) int {
		if a.attempt != b.attempt {
			return cmp.Compare(a.attempt, b.attempt)
		}
		return cmp.Compare(a.prior.RetryAfterMS, b.prior.RetryAfterMS)
	})
	n := min(len(due), cueRetryLimit)
	for _, r := range due[n:] {
		rep.skip(currentCueReason(r.prior.Reason), r.track.Title)
	}
	b.part = rep
	rep.CuePending += n
	b.retries = make(map[string]store.CueRejection, n)
	for _, r := range due[:n] {
		b.retries[r.track.GUID] = r.prior
		b.tracks = append(b.tracks, *r.track)
	}
}

// An in-flight check may have timed out since the listing was read. Order
// each group just before starting, then alternate which queue goes first.
func (l *Library) orderCues(b *cueBatch) {
	n := len(b.tracks) - len(b.retries)
	fresh, retries := b.tracks[:n], b.tracks[n:]
	var order map[string]uint64
	l.mu.RLock()
	if len(l.cueAttempts) > 0 {
		order = make(map[string]uint64, min(len(l.cueAttempts), len(b.tracks)))
		for _, t := range b.tracks {
			if a, ok := l.cueAttempts[t.GUID]; ok && a.key == t.CueFingerprint() {
				order[t.GUID] = a.order
			}
		}
	}
	l.mu.RUnlock()
	if len(order) > 0 {
		byAttempt := func(a, b store.TrackRow) int { return cmp.Compare(order[a.GUID], order[b.GUID]) }
		slices.SortStableFunc(fresh, byAttempt)
		slices.SortStableFunc(retries, byAttempt)
	}
	if len(retries) == 0 || len(fresh) == 0 {
		return
	}
	k := min(len(fresh), len(retries))
	first := fresh[:k]
	front := make([]store.TrackRow, 0, k+len(retries))
	for i, t := range retries {
		if len(first) > 0 && (i > 0 || b.scanID%2 == 1) {
			front = append(front, first[0])
			first = first[1:]
		}
		front = append(front, t)
	}
	front = append(front, first...)
	b.tracks = slices.Replace(fresh, 0, k, front...)
}

func (r *Report) skip(why, name string) {
	r.Skipped++
	if r.SkippedBy == nil {
		r.SkippedBy, r.SkippedSome = map[string]int{}, map[string][]string{}
	}
	r.SkippedBy[why]++
	if len(r.SkippedSome[why]) < 3 {
		r.SkippedSome[why] = append(r.SkippedSome[why], name)
	}
}

func (l *Library) runCues(ctx context.Context) {
	var pending []cueCheck
	var generation uint64
	for {
		select {
		case <-ctx.Done():
			return
		case batch := <-l.cueJobs:
			if batch.generation == generation+1 {
				batch.pending = pending
			}
			if err := l.verifyCues(ctx, batch); err != nil && ctx.Err() == nil {
				l.log.Warn("曲库　飞牛转码验证中断，下一次同步继续", "原因", err)
			}
			pending, generation = batch.pending, batch.generation
		}
	}
}

type cueCheck struct {
	track store.TrackRow
	why   string
}

// Never hold a scan, index or database lock while waiting for the NAS.
// Publish the first result promptly, then batch index rebuilds for large libraries.
func (l *Library) verifyCues(ctx context.Context, b *cueBatch) error {
	if len(b.tracks) == 0 {
		b.pending = nil
		return nil
	}
	l.orderCues(b)
	// Reuse only the measured audio. IDs, titles and other metadata come
	// from the new listing. Transient failures always get a fresh attempt.
	prior := make(map[string]cueCheck, len(b.pending))
	for _, c := range b.pending {
		if c.why != unavailableReason(c.track) {
			prior[c.track.GUID] = c
		}
	}
	b.pending = nil
	todo := b.tracks[:0]
	for _, t := range b.tracks {
		if old, ok := prior[t.GUID]; ok && old.track.CueFingerprint() == t.CueFingerprint() {
			t.Cue, t.Size, t.DurationMS, t.SampleRate = old.track.Cue, old.track.Size, old.track.DurationMS, old.track.SampleRate
			b.pending = append(b.pending, cueCheck{t, old.why})
		} else {
			todo = append(todo, t)
		}
	}
	var last time.Time
	// 先发布上一轮已验过、可直接复用的结果，不排在慢的或会失败的歌后面。
	if len(b.pending) > 0 {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if l.CueCache.Scope() != b.tracks[0].Cue.Source.Scope {
			return feiniu.ErrNotLinked
		}
		if err := l.publishCues(ctx, b); err != nil {
			return err
		}
		if len(b.pending) > 0 { // superseded while waiting for the scan lock
			return nil
		}
		last = time.Now()
	}
	for i, t := range todo {
		if ctx.Err() != nil || l.cueGeneration.Load() != b.generation {
			return ctx.Err()
		}
		if l.CueCache.Scope() != t.Cue.Source.Scope {
			return feiniu.ErrNotLinked
		}
		why := ""
		cue, size, got, err := l.CueCache.Verify(ctx, t.GUID, t.Cue.Source)
		switch {
		case ctx.Err() != nil:
			return ctx.Err()
		case l.CueCache.Scope() != t.Cue.Source.Scope:
			return feiniu.ErrNotLinked
		case t.Cue.Source.DTS && errors.Is(err, feiniu.ErrCueLength):
			why = dtsBadLength
		case t.Cue.Source.DTS && err != nil:
			// 8192 on an ordinary file says nothing about a CUE cut point.
			why = dtsUnavailable
		case errors.Is(err, feiniu.ErrCueStart):
			why = cueBadStart
		case errors.Is(err, feiniu.ErrCueLength):
			why = cueBadLength
		case err != nil:
			why = cueUnavailable
		default:
			t.Cue, t.Size, t.DurationMS, t.SampleRate = cue, size, got.Duration.Round(time.Millisecond).Milliseconds(), got.SampleRate
		}
		if why == unavailableReason(t) {
			l.deferCue(t)
		}
		b.pending = append(b.pending, cueCheck{t, why})
		if i == 0 || i == len(todo)-1 || len(b.pending) >= 256 || time.Since(last) >= 5*time.Minute {
			if err := l.publishCues(ctx, b); err != nil {
				return err
			}
			if len(b.pending) > 0 { // superseded while waiting for the scan lock
				return nil
			}
			last = time.Now()
		}
	}
	return nil
}

func (l *Library) publishCues(ctx context.Context, b *cueBatch) error {
	checks := b.pending
	l.scanMu.Lock()
	defer l.scanMu.Unlock()
	if err := ctx.Err(); err != nil {
		return err
	}
	if l.cueGeneration.Load() != b.generation || b.tracks[0].Cue.Source.Scope != l.CueCache.Scope() {
		return nil
	}
	now := time.Now()
	changes := store.CueChecks{Reject: map[string]store.CueRejection{}, Forget: map[string]store.CueRejection{}}
	for _, c := range checks {
		prior, retry := b.retries[c.track.GUID]
		switch {
		case c.why == "":
			changes.Verified = append(changes.Verified, c.track)
			if retry {
				changes.Forget[c.track.CueFingerprint()] = prior
			}
		case c.why == unavailableReason(c.track):
			if retry {
				// Keep the last definite reason. Try again next scan, behind
				// songs already waiting, without memorizing a network failure.
				prior.RetryAfterMS = now.UnixMilli()
				changes.Reject[c.track.CueFingerprint()] = prior
			}
		default:
			key := c.track.CueFingerprint()
			r := store.CueRejection{Reason: c.why, Scope: c.track.Cue.Source.Scope}
			if cueLengthMismatch(c.why) {
				if retry {
					r.Reason, r.TrackID = prior.Reason, prior.TrackID
				} else if c.track.ID > 0 {
					// A new file under the same GUID must not inherit the old alarm.
					if old, ok := l.cueAt(c.track.Path); ok && old.ID == c.track.ID && old.CueFingerprint() == key {
						r.TrackID = old.ID
					}
				}
				r.RetryAfterMS = now.Add(cueRetryDelay).UnixMilli()
			}
			changes.Reject[key] = r
			if c.track.ID != 0 {
				changes.Drop = append(changes.Drop, c.track.ID)
			}
		}
	}
	if err := l.st.SaveCueChecks(ctx, b.scanID, changes); err != nil {
		return err
	}
	if len(changes.Verified) > 0 || len(changes.Drop) > 0 {
		if err := l.Load(ctx); err != nil {
			l.mu.Lock()
			l.loaded = false
			l.mu.Unlock()
			return err
		}
	}
	l.mu.Lock()
	update := func(rep *Report) {
		rep.CuePending -= len(checks)
		rep.Added += len(changes.Verified)
		rep.Removed += int64(len(changes.Drop))
		for _, c := range checks {
			if c.why != "" {
				rep.skip(c.why, c.track.Title)
			}
		}
	}
	update(b.part)
	if b.report != b.part {
		update(b.report)
	}
	for _, t := range changes.Verified {
		for i := range b.part.Roots {
			if b.part.Roots[i].Name == t.Root {
				b.part.Roots[i].Tracks++
				break
			}
		}
	}
	raw, err := json.Marshal(b.report)
	l.mu.Unlock()
	if err != nil {
		return err
	}
	state := "done"
	if b.report.Error != "" {
		state = "failed"
	}
	b.pending = nil
	return l.st.FinishScan(ctx, b.scanID, state, string(raw), time.UnixMilli(b.report.FinishedMS))
}

// Look up the actual copy, including a secondary Feiniu copy. ByPath
// deliberately returns the displayed twin, which may be a different file.
func (l *Library) cueAt(rel string) (store.TrackRow, bool) {
	if !strings.HasPrefix(rel, RemotePrefix) && !virtual(rel) {
		return store.TrackRow{}, false
	}
	x := l.index()
	i, ok := x.byPath[rel]
	if !ok {
		return store.TrackRow{}, false
	}
	t := x.rows[i]
	if t.Path == rel {
		if orig, ok := x.stored[i]; ok {
			t.Title, t.Artist = orig.Title, orig.Artist
		}
		return t, t.Cue != nil
	}
	for _, other := range x.twins[t.ID] {
		if other.Path == rel {
			return other, other.Cue != nil
		}
	}
	return store.TrackRow{}, false
}

func (l *Library) IsCue(guid string) bool {
	x := l.index()
	if x.feiniu.hidden[guid] {
		return true
	}
	if _, cut := x.feiniu.refs[RemotePrefix+guid]; cut {
		return x.feiniu.singles[guid] == ""
	}
	_, ok := l.cueAt(RemotePrefix + guid)
	return ok
}

func (l *Library) Media(rel string) *media.Representation {
	t, ok := l.cueAt(rel)
	if !ok {
		if virtual(rel) {
			return &media.Representation{Open: func(context.Context) (media.Reader, error) { return nil, os.ErrNotExist }}
		}
		return nil
	}
	m := &media.Representation{Format: t.Format, Size: t.Size, Duration: time.Duration(t.DurationMS) * time.Millisecond, Version: t.Cue.Version}
	if t.Cue.Local != nil {
		m.Local = true
		m.Open = func(ctx context.Context) (media.Reader, error) { return l.openLocalCue(ctx, t) }
		if t.Cue.Local.FLAC != nil {
			m.FLACLayout = func(ctx context.Context) (*media.FLACLayout, error) { return l.localFLACLayout(ctx, t) }
		}
		return m
	}
	if srv := l.ServerOf(rel); srv == nil || !srv.Ready() || l.CueCache == nil || l.CueCache.NeedsCheck(t.Cue) || l.CueCache.Scope() != t.Cue.Source.Scope {
		m.Size = 0
	}
	m.Open = func(ctx context.Context) (media.Reader, error) {
		if l.CueCache == nil || m.Size == 0 {
			return nil, feiniu.ErrCueChanged
		}
		return l.CueCache.Open(ctx, t.GUID, t.Cue, t.Size)
	}
	return m
}
