package library

import (
	"cmp"
	"path"
	"slices"
	"strings"
	"unicode"
)

// FindFolders 为「播放 XX 文件夹」找有歌的非根目录。先精确匹配原目录名或
// 「媒体库 N」，再精确匹配共享名，最后看包含。每档仍优先层级浅、曲目多的目录。
func (v SyncSnapshot) FindFolders(name string) []FolderNode {
	want := folderSpoken(name)
	if want == "" {
		return nil
	}
	ft := v.x.folderTree()
	if !ft.available {
		return nil
	}
	const (
		exactOriginal = iota
		exactShare
		partial
	)
	type hit struct {
		node  FolderNode
		rank  int
		depth int
	}
	var hits []hit
	for _, id := range ft.order {
		n := ft.nodes[id].node
		if n.TotalTracks == 0 || n.RelPath == "" {
			continue
		}
		original, share := folderSpoken(n.Name), ""
		if n.Source == KindFeiniu && ft.feiniuRoots[n.RelPath] != "" {
			original, share = folderSpoken(n.RelPath), original
		}
		var rank int
		switch {
		case original == want:
			rank = exactOriginal
		case share == want:
			rank = exactShare
		case strings.Contains(original, want) || strings.Contains(share, want):
			rank = partial
		default:
			continue
		}
		hits = append(hits, hit{n, rank, strings.Count(n.RelPath, "/")})
	}
	slices.SortStableFunc(hits, func(a, b hit) int {
		return cmp.Or(a.rank-b.rank, a.depth-b.depth, b.node.TotalTracks-a.node.TotalTracks)
	})
	out := make([]FolderNode, len(hits))
	for i, h := range hits {
		out[i] = h.node
	}
	return out
}

// FolderOfTrack is the folder a song lies directly in, for 「播放这个文件夹」.
func (v SyncSnapshot) FolderOfTrack(trackID int64) (FolderNode, bool) {
	ref, _, ok := v.TrackFolderInfo(trackID)
	if !ok {
		return FolderNode{}, false
	}
	dir := path.Dir(ref.FolderRel)
	if dir == "." || dir == "/" {
		dir = ""
	}
	return v.FolderNode(FolderID(ref.SourceKind, dir))
}

// folderSpoken compares a folder name with speech: no case, spaces or punctuation.
func folderSpoken(s string) string {
	return strings.Map(func(r rune) rune {
		if unicode.IsSpace(r) || unicode.IsPunct(r) || unicode.IsSymbol(r) {
			return -1
		}
		return unicode.ToLower(r)
	}, s)
}
