package library

import (
	"bytes"
	"cmp"
	"context"
	"crypto/sha1"
	"encoding/hex"
	"fmt"
	"io/fs"
	"iter"
	"maps"
	"path"
	"path/filepath"
	"slices"
	"strings"
	"sync"

	"golang.org/x/text/collate"
	"golang.org/x/text/language"

	"trackferry/internal/listrules"
	"trackferry/internal/store"
)

// SettingFoldersEnabled 控制全局是否展示文件夹视图（默认开启，仅 "0" 关闭）。
const SettingFoldersEnabled = "library.folders_enabled"

// FolderRootAll 是启用多个曲库来源时的虚拟总根标识。
const FolderRootAll = "fld:all"

// KindMV 只用于文件夹视图，不是歌曲来源。
const KindMV = "mv"

// FolderSourceInfo 描述文件夹树中的一个曲库来源。
type FolderSourceInfo struct {
	Kind string
	Name string
}

// FolderNode 是目录树中的一个节点摘要。
type FolderNode struct {
	ID            string   `json:"id"`
	ParentID      string   `json:"parent_id,omitempty"`
	Name          string   `json:"name"`
	Source        string   `json:"source,omitempty"`
	SourceName    string   `json:"source_name,omitempty"`
	RelPath       string   `json:"rel_path,omitempty"`
	Cover         string   `json:"cover,omitempty"`
	PreviewCovers []string `json:"preview_covers,omitempty"`
	DirectTracks  int      `json:"direct_tracks"`
	TotalTracks   int      `json:"total_tracks"`
	DirectMVs     int      `json:"direct_mvs,omitempty"`
	TotalMVs      int      `json:"total_mvs,omitempty"`
	ChildCount    int      `json:"child_count"`
	AddedMS       int64    `json:"added_ms,omitempty"`
}

// FolderTreeView 是完整轻量目录树视图，供双栏左侧树和离线初始化使用。
type FolderTreeView struct {
	Available      bool         `json:"available"`
	RootID         string       `json:"root_id,omitempty"`
	MultiSource    bool         `json:"multi_source,omitempty"`
	Nodes          []FolderNode `json:"nodes"`
	MissingSources []string     `json:"missing_sources,omitempty"`
}

// FolderBreadcrumb 是面包屑导航中的一级目录。
type FolderBreadcrumb struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

// FolderDetail 是单个文件夹的完整展示内容。
type FolderDetail struct {
	Folder      FolderNode         `json:"folder"`
	Breadcrumbs []FolderBreadcrumb `json:"breadcrumbs"`
	Children    []FolderNode       `json:"children"`
	Tracks      []store.TrackRow   `json:"tracks"`
	VideoIDs    []int64            `json:"-"`
}

// TrackFolderRef 是面向原生客户端的脱敏逻辑路径信息（不含宿主机绝对路径）。
type TrackFolderRef struct {
	SourceKind string `json:"source_kind"`
	FolderRel  string `json:"folder_rel"`
}

type folderEntry struct {
	rowIdx   int
	fileName string
}

type folderVideos struct {
	paths   []folderVideoPath
	music   map[string]int             // 按歌曲扫描报告的顶层目录名计数，不改扫描报告
	aliases map[int64]folderVideoAlias // 按跨根链接的配歌编号查目录里的原件
}

type folderVideoAlias struct {
	root, real string
	original   int64
	cached     bool // 只供目录展示，不参与歌曲 MV 的去重
}

type folderVideoPath struct {
	id          int64
	source, rel string
}

type folderNodeData struct {
	node     FolderNode
	children []string // 已按中文自然序排好的子目录 ID
	byTitle  func() []folderEntry
	direct   []folderEntry
	videos   []folderVideoPath // 只存本层视频，不进歌曲区间
	lo, hi   int               // 整棵子树的曲目在 folderTree.flat 里的区间，用于子树随机排除
}

type folderTree struct {
	available      bool
	rootID         string
	multiSource    bool
	missingSources []string
	feiniuRoots    map[string]string // 逻辑挂载标签 → 展示名，空键是直接铺在来源下的首个挂载
	nodes          map[string]*folderNodeData
	order          []string // 前序遍历顺序，便于返回紧凑树数组
	flat           []int    // 按前序接起来的各目录直属曲目 rowIdx；同一首歌在几个目录里就出现几次
}

// subtree 是目录及其全部子目录的曲目 rowIdx，可能有重复。
func (t *folderTree) subtree(n *folderNodeData) []int { return t.flat[n.lo:n.hi] }

// FolderID 计算稳定的目录标识；Go 后端与 Rust tf-core 必须保持逐字节一致。
func FolderID(source, relDir string) string {
	if source == "" && relDir == "" {
		return FolderRootAll
	}
	if relDir == "" {
		return "fld:" + source + ":root"
	}
	sum := sha1.Sum([]byte(source + "\x00" + relDir))
	return "fld:" + source + ":" + hex.EncodeToString(sum[:6])
}

func isASCIIAlpha(b byte) bool {
	return (b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z')
}

// cleanFolderFilePath 清洗不同平台与曲库服务器上报的路径，拆分为目录段与文件名。
func cleanFolderFilePath(raw string) (dirs []string, fileName string, ok bool) {
	s := raw
	if strings.TrimSpace(s) == "" {
		return nil, "", false
	}
	s = strings.ReplaceAll(s, "\\", "/")
	if len(s) >= 2 && isASCIIAlpha(s[0]) && s[1] == ':' {
		s = s[2:]
	}
	var segs []string
	for part := range strings.SplitSeq(s, "/") {
		if part == "" || part == "." {
			continue
		}
		if strings.TrimSpace(part) == ".." {
			return nil, "", false
		}
		segs = append(segs, part)
	}
	if len(segs) == 0 {
		return nil, "", false
	}
	return segs[:len(segs)-1], segs[len(segs)-1], true
}

func defaultSourceName(kind string) string {
	switch kind {
	case KindMV:
		return "MV 文件夹"
	case SourceFiles:
		return "音乐文件夹"
	case KindFeiniu:
		return "飞牛音乐"
	case KindNavidrome:
		return "Navidrome"
	case KindJellyfin:
		return "Jellyfin"
	case KindEmby:
		return "Emby"
	default:
		return kind
	}
}

// 音乐文件夹直接用扫描时的相对路径，独立 MV 根只露出末级目录名。
// 同名根按配置顺序区分，绝不借用上级目录或盘符。
func (l *Library) folderVideoPaths(ctx context.Context) folderVideos {
	vs, active, err := l.activeVideos(ctx, true)
	if err != nil {
		l.log.Warn("MV　文件夹里的视频暂时读不出来", "原因", err)
		return folderVideos{}
	}
	names := map[string]string{}
	if len(active) > 1 {
		taken := map[string]bool{}
		for _, root := range active {
			base := path.Base(root)
			name := base
			for i := 2; taken[strings.ToLower(name)]; i++ {
				name = fmt.Sprintf("%s（%d）", base, i)
			}
			taken[strings.ToLower(name)] = true
			names[root] = name
		}
	}
	if l.mvs.targets == nil {
		l.mvs.targets = videoTargets{}
	}
	files := map[string]int64{}
	offline := map[int64]bool{}
	previous := l.index().folderVideos.aliases
	out := folderVideos{paths: make([]folderVideoPath, 0, len(vs)), music: map[string]int{}, aliases: map[int64]folderVideoAlias{}}
	for _, v := range vs {
		if !folderVideoValid(v) {
			continue
		}
		root, file := v.Root, v.Path
		if !strings.HasPrefix(root, "/") {
			dir, inside := l.Place(v.Path)
			root, file = dir, filepath.Join(dir, filepath.FromSlash(inside))
		}
		// 本轮能解析时以新目标为准。暂时离线的根连自身都未必能解析，
		// 只沿用同根、同编号上次确认过的别名，不拿旧路径重新判界。
		if real := l.mvs.targets.resolve(file); real != "" {
			if !insideAny(real, []string{l.mvs.targets.root(root)}) || videoExts[strings.ToLower(filepath.Ext(real))] == "" {
				out.aliases[v.ID] = folderVideoAlias{root: root, real: real}
				continue
			}
			files[real] = v.ID
		} else if old, ok := previous[v.ID]; ok && old.root == root {
			old.cached = true
			out.aliases[v.ID] = old
			continue
		} else {
			offline[v.ID] = true
		}
		src, rel := SourceFiles, v.Path
		if strings.HasPrefix(v.Root, "/") {
			src = KindMV
			rel = path.Join(names[v.Root], strings.TrimPrefix(v.Path, v.Root+"/"))
		} else {
			out.music[v.Root]++
		}
		out.paths = append(out.paths, folderVideoPath{v.ID, src, rel})
	}
	for id, link := range out.aliases {
		old := previous[id]
		file := files[link.real]
		switch {
		case link.cached && file != old.original && !offline[old.original]:
			// 原件已移除或换了目标，不能把手选转给同路径的新文件。
			link.original, link.real = 0, ""
		case !link.cached && file != 0:
			link.original = file
		case old.root == link.root && old.real == link.real && offline[old.original]:
			link.original, link.cached = old.original, true
		}
		out.aliases[id] = link
	}
	return out
}

// 歌曲未变时视频仍可能增删。只在路径或编号变了时换掉惰性目录树，
// 已取得的歌曲快照继续使用原来的树，配对和编码信息在取详情时查。
func (l *Library) refreshFolderVideos() {
	l.loadMu.Lock()
	defer l.loadMu.Unlock()
	videos := l.folderVideoPaths(context.Background())
	l.mu.Lock()
	defer l.mu.Unlock()
	if slices.Equal(l.idx.folderVideos.paths, videos.paths) && maps.Equal(l.idx.folderVideos.aliases, videos.aliases) {
		return
	}
	x := *l.idx
	x.folderVideos = videos
	x.folders = folderTreeFor(&x, x.folderSources, x.folderSource)
	l.idx = &x
}

func defaultSourceOf(t store.TrackRow) string {
	if !t.Remote() {
		return SourceFiles
	}
	switch {
	case strings.HasPrefix(t.Path, RemotePrefix):
		return KindFeiniu
	case strings.HasPrefix(t.Path, "nd:"):
		return KindNavidrome
	case strings.HasPrefix(t.Path, "jf:"):
		return KindJellyfin
	case strings.HasPrefix(t.Path, "em:"):
		return KindEmby
	default:
		return ""
	}
}

func folderTreeFor(x *index, sources []FolderSourceInfo, sourceOf func(store.TrackRow) string) func() *folderTree {
	if sourceOf == nil {
		sourceOf = defaultSourceOf
	}
	return sync.OnceValue(func() *folderTree {
		return buildFolderTree(x, sources, sourceOf)
	})
}

func buildFolderTree(x *index, configured []FolderSourceInfo, sourceOf func(store.TrackRow) string) *folderTree {
	tree := &folderTree{
		nodes:       map[string]*folderNodeData{},
		feiniuRoots: x.feiniuRoots,
	}
	if len(x.rows) == 0 && len(x.folderVideos.paths) == 0 {
		return tree
	}

	// 收集各来源下的全部曲目副本（包含孪生副本，保证每个来源的文件树完整不残缺）。
	sourceNames := map[string]string{}
	var sourceOrder []string
	seenOrder := map[string]bool{}
	for _, s := range configured {
		if s.Kind == "" || seenOrder[s.Kind] {
			continue
		}
		seenOrder[s.Kind] = true
		sourceOrder = append(sourceOrder, s.Kind)
		if s.Name != "" {
			sourceNames[s.Kind] = s.Name
		} else {
			sourceNames[s.Kind] = defaultSourceName(s.Kind)
		}
	}

	bySource := map[string]map[string][]folderEntry{}
	sourceHasAny := map[string]bool{}
	addCopy := func(rowIdx int, t store.TrackRow) {
		src := sourceOf(t)
		if src == "" {
			return
		}
		sourceHasAny[src] = true
		if !seenOrder[src] {
			seenOrder[src] = true
			sourceOrder = append(sourceOrder, src)
			sourceNames[src] = defaultSourceName(src)
		}
		rawPath := displayPath(t)
		if t.Remote() {
			rawPath = x.folderPath(t)
		}
		dirs, fileName, ok := cleanFolderFilePath(rawPath)
		if !ok {
			return
		}
		// 先按目录归组，每个目录只算一次祖先路径和编号。
		if bySource[src] == nil {
			bySource[src] = make(map[string][]folderEntry)
		}
		dir := strings.Join(dirs, "/")
		items := bySource[src][dir]
		// 每首的副本紧跟原曲，同目录只保留第一次出现的文件名。
		if len(items) == 0 || items[len(items)-1].rowIdx != rowIdx {
			bySource[src][dir] = append(items, folderEntry{rowIdx: rowIdx, fileName: fileName})
		}
	}

	for i, row := range x.rows {
		addCopy(i, row)
		for _, twin := range x.twins[row.ID] {
			addCopy(i, twin)
		}
	}

	videos := map[string][]folderVideoPath{}
	for _, v := range x.folderVideos.paths {
		videos[v.source] = append(videos[v.source], v)
	}
	for _, src := range []string{SourceFiles, KindMV} {
		if !seenOrder[src] && len(videos[src]) > 0 {
			sourceOrder = append(sourceOrder, src)
			sourceNames[src] = defaultSourceName(src)
		}
	}
	var activeSources []string
	for _, src := range sourceOrder {
		if len(bySource[src]) > 0 || len(videos[src]) > 0 {
			activeSources = append(activeSources, src)
		} else if sourceHasAny[src] {
			tree.missingSources = append(tree.missingSources, sourceNames[src])
		}
	}
	if len(activeSources) == 0 {
		return tree
	}

	tree.available = true
	tree.multiSource = len(activeSources) > 1
	if tree.multiSource {
		tree.rootID = FolderRootAll
		tree.nodes[FolderRootAll] = &folderNodeData{
			node: FolderNode{
				ID:   FolderRootAll,
				Name: "全部曲库",
			},
		}
	} else {
		tree.rootID = FolderID(activeSources[0], "")
	}

	ensureNode := func(id, parentID, name, src, srcName, relPath string) *folderNodeData {
		if n, ok := tree.nodes[id]; ok {
			return n
		}
		n := &folderNodeData{
			node: FolderNode{
				ID:         id,
				ParentID:   parentID,
				Name:       name,
				Source:     src,
				SourceName: srcName,
				RelPath:    relPath,
			},
		}
		tree.nodes[id] = n
		if parentID != "" {
			if p, ok := tree.nodes[parentID]; ok {
				p.children = append(p.children, id)
			}
		}
		return n
	}

	// 按来源的稳定逻辑路径建树。
	for _, src := range activeSources {
		items := bySource[src]
		srcName := sourceNames[src]
		parentOfRoot := ""
		if tree.multiSource {
			parentOfRoot = FolderRootAll
		}
		rootID := FolderID(src, "")
		ensureNode(rootID, parentOfRoot, srcName, src, srcName, "")

		folderFor := func(relDirs []string) *folderNodeData {
			curID := rootID
			for i, seg := range relDirs {
				relPath := strings.Join(relDirs[:i+1], "/")
				nextID := FolderID(src, relPath)
				ensureNode(nextID, curID, seg, src, srcName, relPath)
				curID = nextID
			}
			return tree.nodes[curID]
		}
		for _, v := range videos[src] {
			dirs, _, ok := cleanFolderFilePath(v.rel)
			if ok {
				folder := folderFor(dirs)
				folder.videos = append(folder.videos, v)
			}
		}
		for dir, entries := range items {
			folder := tree.nodes[rootID]
			if dir != "" {
				folder = folderFor(strings.Split(dir, "/"))
			}
			folder.direct = entries
		}
	}

	order := collate.New(language.Chinese, collate.IgnoreCase, collate.Numeric)
	byName := func(a, b string) int {
		if r := order.CompareString(a, b); r != 0 {
			return r
		}
		return strings.Compare(a, b)
	}

	// 排序子节点、排序目录内默认曲目顺序，并自底向上汇总最近时间与封面。
	// 子树曲目不再逐层合并集合（那是 曲目数×深度）：前序遍历时把每个目录的直属曲目接到
	// tree.flat 上，目录记下自己在 flat 里的起止 [lo, hi)，子树就是这一段。
	depth := map[*folderNodeData]int{}
	var finalize func(id string, d int)
	finalize = func(id string, d int) {
		n := tree.nodes[id]
		depth[n] = d
		tree.order = append(tree.order, id)
		if id != FolderRootAll {
			slices.SortFunc(n.children, func(a, b string) int {
				na, nb := tree.nodes[a].node, tree.nodes[b].node
				return cmp.Or(byName(na.Name, nb.Name), cmp.Compare(na.ID, nb.ID))
			})
		}
		sortFolderEntries(x, n.direct, "source", order)
		if len(n.direct) > listrules.MaxQueue {
			n.byTitle = sync.OnceValue(func() []folderEntry { return largeFolderTitles(x, n.direct) })
		}
		slices.SortFunc(n.videos, func(a, b folderVideoPath) int {
			return cmp.Or(byName(path.Base(a.rel), path.Base(b.rel)), cmp.Compare(a.id, b.id))
		})
		n.node.DirectMVs = len(n.videos)
		n.node.TotalMVs = len(n.videos)

		n.lo = len(tree.flat)
		var cover string
		var previews []string
		seenCover := map[string]bool{}
		addPreview := func(c string) {
			if c == "" || seenCover[c] || len(previews) >= 4 {
				return
			}
			seenCover[c] = true
			previews = append(previews, c)
		}

		var addedMS int64
		for _, e := range n.direct {
			tree.flat = append(tree.flat, e.rowIdx)
			t := x.rows[e.rowIdx]
			if t.AddedMS > addedMS {
				addedMS = t.AddedMS
			}
			if cover == "" && t.Cover != "" {
				cover = t.Cover
			}
			addPreview(t.Cover)
		}

		for _, cid := range n.children {
			finalize(cid, d+1)
			cn := tree.nodes[cid].node
			n.node.TotalMVs += cn.TotalMVs
			if cn.AddedMS > addedMS {
				addedMS = cn.AddedMS
			}
			if cover == "" && cn.Cover != "" {
				cover = cn.Cover
			}
			if cn.Cover != "" {
				addPreview(cn.Cover)
			}
			for _, pc := range cn.PreviewCovers {
				addPreview(pc)
			}
		}
		n.hi = len(tree.flat)

		n.node.DirectTracks = len(n.direct)
		n.node.ChildCount = len(n.children)
		n.node.AddedMS = addedMS
		n.node.Cover = cover
		if len(previews) > 0 {
			n.node.PreviewCovers = previews
		}
	}
	finalize(tree.rootID, 0)
	// 先按原来的逻辑目录排好播放顺序。展示名不能改变递归播放、封面和续播位置。
	for rel, name := range tree.feiniuRoots {
		if rel != "" && name != "" {
			if n := tree.nodes[FolderID(KindFeiniu, rel)]; n != nil && n.node.RelPath == rel {
				n.node.Name = name
			}
		}
	}

	// 同一首歌可能落在几个目录里（多个来源各有一份）。子树里不重复计数：按前序看这首歌
	// 相邻的两次出现，在两处的最近公共祖先上减一，子树求和就正好每首算一次。
	at := make([]*folderNodeData, len(x.rows))
	extra := map[*folderNodeData]int{}
	lca := func(a, b *folderNodeData) *folderNodeData {
		for depth[a] > depth[b] {
			a = tree.nodes[a.node.ParentID]
		}
		for depth[b] > depth[a] {
			b = tree.nodes[b.node.ParentID]
		}
		for a != b {
			a, b = tree.nodes[a.node.ParentID], tree.nodes[b.node.ParentID]
		}
		return a
	}
	for _, id := range tree.order {
		n := tree.nodes[id]
		for _, e := range n.direct {
			if prev := at[e.rowIdx]; prev != nil {
				extra[lca(prev, n)]++
			}
			at[e.rowIdx] = n
		}
	}
	for i := len(tree.order) - 1; i >= 0; i-- { // 倒着走前序：子目录先于父目录
		n := tree.nodes[tree.order[i]]
		total := len(n.direct) - extra[n]
		for _, cid := range n.children {
			total += tree.nodes[cid].node.TotalTracks
		}
		n.node.TotalTracks = total
	}
	return tree
}

// 大目录翻页与播放都用同一份顺序。跟整库一样每首只生成一次排序键，
// 仅保留排好的条目，目录快照换掉时一起释放。同名时仍比较文件名和编号。
func largeFolderTitles(x *index, entries []folderEntry) []folderEntry {
	order := collate.New(language.Chinese, collate.IgnoreCase, collate.Numeric)
	var buf collate.Buffer
	keys := make([][]byte, len(entries))
	positions := make([]int, len(entries))
	for i, e := range entries {
		positions[i] = i
		keys[i] = append([]byte(nil), order.KeyFromString(&buf, x.rows[e.rowIdx].Title)...)
		buf.Reset()
	}
	slices.SortFunc(positions, func(i, j int) int {
		if c := bytes.Compare(keys[i], keys[j]); c != 0 {
			return c
		}
		a, b := entries[i], entries[j]
		ta, tb := x.rows[a.rowIdx], x.rows[b.rowIdx]
		return cmp.Or(strings.Compare(ta.Title, tb.Title), order.CompareString(a.fileName, b.fileName), strings.Compare(a.fileName, b.fileName), cmp.Compare(ta.ID, tb.ID))
	})
	sorted := make([]folderEntry, len(entries))
	for i, pos := range positions {
		sorted[i] = entries[pos]
	}
	return sorted
}

func sortFolderEntries(x *index, entries []folderEntry, mode string, order *collate.Collator) {
	if len(entries) <= 1 {
		return
	}
	if order == nil {
		order = collate.New(language.Chinese, collate.IgnoreCase, collate.Numeric)
	}
	byStr := func(a, b string) int {
		if r := order.CompareString(a, b); r != 0 {
			return r
		}
		return strings.Compare(a, b)
	}
	switch mode {
	case "title":
		slices.SortStableFunc(entries, func(a, b folderEntry) int {
			ta, tb := x.rows[a.rowIdx], x.rows[b.rowIdx]
			return cmp.Or(byStr(ta.Title, tb.Title), byStr(a.fileName, b.fileName), cmp.Compare(ta.ID, tb.ID))
		})
	case "added":
		slices.SortStableFunc(entries, func(a, b folderEntry) int {
			ta, tb := x.rows[a.rowIdx], x.rows[b.rowIdx]
			return cmp.Or(cmp.Compare(tb.AddedMS, ta.AddedMS), cmp.Compare(tb.ID, ta.ID))
		})
	default:
		// 默认按目录原序：若全部带曲序且属同一专辑，则按盘号+曲序，否则按原始文件名自然排序。
		sameAlbum := true
		albumID := ""
		for _, e := range entries {
			t := x.rows[e.rowIdx]
			if t.TrackNo <= 0 || t.AlbumID == "" {
				sameAlbum = false
				break
			}
			if albumID == "" {
				albumID = t.AlbumID
			} else if albumID != t.AlbumID {
				sameAlbum = false
				break
			}
		}
		if sameAlbum && albumID != "" {
			slices.SortStableFunc(entries, func(a, b folderEntry) int {
				ta, tb := x.rows[a.rowIdx], x.rows[b.rowIdx]
				if n := cmp.Or(cmp.Compare(ta.DiscNo, tb.DiscNo), cmp.Compare(ta.TrackNo, tb.TrackNo)); n != 0 {
					return n
				}
				return cmp.Or(byStr(a.fileName, b.fileName), cmp.Compare(ta.ID, tb.ID))
			})
			return
		}
		slices.SortStableFunc(entries, func(a, b folderEntry) int {
			ta, tb := x.rows[a.rowIdx], x.rows[b.rowIdx]
			if n := byStr(a.fileName, b.fileName); n != 0 {
				return n
			}
			return cmp.Or(byStr(ta.Title, tb.Title), cmp.Compare(ta.ID, tb.ID))
		})
	}
}

// FoldersEnabled 返回全局是否开启文件夹视图（默认开启）。
func (l *Library) FoldersEnabled(ctx context.Context) bool {
	if l.st == nil {
		return true
	}
	v, _ := l.st.Setting(ctx, SettingFoldersEnabled)
	return strings.TrimSpace(v) != "0"
}

// SetFoldersEnabled 设置全局文件夹视图开关。
func (l *Library) SetFoldersEnabled(ctx context.Context, on bool) error {
	v := "0"
	if on {
		v = "1"
	}
	return l.st.SetSetting(ctx, SettingFoldersEnabled, v)
}

func (x *index) folderTree() *folderTree {
	if x.folders == nil {
		return &folderTree{nodes: map[string]*folderNodeData{}}
	}
	return x.folders()
}

// FoldersAvailable 报告当前曲库是否存在可用于构建目录树的路径数据。
func (l *Library) FoldersAvailable() bool {
	x := l.index()
	return x.foldersAvailable || len(x.folderVideos.paths) > 0
}

// FolderMVCounts 返回视频总数，设置页还需要按音乐目录拆分的计数。
func (l *Library) FolderMVCounts() (int, map[string]int) {
	v := l.index().folderVideos
	return len(v.paths), maps.Clone(v.music)
}

// MissingFolderSources is computed during index publication, without expanding the tree.
func (l *Library) MissingFolderSources() []string {
	return slices.Clone(l.index().missingFolderSources)
}

// FolderTree 返回完整轻量目录树（前序排列）。
func (l *Library) FolderTree() FolderTreeView {
	ft := l.index().folderTree()
	out := FolderTreeView{
		Available:      ft.available,
		RootID:         ft.rootID,
		MultiSource:    ft.multiSource,
		Nodes:          make([]FolderNode, 0, len(ft.order)),
		MissingSources: slices.Clone(ft.missingSources),
	}
	for _, id := range ft.order {
		node := ft.nodes[id].node
		// 封面仅随目录详情返回。
		node.Cover = ""
		node.PreviewCovers = nil
		out.Nodes = append(out.Nodes, node)
	}
	return out
}

// FolderAncestors 返回从根节点到指定目录（含自身）的祖先链路。
func (l *Library) FolderAncestors(id string) []FolderBreadcrumb {
	return l.index().folderTree().ancestors(id)
}
func (ft *folderTree) ancestors(id string) []FolderBreadcrumb {
	if !ft.available {
		return nil
	}
	if id == "" {
		id = ft.rootID
	}
	if _, ok := ft.nodes[id]; !ok {
		return nil
	}
	var chain []FolderBreadcrumb
	for cur := id; cur != ""; {
		n, ok := ft.nodes[cur]
		if !ok {
			break
		}
		chain = append(chain, FolderBreadcrumb{ID: n.node.ID, Name: n.node.Name})
		cur = n.node.ParentID
	}
	slices.Reverse(chain)
	return chain
}

// Folder 返回指定目录的详情（id 为空时返回根目录）。
func (l *Library) Folder(id, childSort, trackSort string) (FolderDetail, bool) {
	return l.Snapshot().Folder(id, childSort, trackSort)
}

func (v SyncSnapshot) FolderNode(id string) (FolderNode, bool) {
	ft := v.x.folderTree()
	if id == "" {
		id = ft.rootID
	}
	if n := ft.nodes[id]; n != nil {
		return n.node, true
	}
	return FolderNode{}, false
}

func (v SyncSnapshot) Folder(id, childSort, trackSort string) (FolderDetail, bool) {
	x := v.x
	ft := x.folderTree()
	if id == "" {
		id = ft.rootID
	}
	n := ft.nodes[id]
	if n == nil {
		return FolderDetail{}, false
	}
	children := make([]FolderNode, 0, len(n.children))
	for _, cid := range n.children {
		children = append(children, ft.nodes[cid].node)
	}
	if id != FolderRootAll {
		switch childSort {
		case "name":
			// 只有飞牛来源根下的挂载可能改过名。只重排详情副本，保留树上的播放顺序。
			if id == FolderID(KindFeiniu, "") && slices.ContainsFunc(children, func(c FolderNode) bool { return c.Name != c.RelPath }) {
				order := collate.New(language.Chinese, collate.IgnoreCase, collate.Numeric)
				slices.SortStableFunc(children, func(a, b FolderNode) int {
					return cmp.Or(order.CompareString(a.Name, b.Name), strings.Compare(a.Name, b.Name))
				})
			}
		case "added":
			slices.SortStableFunc(children, func(a, b FolderNode) int {
				return cmp.Compare(b.AddedMS, a.AddedMS)
			})
		case "tracks":
			slices.SortStableFunc(children, func(a, b FolderNode) int {
				return cmp.Compare(b.TotalTracks, a.TotalTracks)
			})
		}
	}

	tracks := make([]store.TrackRow, 0, len(n.direct))
	for t := range v.FolderRows(id, false, trackSort) {
		tracks = append(tracks, t)
	}
	ids := make([]int64, len(n.videos))
	for i, video := range n.videos {
		ids[i] = video.id
	}
	return FolderDetail{
		Folder:      n.node,
		Breadcrumbs: ft.ancestors(id),
		Children:    children,
		Tracks:      tracks,
		VideoIDs:    ids,
	}, true
}

// FolderTracks 返回文件夹内的曲目列表（recursive 为 true 时按目录树顺序递归收集全部子目录曲目）。
func (l *Library) FolderTracks(id string, recursive bool, trackSort string) (FolderNode, []store.TrackRow, bool) {
	v := l.Snapshot()
	node, ok := v.FolderNode(id)
	if !ok {
		return FolderNode{}, nil, false
	}
	out := make([]store.TrackRow, 0, node.Count(recursive))
	for row := range v.FolderRows(node.ID, recursive, trackSort) {
		out = append(out, row)
	}
	return node, out, true
}

func (n FolderNode) Count(recursive bool) int {
	if recursive {
		return n.TotalTracks
	}
	return n.DirectTracks
}

// FolderRows streams one immutable tree in playback order. Resume lookup
// can stop on the saved song without allocating all remaining track rows.
func (v SyncSnapshot) FolderRows(id string, recursive bool, trackSort string) iter.Seq[store.TrackRow] {
	return func(yield func(store.TrackRow) bool) {
		x := v.x
		ft := x.folderTree()
		if id == "" {
			id = ft.rootID
		}
		if ft.nodes[id] == nil {
			return
		}
		var seen map[int]bool
		if recursive && ft.multiSource && id == FolderRootAll {
			seen = map[int]bool{}
		}
		var order *collate.Collator
		if trackSort == "title" || trackSort == "added" {
			order = collate.New(language.Chinese, collate.IgnoreCase, collate.Numeric)
		}
		var walk func(string) bool
		walk = func(nid string) bool {
			n := ft.nodes[nid]
			entries := n.direct
			if trackSort == "title" && n.byTitle != nil {
				entries = n.byTitle()
			} else if order != nil && len(entries) > 1 {
				entries = slices.Clone(entries)
				sortFolderEntries(x, entries, trackSort, order)
			}
			for _, e := range entries {
				if seen != nil {
					if seen[e.rowIdx] {
						continue
					}
					seen[e.rowIdx] = true
				}
				if !yield(x.rows[e.rowIdx]) {
					return false
				}
			}
			if recursive {
				for _, child := range n.children {
					if !walk(child) {
						return false
					}
				}
			}
			return true
		}
		walk(id)
	}
}

// FolderSubtreePaths 返回目录及其全部子目录下所有曲目的 Path（含孪生路径），供排除随机持久化快照使用。
func (l *Library) FolderSubtreePaths(id string) ([]string, bool) {
	x := l.index()
	ft := x.folderTree()
	if !ft.available {
		return nil, false
	}
	n, ok := ft.nodes[id]
	if !ok {
		return nil, false
	}
	seen := map[string]bool{}
	var out []string
	for _, idx := range ft.subtree(n) {
		t := x.rows[idx]
		if p := t.ListPath(); !seen[p] {
			seen[p] = true
			out = append(out, p)
		}
		for _, tw := range x.twins[t.ID] {
			if p := tw.ListPath(); !seen[p] {
				seen[p] = true
				out = append(out, p)
			}
		}
	}
	return out, true
}

func (x *index) folderPath(t store.TrackRow) string {
	if !t.Remote() {
		if t.Cue != nil && t.Cue.Local != nil {
			return displayPath(t)
		}
		if fs.ValidPath(t.Path) && t.Path != "." && !strings.ContainsAny(t.Path, "\\:") {
			return t.Path
		}
		dirs, file, ok := cleanFolderFilePath(t.Path)
		if !ok {
			return ""
		}
		return strings.Join(append(dirs, file), "/")
	}
	if x.folderPaths != nil {
		return x.folderPaths[t.Path]
	}
	_, rel := remoteFolderPath(t.FilePath)
	return rel
}

// TrackFolderInfo reads just the requested song and its twins. A search or
// sync page must not initialize the whole navigation tree.
func (l *Library) TrackFolderInfo(trackID int64) (TrackFolderRef, []TrackFolderRef, bool) {
	return l.Snapshot().TrackFolderInfo(trackID)
}
func (v SyncSnapshot) TrackFolderInfo(trackID int64) (TrackFolderRef, []TrackFolderRef, bool) {
	x := v.x
	i, found := x.byID[trackID]
	if !found {
		return TrackFolderRef{}, nil, false
	}
	var primary TrackFolderRef
	var other []TrackFolderRef
	add := func(t store.TrackRow) {
		rel := x.folderPath(t)
		if rel == "" {
			return
		}
		src := x.folderSource(t)
		if src == "" {
			return
		}
		ref := TrackFolderRef{SourceKind: src, FolderRel: rel}
		if primary.SourceKind == "" {
			primary = ref
		} else if ref != primary && !slices.Contains(other, ref) {
			other = append(other, ref)
		}
	}
	t := x.rows[i]
	add(t)
	for _, tw := range x.twins[t.ID] {
		add(tw)
	}
	return primary, other, primary.SourceKind != ""
}
