package library

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"trackferry/internal/names"
	"trackferry/internal/store"
)

// 视频跟着曲库扫描一起记下，存在 videos 表，再配到歌上（规则在 video_match.go）。
// 歌曲本身一个字段都不加：界面只查「哪些歌有 MV」这份清单。

// videoExts 是认得的视频后缀和它的封装。
var videoExts = map[string]string{".mp4": "mp4", ".m4v": "mp4", ".mov": "mov", ".mkv": "mkv", ".webm": "webm", ".avi": "avi",
	".ts": "ts", ".m2ts": "ts", ".mts": "ts", ".mpg": "mpeg", ".mpeg": "mpeg", ".wmv": "wmv", ".flv": "flv"}

// settingMVFolders 是「MV 文件夹」，完整路径的 JSON 列表。这里只找视频，不收歌。
const settingMVFolders = "library.mv_folders"

const maxMVFolders = 10

// ErrNoMV：这首歌没有这个 MV，或者文件不在了。
var ErrNoMV = errors.New("这首歌没有这个 MV，或者文件已经不在了")

// MV 是配给一首歌的视频。
type MV struct {
	store.VideoRow
	Auto bool // 自动配上的，不是管理员指定的
}

func (v MV) Name() string { return videoStem(v.Path) }

// mvState 是配好的结果，曲库、视频或选择变了，下次用到时重算。
type mvState struct {
	work    sync.Mutex // 同时只配一份
	table   atomic.Pointer[mvTable]
	changed atomic.Int64
	wake    chan struct{} // 有文件头要读
}

type mvTable struct {
	born, changed int64
	root          string // 当时的主文件夹
	videos        map[int64]store.VideoRow
	tracks        map[int64][]MV
	ids           []int64
	rev           string
	unread        []store.VideoRow // 名字对上了，等读文件头的
}

func (l *Library) videosChanged() {
	l.mvs.changed.Add(1)
	select {
	case l.mvs.wake <- struct{}{}:
	default:
	}
}

// mvTable 是配好的结果。别人正在重配时先用上一份，不等。
func (l *Library) mvTable(ctx context.Context) (*mvTable, error) {
	if !l.mvs.work.TryLock() {
		if t := l.mvs.table.Load(); t != nil && t.root == l.ListRoot() {
			return t, nil
		}
		l.mvs.work.Lock()
	}
	defer l.mvs.work.Unlock()
	return l.rematch(ctx)
}

// mvTableNow 一定给最新的。
func (l *Library) mvTableNow(ctx context.Context) (*mvTable, error) {
	l.mvs.work.Lock()
	defer l.mvs.work.Unlock()
	return l.rematch(ctx)
}

// rematch 要在拿着 work 时调用。
func (l *Library) rematch(ctx context.Context) (*mvTable, error) {
	changed, x := l.mvs.changed.Load(), l.index()
	if t := l.mvs.table.Load(); t != nil && t.changed == changed && t.born == x.born {
		return t, nil
	}
	t, err := l.matchVideos(ctx, x)
	if err != nil {
		return nil, err
	}
	t.born, t.changed, t.root = x.born, changed, x.listRoot
	l.mvs.table.Store(t)
	return t, nil
}

func (l *Library) matchVideos(ctx context.Context, x *index) (*mvTable, error) {
	t := &mvTable{videos: map[int64]store.VideoRow{}, tracks: map[int64][]MV{}, ids: []int64{}, rev: "0"}
	vs, err := l.st.Videos(ctx)
	if err != nil || len(vs) == 0 {
		return t, err
	}
	folder, active := l.Sources(ctx).Folder, l.activeMVFolders(ctx)
	vs = slices.DeleteFunc(vs, func(v store.VideoRow) bool {
		if strings.HasPrefix(v.Root, "/") {
			return !slices.Contains(active, v.Root)
		}
		return !folder // 音乐文件夹没有当曲库用
	})
	byRef := make(map[string]store.VideoRow, len(vs))
	for _, v := range vs {
		t.videos[v.ID], byRef[x.videoRef(v)] = v, v
	}
	choices, err := l.st.MVChoices(ctx)
	if err != nil {
		return nil, err
	}
	chosen := map[int]string{}
	for song, video := range choices {
		if _, here := byRef[video]; video != "" && !here {
			continue // 指定的视频现在找不到，先按自动的配；记录留着，文件回来接着用
		}
		if i, ok := x.listIndex(song); ok {
			if _, own := choices[x.rows[i].ListPath()]; !own || song == x.rows[i].ListPath() {
				chosen[i] = video
			}
		}
	}
	found := map[int][]MV{}
	waiting := map[int64]bool{}
	m := newMVMatcher(x, vs)
	for _, v := range vs {
		for _, i := range m.match(v) {
			if _, ok := chosen[i]; ok {
				continue
			}
			// 没读过文件头，还不知道是不是整场演唱会，先不给。
			if v.Head == store.HeadUnread {
				waiting[v.ID] = true
				continue
			}
			found[i] = append(found[i], MV{v, true})
		}
	}
	for i, ref := range chosen {
		if v, ok := byRef[ref]; ok {
			found[i] = []MV{{v, false}}
			if v.Head == store.HeadUnread {
				waiting[v.ID] = true
			}
		}
	}
	for id := range waiting {
		t.unread = append(t.unread, t.videos[id])
	}
	for i, mvs := range found {
		slices.SortStableFunc(mvs, compareMV)
		t.tracks[x.rows[i].ID] = mvs
		t.ids = append(t.ids, x.rows[i].ID)
		for _, twin := range x.twins[x.rows[i].ID] { // 播放列表里可能记着另一份的编号
			t.tracks[twin.ID] = mvs
			t.ids = append(t.ids, twin.ID)
		}
	}
	slices.Sort(t.ids)
	h := sha256.New()
	for _, id := range t.ids {
		fmt.Fprint(h, id)
		for _, v := range t.tracks[id] {
			fmt.Fprint(h, ":", v.ID, ".", v.Size, ".", v.MTimeMS, ".", v.Head)
		}
		fmt.Fprintln(h)
	}
	t.rev = fmt.Sprintf("%x", h.Sum(nil)[:8])
	return t, nil
}

// compareMV 把各端都能放的排前面，再看清晰度。客户端还会按自己能放什么重选。
func compareMV(a, b MV) int {
	easy := func(v MV) int {
		if v.Container == "mp4" && v.Video == "h264" && (v.Audio == "aac" || v.Audio == "") {
			return 1
		}
		return 0
	}
	if d := easy(b) - easy(a); d != 0 {
		return d
	}
	return b.Height - a.Height
}

// videoRef 是视频的身份，和歌的 ListPath 一样认文件夹本身：换主文件夹、另加的文件夹改了名字都不变。
func (x *index) videoRef(v store.VideoRow) string {
	if strings.HasPrefix(v.Path, "/") {
		return v.Path
	}
	t := store.TrackRow{Path: v.Path, ListRoot: x.listRoot}
	if name, inside, ok := strings.Cut(v.Path, "/"); ok && x.extraScopes[name] != "" {
		t.ListRoot, t.ListRel = x.extraScopes[name], inside
	}
	return t.ListPath()
}

// MVTracks 是有 MV 的歌和这份清单的版本。
func (l *Library) MVTracks(ctx context.Context) (rev string, ids []int64, err error) {
	t, err := l.mvTable(ctx)
	if err != nil {
		return "", nil, err
	}
	return t.rev, t.ids, nil
}

// MVOf 是一首歌的 MV，第一个是默认的。
func (l *Library) MVOf(ctx context.Context, track int64) ([]MV, error) {
	t, err := l.mvTable(ctx)
	if err != nil {
		return nil, err
	}
	return t.tracks[track], nil
}

// MVPool 按文件名找扫到的视频，最多给 limit 个；total 是一共扫到多少个。
func (l *Library) MVPool(ctx context.Context, q string, limit int) (found []MV, total int, err error) {
	t, err := l.mvTable(ctx)
	if err != nil {
		return nil, 0, err
	}
	words := strings.Fields(q)
	for i := range words {
		words[i] = names.Norm(words[i])
	}
	for _, v := range t.videos {
		mv := MV{VideoRow: v}
		name := names.Norm(mv.Name())
		if every(words, func(w string) bool { return strings.Contains(name, w) }) {
			found = append(found, mv)
		}
	}
	slices.SortFunc(found, func(a, b MV) int {
		if d := strings.Compare(a.Name(), b.Name()); d != 0 {
			return d
		}
		return int(a.ID - b.ID)
	})
	return found[:min(len(found), limit)], len(t.videos), nil
}

// SetMV 记下管理员给一首歌的选择。video 为 nil 恢复自动，0 是不要 MV。
func (l *Library) SetMV(ctx context.Context, track int64, video *int64) error {
	x := l.index()
	i, ok := x.byID[track]
	if !ok {
		return ErrNoMV
	}
	songs := []string{x.rows[i].ListPath()}
	for _, twin := range x.twins[x.rows[i].ID] {
		songs = append(songs, twin.ListPath())
	}
	var ref *string
	if video != nil {
		ref = new(string)
		if *video != 0 {
			t, err := l.mvTableNow(ctx)
			if err != nil {
				return err
			}
			v, ok := t.videos[*video]
			if !ok {
				return ErrNoMV
			}
			*ref = x.videoRef(v)
		}
	}
	if err := l.st.SetMVChoice(ctx, songs, ref); err != nil {
		return err
	}
	l.videosChanged()
	_, err := l.mvTableNow(ctx) // 接着查这首歌的，要看到刚才的选择
	return err
}

// OpenMV 打开配给这首歌的视频，id 为 0 时是默认那个。只认编号，不接受路径。
func (l *Library) OpenMV(ctx context.Context, track, id int64) (*os.File, MV, error) {
	mvs, err := l.MVOf(ctx, track)
	if err != nil {
		return nil, MV{}, err
	}
	i := slices.IndexFunc(mvs, func(v MV) bool { return id == 0 || v.ID == id })
	if i < 0 {
		return nil, MV{}, ErrNoMV
	}
	p, ok := l.videoFile(mvs[i].VideoRow)
	if !ok {
		return nil, MV{}, ErrNoMV
	}
	// 链接可以指到文件夹外面（网盘挂载常这样），但指到的也得是视频。
	real, err := filepath.EvalSymlinks(p)
	if err != nil || videoExts[strings.ToLower(filepath.Ext(real))] == "" {
		return nil, MV{}, ErrNoMV
	}
	if fi, err := os.Stat(real); err != nil || !fi.Mode().IsRegular() {
		return nil, MV{}, ErrNoMV
	}
	f, err := os.Open(real)
	if err != nil {
		return nil, MV{}, ErrNoMV
	}
	return f, mvs[i], nil
}

// videoFile 是视频在磁盘上的位置，核对过后缀，也没有越出它的文件夹。
func (l *Library) videoFile(v store.VideoRow) (string, bool) {
	inside, ok := strings.CutPrefix(v.Path, v.Root+"/")
	p := v.Path
	if !strings.HasPrefix(v.Path, "/") {
		inside, ok, p = v.Path, true, l.File(v.Path)
	}
	return p, ok && filepath.IsLocal(filepath.FromSlash(inside)) && videoExts[strings.ToLower(filepath.Ext(p))] != ""
}

// videoScan 收一次扫描里见到的视频。没变的不写数据库；一个视频都没有时什么也不做。
type videoScan struct {
	st      *store.Store
	known   map[string]store.VideoRow
	seen    map[string]bool
	partial map[string]bool // 有视频没看清的文件夹，这次不删它的
	fresh   []store.VideoRow
}

func (l *Library) newVideoScan(ctx context.Context) (*videoScan, error) {
	vs, err := l.st.Videos(ctx)
	if err != nil {
		return nil, err
	}
	s := &videoScan{st: l.st, known: make(map[string]store.VideoRow, len(vs)), seen: map[string]bool{}, partial: map[string]bool{}}
	for _, v := range vs {
		s.known[v.Path] = v
	}
	return s, nil
}

// see 记下一个视频，fi 为 nil 时现取。
func (s *videoScan) see(root, rel string, d fs.DirEntry, fi fs.FileInfo) {
	if fi == nil {
		var err error
		if fi, err = d.Info(); err != nil {
			s.partial[root] = true
			return
		}
	}
	s.seen[rel] = true
	v := store.VideoRow{Path: rel, Root: root, Size: fi.Size(), MTimeMS: fi.ModTime().UnixMilli(), Container: videoExts[strings.ToLower(filepath.Ext(rel))]}
	if old, ok := s.known[rel]; !ok || old.Size != v.Size || old.MTimeMS != v.MTimeMS || old.Root != root {
		s.fresh = append(s.fresh, v)
	}
}

func (s *videoScan) save(ctx context.Context) error {
	err := s.st.SaveVideos(ctx, s.fresh)
	s.fresh = nil
	return err
}

// dropUnseen 删掉文件夹里没见到的视频。只在整个文件夹都读完时调用。
func (s *videoScan) dropUnseen(ctx context.Context, root string) error {
	if s.partial[root] {
		return nil
	}
	var gone []int64
	for p, v := range s.known {
		if v.Root == root && !s.seen[p] {
			gone = append(gone, v.ID)
		}
	}
	return s.st.DropVideos(ctx, gone)
}

func (s *videoScan) holds(root string) bool {
	for _, v := range s.known {
		if v.Root == root {
			return true
		}
	}
	return false
}

// inMusicFolder 报告主文件夹里有没有记着的视频。
func (s *videoScan) inMusicFolder(l *Library) bool {
	for p := range s.known {
		if !strings.HasPrefix(p, "/") && !l.inExtra(p) {
			return true
		}
	}
	return false
}

// scanMVFolders 读「MV 文件夹」。用音乐服务器当曲库时也读。
func (l *Library) scanMVFolders(ctx context.Context) error {
	s, err := l.newVideoScan(ctx)
	if err != nil {
		return err
	}
	active := l.activeMVFolders(ctx)
	for _, v := range s.known {
		if strings.HasPrefix(v.Root, "/") && !slices.Contains(active, v.Root) {
			if err := l.st.DropVideoRoot(ctx, v.Root); err != nil {
				return err
			}
		}
	}
	for _, dir := range active {
		// 整个空了可能是网络共享掉线，和另加的音乐文件夹一样先留着。
		if held, err := l.keepEmptyExtra(ctx, ExtraFolder{Name: dir, Dir: dir}, s.holds(dir), false, time.Now()); err != nil {
			return err
		} else if held {
			continue
		}
		whole := true
		err := walkDirFollowSymlinks(dir, "", func(p string, d fs.DirEntry, werr error) error {
			if ctx.Err() != nil {
				return ctx.Err()
			}
			if werr != nil {
				whole = false
				return fs.SkipDir
			}
			if p != dir && skip(d.Name()) {
				if d.IsDir() {
					return fs.SkipDir
				}
				return nil
			}
			if d.IsDir() || videoExts[strings.ToLower(filepath.Ext(p))] == "" {
				return nil
			}
			var fi fs.FileInfo
			if !d.Type().IsRegular() {
				if fi, werr = os.Stat(p); werr != nil || !fi.Mode().IsRegular() {
					return nil
				}
			}
			s.see(dir, filepath.ToSlash(p), d, fi)
			return nil
		})
		if err != nil && !errors.Is(err, fs.SkipDir) {
			return err
		}
		if err := s.save(ctx); err != nil {
			return err
		}
		if whole {
			if err := s.dropUnseen(ctx, dir); err != nil {
				return err
			}
		}
	}
	return nil
}

func (l *Library) mvFolders(ctx context.Context) ([]string, error) {
	dirs := []string{}
	v, err := l.st.Setting(ctx, settingMVFolders)
	if err != nil || v == "" {
		return dirs, err
	}
	if err := json.Unmarshal([]byte(v), &dirs); err != nil {
		return nil, fmt.Errorf("MV 文件夹的记录读不出来: %w", err)
	}
	return dirs, nil
}

// inLibrary 报告一个文件夹是不是已经跟着曲库一起扫了，再单独读一遍会重复。
func (l *Library) inLibrary(ctx context.Context, dir string) bool {
	return l.Sources(ctx).Folder && (overlap(dir, l.Dir()) || slices.ContainsFunc(l.ExtraFolders(), func(f ExtraFolder) bool { return overlap(dir, f.Dir) }))
}

func (l *Library) activeMVFolders(ctx context.Context) []string {
	dirs, err := l.mvFolders(ctx)
	if err != nil {
		l.log.Warn("MV　" + err.Error())
	}
	return slices.DeleteFunc(dirs, func(dir string) bool { return l.inLibrary(ctx, dir) })
}

// MVFolder 是一个「MV 文件夹」和它现在能不能读。
type MVFolder struct {
	Dir    string `json:"dir"`
	Videos int    `json:"videos"`
	Error  string `json:"error,omitempty"` // missing、denied、empty，covered：已经在曲库的文件夹里
}

// MVFolders 列出「MV 文件夹」。
func (l *Library) MVFolders(ctx context.Context) ([]MVFolder, error) {
	dirs, err := l.mvFolders(ctx)
	if err != nil {
		return nil, err
	}
	t, err := l.mvTable(ctx)
	if err != nil {
		return nil, err
	}
	count := map[string]int{}
	for _, v := range t.videos {
		count[v.Root]++
	}
	out := []MVFolder{}
	for _, dir := range dirs {
		f := MVFolder{Dir: dir, Videos: count[dir]}
		if f.Error = folderTrouble(dir); l.inLibrary(ctx, dir) {
			f.Error = "covered"
		}
		out = append(out, f)
	}
	return out, nil
}

// SetMVFolders 换掉「MV 文件夹」的整份名单，然后重新扫描。原来就有的不再检查，网盘临时掉线也能改别的。
func (l *Library) SetMVFolders(ctx context.Context, raw []string) error {
	if len(raw) > maxMVFolders {
		return ErrSourceRule(fmt.Sprintf("最多添加 %d 个 MV 文件夹。", maxMVFolders))
	}
	had, err := l.mvFolders(ctx)
	if err != nil {
		l.log.Warn("MV　" + err.Error()) // 坏了的记录整份换掉
	}
	dirs := []string{}
	for _, r := range raw {
		dir := r
		if !slices.Contains(had, r) {
			if dir, err = readableDir(r); err != nil {
				return err
			}
			if l.inLibrary(ctx, dir) {
				return ErrSourceRule("这个文件夹和音乐文件夹是同一个或互相包含，里面的 MV 会自动认出来，不用再加。")
			}
		}
		if slices.ContainsFunc(dirs, func(d string) bool { return overlap(d, dir) }) {
			return ErrSourceRule("和已添加的 MV 文件夹是同一个或互相包含：" + dir)
		}
		dirs = append(dirs, dir)
	}
	unlock := l.pauseScan()
	defer unlock()
	if err := l.saveJSON(ctx, settingMVFolders, dirs); err != nil {
		return err
	}
	l.videosChanged()
	return nil
}

// runVideoHeads 在后台读文件头，不挡住扫描。
func (l *Library) runVideoHeads(ctx context.Context) {
	for {
		select {
		case <-ctx.Done():
			return
		case <-l.mvs.wake:
			if err := l.guardedHeads(ctx); err != nil && ctx.Err() == nil {
				l.log.Warn("MV　视频信息没有读完，下次扫描再读", "原因", err)
			}
		}
	}
}

// guardedHeads 让一个古怪的文件最多耽误 MV，不会带倒整个服务。
func (l *Library) guardedHeads(ctx context.Context) (err error) {
	defer func() {
		if p := recover(); p != nil {
			err = fmt.Errorf("程序出错：%v", p)
		}
	}()
	return l.ReadVideoHeads(ctx)
}

// ReadVideoHeads 读配上了歌的视频，每个只读一次。网盘上的不打开，免得触发限流。
func (l *Library) ReadVideoHeads(ctx context.Context) error {
	remote := &remoteFSCache{}
	shown := time.Now()
	for {
		t, err := l.mvTableNow(ctx)
		if err != nil || len(t.unread) == 0 {
			return err
		}
		for part := range slices.Chunk(t.unread, 50) {
			for i := range part {
				if ctx.Err() != nil {
					return ctx.Err()
				}
				v := &part[i]
				p, ok := l.videoFile(*v)
				if ok { // 链接指向网盘的也不打开，先看清指到哪里
					var err error
					p, err = filepath.EvalSymlinks(p)
					ok = err == nil
				}
				switch {
				case !ok:
					v.Head = store.HeadBroken
				case remote.isRemote(p):
					v.Head = store.HeadSkipped
				case readVideoHead(p, v) != nil:
					v.Head = store.HeadBroken
				default:
					v.Head = store.HeadRead
				}
			}
			if err := l.st.SaveVideoHeads(ctx, part); err != nil {
				return err
			}
			if time.Since(shown) > 30*time.Second { // 视频多时分批出现，又不必每批重配一遍
				l.mvs.changed.Add(1)
				shown = time.Now()
			}
		}
		l.mvs.changed.Add(1)
	}
}
