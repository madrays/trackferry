package library

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path"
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

// settingMVFolders 是音乐文件夹以外另加的「MV 文件夹」，完整路径的 JSON 列表。这里只找视频，不收歌。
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
	scope   atomic.Int64  // 音源或文件夹变过，不能再借用此前的清单
	wake    chan struct{} // 有文件头要读
	targets videoTargets  // 扫描和目录快照共用的链接解析结果，由 Library.loadMu 保护

	// 后台扫描或读文件头的进度，供设置页判断是否继续等结果。
	mu          sync.Mutex
	deployDir   string // 启动时通过环境变量或配置指定的 MV 文件夹，不写进网页保存的名单
	runner      bool   // Run 正在后台跑，已排队的扫描和读头才会被领走
	scanSeq     uint64 // 已安排的扫描序号
	scanDone    uint64 // 已结束的扫描序号
	scanning    bool   // Scan 正在执行（含 scanMVFolders）
	headsSeq    uint64 // 已安排的读头序号
	headsDone   uint64 // 已结束的读头序号
	headsActive int    // 正在执行的 ReadVideoHeads 次数
}

// MVScanning 报告后台是否正在扫描文件夹或读取视频信息。
func (l *Library) MVScanning() bool {
	l.mvs.mu.Lock()
	defer l.mvs.mu.Unlock()
	if l.mvs.scanning || l.mvs.headsActive > 0 {
		return true
	}
	if !l.mvs.runner {
		return false
	}
	return l.mvs.scanSeq != l.mvs.scanDone || l.mvs.headsSeq != l.mvs.headsDone
}

type mvTable struct {
	born, changed int64
	scope         int64
	musicOff      bool // 音源全关时，旧目录编号也不能在文件夹详情里带出音乐目录的视频
	videos        map[int64]store.VideoRow
	tracks        map[int64][]MV
	firstTrack    map[int64]int64 // 视频编号 → 清单里第一首配对歌曲
	ids           []int64
	rev           string
	unread        []store.VideoRow // 先读能配到歌的，再读其余文件夹视频
}

func (l *Library) videosChanged() {
	l.refreshFolderVideos()
	l.mvs.changed.Add(1) // 重配要用刚刷新的原件编号
	l.mvs.mu.Lock()
	if l.mvs.runner {
		l.mvs.headsSeq++
	}
	l.mvs.mu.Unlock()
	select {
	case l.mvs.wake <- struct{}{}:
	default:
	}
}

// 别人正在重配时先用上一份。音源或目录变过的旧清单不能再给，先返回空清单。
func (l *Library) mvTable(ctx context.Context) (*mvTable, error) {
	if !l.mvs.work.TryLock() {
		if t := l.mvs.table.Load(); t != nil {
			if t.scope != l.mvs.scope.Load() {
				return &mvTable{ids: []int64{}, rev: "0"}, nil
			}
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
	for {
		scope, changed, x := l.mvs.scope.Load(), l.mvs.changed.Load(), l.index()
		if t := l.mvs.table.Load(); t != nil && t.scope == scope && t.changed == changed && t.born == x.born {
			return t, nil
		}
		t, err := l.matchVideos(ctx, x)
		if err != nil {
			return nil, err
		}
		if scope != l.mvs.scope.Load() {
			continue // 重配过程中换过音源或目录，重新核对
		}
		t.born, t.changed, t.scope = x.born, changed, scope
		l.mvs.table.Store(t)
		return t, nil
	}
}

// 移除目录后不必等下次扫描删掉旧记录。音源全关时主、附加音乐目录都停扫，
// 只在文件夹视图隐藏它们的缓存，配歌和管理仍按原范围读取。
func (l *Library) activeVideos(ctx context.Context, forFolders bool) ([]store.VideoRow, []string, error) {
	vs, err := l.st.Videos(ctx)
	if err != nil || len(vs) == 0 {
		return nil, nil, err
	}
	src := l.Sources(ctx)
	music, active := l.musicFolder(src.Folder), l.activeMVFolders(ctx)
	vs = slices.DeleteFunc(vs, func(v store.VideoRow) bool {
		if strings.HasPrefix(v.Root, "/") {
			rel, ok := strings.CutPrefix(v.Path, v.Root+"/")
			return !ok || !fs.ValidPath(rel) || !slices.Contains(active, v.Root)
		}
		if forFolders && len(src.Order) == 0 {
			return true
		}
		return !fs.ValidPath(v.Path) || music == "" && !l.inExtra(v.Path)
	})
	return vs, active, nil
}

// 未读头、网盘跳过或编码未知仍可交给播放器尝试，确定只有声音的除外。
func folderVideoValid(v store.VideoRow) bool {
	return v.Size > 0 && (v.Head != store.HeadRead || v.Video != "") && videoExts[strings.ToLower(path.Ext(v.Path))] != ""
}

func (l *Library) matchVideos(ctx context.Context, x *index) (*mvTable, error) {
	t := &mvTable{videos: map[int64]store.VideoRow{}, tracks: map[int64][]MV{}, firstTrack: map[int64]int64{}, ids: []int64{}, rev: "0"}
	vs, _, err := l.activeVideos(ctx, false)
	if err != nil || len(vs) == 0 {
		return t, err
	}
	src := l.Sources(ctx)
	t.musicOff = len(src.Order) == 0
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
	if len(waiting) == 0 { // 配对先发布，独立视频再多也不拖慢歌曲小标
		for _, v := range vs {
			if v.Head == store.HeadUnread && folderVideoValid(v) {
				t.unread = append(t.unread, v)
			}
		}
	}
	add := func(song store.TrackRow, mvs []MV) {
		// 开关已经保存，曲库索引可能还没来得及重新加载。
		if k := l.sourceOf(song); k != "" && !slices.Contains(src.Order, k) {
			return
		}
		t.tracks[song.ID] = mvs
		t.ids = append(t.ids, song.ID)
	}
	// 同一首歌既能从别名配上，又能从新增的原件配上时，沿用较早的编号。
	// 手选仍然按原路径查找，目录里的原件也能显示配对歌曲。
	original := func(id int64, forFolder bool) int64 {
		if link := x.folderVideos.aliases[id]; link.original != 0 && (forFolder || !link.cached) {
			return link.original
		}
		return id
	}
	for i, mvs := range found {
		if len(mvs) > 1 && len(x.folderVideos.aliases) > 0 {
			seen := map[int64]bool{}
			mvs = slices.DeleteFunc(mvs, func(v MV) bool {
				id := original(v.ID, false)
				duplicate := seen[id]
				seen[id] = true
				return duplicate
			})
		}
		slices.SortStableFunc(mvs, compareMV)
		add(x.rows[i], mvs)
		for _, twin := range x.twins[x.rows[i].ID] { // 播放列表里可能记着另一份的编号
			add(twin, mvs)
		}
	}
	slices.Sort(t.ids)
	h := sha256.New()
	for _, id := range t.ids {
		fmt.Fprint(h, id)
		for _, v := range t.tracks[id] {
			if file := original(v.ID, true); t.firstTrack[file] == 0 {
				t.firstTrack[file] = id
			}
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

// FolderVideo 是目录中的视频，可能尚未配给任何歌曲。
type FolderVideo struct {
	MV
	TrackID int64
}

// FolderVideos 按目录原序取最新的文件头和配对，不给已移除目录的旧记录。
func (l *Library) FolderVideos(ctx context.Context, ids []int64) ([]FolderVideo, error) {
	t, err := l.mvTableNow(ctx)
	if err != nil {
		return nil, err
	}
	out := make([]FolderVideo, 0, len(ids))
	aliases := l.index().folderVideos.aliases
	for _, id := range ids {
		if _, link := aliases[id]; link {
			continue
		}
		if v, ok := t.videos[id]; ok && folderVideoValid(v) {
			if t.musicOff && !strings.HasPrefix(v.Root, "/") {
				continue
			}
			out = append(out, FolderVideo{MV{VideoRow: v}, t.firstTrack[id]})
		}
	}
	return out, nil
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

// OpenVideo 按扫描编号取原文件。独立播放不依赖配歌，链接解析后也必须在有效根内。
func (l *Library) OpenVideo(ctx context.Context, videoID int64) (*os.File, MV, error) {
	t, err := l.mvTableNow(ctx)
	if err != nil {
		return nil, MV{}, err
	}
	v, ok := t.videos[videoID]
	if !ok || !folderVideoValid(v) {
		return nil, MV{}, ErrNoMV
	}
	root, rel := v.Root, v.Path
	if strings.HasPrefix(root, "/") {
		rel, ok = strings.CutPrefix(v.Path, root+"/")
		if !ok || !slices.Contains(l.activeMVFolders(ctx), root) {
			return nil, MV{}, ErrNoMV
		}
	} else {
		root, rel = l.Place(v.Path)
		if !l.inExtra(v.Path) && root != l.musicFolder(l.Sources(ctx).Folder) {
			return nil, MV{}, ErrNoMV
		}
	}
	if root == "" || !fs.ValidPath(rel) || !filepath.IsLocal(filepath.FromSlash(rel)) {
		return nil, MV{}, ErrNoMV
	}
	root = realDir(root)
	real, err := filepath.EvalSymlinks(filepath.Join(root, filepath.FromSlash(rel)))
	if err != nil || videoExts[strings.ToLower(filepath.Ext(real))] == "" {
		return nil, MV{}, ErrNoMV
	}
	inside, err := filepath.Rel(root, real)
	if err != nil || !filepath.IsLocal(inside) {
		return nil, MV{}, ErrNoMV
	}
	fi, err := os.Stat(real)
	if err != nil || !fi.Mode().IsRegular() {
		return nil, MV{}, ErrNoMV
	}
	f, err := os.OpenInRoot(root, inside)
	if err != nil {
		return nil, MV{}, ErrNoMV
	}
	if opened, err := f.Stat(); err != nil || !os.SameFile(fi, opened) || t.scope != l.mvs.scope.Load() {
		f.Close()
		return nil, MV{}, ErrNoMV
	}
	return f, MV{VideoRow: v}, nil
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

// videoTargets 只供扫描去重和目录展示，不能用来打开文件。重启后建索引时补齐，
// 同一轮扫描内重载歌曲、读文件头或改手选不必逐个重新访问挂载盘。
type videoTargets map[string]string

func (t videoTargets) resolve(file string) string {
	if real, ok := t[file]; ok {
		return real
	}
	real, _ := filepath.EvalSymlinks(file)
	t[file] = real
	return real
}

// 根和文件要用同一轮的解析结果。重扫前可能先重载曲库，此时挂载点
// 已离线，用根的字面路径比较上次的真实路径会把根内文件判到外面。
func (t videoTargets) root(dir string) string {
	if real := t.resolve(dir); real != "" {
		return real
	}
	return filepath.Clean(dir)
}

// videoScan 收一次扫描里见到的视频。没变的不写数据库；一个视频都没有时什么也不做。
type videoScan struct {
	st      *store.Store
	known   map[string]store.VideoRow
	seen    map[string]bool
	partial map[string]bool // 有视频没看清的文件夹，这次不删它的
	fresh   []store.VideoRow
	music   []string // 单独扫 MV 文件夹时跳过的音乐目录，已解析链接
	targets videoTargets
	files   map[string]bool   // 独立 MV 根内可用的文件
	links   map[string]bool   // 指向根外的链接仍可配歌，但不能占掉原件
	skipped map[string]string // 本轮未跟进的链接，仅在核对离线记录时读指向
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
	return s.drop(ctx, func(v store.VideoRow) bool { return v.Root == root && !s.seen[v.Path] })
}

func (s *videoScan) drop(ctx context.Context, gone func(store.VideoRow) bool) error {
	var ids []int64
	for _, v := range s.known {
		if gone(v) {
			ids = append(ids, v.ID)
		}
	}
	return s.st.DropVideos(ctx, ids)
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

// walk 走一个文件夹，把里面的视频记到 root 名下，路径以 as 开头；整个读完了才删没见到的。
// flat：只看这一层，下面的另外走。
func (s *videoScan) walk(ctx context.Context, top, skipReal, root, as string, flat bool) error {
	var own string
	if s.files != nil {
		own = s.targets.root(top)
	}
	err := walkDirFollowSymlinks(top, skipReal, func(p string, d fs.DirEntry, werr error) error {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if werr != nil {
			s.partial[root] = true
			return fs.SkipDir
		}
		if p != top && (skip(d.Name()) || flat && d.IsDir()) {
			if d.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		if d.IsDir() {
			return nil
		}
		video := videoExts[strings.ToLower(filepath.Ext(p))] != ""
		var fi fs.FileInfo
		if video && !d.Type().IsRegular() {
			fi, werr = os.Stat(p)
			video = werr == nil && fi.Mode().IsRegular()
		}
		if !video {
			// 目标离线后，目录链接也会作为普通链接交给遍历回调。
			if s.skipped != nil && d.Type()&fs.ModeSymlink != 0 {
				s.skipped[p] = ""
			}
			return nil
		}
		if s.files != nil {
			real := s.targets.resolve(p)
			if real == "" {
				s.partial[root] = true
				return nil
			}
			seen := s.files
			if !insideAny(real, []string{own}) {
				seen = s.links
			}
			if insideAny(real, s.music) || seen[real] {
				return nil
			}
			seen[real] = true
		}
		rel, _ := filepath.Rel(top, p)
		s.see(root, path.Join(as, filepath.ToSlash(rel)), d, fi)
		return nil
	}, s.music...)
	if err != nil && !errors.Is(err, fs.SkipDir) {
		return err
	}
	if err := s.save(ctx); err != nil {
		return err
	}
	if s.files != nil {
		return nil // 独立 MV 目录等各根都读完，才能判断断链指向的原件是否保留
	}
	return s.dropUnseen(ctx, root)
}

// 只按这次读到的链接和另一个根保留的记录认回别名。链接删了、原件确实
// 删了或移除了来源，都照常清理。目录快照的历史关联不参与扫描。
func (s *videoScan) linksToOfflineVideo(v store.VideoRow) bool {
	if len(s.skipped) == 0 || len(s.partial) == 0 {
		return false
	}
	for p := v.Path; len(p) > len(v.Root); p = path.Dir(p) {
		dest, ok := s.skipped[p]
		if !ok {
			continue
		}
		if dest == "" {
			raw, err := os.Readlink(p)
			if err != nil {
				delete(s.skipped, p)
				return false
			}
			if !filepath.IsAbs(raw) {
				raw = filepath.Join(filepath.Dir(p), raw)
			}
			dest = filepath.Clean(raw)
			s.skipped[p] = dest
		}
		target, known := s.known[dest+strings.TrimPrefix(v.Path, p)]
		return known && s.partial[target.Root]
	}
	return false
}

// musicFolder 是现在能找 MV 的主文件夹，没有就是空的。没当曲库用时也找，但只限真的配置过或挂载进来的：
// Docker 没挂载、飞牛没设置的不算，也不碰系统目录。
func (l *Library) musicFolder(source bool) string {
	dir := l.Dir()
	if source {
		return dir
	}
	if l.FolderBlock != nil {
		if why := l.FolderBlock(); why != "" && why != FolderNotDocker { // 直接安装的可以在配置里写
			return ""
		}
	}
	for _, d := range []string{dir, realDir(dir)} {
		if clean, err := ValidateFolderDir(d); err != nil || clean == "" {
			return ""
		}
	}
	return dir
}

// emptyVideos 报告一个空了的文件夹要不要先留着它的视频：可能是网络共享掉线。
// 按完整路径计时，和歌曲的分开，互不影响。
func (l *Library) emptyVideos(ctx context.Context, dir string, known bool) (bool, error) {
	return l.keepEmptyExtra(ctx, ExtraFolder{Name: dir, Dir: dir}, known, false, time.Now())
}

// scanMVFolders 在歌曲以外单独找视频：「MV 文件夹」，和没当曲库用的音乐文件夹。
func (l *Library) scanMVFolders(ctx context.Context) error {
	s, err := l.newVideoScan(ctx)
	if err != nil {
		return err
	}
	src := l.Sources(ctx)
	switch {
	case src.Folder: // 视频跟着歌曲一起扫过了
		err = l.clearEmptyVideos(ctx)
	case len(src.Order) > 0: // 音源全关着时没有歌可配
		err = l.scanMusicVideos(ctx, s, l.musicFolder(false))
	}
	if err != nil {
		return err
	}
	active := l.activeMVFolders(ctx)
	if err := s.drop(ctx, func(v store.VideoRow) bool { return strings.HasPrefix(v.Root, "/") && !slices.Contains(active, v.Root) }); err != nil {
		return err
	}
	s.targets = videoTargets{}
	defer func() {
		l.loadMu.Lock()
		l.mvs.targets = s.targets
		l.loadMu.Unlock()
	}()
	if len(active) == 0 {
		return nil
	}
	main := l.musicFolder(src.Folder)
	if main != "" {
		s.music = append(s.music, s.targets.root(main))
	}
	for _, f := range l.ExtraFolders() {
		s.music = append(s.music, s.targets.root(f.Dir))
	}
	s.files = map[string]bool{}
	s.links = map[string]bool{}
	s.skipped = map[string]string{}
	// 音乐文件夹里也可能有指向外面视频的链接。
	for p := range s.known {
		if err := ctx.Err(); err != nil {
			return err
		}
		if !s.seen[p] && !strings.HasPrefix(p, "/") && (main != "" || l.inExtra(p)) {
			s.links[s.targets.resolve(l.File(p))] = true
		}
	}
	for p := range s.seen {
		if err := ctx.Err(); err != nil {
			return err
		}
		s.links[s.targets.resolve(l.File(p))] = true
	}
	for _, dir := range active {
		if held, err := l.emptyVideos(ctx, dir, s.holds(dir)); err != nil {
			return err
		} else if held {
			s.partial[dir] = true
			continue
		}
		if err := s.walk(ctx, dir, "", dir, dir, false); err != nil {
			return err
		}
	}
	return s.drop(ctx, func(v store.VideoRow) bool {
		return slices.Contains(active, v.Root) && !s.partial[v.Root] && !s.seen[v.Path] && !s.linksToOfflineVideo(v)
	})
}

// scanMusicVideos 找没当曲库用的音乐文件夹里的视频。只记视频，不碰歌曲和同步结果。
// 路径和当曲库用时一样，来回切换时编号和管理员的选择都不变。
func (l *Library) scanMusicVideos(ctx context.Context, s *videoScan, main string) error {
	extras := l.ExtraFolders()
	for _, f := range extras {
		if held, err := l.emptyVideos(ctx, f.Dir, s.holds(f.Name)); err != nil {
			return err
		} else if held {
			continue
		}
		if err := s.walk(ctx, f.Dir, "", f.Name, f.Name, false); err != nil {
			return err
		}
	}
	if main == "" {
		return nil
	}
	entries, err := os.ReadDir(main)
	if err != nil {
		return nil // 读不到的什么都不删，设置页会说原因
	}
	if held, err := l.emptyVideos(ctx, main, s.inMusicFolder(l)); err != nil || held {
		return err
	}
	if len(entries) == 0 && folderTrouble(main) != "empty" {
		return nil // 刚恢复，下次再读
	}
	roots, _ := topFolders(main, entries, extras)
	for _, root := range roots {
		skipReal := ""
		if root != "" {
			skipReal = realDir(main)
		}
		if err := s.walk(ctx, filepath.Join(main, root), skipReal, root, root, root == ""); err != nil {
			return err
		}
	}
	return s.drop(ctx, func(v store.VideoRow) bool {
		return !strings.HasPrefix(v.Root, "/") && !l.inExtra(v.Path) && !slices.Contains(roots, v.Root)
	})
}

// clearEmptyVideos 在音乐文件夹当曲库用时清掉单独的计时，以后再切回来重新算起。
func (l *Library) clearEmptyVideos(ctx context.Context) error {
	dirs := []string{l.Dir()}
	for _, f := range l.ExtraFolders() {
		dirs = append(dirs, f.Dir)
	}
	for _, dir := range dirs {
		key := settingEmptySince + "." + dir
		if v, err := l.st.Setting(ctx, key); err != nil {
			return err
		} else if v == "" {
			continue
		}
		if err := l.st.SetSetting(ctx, key, ""); err != nil {
			return err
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

// inLibrary 只认音乐文件夹本身和它的子目录，上级目录里还可能有别的视频。
func (l *Library) inLibrary(ctx context.Context, dir string) bool {
	main := l.musicFolder(l.Sources(ctx).Folder)
	return main != "" && within(dir, main) || slices.ContainsFunc(l.ExtraFolders(), func(f ExtraFolder) bool { return within(dir, f.Dir) })
}

func (l *Library) deployMVDir() string {
	l.mvs.mu.Lock()
	defer l.mvs.mu.Unlock()
	return l.mvs.deployDir
}

// SetDeployMVDir 记下启动时指定的 MV 文件夹（如 TRACKFERRY_MV_DIR）。
// 传空字符串表示未指定；目录不存在、不可读或路径不合法时返回错误，不启用它。
func (l *Library) SetDeployMVDir(raw string) error {
	var dir string
	if strings.TrimSpace(raw) != "" {
		var err error
		dir, err = readableDir(raw)
		if err != nil {
			return err
		}
	}
	l.mvs.mu.Lock()
	changed := l.mvs.deployDir != dir
	l.mvs.deployDir = dir
	l.mvs.mu.Unlock()
	if changed {
		l.mvs.scope.Add(1)
		l.videosChanged()
	}
	return nil
}

func (l *Library) activeMVFolders(ctx context.Context) []string {
	dirs, err := l.mvFolders(ctx)
	if err != nil {
		l.log.Warn("MV　" + err.Error())
	}
	deploy := l.deployMVDir()
	active := make([]string, 0, len(dirs)+1)
	if deploy != "" && !l.inLibrary(ctx, deploy) {
		active = append(active, deploy)
	}
	for _, dir := range dirs {
		if (deploy != "" && within(dir, deploy)) || l.inLibrary(ctx, dir) {
			continue
		}
		active = append(active, dir)
	}
	return active
}

// MVFolder 是一个「MV 文件夹」和它现在能不能读。
type MVFolder struct {
	Dir    string `json:"dir"`
	Videos int    `json:"videos"`
	Error  string `json:"error,omitempty"`  // missing、denied、empty，covered：在自动找的音乐文件夹内
	Deploy bool   `json:"deploy,omitempty"` // 安装或启动配置里指定的，网页上不能直接移除
}

// MVFolders 列出「MV 文件夹」，和不用添加、自动会找的音乐文件夹。
func (l *Library) MVFolders(ctx context.Context) (added, auto []MVFolder, err error) {
	dirs, err := l.mvFolders(ctx)
	if err != nil {
		return nil, nil, err
	}
	t, err := l.mvTable(ctx)
	if err != nil {
		return nil, nil, err
	}
	extras := l.ExtraDirs()
	music := l.musicFolder(l.Sources(ctx).Folder)
	count := map[string]int{}
	for _, v := range t.videos {
		if dir := extras[v.Root]; strings.HasPrefix(v.Root, "/") {
			count[v.Root]++
		} else if dir != "" {
			count[dir]++
		} else {
			count[music]++
		}
	}
	added, auto = []MVFolder{}, []MVFolder{}
	deploy := l.deployMVDir()
	if deploy != "" {
		f := MVFolder{Dir: deploy, Videos: count[deploy], Deploy: true}
		if f.Error = folderTrouble(deploy); l.inLibrary(ctx, deploy) {
			f.Error = "covered"
		}
		added = append(added, f)
	}
	for _, dir := range dirs {
		if dir == deploy {
			continue
		}
		f := MVFolder{Dir: dir, Videos: count[dir]}
		if f.Error = folderTrouble(dir); l.inLibrary(ctx, dir) || (deploy != "" && within(dir, deploy)) {
			f.Error = "covered"
		}
		added = append(added, f)
	}
	why := ""
	if l.FolderBlock != nil {
		why = l.FolderBlock()
	}
	switch main := (MVFolder{Dir: music, Videos: count[music]}); {
	case music == "" && why == FolderMissing && l.Dir() != "":
		auto = append(auto, MVFolder{Dir: l.Dir(), Error: "missing"}) // 没挂载，或者设好的不见了
	case music != "":
		main.Error = folderTrouble(music)
		// 默认的 /music 不在，而它本来就用不上：直接安装没配置过，或者只用另加的文件夹。
		if music != "/music" || main.Error != "missing" || why == "" && len(extras) == 0 {
			auto = append(auto, main)
		}
	}
	for _, f := range l.ExtraFolders() {
		auto = append(auto, MVFolder{Dir: f.Dir, Videos: count[f.Dir], Error: folderTrouble(f.Dir)})
	}
	return added, auto, nil
}

// SetMVFolders 换掉「MV 文件夹」的整份名单，然后重新扫描。原来就有的不再检查，网盘临时掉线也能改别的。
// covered 是不用单独保存的：在自动找的音乐文件夹内，或者在名单里另一个的里面。
func (l *Library) SetMVFolders(ctx context.Context, raw []string) (covered []string, err error) {
	had, err := l.mvFolders(ctx)
	if err != nil {
		l.log.Warn("MV　" + err.Error()) // 坏了的记录整份换掉
	}
	deploy := l.deployMVDir()
	dirs, covered := []string{}, []string{}
	// 同路径只显示安装项，客户端保存时会略过它。被安装目录覆盖的子目录
	// 仍有移除按钮，留在提交名单里的才保留。新加的重叠目录照常去掉。
	if deploy != "" {
		for _, dir := range had {
			if dir == deploy || (slices.Contains(raw, dir) && within(dir, deploy)) {
				dirs = append(dirs, dir)
			}
		}
	}
	for _, r := range raw {
		dir := r
		if !slices.Contains(had, r) {
			if dir, err = readableDir(r); err != nil {
				return nil, err
			}
		}
		switch {
		case slices.Contains(dirs, dir):
		case l.inLibrary(ctx, dir), deploy != "" && within(dir, deploy), slices.ContainsFunc(dirs, func(d string) bool { return within(dir, d) }):
			covered = append(covered, dir)
		default:
			dirs = slices.DeleteFunc(dirs, func(d string) bool {
				if !within(d, dir) {
					return false
				}
				covered = append(covered, d)
				return true
			})
			dirs = append(dirs, dir)
		}
	}
	if len(dirs) > maxMVFolders {
		return nil, ErrSourceRule(fmt.Sprintf("最多添加 %d 个 MV 文件夹。", maxMVFolders))
	}
	unlock := l.pauseScan()
	defer unlock()
	if err := l.saveJSON(ctx, settingMVFolders, dirs); err != nil {
		return nil, err
	}
	l.mvs.scope.Add(1)
	l.videosChanged()
	return covered, nil
}

// runVideoHeads 在后台读文件头，不挡住扫描。
func (l *Library) runVideoHeads(ctx context.Context) {
	for {
		select {
		case <-ctx.Done():
			return
		case <-l.mvs.wake:
			l.mvs.mu.Lock()
			seq := l.mvs.headsSeq
			l.mvs.headsActive++
			l.mvs.mu.Unlock()
			err := l.guardedHeads(ctx)
			l.mvs.mu.Lock()
			l.mvs.headsActive--
			if seq > l.mvs.headsDone {
				l.mvs.headsDone = seq
			}
			l.mvs.mu.Unlock()
			if err != nil && ctx.Err() == nil {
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

// ReadVideoHeads 先读配上了歌的视频，每个只读一次。网盘上的不打开，免得触发限流。
func (l *Library) ReadVideoHeads(ctx context.Context) error {
	l.mvs.mu.Lock()
	l.mvs.headsActive++
	l.mvs.mu.Unlock()
	defer func() {
		l.mvs.mu.Lock()
		l.mvs.headsActive--
		l.mvs.mu.Unlock()
	}()
	remote := &remoteFSCache{}
	shown := time.Now()
	for {
		t, err := l.mvTableNow(ctx)
		if err != nil || len(t.unread) == 0 {
			return err
		}
		for batch := range slices.Chunk(t.unread, 50) {
			part := slices.Clone(batch)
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
			if slices.ContainsFunc(part, func(v store.VideoRow) bool { return v.Head == store.HeadRead && v.Video == "" }) {
				l.refreshFolderVideos()
			}
			if time.Since(shown) > 30*time.Second { // 视频多时分批出现，又不必每批重配一遍
				l.mvs.changed.Add(1)
				shown = time.Now()
			}
		}
		l.mvs.changed.Add(1)
	}
}
