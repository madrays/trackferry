// Package sessions 保管播放会话：每台设备自己的播放列表和放到哪，存在数据库里，用到时才读进内存。
// 排队规则都在 internal/playlist；这里只管归谁、什么时候写、什么时候放掉。
//
// 同一份会话的操作排队做，不同会话互不等待。写数据库不占着会话，曲库扫描占住写连接时照样能切歌。
package sessions

import (
	"context"
	crand "crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"log/slog"
	"slices"
	"sync"
	"time"

	"trackferry/internal/library"
	"trackferry/internal/logx"
	"trackferry/internal/playlist"
	"trackferry/internal/store"
)

const (
	listDelay = 2 * time.Second  // 清单变了，等这么久一起写
	turnDelay = time.Second      // 换歌、暂停，等这么久一起写：连按几下下一首只写一次
	tickEvery = 15 * time.Second // 只是秒数在走，最多这么久写一次；写失败也隔这么久再试
	sweepTime = time.Minute      // 多久收拾一次内存
	idleAfter = 10 * time.Minute // 这么久没用就从内存放掉
	keepOpen  = 24               // 内存里最多留几份；打乱的 17 万首一份约 2.5 MB
	keepFor   = 30 * 24 * time.Hour
	keepDone  = 500 // 记住最近多少个做过的操作
)

// ErrNotFound：没有这份会话，或者它不是你的。两种情况不区分。
var ErrNotFound = errors.New("这份播放列表已经不在了")

// Owner 是会话归谁：账号加上哪一次登录。
type Owner = store.PlayOwner

// Origin 是一份列表从哪来。
type Origin struct {
	List       string          `json:"list,omitempty"`        // 显示的名字
	PlaylistID string          `json:"playlist_id,omitempty"` // 记着进度的歌单、专辑或文件夹，上报进度用
	Source     json.RawMessage `json:"source,omitempty"`      // 能重新展开的来源；手选的歌没有
	Follow     bool            `json:"follow,omitempty"`      // 后面接了随机的歌
}

// Service 管着全部会话。
type Service struct {
	st  *store.Store
	lib *library.Library
	log *slog.Logger

	mu   sync.Mutex
	open map[string]*session
}

// session 是读进内存的一份会话。list 为 nil 表示还没读，或者已经被删掉。
type session struct {
	id   string
	pins int // 正在用它的请求数，归 Service.mu 管

	saving sync.Mutex // 一次只写一份，先后不乱
	mu     sync.Mutex // 以下归它管
	owner  Owner
	list   *playlist.List
	done   []string // 最近做过的操作的键
	// 放到哪一首在 list 里
	position, seq int64
	used          time.Time
	origin        Origin // 清空过就不再带来源，免得又展开回来
	path          string // pathOf 这首的曲库路径
	pathOf        int64
	checked       int64 // 按哪一版曲库核对过失效的歌

	touched time.Time // 最近一次访问，只用来决定什么时候放掉
	saved   time.Time
	listNew bool // 清单还没写
	posNew  bool // 位置还没写
	writing bool
	failed  bool
	timer   *time.Timer
	due     time.Time
}

func New(st *store.Store, lib *library.Library, log *slog.Logger) *Service {
	return &Service{st: st, lib: lib, log: log, open: map[string]*session{}}
}

// State 是一份会话现在的样子。
type State struct {
	ID         string
	Rev        uint64
	Total      int
	Mode       playlist.Mode
	Current    playlist.Entry // 列表空了时 Slot 是 -1
	PositionMS int64
	Seq        int64
	UsedAt     time.Time
	Saved      bool // 最近一次写盘是成功的
	Origin     Origin
}

func (e *session) state() State {
	now, ok := e.list.Current()
	if !ok {
		now.Slot, now.Index = -1, -1
	}
	return State{e.id, e.list.Rev(), e.list.Len(), e.list.Mode(), now, e.position, e.seq, e.used, !e.failed, e.origin}
}

// Create 用排好的列表建一份会话，成为这台设备当前的列表，原来的留作「上一张」。
// 同一个 key 重发时返回已经建好的那份。
func (s *Service) Create(ctx context.Context, owner Owner, key string, list *playlist.List, positionMS int64, from Origin) (id string, err error) {
	raw := make([]byte, 16)
	crand.Read(raw)
	now := time.Now()
	e := &session{id: hex.EncodeToString(raw), owner: owner, list: list, position: positionMS, used: now, touched: now, saved: now, origin: from}
	e.notePath(s.lib)
	row := e.row(true)
	row.CreateKey = key
	id, dropped, err := s.st.AddPlaySession(ctx, row)
	if errors.Is(err, store.ErrNotFound) {
		return "", ErrNotFound
	}
	if err != nil {
		return "", err
	}
	s.forget(dropped)
	s.mu.Lock()
	if id == e.id && s.open[id] == nil { // 同一个 key 的重发可能已经先把它读进来了
		s.open[id] = e
	}
	s.mu.Unlock()
	s.sweep()
	return id, nil
}

// row 是要写进数据库的样子。
func (e *session) row(withList bool) store.PlaySession {
	now := e.state()
	p := store.PlaySession{ID: e.id, Owner: e.owner, Slot: now.Current.Slot, Round: now.Current.Round, Position: e.position, Seq: e.seq, UsedMS: e.used.UnixMilli()}
	if e.pathOf != 0 && e.pathOf == now.Current.Song.ID {
		p.Path = e.path
	}
	if withList {
		done, _ := json.Marshal(e.done)
		origin, _ := json.Marshal(e.origin)
		p.List, p.Origin, p.Done = e.list.Encode(), string(origin), string(done)
	}
	return p
}

// notePath 趁当前这首还在曲库里，记下它的路径。
func (e *session) notePath(lib *library.Library) {
	now, _ := e.list.Current()
	if now.Song.ID == 0 || lib == nil {
		return
	}
	if t, ok := lib.Track(now.Song.ID); ok {
		e.path, e.pathOf = t.ListPath(), now.Song.ID
	}
}

// View 看一份会话。look 里不能留着 list 不还。
func (s *Service) View(ctx context.Context, owner Owner, id string, look func(State, *playlist.List)) error {
	return s.with(ctx, owner, id, func(e *session) { look(e.state(), e.list) })
}

// Restore 把留着的一张放回来，成为当前这张，歌和进度都是原来的。
func (s *Service) Restore(ctx context.Context, owner Owner, id string) error {
	return s.with(ctx, owner, id, func(e *session) {
		e.used = time.Now()
		e.posNew = true
		s.later(e, turnDelay)
	})
}

// IDs 是这台设备留着的会话，最近用的在前。
func (s *Service) IDs(ctx context.Context, owner Owner) ([]string, error) {
	return s.st.PlaySessionIDs(ctx, owner)
}

// Delete 删掉一份会话；id 为空时清掉这台设备的全部。
func (s *Service) Delete(ctx context.Context, owner Owner, id string) error {
	ids, err := s.st.DeletePlaySession(ctx, owner, id)
	s.forget(ids)
	return err
}

// with 独占一份会话去做 do，不在内存就先读回来。
func (s *Service) with(ctx context.Context, owner Owner, id string, do func(*session)) error {
	s.mu.Lock()
	e := s.open[id]
	if e == nil {
		e = &session{id: id}
		s.open[id] = e
	}
	e.pins++
	s.mu.Unlock()
	e.mu.Lock()
	loaded := false
	defer func() {
		empty := e.list == nil
		e.mu.Unlock()
		s.mu.Lock()
		if e.pins--; e.pins == 0 && empty && s.open[id] == e {
			delete(s.open, id)
		}
		s.mu.Unlock()
		if loaded {
			s.sweep()
		}
	}()
	if e.list == nil {
		if err := s.load(ctx, e, owner); err != nil {
			return err
		}
		loaded = true
	}
	if e.owner != owner {
		return ErrNotFound
	}
	e.touched = time.Now()
	do(e)
	e.notePath(s.lib)
	return nil
}

// load 从数据库读回一份。读坏了的当作没有，并删掉；更新版本写的留着，升级回去还能用。
func (s *Service) load(ctx context.Context, e *session, owner Owner) error {
	p, err := s.st.PlaySession(ctx, owner, e.id)
	if errors.Is(err, store.ErrNotFound) {
		return ErrNotFound
	}
	if err != nil {
		return err
	}
	list, err := playlist.Decode(p.List)
	if err != nil {
		s.log.Warn("播放列表　存的数据读不出来", "原因", err)
		if errors.Is(err, playlist.ErrCorrupt) {
			_, _ = s.st.DeletePlaySession(ctx, owner, e.id)
		}
		return ErrNotFound
	}
	if p.Slot >= 0 {
		_ = list.Select(p.Slot, p.Round) // 对不上就停在清单自己记的那首
	}
	e.origin, e.path, e.pathOf, e.checked = Origin{}, p.Path, 0, 0
	_ = json.Unmarshal([]byte(p.Origin), &e.origin)
	if now, ok := list.Current(); ok {
		e.pathOf = now.Song.ID
	}
	e.done = nil
	_ = json.Unmarshal([]byte(p.Done), &e.done)
	e.owner, e.list, e.position, e.seq = owner, list, p.Position, p.Seq
	e.used, e.saved = time.UnixMilli(p.UsedMS), time.Now()
	e.listNew, e.posNew, e.failed = false, false, false
	return nil
}

// later 约好最迟 wait 之后写盘；已经约了更早的就不动。
func (s *Service) later(e *session, wait time.Duration) {
	due := time.Now().Add(wait)
	if !e.due.IsZero() && !due.Before(e.due) {
		return
	}
	e.due = due
	if e.timer != nil {
		e.timer.Stop()
	}
	e.timer = time.AfterFunc(max(wait, 0), func() {
		defer logx.Recover(s.log, "播放列表")
		s.save(e)
	})
}

// save 把没写的写下去。清单没写时位置和它一起写，两边不会对不上。
func (s *Service) save(e *session) {
	e.saving.Lock()
	defer e.saving.Unlock()
	e.mu.Lock()
	e.due = time.Time{}
	if e.list == nil || !e.listNew && !e.posNew {
		e.mu.Unlock()
		return
	}
	withList := e.listNew
	row := e.row(withList)
	e.listNew, e.posNew, e.writing = false, false, true
	e.mu.Unlock()

	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	err := s.st.SavePlaySession(ctx, row)
	cancel()

	e.mu.Lock()
	defer e.mu.Unlock()
	e.writing = false
	switch {
	case err == nil:
		e.saved, e.failed = time.Now(), false
	case errors.Is(err, store.ErrNotFound): // 已经退出登录或清掉了
		e.list = nil
	default:
		if !e.failed {
			s.log.Warn("播放列表　没存进数据库，稍后再试", "原因", err)
		}
		e.failed, e.posNew, e.listNew = true, true, e.listNew || withList
		s.later(e, tickEvery)
	}
}

// forget 把已经删掉的从内存拿走。
func (s *Service) forget(ids []string) {
	for _, id := range ids {
		s.mu.Lock()
		e := s.open[id]
		delete(s.open, id)
		s.mu.Unlock()
		if e != nil {
			e.mu.Lock()
			e.list = nil
			e.mu.Unlock()
		}
	}
}

// sweep 放掉很久没用的，再多就从最久没用的放起。没写完的和正在用的留着。
func (s *Service) sweep() {
	s.mu.Lock()
	defer s.mu.Unlock()
	type idle struct {
		id string
		at time.Time
	}
	var rest []idle
	for id, e := range s.open {
		if e.pins > 0 || !e.mu.TryLock() {
			continue
		}
		busy, at, empty := e.listNew || e.posNew || e.writing, e.touched, e.list == nil
		e.mu.Unlock()
		switch {
		case busy:
		case empty || time.Since(at) > idleAfter:
			delete(s.open, id)
		default:
			rest = append(rest, idle{id, at})
		}
	}
	if over := len(s.open) - keepOpen; over > 0 {
		slices.SortFunc(rest, func(a, b idle) int { return a.at.Compare(b.at) })
		for _, x := range rest[:min(over, len(rest))] {
			delete(s.open, x.id)
		}
	}
}

// Run 定时收拾内存，每天清一次很久没用的，直到 ctx 结束。
func (s *Service) Run(ctx context.Context) {
	tick := time.NewTicker(sweepTime)
	defer tick.Stop()
	var pruned time.Time
	for {
		if time.Since(pruned) >= 24*time.Hour {
			pruned = time.Now()
			if err := s.st.PrunePlaySessions(ctx, pruned.Add(-keepFor)); err != nil && ctx.Err() == nil {
				s.log.Warn("播放列表　没清掉很久没用的", "原因", err)
			}
		}
		s.dropDeleted(ctx)
		s.sweep()
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
		}
	}
}

// dropDeleted 放掉数据库里已经没有的：退出登录时由数据库的触发器删，内存在这里跟上。
func (s *Service) dropDeleted(ctx context.Context) {
	s.mu.Lock()
	held := make([]string, 0, len(s.open))
	for id := range s.open {
		held = append(held, id)
	}
	s.mu.Unlock()
	if len(held) == 0 {
		return
	}
	ids, err := s.st.AllPlaySessionIDs(ctx)
	if err != nil {
		return
	}
	s.forget(slices.DeleteFunc(held, func(id string) bool { return slices.Contains(ids, id) }))
}

// Close 写完所有没写的。要在数据库关闭之前调用。
func (s *Service) Close() {
	s.mu.Lock()
	all := make([]*session, 0, len(s.open))
	for _, e := range s.open {
		all = append(all, e)
	}
	s.mu.Unlock()
	for _, e := range all {
		s.save(e)
	}
}
