package takeover

import (
	"context"
	"errors"
	"fmt"
	"math/rand/v2"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"trackferry/internal/library"
	"trackferry/internal/listrules"
	"trackferry/internal/lists"
	"trackferry/internal/live"
	"trackferry/internal/online"
	"trackferry/internal/routing"
	"trackferry/internal/store"
	"trackferry/internal/stream"
)

// End is how a run ended.
type End int

const (
	EndOther    End = iota // stopped, replaced, or something else plays
	EndPlayed              // the song played through
	EndUnplayed            // the speaker did not play it
)

// queue is a list being played on a speaker, one song after another.
type queue struct {
	dev, hardware, list string
	ids                 []int64
	pos                 int
	turn                int    // which start is the current one
	fails               int    // songs in a row that did not play
	web                 bool   // sent from the page, so watching is enough
	by                  string // the browser that asked for it: 客厅 iPad; empty for Xiao AI
	until               time.Time

	order      []int64        // the list as it was given
	first      *routing.Route // song 0: one that is not in the library
	solo       bool           // a single song: nothing follows it on its own
	drift      bool           // single-song or discovery queue, eligible for random continuation
	mode       string         // mode inherited during handoff; blank uses the output preference
	playlistID string
	sessionMS  int64
	said       string             // what Xiao AI heard when the list was asked for by voice
	startedMS  int64              // when the list began, for saying where it came from
	move       sync.Mutex         // one move at a time
	jump       int                // latest manual selection, protected by move
	stopProbe  context.CancelFunc // automatic lookup between songs, protected by d.mu

	wishes    []Wish         // asked for by hand, before the list goes on
	aside     bool           // what plays is one of these; pos is where the list stands
	keepOrder bool           // a removed first song wraps to the next one without a shuffle
	outside   map[int64]Item // online songs handed over, under negative ids
	inserted  map[int64]bool // put in by hand to come next, until they play
}

// byHand says whether somebody asked for the song that is about to play. A song put into the list
// counts once: when the list comes round again it is there by itself. d.mu is held.
func (q *queue) byHand() bool {
	if q.aside {
		return true
	}
	id := q.ids[q.pos]
	is := q.inserted[id]
	delete(q.inserted, id)
	return is
}

// Wish is a song to play after the one that is on.
type Wish struct {
	ID     int64 // names it while it waits
	Track  int64 // 0: not in the library
	Title  string
	Artist string
	Route  func(ctx context.Context) (*routing.Route, error) // found anew: audio does not last
}

// maxWishes bounds what is asked for ahead.
const maxWishes = 50

// wishFor is how long finding a wish may take.
const wishFor = 20 * time.Second

// Want plays a song after the one that is on; false: nothing of ours is on.
func (d *Dispatcher) Want(dev string, w Wish) (bool, error) {
	d.mu.Lock()
	defer d.mu.Unlock()
	q := d.queues[dev]
	if q == nil {
		return false, nil
	}
	if len(q.wishes) >= maxWishes {
		return false, errors.New("排着的歌太多了")
	}
	d.wished++
	w.ID = d.wished
	q.wishes = append([]Wish{w}, q.wishes...)
	q.web = true
	return true, nil
}

// QueueTrack inserts a library song next or at the end. A song already there moves.
func (d *Dispatcher) QueueTrack(dev string, id int64, next bool) bool {
	if d.blocked(id) != nil {
		return false
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	q := d.queues[dev]
	if q == nil {
		return false
	}
	q.web = true
	if q.ids[q.pos] == id {
		return true
	}
	if at := slices.Index(q.ids, id); at >= 0 {
		q.removeSlot(at)
	}
	if next {
		at := slices.Index(q.order, q.ids[q.pos])
		q.ids = slices.Insert(q.ids, q.pos+1, id)
		q.order = slices.Insert(q.order, at+1, id)
		if q.inserted == nil {
			q.inserted = map[int64]bool{}
		}
		q.inserted[id] = true
	} else {
		q.ids = append(q.ids, id)
		q.order = append(q.order, id)
	}
	q.solo = false
	return true
}

// wish takes the next wish that can be played.
func (d *Dispatcher) wish(ctx context.Context, q *queue) (*routing.Route, bool) {
	for {
		d.mu.Lock()
		if len(q.wishes) == 0 || d.queues[q.dev] != q {
			d.mu.Unlock()
			return nil, false
		}
		w := q.wishes[0]
		q.wishes = q.wishes[1:]
		d.mu.Unlock()
		c, cancel := context.WithTimeout(ctx, wishFor)
		rt, err := w.Route(c)
		cancel()
		if err == nil {
			return rt, true
		}
		d.Log.Warn("点播　这首跳过", "歌名", w.Title, "原因", err)
	}
}

// choose is what to play when somebody asks for another song.
func (d *Dispatcher) choose(ctx context.Context, q *queue, by int) (rt *routing.Route, ok bool) {
	d.mu.Lock()
	was, id := q.aside, q.ids[q.pos]
	d.mu.Unlock()
	if by > 0 {
		rt, ok = d.wish(ctx, q)
	}
	aside := ok
	if !ok && by < 0 && was { // back to where the list stands
		rt, ok = d.song(q, id)
	}
	if !ok {
		rt, ok = d.step(q, by, true)
	}
	if ok {
		d.mu.Lock()
		q.aside = aside
		d.mu.Unlock()
	}
	return rt, ok
}

// Modes of a speaker: what comes after a song.
const (
	ModeLoop    = "loop"    // the list in its order, over and over
	ModeShuffle = "shuffle" // in random order
	ModeOne     = "one"     // the same song again
	ModeOrder   = "order"   // the selected order once, then stop
)

const settingMode = store.SettingPlayMode

// PlayMode is how a speaker goes through a list.
func (d *Dispatcher) PlayMode(ctx context.Context, dev string) string {
	d.mu.Lock()
	if q := d.queues[dev]; q != nil && q.mode != "" {
		mode := q.mode
		d.mu.Unlock()
		return mode
	}
	d.mu.Unlock()
	return d.savedMode(ctx, dev)
}

// 建新列表时旧队列可能还在放，只读音箱保存的模式。
func (d *Dispatcher) savedMode(ctx context.Context, dev string) string {
	if m, _ := d.Store.Setting(ctx, settingMode+dev); m == ModeShuffle || m == ModeOne || m == ModeOrder {
		return m
	}
	return ModeLoop
}

// SetPlayMode changes it. The song that plays goes on.
func (d *Dispatcher) SetPlayMode(ctx context.Context, dev, mode string) error {
	if err := d.Store.SetSetting(ctx, settingMode+dev, mode); err != nil {
		return err
	}
	prefs := LoadPrefs(context.Background(), d.Store)
	d.mu.Lock()
	defer d.mu.Unlock()
	q := d.queues[dev]
	if q == nil {
		return nil
	}
	// 按顺序播放一次可以播完列表。退出时只补缺失的时限，来回切换不续期。
	if q.mode == ModeOrder && q.until.IsZero() {
		q.until = prefs.followUntil(mode)
	}
	q.mode = mode
	if mode == ModeOne {
		return nil
	}
	cur, at := q.ids[q.pos], slices.Index(q.order, q.ids[q.pos])
	q.ids, q.pos = slices.Clone(q.order), max(0, at)
	if mode == ModeShuffle {
		q.ids = slices.Delete(q.ids, q.pos, q.pos+1)
		rand.Shuffle(len(q.ids), func(i, j int) { q.ids[i], q.ids[j] = q.ids[j], q.ids[i] })
		q.ids, q.pos = slices.Insert(q.ids, 0, cur), 0
	}
	return nil
}

// Queue is what a page may know of the list on a speaker.
type Queue struct {
	List  string   `json:"list"` // empty: a single song
	At    int      `json:"at"`
	Total int      `json:"total"`
	Next  []string `json:"next"`         // asked for by hand, to come first
	By    string   `json:"by,omitempty"` // the browser that put it on
}

// Queue tells what plays on a speaker; nil when no song of ours does.
func (d *Dispatcher) Queue(dev string) *Queue {
	d.mu.Lock()
	defer d.mu.Unlock()
	q := d.queues[dev]
	switch {
	case q == nil:
		return nil
	}
	out := &Queue{List: q.list, At: q.pos + 1, Total: len(q.ids), Next: []string{}}
	if q.solo {
		out = &Queue{At: 1, Total: 1, Next: []string{}}
	}
	for _, w := range q.wishes {
		out.Next = append(out.Next, w.Title)
	}
	out.By = q.by
	return out
}

// By is the browser that put on what plays on a speaker; "" when nothing of ours plays or
// Xiao AI was asked.
func (d *Dispatcher) By(dev string) string {
	d.mu.Lock()
	defer d.mu.Unlock()
	if q := d.queues[dev]; q != nil {
		return q.by
	}
	return ""
}

// Tag marks what plays on a speaker as put on by a browser.
func (d *Dispatcher) Tag(dev, by string) {
	d.mu.Lock()
	if q := d.queues[dev]; q != nil {
		q.by = by
	}
	d.mu.Unlock()
	d.Live.MarkBy(dev, by)
}

// Why there is no other song.
var (
	ErrNoQueue = errors.New("没有正在放的歌")
	ErrNoSong  = errors.New("后面没有能放的歌")
)

// Skip plays the next song (by 1) or the one before (by -1), as a button asks for.
func (d *Dispatcher) Skip(ctx context.Context, dev string, by int) error {
	ctx = PlaybackRequest(ctx)
	q := d.queued(dev)
	if q == nil {
		return ErrNoQueue
	}
	q.move.Lock()
	defer q.move.Unlock()
	if err := d.CheckPlayback(ctx, dev); err != nil {
		return err
	}
	if d.queued(dev) != q {
		return ErrNoQueue
	}
	rt, ok := d.choose(ctx, q, by)
	if !ok {
		return ErrNoSong
	}
	d.lasts(q) // somebody is listening
	return d.play(ctx, q, rt, false)
}

// Slot is a song of a list: where it stands, and which it is.
type Slot struct {
	At int   `json:"at"`
	ID int64 `json:"id"`
}

// ListedSlot pairs the pick with its saved metadata when it belongs to an online song.
type ListedSlot struct {
	Slot
	Online Item
}

// Listing is a stretch of what comes after the song on a speaker, in order.
type Listing struct {
	List   string
	Total  int
	Aside  bool // what plays was asked for by hand
	Wishes []Wish
	Songs  []ListedSlot
	Left   int // songs after these

	// Where the list came from, for people.
	Web        bool   // put on from a page or an app, not by voice
	By         string // the device that put it on, when it said
	Said       string // what Xiao AI heard
	PlaylistID string
	StartedMS  int64
	ListMode   string // the order the list itself asks for; blank: the speaker's
	Drift      bool   // random songs follow when it ends
	Online     int    // songs of it the library does not have
}

// Listing tells what comes, limit songs of it after the first from; false when no song of ours
// is on. Only those are copied: a list may be the whole library.
func (d *Dispatcher) Listing(ctx context.Context, dev string, from, limit int) (Listing, bool) {
	mode := d.PlayMode(ctx, dev)
	d.mu.Lock()
	defer d.mu.Unlock()
	q := d.queues[dev]
	if q == nil {
		return Listing{}, false
	}
	out := Listing{List: q.list, Total: len(q.ids), Aside: q.aside, Wishes: slices.Clone(q.wishes), Songs: []ListedSlot{},
		Web: q.web, By: q.by, Said: q.said, PlaylistID: q.playlistID, StartedMS: q.startedMS, ListMode: q.mode, Drift: q.drift}
	for _, id := range q.ids {
		if id < 0 {
			out.Online++
		}
	}
	if q.solo {
		out.List, out.Total = "", 1
		return out, true
	}
	page, total := listrules.UpcomingPage(len(q.ids), q.pos, mode, from, limit)
	for _, at := range page {
		id := q.ids[at]
		out.Songs = append(out.Songs, ListedSlot{Slot: Slot{At: at, ID: id}, Online: q.outside[id]})
	}
	out.Left = total - min(max(from, 0), total) - len(page)
	return out, true
}

// Pick names one of the songs of a Listing: a wish, or a slot.
type Pick struct {
	Wish int64 `json:"wish"`
	Slot
}

// ErrMoved is a song that does not come any more.
var ErrMoved = errors.New("列表已经变了，这首不在后面了")

// find says where a pick stands now. d.mu is held.
func (q *queue) find(p Pick) (at int, ok bool) {
	if p.Wish != 0 {
		at = slices.IndexFunc(q.wishes, func(w Wish) bool { return w.ID == p.Wish })
		return at, at >= 0
	}
	if p.At >= 0 && p.At < len(q.ids) && q.ids[p.At] == p.ID {
		return p.At, true
	}
	at = slices.Index(q.ids, p.ID)
	return at, at >= 0
}

// Jump plays one of the songs that come, and goes on from there.
func (d *Dispatcher) Jump(ctx context.Context, dev string, p Pick) error {
	ctx = PlaybackRequest(ctx)
	q := d.queued(dev)
	if q == nil {
		return ErrNoQueue
	}
	q.move.Lock()
	defer q.move.Unlock()
	d.mu.Lock()
	if d.queues[dev] != q {
		d.mu.Unlock()
		return ErrNoQueue
	}
	at, ok := q.find(p)
	if !ok {
		d.mu.Unlock()
		return ErrMoved
	}
	var w Wish
	if p.Wish != 0 {
		w = q.wishes[at]
	}
	d.mu.Unlock()
	var rt *routing.Route
	if p.Wish != 0 {
		c, cancel := context.WithTimeout(ctx, wishFor)
		defer cancel()
		var err error
		if rt, err = w.Route(c); err != nil {
			return errors.New("这首放不了：" + err.Error())
		}
	} else if err := d.blocked(p.ID); err != nil {
		return err
	} else if rt, ok = d.song(q, p.ID); !ok {
		return errors.New("这首歌暂时读不到")
	}
	q.jump++
	return d.playPick(ctx, q, rt, false, &p)
}

// selectPick commits a manual jump only after its audio is ready. The old
// song may have ended or the listener may have changed the list meanwhile.
func (d *Dispatcher) selectPick(q *queue, p Pick, turn, jump int) error {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.queues[q.dev] != q {
		return ErrNoQueue
	}
	at, ok := q.find(p)
	if !ok || q.turn != turn || q.jump != jump {
		return ErrMoved
	}
	q.aside = p.Wish != 0
	if q.aside {
		q.wishes = slices.Delete(slices.Clone(q.wishes), at, at+1)
	} else {
		q.pos = at
	}
	q.byHand()
	return nil
}

// Remove takes one of the songs that come off the list a speaker plays. Playlists and
// favourites keep it.
func (d *Dispatcher) Remove(dev string, p Pick) error {
	d.mu.Lock()
	defer d.mu.Unlock()
	q := d.queues[dev]
	if q == nil {
		return ErrNoQueue
	}
	at, ok := q.find(p)
	switch {
	case !ok:
		return ErrMoved
	case p.Wish != 0:
		q.wishes = slices.Delete(slices.Clone(q.wishes), at, at+1)
		return nil
	case at == q.pos:
		return errors.New("这首正在放")
	}
	q.removeSlot(at)
	return nil
}

func (q *queue) removeSlot(at int) {
	id := q.ids[at]
	q.ids = slices.Delete(slices.Clone(q.ids), at, at+1)
	delete(q.inserted, id)
	if at < q.pos {
		q.pos--
	} else if at == q.pos && q.aside {
		q.keepOrder = at == 0
		q.pos = (q.pos + len(q.ids) - 1) % len(q.ids)
	}
	if i := slices.Index(q.order, id); i >= 0 {
		q.order = slices.Delete(slices.Clone(q.order), i, i+1)
	}
}

// RemoveCurrent plays the next song and takes the one that was on off the list.
func (d *Dispatcher) RemoveCurrent(ctx context.Context, dev string) error {
	ctx = PlaybackRequest(ctx)
	q := d.queued(dev)
	if q == nil {
		return ErrNoQueue
	}
	q.move.Lock()
	defer q.move.Unlock()
	if err := d.CheckPlayback(ctx, dev); err != nil {
		return err
	}
	d.mu.Lock()
	if d.queues[dev] != q {
		d.mu.Unlock()
		return ErrNoQueue
	}
	p, listed := Pick{Slot: Slot{q.pos, q.ids[q.pos]}}, !q.aside && !q.solo
	alone := listed && len(q.ids) == 1
	d.mu.Unlock()
	if alone {
		return errors.New("列表里只剩这一首了")
	}
	rt, ok := d.choose(ctx, q, 1)
	if !ok {
		return ErrNoSong
	}
	d.lasts(q)
	if err := d.play(ctx, q, rt, false); err != nil || !listed {
		return err
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.queues[dev] == q {
		if at, ok := q.find(p); ok && len(q.ids) > 1 && (at != q.pos || q.aside) {
			q.removeSlot(at)
		}
	}
	return nil
}

// song is the route of one of a queue's songs.
func (d *Dispatcher) song(q *queue, id int64) (*routing.Route, bool) {
	if id < 0 {
		rt, err := d.outsider(context.Background(), q, id)
		return rt, err == nil
	}
	if id != 0 {
		return d.nextTrack(context.Background(), q.dev, id, q.list)
	}
	if q.first == nil {
		return nil, false
	}
	rt := *q.first
	return &rt, true
}

// more draws songs to come after a single one that was skipped.
func (d *Dispatcher) more(q *queue, asked bool) {
	d.mu.Lock()
	dry := (asked || !q.web) && q.solo && q.pos == len(q.ids)-1
	d.mu.Unlock()
	if !dry {
		return
	}
	var ids []int64
	if d.Random != nil {
		ids = d.Random(listrules.Follow)
	}
	if len(ids) == 0 && asked && d.Draw != nil {
		// Nothing follows a single song on its own, but "next" was asked for: not the same one again.
		ids = d.Draw(listrules.Follow)
	}
	if len(ids) == 0 {
		return
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	cur := q.ids[q.pos]
	for _, id := range ids {
		if id != cur {
			q.ids, q.order = append(q.ids, id), append(q.order, id)
		}
	}
}

func (p Prefs) followUntil(mode string) time.Time {
	if p.Hours > 0 && mode != ModeOrder {
		return time.Now().Add(time.Duration(p.Hours) * time.Hour)
	}
	return time.Time{}
}

// lasts says until when songs follow on their own.
func (d *Dispatcher) lasts(q *queue) {
	prefs := LoadPrefs(context.Background(), d.Store)
	d.mu.Lock()
	q.until = prefs.followUntil(q.mode)
	d.mu.Unlock()
}

func (d *Dispatcher) progressOf(q *queue, rt *routing.Route) func(int64, bool) {
	if q == nil || rt == nil || d.RecordProgress == nil {
		return nil
	}
	d.mu.Lock()
	id, session, aside := q.playlistID, q.sessionMS, q.aside
	// The song as the list holds it: an online one found on another platform this time is
	// still the list's own, or resuming would not find it there.
	track, key := rt.TrackID, onlineKey(rt)
	if q.pos >= 0 && q.pos < len(q.ids) {
		if n := q.ids[q.pos]; n > 0 && rt.TrackID == n {
			track, key = n, ""
		} else if it, ok := q.outside[n]; ok && n < 0 && it.Online != "" && rt.TrackID == 0 {
			track, key = 0, it.Online
		}
	}
	d.mu.Unlock()
	if id == "" || session <= 0 || aside {
		return nil
	}
	var latest time.Time
	return func(position int64, finished bool) {
		now := time.Now()
		if !finished && !latest.IsZero() && now.Sub(latest) < 4*time.Second {
			return
		}
		latest = now
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		defer cancel()
		_ = d.RecordProgress(ctx, id, store.PlaylistProgress{TrackID: track, Online: key, Position: max(0, position), Finished: finished, SessionMS: session, SampleMS: now.UnixMilli()})
	}
}

// maxFails ends a queue whose songs do not play.
const maxFails = 3

// Drop ends the list a speaker plays; the song on it goes on.
func (d *Dispatcher) Drop(dev string) { d.unqueue(dev) }

func (d *Dispatcher) unqueue(dev string) *queue {
	d.mu.Lock()
	defer d.mu.Unlock()
	q := d.queues[dev]
	if q != nil && q.stopProbe != nil {
		q.stopProbe()
	}
	delete(d.queues, dev)
	return q
}

func (d *Dispatcher) enqueue(q *queue) {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.queues == nil {
		d.queues = map[string]*queue{}
	}
	if q.startedMS == 0 {
		q.startedMS = time.Now().UnixMilli()
	}
	if old := d.queues[q.dev]; old != nil && old != q && old.stopProbe != nil {
		old.stopProbe()
	}
	d.queues[q.dev] = q
}

// heard keeps what Xiao AI heard with the list it started, if that list began at or after since.
func (d *Dispatcher) heard(dev, said string, since int64) {
	d.mu.Lock()
	defer d.mu.Unlock()
	if q := d.queues[dev]; q != nil && q.startedMS >= since && q.said == "" {
		q.said = said
	}
}

func (d *Dispatcher) queued(dev string) *queue {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.queues[dev]
}

// Playing settings.
const (
	SettingSingle = "play.single" // random songs follow what was not picked as a whole: on (default) | off
	SettingPool   = "play.pool"   // where they are drawn from: library (default) | favorites
	SettingHours  = "play.hours"  // how long songs follow on their own; 0: no limit
)

// DefaultHours ends a list nobody listens to any more.
const DefaultHours = 3

// Prefs is how songs follow one another, the same on every output. An artist's, an album's, the
// favourites' or a playlist's songs follow one of them; what follows anything else is set here.
type Prefs struct {
	Single bool   `json:"single"` // random songs follow a single song, the picks, "play some music"
	Pool   string `json:"pool"`   // library | favorites
	Hours  int    `json:"hours"`
}

// LoadPrefs reads the settings.
func LoadPrefs(ctx context.Context, st *store.Store) Prefs {
	get := func(k string) string { v, _ := st.Setting(ctx, k); return v }
	p := Prefs{Single: get(SettingSingle) != "off", Pool: "library", Hours: DefaultHours}
	if get(SettingPool) == "favorites" {
		p.Pool = "favorites"
	}
	if n, err := strconv.Atoi(get(SettingHours)); err == nil {
		p.Hours = n
	}
	return p
}

// SavePrefs stores the settings.
func SavePrefs(ctx context.Context, st *store.Store, p Prefs) error {
	single := "on"
	if !p.Single {
		single = "off"
	}
	return errors.Join(st.SetSetting(ctx, SettingSingle, single), st.SetSetting(ctx, SettingPool, p.Pool),
		st.SetSetting(ctx, SettingHours, strconv.Itoa(p.Hours)))
}

// Following draws what follows a song that was not picked as a whole, as the settings say: nothing
// when that is off. Every output asks this, so they all go on alike.
func Following(ctx context.Context, st *store.Store, lib *library.Library, n int, check func(store.TrackRow) error) []int64 {
	if !LoadPrefs(ctx, st).Single {
		return nil
	}
	return Draw(ctx, st, lib, n, check)
}

// Draw draws random songs from where the settings say, whether or not they follow on their own:
// what "next" brings after a song that was put on alone.
func Draw(ctx context.Context, st *store.Store, lib *library.Library, n int, check func(store.TrackRow) error) []int64 {
	return lib.DrawIDs(n, LoadPrefs(ctx, st).Pool == "favorites", check)
}

// follow has ids play one after another on a speaker, the first of which is about to be
// started, and returns what the end of that one calls.
func (d *Dispatcher) follow(q *queue) func(End) {
	if q.order == nil {
		q.order = slices.Clone(q.ids)
	}
	d.lasts(q)
	d.enqueue(q)
	return d.turn(q)
}

// After looks after a single song: random songs follow it as the settings say, it repeats if the
// speaker is set to that, and it can be skipped. rt is for a song that is not in the library;
// its track is 0.
func (d *Dispatcher) After(dev, hardware string, track int64, rt *routing.Route, web bool) func(End) {
	if d.Next == nil {
		return nil
	}
	q := &queue{dev: dev, hardware: hardware, ids: []int64{track}, web: web, solo: true, drift: true, first: rt}
	if d.Random != nil {
		for _, id := range d.Random(listrules.Follow) {
			if id != track {
				q.ids = append(q.ids, id)
			}
		}
		if len(q.ids) > 1 {
			q.list, q.solo = "接着随机放", false
		}
	}
	return d.follow(q)
}

// PlayList plays a list on a speaker until something else is asked for.
func (d *Dispatcher) PlayList(ctx context.Context, dev store.Device, list string, ids []int64, start int64) (store.TakeoverRun, error) {
	at := -1
	if start != 0 {
		at = slices.Index(ids, start)
		if at < 0 {
			return store.TakeoverRun{}, ErrMoved
		}
	}
	items := make([]Item, len(ids))
	for i, id := range ids {
		items[i].ID = id
	}
	return d.PlayItems(ctx, dev, list, items, at)
}

// Push plays one song that was picked by hand.
func (d *Dispatcher) Push(ctx context.Context, dev store.Device, rt *routing.Route) (store.TakeoverRun, error) {
	return d.push(ctx, dev, rt, func() func(End) { return d.After(dev.DeviceID, dev.Hardware, rt.TrackID, rt, true) })
}

func (d *Dispatcher) lockStart(dev string) func() {
	lock, _ := d.startLocks.LoadOrStore(dev, make(chan struct{}, 1))
	ch := lock.(chan struct{})
	ch <- struct{}{}
	return func() { <-ch }
}

// LockPlayback serializes the final queue update and start with sleep. The
// caller must mark the request before lookup and unlock after Engine.Start.
func (d *Dispatcher) LockPlayback(ctx context.Context, dev string, tr *live.Trace) (func(), error) {
	unlock := d.lockStart(dev)
	if err := ctx.Err(); err != nil {
		unlock()
		tr.Done("有了更新的播放请求")
		return nil, err
	}
	if err := d.CheckPlayback(ctx, dev); err != nil {
		unlock()
		tr.Done(err.Error())
		return nil, err
	}
	return unlock, nil
}

func (d *Dispatcher) push(ctx context.Context, dev store.Device, rt *routing.Route, ended func() func(End)) (store.TakeoverRun, error) {
	return d.pushAt(ctx, dev, rt, ended, 0, false)
}

func (d *Dispatcher) pushAt(ctx context.Context, dev store.Device, rt *routing.Route, ended func() func(End), at time.Duration, handoff bool, progress ...func(int64, bool)) (store.TakeoverRun, error) {
	ctx = PlaybackRequest(ctx)
	if err := ctx.Err(); err != nil {
		return store.TakeoverRun{}, err
	}
	tr := d.Live.Begin(live.Flow{Kind: "push", DeviceID: dev.DeviceID, Device: d.name(dev.DeviceID), Said: rt.Label()})
	t, ok, err := d.trackOf(ctx, dev.DeviceID, rt, tr)
	if err == nil && !ok {
		err = errors.New("没有可放的音频")
	}
	if err != nil {
		tr.Done(preparationNote(err))
		return store.TakeoverRun{}, err
	}
	var actual time.Duration
	if at > 0 {
		// 能从中间接着放就接着放；格式不支持（M4A 之类）或切不出来时从这首开头放，而不是卡住不放。
		var next Track
		var cut error = ErrCannotSeek
		if t.Seekable && t.Resume != nil {
			next, actual, cut = t.Resume(ctx, at)
		}
		if ctx.Err() != nil {
			tr.Done("有了更新的播放请求")
			return store.TakeoverRun{}, ctx.Err()
		}
		if cut != nil {
			actual = 0
			d.Log.Info("音箱　这首不能从中间放，从开头放", "歌曲", rt.Title, "原因", cut)
		} else {
			// The cut stream provides the initial bytes; further seeks still address the original song.
			t.startWith(next)
		}
	}
	unlock, err := d.LockPlayback(ctx, dev.DeviceID, tr)
	if err != nil {
		return store.TakeoverRun{}, err
	}
	defer unlock()
	d.Halt(dev.DeviceID) // prepared successfully; it wins over the prior queue
	d.Remember(dev.DeviceID, rt.Title, rt.Artist, rt.TrackID, onlineKey(rt))
	song := &store.Song{TrackID: rt.TrackID, Title: rt.Title, Artist: rt.Artist, Album: rt.Album, Cover: rt.Cover, DurationMS: rt.DurationMS, List: rt.List, Online: onlineKey(rt), Source: onlineSource(rt), Origin: rt.Origin, MP3: t.MP3}
	req := Request{DeviceID: dev.DeviceID, Hardware: dev.Hardware, Kind: "push", Track: t, StartAt: actual, Song: song, Trace: tr, Ended: ended(), Handoff: handoff, PlaybackEvent: d.playbackEvents(dev.DeviceID, rt, rt.List)}
	if len(progress) != 0 {
		req.Progress = progress[0]
	}
	run, err := d.Engine.Start(ctx, req)
	if err != nil {
		d.Drop(dev.DeviceID)
		tr.Done("没能开始")
	} else if at == 0 {
		d.started(dev.DeviceID, rt, rt.List)
	}
	return run, err
}

// turn makes the next start the current one and returns what its end calls.
func (d *Dispatcher) turn(q *queue) func(End) {
	d.mu.Lock()
	defer d.mu.Unlock()
	q.turn++
	n := q.turn
	return func(how End) {
		d.mu.Lock()
		on := d.queues[q.dev] == q && q.turn == n
		if on {
			switch how {
			case EndPlayed:
				q.fails = 0
			case EndUnplayed:
				q.fails++
			}
			if on = how != EndOther && q.fails < maxFails; !on {
				delete(d.queues, q.dev)
			}
		}
		d.mu.Unlock()
		if on {
			d.advance(q, n)
		}
	}
}

// step moves the queue and returns a song that can be read now. The list starts over, in a
// new order, when it is through.
func (d *Dispatcher) step(q *queue, by int, asked bool) (*routing.Route, bool) {
	return d.stepWith(context.Background(), q, by, asked, d.song)
}

func (d *Dispatcher) stepWith(ctx context.Context, q *queue, by int, asked bool, song func(*queue, int64) (*routing.Route, bool)) (*routing.Route, bool) {
	back := by < 0
	if !back {
		d.more(q, asked)
	}
	mode := d.PlayMode(context.Background(), q.dev)
	shuffled := mode == ModeShuffle
	d.mu.Lock()
	was, n := q.ids[q.pos], len(q.ids)
	d.mu.Unlock()
	for i := range min(40, 2*n) {
		if ctx.Err() != nil {
			break
		}
		d.mu.Lock()
		q.pos += by
		if q.pos < 0 {
			q.pos = 0
			by = 1 // if the first song cannot be read, the one after it
		}
		if q.pos >= len(q.ids) {
			if mode == ModeOrder {
				q.pos = len(q.ids) - 1
				d.mu.Unlock()
				return nil, false
			}
			q.pos = 0
			if shuffled && !q.keepOrder && len(q.ids) > 2 {
				// as on every output: shuffle again with the song just played first, go on to the second
				last := len(q.ids) - 1
				rest := q.ids[:last]
				rand.Shuffle(len(rest), func(i, j int) { rest[i], rest[j] = rest[j], rest[i] })
				q.ids = append([]int64{q.ids[last]}, rest...)
				q.pos = 1
			} else if shuffled && !q.keepOrder {
				rand.Shuffle(len(q.ids), func(i, j int) { q.ids[i], q.ids[j] = q.ids[j], q.ids[i] })
			}
			q.keepOrder = false
		}
		id := q.ids[q.pos]
		d.mu.Unlock()
		if id == was && !back && i < n-1 {
			continue // not twice in a row, unless it is all there is
		}
		if rt, ok := song(q, id); ok {
			return rt, true
		}
	}
	return nil, false
}

// An STRM server may need several seconds to open its source. Leave room
// for a second candidate without charging a full timeout for every song.
const (
	followProbeWait   = 6 * time.Second
	followProbeBudget = 8 * time.Second
)

type followFailure struct {
	title string
	id    int64
	err   error
	wait  time.Duration
}

// Keep the first failure unless a later song accounts for more of the wait.
// A run of instant misses during cooldown must not hide the original timeout.
func (d *Dispatcher) followSong(ctx context.Context, q *queue, miss *followFailure) func(*queue, int64) (*routing.Route, bool) {
	var next *routing.Router
	var problem error
	router, _ := d.Router.(*routing.Router)
	if s, ok := d.Streams.(*stream.Server); ok && s.Remote != nil && router != nil && router.Library != nil && router.Openable != nil {
		next = d.SpeakerRouter(ctx, q.dev, router)
		probe := s.NextProbe(ctx, followProbeWait, followProbeBudget)
		next.Openable = func(rel string) bool {
			problem = probe(rel)
			return problem == nil
		}
	}
	return func(q *queue, id int64) (*routing.Route, bool) {
		start := time.Now()
		var rt *routing.Route
		var ok bool
		problem = nil
		switch {
		case id < 0:
			rt, problem = d.outsider(ctx, q, id)
			ok = problem == nil
		case id > 0 && next != nil:
			rt, ok = next.Next(id, q.list)
		default:
			rt, ok = d.song(q, id)
		}
		wait := time.Since(start)
		if ok || miss.err != nil && wait.Milliseconds() <= miss.wait.Milliseconds() {
			return rt, ok
		}
		title := fmt.Sprintf("曲目 %d", id)
		if id > 0 && router != nil && router.Library != nil {
			if t, found := router.Library.Track(id); found {
				title = t.Title
				if problem == nil {
					problem = d.blocked(id)
				}
			} else {
				problem = errors.New("曲库里已没有这首歌")
			}
		} else if id < 0 {
			d.mu.Lock()
			title = q.outside[id].Title
			d.mu.Unlock()
		}
		if errors.Is(problem, context.DeadlineExceeded) {
			problem = errors.New("等待音频超时")
		} else if problem == nil {
			problem = ErrNoSong
		}
		*miss = followFailure{title, id, problem, wait}
		return nil, false
	}
}

// advance plays the next song of a queue after turn n ended.
func (d *Dispatcher) advance(q *queue, n int) {
	ctx := context.Background()
	q.move.Lock()
	defer q.move.Unlock()
	d.mu.Lock()
	moved := d.queues[q.dev] != q || q.turn != n
	id, until, fails, web := q.ids[q.pos], q.until, q.fails, q.web
	d.mu.Unlock()
	if moved {
		return
	}
	end := func(why string) {
		d.finished(q, n)
		d.Log.Info("连播　结束", "说明", why)
	}
	dev, err := d.Store.Device(ctx, q.dev)
	if err != nil || dev.Mode == store.ModeOff || !dev.InAccount || !web && (dev.Mode != store.ModeTakeover || !d.Allowed(q.dev)) {
		end("音箱不再接管")
		return
	}
	if !until.IsZero() && time.Now().After(until) {
		end("放够了设定的最长时间")
		return
	}
	var rt *routing.Route
	ok := false
	if rt, ok = d.wish(ctx, q); ok {
		d.mu.Lock()
		q.aside = true
		d.mu.Unlock()
		if err := d.play(ctx, q, rt, true); err != nil {
			end(err.Error())
		}
		return
	}
	d.mu.Lock()
	q.aside = false
	solo, count := q.solo, len(q.ids)
	if d.queues[q.dev] != q || q.turn != n {
		d.mu.Unlock()
		return
	}
	lookup, cancel := context.WithCancel(ctx)
	q.stopProbe = cancel
	d.mu.Unlock()
	defer func() {
		cancel()
		d.mu.Lock()
		q.stopProbe = nil
		d.mu.Unlock()
	}()
	mode := d.PlayMode(ctx, q.dev)
	start := time.Now()
	var miss followFailure
	song := d.followSong(lookup, q, &miss)
	if mode == ModeOne && (solo || fails == 0) {
		rt, ok = song(q, id)
	}
	if !ok && !solo && !(web && count == 1) {
		rt, ok = d.stepWith(lookup, q, 1, false, song)
	}
	if lookup.Err() != nil {
		return
	}
	if !ok {
		d.finished(q, n)
		if miss.err != nil {
			d.Log.Info("连播　结束", "说明", fmt.Sprintf("《%s》%v，等了 %d 毫秒", miss.title, miss.err, miss.wait.Milliseconds()),
				"曲目编号", miss.id, "模式", mode, "队列首数", count, "用时ms", time.Since(start).Milliseconds())
		}
		return
	}
	if err := d.play(ctx, q, rt, true); err != nil {
		end(fmt.Sprintf("《%s》%v，用时 %d 毫秒", rt.Label(), err, time.Since(start).Milliseconds()))
	}
}

// finished ends a queue, unless it has moved on.
func (d *Dispatcher) finished(q *queue, n int) {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.queues[q.dev] == q && q.turn == n {
		delete(d.queues, q.dev)
	}
}

// play starts a song of a queue. over: the one before it has ended, so nothing needs silencing.
func (d *Dispatcher) play(ctx context.Context, q *queue, rt *routing.Route, over bool) error {
	return d.playPick(ctx, q, rt, over, nil)
}

func (d *Dispatcher) playPick(ctx context.Context, q *queue, rt *routing.Route, over bool, pick *Pick) error {
	d.mu.Lock()
	by, turn, jump := q.by, q.turn, q.jump
	asked := pick != nil || q.byHand()
	d.mu.Unlock()
	auto := over && !asked
	tr := d.Live.Begin(live.Flow{Kind: "push", DeviceID: q.dev, Device: d.name(q.dev), Said: rt.Label(), By: by, Auto: auto})
	t, ok, err := func() (Track, bool, error) {
		if m := rt.Match(); pick != nil && m != nil && (PlainWMA(m.TrackRow) || stream.NeedsCopy(m.TrackRow)) {
			// A conversion can take longer than the song still playing.
			q.move.Unlock()
			defer q.move.Lock()
		}
		return d.trackOf(ctx, q.dev, rt, tr)
	}()
	if err == nil && !ok {
		err = ErrNoSong
	}
	if err != nil {
		tr.Done(preparationNote(err))
		return fmt.Errorf("准备音频失败：%w", err)
	}
	unlock, err := d.LockPlayback(ctx, q.dev, tr)
	if err != nil {
		return err
	}
	defer unlock()
	if pick != nil {
		if err := d.selectPick(q, *pick, turn, jump); err != nil {
			tr.Done(err.Error())
			return err
		}
		d.lasts(q)
	}
	if d.queued(q.dev) != q {
		tr.Done("有了更新的口令")
		return ErrNoQueue
	}
	ended := d.turn(q)
	list := q.list
	d.mu.Lock()
	if q.aside {
		list = ""
	}
	d.mu.Unlock()
	d.Remember(q.dev, rt.Title, rt.Artist, rt.TrackID, onlineKey(rt))
	song := &store.Song{TrackID: rt.TrackID, Title: rt.Title, Artist: rt.Artist, Album: rt.Album, Cover: rt.Cover, DurationMS: rt.DurationMS, List: list, Online: onlineKey(rt), Source: onlineSource(rt), Origin: rt.Origin, Auto: auto, MP3: t.MP3}
	_, err = d.Engine.Start(ctx, Request{DeviceID: q.dev, Hardware: q.hardware, Kind: "push", Track: t, Song: song, Trace: tr, Follows: over, Ended: ended, PlaybackEvent: d.playbackEvents(q.dev, rt, list), Progress: d.progressOf(q, rt)})
	if err == nil {
		d.started(q.dev, rt, list)
	}
	if err != nil {
		d.mu.Lock()
		if d.queues[q.dev] == q {
			delete(d.queues, q.dev)
		}
		d.mu.Unlock()
		tr.Done("没能开始")
		return errors.New("没能开始：" + err.Error())
	}
	d.warm(q)
	return nil
}

func (d *Dispatcher) name(dev string) string {
	if d.Name == nil {
		return ""
	}
	return d.Name(dev)
}

// skip answers "下一首" and "上一首" while a list plays.
func (d *Dispatcher) skip(ctx context.Context, q *queue, c store.Command, hardware string, tr *live.Trace) (*routing.Route, Request, bool) {
	by := 1
	if c.IntentControl == "previous" {
		by = -1
	}
	start := time.Now()
	q.move.Lock()
	defer q.move.Unlock()
	rt, ok := d.choose(ctx, q, by)
	if !ok {
		return nil, Request{}, false
	}
	t, _, err := d.trackOf(ctx, q.dev, rt, tr)
	if err != nil {
		if errors.Is(err, errWMAMP3) {
			rt.Reason = preparationNote(err)
			return rt, Request{}, false
		}
		return nil, Request{}, false
	}
	rt.MS = time.Since(start).Milliseconds()
	list := q.list
	d.mu.Lock()
	q.byHand() // it has had its turn
	if q.aside {
		list = ""
	}
	d.mu.Unlock()
	song := &store.Song{TrackID: rt.TrackID, Title: rt.Title, Artist: rt.Artist, Album: rt.Album, Cover: rt.Cover, DurationMS: rt.DurationMS, List: list, Online: onlineKey(rt), Source: onlineSource(rt), Origin: rt.Origin, MP3: t.MP3}
	return rt, Request{DeviceID: q.dev, Hardware: hardware, Kind: "command", CommandID: c.ID, UpstreamMS: c.UpstreamMS, Track: t, Song: song, Trace: tr, PlaybackEvent: d.playbackEvents(q.dev, rt, list), Progress: d.progressOf(q, rt)}, true
}

// put adds the song on the speaker to a playlist, or takes it out, and says how it went.
func (d *Dispatcher) put(ctx context.Context, dev, name string, on bool) (string, string) {
	d.mu.Lock()
	l, ok := d.last[dev]
	d.mu.Unlock()
	song := "《" + l.Title + "》"
	switch {
	case !ok:
		return "不知道说的是哪首歌", "没听出是哪首歌"
	case l.track == 0 && l.key == "":
		return song + "不是我们放的歌，加不进歌单", l.Title + "不是我们放的，没法加进歌单"
	case d.Put == nil && d.PutReport == nil:
		return "歌单用不了", "现在没法加进歌单"
	}
	ctx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	if d.PutReport != nil {
		title, result, err := d.PutReport(ctx, l.song(), name, on)
		if err != nil {
			return song + "：" + err.Error(), sayable(err)
		}
		ok, _, failed := lists.WriteCounts(result)
		if ok == 0 {
			return song + resultDetails(result), "没能更新" + title + "歌单"
		}
		said := "已加入" + title + "歌单"
		if ok > 1 {
			said = fmt.Sprintf("已加入%d张%s歌单", ok, title)
		} else if !on {
			said = "已移出" + title + "歌单"
		}
		if len(failed) > 0 {
			said += "，" + failed[0] + "没能更新"
		}
		return song + resultDetails(result), said
	}
	list, changed, err := d.Put(ctx, l.song(), name, on)
	switch {
	case err != nil:
		d.Log.Warn("歌单　没有成功", "原因", err)
		said := l.Title + "没能加进歌单"
		if !on {
			said = l.Title + "没能移出歌单"
		}
		if list == "" || errors.Is(err, lists.ErrOnline) || errors.Is(err, lists.ErrNotLinked) || errors.Is(err, lists.ErrListLocked) {
			said = strings.TrimSpace(sayable(err)) // which playlist, or why: worth hearing
		}
		return song + "：" + err.Error(), said
	case on && changed:
		return song + "已加入歌单“" + list + "”", "已加入" + list + "歌单"
	case on:
		return song + "已经在歌单“" + list + "”里", "已经在" + list + "歌单里了"
	case changed:
		return song + "已移出歌单“" + list + "”", "已移出" + list + "歌单"
	}
	return song + "不在歌单“" + list + "”里", "它不在" + list + "歌单里"
}

// sayable shortens an error for the speaker.
func sayable(err error) string {
	s, _, cut := strings.Cut(err.Error(), "：")
	if cut && !strings.HasPrefix(s, "有几个") {
		return s
	}
	return err.Error()
}

// skipped says why a song came after "下一首" or "上一首".
func skipped(q *queue) string {
	if q.solo {
		return "放的是单曲，切到别的歌"
	}
	return q.list + "正在连播"
}

// Snapshot captures the currently sounding local recording and the future queue.
func (d *Dispatcher) Snapshot(dev string, current Item) ([]Item, int) {
	items, at, _ := d.SnapshotContinuation(dev, current)
	return items, at
}

type Continuation struct {
	List       string `json:"list,omitempty"`
	Mode       string `json:"mode,omitempty"`
	Drift      bool   `json:"drift"`
	PlaylistID string `json:"playlist_id,omitempty"`
	SessionMS  int64  `json:"session_ms,omitempty"`
	// Resumed says the first song came from saved progress, not from a hand: if it cannot be had, the songs after it are tried.
	Resumed   bool      `json:"-"`
	OnSkipped func(int) `json:"-"`
}

func (d *Dispatcher) SnapshotContinuation(dev string, current Item) ([]Item, int, Continuation) {
	d.mu.Lock()
	defer d.mu.Unlock()
	q := d.queues[dev]
	if q == nil || q.pos >= len(q.ids) {
		return []Item{current}, 0, Continuation{}
	}
	item := func(id int64) (Item, bool) {
		if id > 0 {
			return Item{ID: id}, true
		}
		it, ok := q.outside[id]
		return it, ok
	}
	// 切歌时位置先挪到下一首，新歌找到能放的地址才开播；这段时间响着的还是原来那首。
	// 按响着的那首在列表里的位置取，不能把它塞到新位置上，否则列表和当前歌都会错一下。
	pos := q.pos
	if !q.aside && !sameItem(item, q.ids[pos], current) {
		for i, id := range q.ids {
			if sameItem(item, id, current) {
				pos = i
				break
			}
		}
	}
	items := make([]Item, 0, len(q.ids)+len(q.wishes)+1)
	for _, id := range q.ids[:pos] {
		if it, ok := item(id); ok {
			items = append(items, it)
		}
	}
	at := len(items)
	items = append(items, current)
	for _, w := range q.wishes {
		if w.Track > 0 {
			items = append(items, Item{ID: w.Track})
		}
	}
	for _, id := range q.ids[pos+1:] {
		if it, ok := item(id); ok {
			items = append(items, it)
		}
	}
	return items, at, q.scope()
}

// Scope is what SnapshotContinuation tells beside the songs.
func (d *Dispatcher) Scope(dev string) Continuation {
	d.mu.Lock()
	defer d.mu.Unlock()
	if q := d.queues[dev]; q != nil {
		return q.scope()
	}
	return Continuation{}
}

func (q *queue) scope() Continuation {
	return Continuation{List: q.list, Mode: q.mode, Drift: q.drift, PlaylistID: q.playlistID, SessionMS: q.sessionMS}
}

// sameItem says whether slot id of a queue holds the song current.
func sameItem(item func(int64) (Item, bool), id int64, current Item) bool {
	it, ok := item(id)
	switch {
	case !ok:
		return false
	case it.ID > 0 || current.ID > 0:
		return it.ID == current.ID
	default:
		return it.Online != "" && it.Online == current.Online
	}
}

// Item is one song handed over: a song of the library (ID) or an online one (Online, its key).
type Item struct {
	ID     int64
	Online string
	Title  string
	Artist string
}

// onlineKey is the key of an online song that is not in the library, or "".
func onlineKey(rt *routing.Route) string {
	if f := rt.Found(); f != nil && rt.TrackID == 0 {
		return f.Candidate.Key
	}
	return ""
}

func onlineSource(rt *routing.Route) string {
	if f := rt.Found(); f != nil && rt.TrackID == 0 {
		return f.Candidate.Source
	}
	return ""
}

// onlineQueue plays on the online songs a route found after it, round and round. The one that
// plays first is a song of the queue too, so it is found anew when the list comes back to it.
func onlineQueue(dev, hardware string, rt *routing.Route, more []online.Candidate) *queue {
	q := &queue{dev: dev, hardware: hardware, list: rt.List, outside: map[int64]Item{}}
	add := func(key, title, artist string) {
		id := -int64(len(q.ids) + 1)
		q.ids = append(q.ids, id)
		q.outside[id] = Item{Online: key, Title: title, Artist: artist}
	}
	add(onlineKey(rt), rt.Title, rt.Artist)
	for _, c := range more {
		add(c.Key, c.Title, c.Artist)
	}
	return q
}

// outsider finds an online song of a queue anew: its audio does not last.
func (d *Dispatcher) outsider(ctx context.Context, q *queue, id int64) (*routing.Route, error) {
	d.mu.Lock()
	it, ok := q.outside[id]
	d.mu.Unlock()
	if !ok || d.Online == nil {
		return nil, errors.New("线上歌曲或音源不可用")
	}
	ctx, cancel := context.WithTimeout(ctx, wishFor)
	defer cancel()
	rt, err := d.Online(ctx, it.Online)
	if err != nil && it.Title != "" && ctx.Err() == nil {
		// Its own copy cannot be had (switched off, for members, forgotten): the same song elsewhere.
		if _, _, byName := online.ByName(it.Online); !byName {
			if again, e := d.Online(ctx, online.NameKey(it.Title, it.Artist)); e == nil {
				rt, err = again, nil
			}
		}
	}
	if err != nil {
		d.Log.Warn("接力　在线歌曲取不到", "歌名", it.Title, "原因", err)
		return nil, err
	}
	if rt.List == "" {
		rt.List = q.list
	}
	return rt, nil
}

// PlayOnline plays online songs in the order given, from one of them, until something else is
// asked for: an artist's or an album's songs found online go on with each other, not at random.
func (d *Dispatcher) PlayOnline(ctx context.Context, dev store.Device, list string, items []Item, index int) (store.TakeoverRun, error) {
	return d.PlayItems(ctx, dev, list, items, index)
}

// PlayItems plays a list in its order — songs of the library and online ones together, as a
// chart or a playlist has them — from one of them, until something else is asked for. index -1:
// from the top, or anywhere in shuffle; then a song that cannot be had is passed for the next.
// A song picked by hand that cannot be had is said so.
func (d *Dispatcher) PlayItems(ctx context.Context, dev store.Device, list string, items []Item, index int) (store.TakeoverRun, error) {
	return d.PlayCollection(ctx, dev, list, items, index, 0, Continuation{})
}

func (d *Dispatcher) itemQueue(dev store.Device, list string, items []Item, index int, scope Continuation) (*queue, error) {
	if index < -1 || index >= len(items) || len(items) == 0 {
		return nil, ErrMoved
	}
	total := len(items)
	items, at, err := library.OutputQueue(items, index, func(it Item) error { return d.blocked(it.ID) })
	if err != nil {
		return nil, err
	}
	if scope.OnSkipped != nil && total > len(items) {
		scope.OnSkipped(total - len(items))
	}

	q := &queue{dev: dev.DeviceID, hardware: dev.Hardware, list: list, ids: make([]int64, len(items)), web: true, solo: len(items) == 1, drift: scope.Drift, mode: scope.Mode, playlistID: scope.PlaylistID, sessionMS: scope.SessionMS}
	for i, it := range items {
		if it.ID > 0 {
			q.ids[i] = it.ID
			continue
		}
		if q.outside == nil {
			q.outside = make(map[int64]Item)
		}
		q.ids[i] = -int64(i + 1)
		q.outside[q.ids[i]] = it
	}
	q.pos = max(at, 0)
	return q, nil
}

func (d *Dispatcher) PlayCollection(ctx context.Context, dev store.Device, list string, items []Item, index int, offset time.Duration, scope Continuation) (store.TakeoverRun, error) {
	ctx = PlaybackRequest(ctx)
	scope.Drift = list == "随手翻到的"
	q, err := d.itemQueue(dev, list, items, index, scope)
	if err != nil {
		return store.TakeoverRun{}, err
	}
	q.order = slices.Clone(q.ids)
	picked := index >= 0
	at := q.pos
	mode := scope.Mode
	if mode == "" {
		mode = d.savedMode(ctx, dev.DeviceID)
	}
	if scope.Mode == "" && mode == ModeShuffle {
		if picked {
			q.ids[0], q.ids[at] = q.ids[at], q.ids[0]
			rest := q.ids[1:]
			rand.Shuffle(len(rest), func(i, j int) { rest[i], rest[j] = rest[j], rest[i] })
		} else {
			rand.Shuffle(len(q.ids), func(i, j int) { q.ids[i], q.ids[j] = q.ids[j], q.ids[i] })
		}
		at = 0
	}
	tries := 1
	if !picked || scope.Resumed {
		tries = min(10, len(q.ids))
	}
	// 按顺序放一次的到尾就停，不绕回第一首：听到最后一集的人不该又从头听起。
	if mode == ModeOrder {
		tries = min(tries, len(q.ids)-at)
	}
	var last error
	for n := range tries {
		k := (at + n) % len(q.ids)
		if n > 0 {
			offset = 0 // the saved position belongs to the song that could not be had
		}
		rt, err := d.itemRoute(ctx, q, q.ids[k], list, true)
		if err != nil {
			last = err
			continue
		}
		q.pos = k
		// A remembered song that cannot start midway (an M4A, say) starts from its top: pushAt sees to it.
		run, err := d.pushAt(ctx, dev, rt, func() func(End) { return d.follow(q) }, offset, false, d.progressOf(q, rt))
		if err == nil {
			d.warm(q)
		}
		return run, err
	}
	if last == nil || !picked || scope.Resumed {
		last = errors.New(list + "里的歌暂时读不到")
	}
	return store.TakeoverRun{}, last
}

// itemRoute finds one song of a queue to start with.
func (d *Dispatcher) itemRoute(ctx context.Context, q *queue, id int64, list string, byNameFallback bool) (*routing.Route, error) {
	if id > 0 {
		rt, ok := d.nextTrack(ctx, q.dev, id, list)
		if !ok {
			return nil, ErrNoSong
		}
		return rt, nil
	}
	it := q.outside[id]
	if d.Online == nil {
		return nil, ErrNoSong
	}
	rt, err := d.Online(ctx, it.Online)
	if err != nil && byNameFallback && it.Title != "" && ctx.Err() == nil {
		if _, _, byName := online.ByName(it.Online); !byName {
			if again, e := d.Online(ctx, online.NameKey(it.Title, it.Artist)); e == nil {
				rt, err = again, nil
			}
		}
	}
	if err != nil {
		return nil, err
	}
	rt.List = list
	return rt, nil
}

// Receive keeps the incoming order and starts the selected occurrence at a measured offset.
func (d *Dispatcher) Receive(ctx context.Context, dev store.Device, items []Item, index int, at time.Duration) (store.TakeoverRun, error) {
	return d.ReceiveContinuation(ctx, dev, items, index, at, Continuation{Drift: len(items) == 1})
}

func (d *Dispatcher) ReceiveContinuation(ctx context.Context, dev store.Device, items []Item, index int, at time.Duration, next Continuation) (store.TakeoverRun, error) {
	ctx = PlaybackRequest(ctx)
	list := next.List
	if list == "" {
		list = "接力播放"
	}
	q, err := d.itemQueue(dev, list, items, index, next)
	if err != nil {
		return store.TakeoverRun{}, err
	}
	if next.Drift && len(items) == 1 && d.Random != nil {
		for _, id := range d.Random(listrules.Follow) {
			if id != q.ids[0] {
				q.ids = append(q.ids, id)
			}
		}
		if len(q.ids) > 1 {
			q.list, q.solo = "接着随机放", false
		}
	}
	rt, err := d.itemRoute(ctx, q, q.ids[q.pos], list, false)
	if err != nil {
		return store.TakeoverRun{}, err
	}
	run, err := d.pushAt(ctx, dev, rt, func() func(End) { return d.follow(q) }, at, true, d.progressOf(q, rt))
	if err == nil {
		d.warm(q)
	}
	return run, err
}
