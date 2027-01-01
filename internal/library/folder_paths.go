package library

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"io/fs"
	"maps"
	"slices"
	"strings"
	"unicode"

	"trackferry/internal/store"
)

// Remote paths may span volumes, user homes and UNC shares. Derive each path
// independently so unrelated additions never change an existing folder ID.
// Keep server-relative paths. For an unknown absolute layout, hide the mount or home
// and the first folder under it, at a depth that does not depend on the file.
func remoteFolderPath(raw string) (root, rel string) {
	raw = strings.ReplaceAll(raw, "\\", "/")
	if strings.Contains(raw, "://") {
		return "", ""
	}
	dirs, file, ok := cleanFolderFilePath(raw)
	if !ok {
		return "", ""
	}
	drive := ""
	if len(raw) >= 2 && isASCIIAlpha(raw[0]) && raw[1] == ':' {
		drive = strings.ToLower(raw[:2])
	}
	if drive == "" && !strings.HasPrefix(raw, "/") {
		return "", strings.Join(append(dirs, file), "/")
	}
	floor := 0
	if strings.HasPrefix(raw, "//") {
		floor = 2
	}
	// A mount name, user home or drive is not an album. Do not
	// interpret a folder deeper in the collection named "Home" as a user.
	if len(dirs) > 0 && floor == 0 {
		first := strings.ToLower(dirs[0])
		switch first {
		case "users", "home", "homes", "mnt", "volumes":
			floor = 2
		default:
			if strings.HasPrefix(first, "vol") && len(first) > 3 && strings.Trim(first[3:], "0123456789") == "" {
				floor = 2
			}
		}
	}
	if floor < len(dirs) && strings.EqualFold(dirs[floor], "homes") {
		floor += 2
	}
	// Without a known music folder, the root is the first folder under the mount or home: a
	// fixed depth, never the file's own parent, so an album's songs and its CD1 subfolder
	// stay under one root.
	cut := min(len(dirs), floor+1)
findRoot:
	for i := floor; i < len(dirs); i++ {
		switch strings.ToLower(dirs[i]) {
		case "music", "音乐", "音乐库", "music library", "audiobooks", "books", "音乐文件夹":
			cut = i + 1
			break findRoot
		}
	}
	prefix := drive + "/" + strings.Join(dirs[:cut], "/")
	return rootSignature(prefix), strings.Join(append(dirs[cut:], file), "/")
}

// Stable per-source aliases keep equal album names on different mounts
// distinct. Persist only fingerprints, including when a mount goes offline.
func (l *Library) logicalPaths(ctx context.Context, rows []store.TrackRow, sourcePaths map[string]bool, feiniu *feiniuMounts) (map[string]string, map[string]string, error) {
	const key = "library.folder_roots"
	var paths map[string]string
	settings := map[string]string{}
	var aliases map[string]map[string]int
	changed := false
	for _, t := range rows {
		if !t.Remote() {
			continue
		}
		src := l.sourceOf(t)
		if src == "" {
			continue
		}
		if _, seen := sourcePaths[src]; !seen {
			sourcePaths[src] = false
		}
		root, rel := remoteFolderPath(t.FilePath)
		if rel == "" {
			continue
		}
		// Reserve generated mount labels. Escape the escape prefix too so
		// adding a disk cannot change the identity of an existing directory.
		if first, _, hasDir := strings.Cut(rel, "/"); hasDir && (strings.HasPrefix(first, "媒体库 ") || strings.HasPrefix(first, "原目录 · ")) {
			rel = "原目录 · " + rel
		}
		if paths == nil {
			paths = make(map[string]string, len(rows))
		}
		n := 1
		if root != "" {
			if aliases == nil {
				aliases = map[string]map[string]int{}
				v, err := l.st.Setting(ctx, key)
				if err != nil {
					return nil, nil, err
				}
				if v != "" {
					if err = json.Unmarshal([]byte(v), &aliases); err != nil || aliases == nil {
						return nil, nil, fmt.Errorf("目录映射无效")
					}
				}
			}
			if aliases[src] == nil {
				aliases[src] = map[string]int{}
			}
			mounts := aliases[src]
			if _, ok := mounts[root]; !ok {
				mounts[root] = len(mounts) + 1
				changed = true
			}
			n = mounts[root]
			if n > 1 {
				rel = fmt.Sprintf("媒体库 %d/%s", n, rel)
			}
		}
		if src == KindFeiniu {
			feiniu.note(n, t, rel)
		}
		// 只复用已经脱敏、清洗并分配挂载别名后的相同字节。
		if strings.HasSuffix(t.FilePath, rel) {
			rel = t.FilePath[len(t.FilePath)-len(rel):]
		}
		sourcePaths[src] = true
		paths[t.Path] = rel
	}
	if changed {
		v, err := json.Marshal(aliases)
		if err != nil {
			return nil, nil, err
		}
		settings[key] = string(v)
	}
	return paths, settings, nil
}

// FeiniuShareName 只认同步报告中的共享目录名。libraryOf 在不认识的布局下
// 也可能返回来源名，或把用户主目录当成共享目录，展示前再核对完整位置。
func FeiniuShareName(t store.TrackRow) string {
	p, ok := strings.CutPrefix(t.FilePath, "/vol")
	if !ok || !fs.ValidPath(p) || strings.ContainsAny(p, "\\:") {
		return ""
	}
	volume, rest, _ := strings.Cut(p, "/")
	user, rest, _ := strings.Cut(rest, "/")
	name, _, hasFile := strings.Cut(rest, "/")
	if volume == "" || strings.Trim(volume, "0123456789") != "" || !hasFile || name != t.Root ||
		strings.TrimSpace(user) != user || strings.EqualFold(name, user) {
		return ""
	}
	for _, part := range []string{user, name} {
		switch strings.ToLower(part) {
		case "home", "homes", "users", "root", "mnt", "volumes":
			return ""
		}
	}
	if strings.TrimSpace(name) != name || strings.HasPrefix(name, ".") || strings.ContainsAny(name, "@?#%") ||
		strings.Trim(name, "0123456789") == "" || hiddenTop[strings.ToLower(name)] {
		return ""
	}
	if strings.IndexFunc(name, func(r rune) bool { return !unicode.IsPrint(r) }) >= 0 {
		return ""
	}
	if n, ok := strings.CutPrefix(strings.ToLower(name), "vol"); ok && strings.Trim(n, "0123456789") == "" {
		return ""
	}
	return t.Root
}

// 在合并孪生副本前按各自的挂载核对名称。同步页和目录树共用结果，
// 不必为了取名构建整棵树。
type feiniuMounts struct {
	base  map[int]string
	taken map[string]bool
}

func (m *feiniuMounts) note(n int, t store.TrackRow, rel string) {
	if m.base == nil {
		m.base = map[int]string{}
		m.taken = map[string]bool{}
	}
	if child, _, ok := strings.Cut(rel, "/"); ok {
		m.taken[strings.ToLower(strings.TrimSpace(child))] = true
	}
	name := FeiniuShareName(t)
	if prev, seen := m.base[n]; seen && prev != name {
		name = "" // 同一挂载的记录不一致，整组保留原标签
	}
	m.base[n] = name
}

func (m *feiniuMounts) displayNames() map[string]string {
	if len(m.base) == 0 {
		return nil
	}
	names := make(map[string]string, len(m.base))
	if first, ok := m.base[1]; ok {
		names[""] = first
		m.taken[strings.ToLower(first)] = true
	}
	// 数字顺序就是原逻辑标签的自然序。无法确认的挂载也要计入位置说明。
	for _, n := range slices.Sorted(maps.Keys(m.base)) {
		if n <= 1 {
			continue
		}
		base := m.base[n]
		name := base
		for i := 2; base != "" && m.taken[strings.ToLower(name)]; i++ {
			name = fmt.Sprintf("%s（%d）", base, i)
		}
		names[fmt.Sprintf("媒体库 %d", n)] = name
		m.taken[strings.ToLower(name)] = true
	}
	return names
}

// FeiniuFolderNames 只同步有独立节点且已核实的挂载，首个挂载仍铺在来源下。
func (v SyncSnapshot) FeiniuFolderNames() map[string]string {
	names := map[string]string{}
	for rel, name := range v.x.feiniuRoots {
		if rel != "" && name != "" {
			names[FolderID(KindFeiniu, rel)] = name
		}
	}
	return names
}

// FolderDisplayPath 只供位置说明使用。RelPath 和曲目同步路径仍是原来的逻辑键。
func (v SyncSnapshot) FolderDisplayPath(node FolderNode) string {
	if node.Source != KindFeiniu {
		return node.RelPath
	}
	roots := v.x.feiniuRoots
	if node.RelPath == "" {
		if len(roots) == 1 || node.DirectTracks > 0 {
			return roots[""] // 多挂载时仅说明本层直属歌曲的位置
		}
		return ""
	}
	first, _, _ := strings.Cut(node.RelPath, "/")
	if strings.HasPrefix(first, "媒体库 ") {
		if name := roots[first]; name != "" {
			return name + node.RelPath[len(first):]
		}
	} else if name := roots[""]; name != "" {
		return name + "/" + node.RelPath
	}
	return node.RelPath
}

const settingFolderScope = "library.folder_scope"

func folderScopeSignature(order []string, twins map[int64][]store.TrackRow) string {
	h := sha256.New()
	fmt.Fprintln(h, "folders-v3", order)
	for _, id := range slices.Sorted(maps.Keys(twins)) {
		for _, t := range twins[id] {
			fmt.Fprintf(h, "%d/%d/%q/%q\n", id, t.ID, t.Path, t.FilePath)
		}
	}
	return fmt.Sprintf("%x", h.Sum(nil))
}

// The normal change log covers single-row updates. A different canonical
// copy or source order can also change the paths of otherwise unchanged rows.
func (l *Library) publishFolderScope(ctx context.Context, order []string, twins map[int64][]store.TrackRow, settings map[string]string, remote bool, version int64) (int64, error) {
	sig := folderScopeSignature(order, twins)
	prev, err := l.st.Setting(ctx, settingFolderScope)
	if err != nil {
		return 0, err
	}
	if prev == sig && len(settings) == 0 {
		return version, nil
	}
	settings[settingFolderScope] = sig
	return l.st.PublishLibraryScope(ctx, settings, prev != sig && (prev != "" || remote), version)
}
