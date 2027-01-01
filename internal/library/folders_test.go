package library

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path"
	"path/filepath"
	"slices"
	"strings"
	"testing"

	"trackferry/internal/feiniu"
	"trackferry/internal/store"
)

func TestFolderIDAndPathCleaning(t *testing.T) {
	t.Parallel()
	if got := FolderID("", ""); got != FolderRootAll {
		t.Fatalf("root all = %q", got)
	}
	if got := FolderID(KindFeiniu, ""); got != "fld:feiniu:root" {
		t.Fatalf("source root = %q", got)
	}
	id1 := FolderID(KindFeiniu, "有声书/三体")
	id2 := FolderID(KindFeiniu, "有声书/三体")
	if id1 != id2 || len(id1) != len("fld:feiniu:")+12 {
		t.Fatalf("unexpected folder id: %q", id1)
	}

	dirs, file, ok := cleanFolderFilePath(`D:\Music\有声书\第2章\01.flac`)
	if !ok || file != "01.flac" || len(dirs) != 3 || dirs[0] != "Music" || dirs[2] != "第2章" {
		t.Fatalf("windows path: dirs=%v file=%q ok=%v", dirs, file, ok)
	}
	if _, _, ok := cleanFolderFilePath("../secret/a.mp3"); ok {
		t.Fatal("path traversal must be rejected")
	}
}

func TestFolderTreeSingleRemoteSourceStripsCommonPrefixAndSorts(t *testing.T) {
	t.Parallel()
	ctx := context.Background()
	l, _ := newLib(t, nil)
	s1 := song(1, "第10集", "演播", "/vol1/1000/音乐/有声书/三体/10_第10集.flac")
	s1.CoverID = "c10"
	s2 := song(2, "第2集", "演播", "/vol1/1000/音乐/有声书/三体/2_第2集.flac")
	s2.CoverID = "c2"
	s3 := song(3, "晴天", "周杰伦", "/vol1/1000/音乐/华语/周杰伦/晴天.flac")
	s3.CoverID = "c3"
	fn := &fakeRemote{
		linked: true,
		songs:  []feiniu.Song{s1, s2, s3},
		total:  3,
	}
	l.Servers = []Server{Feiniu{fn}}
	if err := l.SetFeiniu(ctx, true); err != nil {
		t.Fatal(err)
	}
	if err := l.SetFolder(ctx, false); err != nil {
		t.Fatal(err)
	}
	if err := l.Scan(ctx); err != nil {
		t.Fatal(err)
	}

	tree := l.FolderTree()
	if !tree.Available || tree.MultiSource || tree.RootID != FolderID(KindFeiniu, "") {
		t.Fatalf("tree header = %+v", tree)
	}
	root, ok := l.Folder("", "", "")
	if !ok || len(root.Children) != 2 {
		t.Fatalf("root = %+v ok=%v", root, ok)
	}
	// 公共前缀 /vol1/1000/音乐 已被自动剥离，顶层直接看到 华语 和 有声书。
	names := []string{root.Children[0].Name, root.Children[1].Name}
	if !(names[0] == "华语" && names[1] == "有声书" || names[0] == "有声书" && names[1] == "华语") {
		t.Fatalf("unexpected top children: %v", names)
	}

	threeBodyID := FolderID(KindFeiniu, "有声书/三体")
	detail, ok := l.Folder(threeBodyID, "", "")
	if !ok {
		t.Fatal("三体 folder missing")
	}
	if len(detail.Tracks) != 2 || detail.Tracks[0].Title != "第2集" || detail.Tracks[1].Title != "第10集" {
		t.Fatalf("natural filename order failed: %+v", detail.Tracks)
	}
	if len(detail.Breadcrumbs) != 3 || detail.Breadcrumbs[1].Name != "有声书" || detail.Breadcrumbs[2].Name != "三体" {
		t.Fatalf("breadcrumbs = %+v", detail.Breadcrumbs)
	}

	// 封面冒泡到纯分类目录「有声书」。
	audiobook, ok := l.Folder(FolderID(KindFeiniu, "有声书"), "", "")
	if !ok || audiobook.Folder.Cover == "" || audiobook.Folder.DirectTracks != 0 || audiobook.Folder.TotalTracks != 2 {
		t.Fatalf("audiobook folder = %+v", audiobook.Folder)
	}
	// 递归播放纯分类目录。
	_, rec, ok := l.FolderTracks(audiobook.Folder.ID, true, "")
	if !ok || len(rec) != 2 || rec[0].Title != "第2集" {
		t.Fatalf("recursive tracks = %+v", rec)
	}

	// 排除父目录「有声书」自动向下继承到子目录曲目。
	l.SetRandomExcludedFolders(map[string]bool{audiobook.Folder.ID: true})
	ids := l.RandomIDs(10)
	if len(ids) != 1 {
		t.Fatalf("expected only 1 non-excluded track, got %v", ids)
	}
	tr, _ := l.Track(ids[0])
	if tr.Title != "晴天" {
		t.Fatalf("expected 晴天, got %q", tr.Title)
	}

	// 脱敏同步信息不含 /vol1/1000/音乐 前缀。
	primary, alts, ok := l.TrackFolderInfo(detail.Tracks[0].ID)
	if !ok || len(alts) != 0 || primary.SourceKind != KindFeiniu || primary.FolderRel != "有声书/三体/2_第2集.flac" {
		t.Fatalf("track folder ref = %+v alts=%+v ok=%v", primary, alts, ok)
	}
}

func TestFolderTreeMultiSourceAndTwins(t *testing.T) {
	t.Parallel()
	ctx := context.Background()
	l, _ := newLib(t, map[string][]byte{
		"现场/晴天.mp3": id3("晴天", "周杰伦"),
		"独有/夜曲.mp3": id3("夜曲", "周杰伦"),
	})
	// 飞牛也有同一首《晴天》（时长一致，形成孪生副本），但次来源本地文件夹的「现场」目录仍应完整展示它。
	if err := l.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	localSong, _ := l.ByPath("现场/晴天.mp3")
	fnSong := song(1, "晴天", "周杰伦", "/vol1/1000/Music/流行/晴天.flac")
	fnSong.Duration = float64(localSong.DurationMS)
	fn := &fakeRemote{
		linked: true,
		songs:  []feiniu.Song{fnSong},
		total:  1,
	}
	l.Servers = []Server{Feiniu{fn}}
	if err := l.SetFeiniu(ctx, true); err != nil {
		t.Fatal(err)
	}
	if err := l.SetFolder(ctx, true); err != nil {
		t.Fatal(err)
	}
	if err := l.SetOrder(ctx, []string{KindFeiniu, SourceFiles}); err != nil {
		t.Fatal(err)
	}
	if err := l.Scan(ctx); err != nil {
		t.Fatal(err)
	}

	tree := l.FolderTree()
	if !tree.Available || !tree.MultiSource || tree.RootID != FolderRootAll {
		t.Fatalf("multi source tree = %+v", tree)
	}
	root, ok := l.Folder("", "", "")
	if !ok || len(root.Children) != 2 || root.Children[0].Source != KindFeiniu || root.Children[1].Source != SourceFiles {
		t.Fatalf("multi source roots = %+v", root.Children)
	}
	// 《晴天》在两个来源下各出现一次：每个来源各算一首，总根只算一首。
	if root.Folder.TotalTracks != 2 || root.Children[0].TotalTracks != 1 || root.Children[1].TotalTracks != 2 {
		t.Fatalf("counts: all=%d feiniu=%d files=%d", root.Folder.TotalTracks, root.Children[0].TotalTracks, root.Children[1].TotalTracks)
	}
	if paths, ok := l.FolderSubtreePaths(FolderRootAll); !ok || len(paths) != 3 {
		t.Fatalf("subtree paths = %v", paths)
	}
	// 次来源本地目录「现场」不能因为去重而变空。
	liveFolder, ok := l.Folder(FolderID(SourceFiles, "现场"), "", "")
	if !ok || len(liveFolder.Tracks) != 1 || liveFolder.Tracks[0].Title != "晴天" {
		t.Fatalf("twin folder lost song: %+v ok=%v", liveFolder, ok)
	}
}

func TestFolderPathPrivacy(t *testing.T) {
	t.Parallel()
	for path, want := range map[string]string{
		"/home/demo/Music/Home/录音/01.mp3":         "Home/录音/01.mp3",
		"/vol1/demo/Books/A/a.mp3":                "A/a.mp3",
		"Album/Disc A/01.mp3":                     "Album/Disc A/01.mp3",
		"D:\\Users\\example\\Music\\Album\\1.mp3": "Album/1.mp3",
		"//demo/share/Music/A/1.mp3":              "A/1.mp3",
		"/home/demo/01.mp3":                       "01.mp3",
		"https://demo.invalid/private/song.mp3":   "",
		"../private/1.mp3":                        "",
	} {
		if _, got := remoteFolderPath(path); got != want {
			t.Errorf("%q: got %q, want %q", path, got, want)
		}
	}
}

// Without a known music folder, an album's own songs and its disc subfolder share one root.
func TestUnknownLayoutKeepsOneRoot(t *testing.T) {
	t.Parallel()
	r1, rel1 := remoteFolderPath("/home/demo/Custom/Artist/Record/a.mp3")
	r2, rel2 := remoteFolderPath("/home/demo/Custom/Artist/Record/CD1/b.mp3")
	if r1 == "" || r1 != r2 || rel1 != "Artist/Record/a.mp3" || rel2 != "Artist/Record/CD1/b.mp3" {
		t.Fatalf("%q %q / %q %q", r1, rel1, r2, rel2)
	}
	r3, _ := remoteFolderPath("/home/demo/Custom/Other/c.mp3")
	if r3 != r1 {
		t.Fatalf("one collection split into roots %q and %q", r1, r3)
	}
}

func TestFolderMountIdentity(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	l, _ := newLib(t, nil)
	fn := &fakeRemote{linked: true, songs: []feiniu.Song{song(1, "第一章", "演播", "/vol1/demo-private/Books/A/1.mp3")}, total: 1}
	l.Servers = []Server{Feiniu{fn}}
	if err := l.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	id := FolderID(KindFeiniu, "A")
	first, ok := l.Folder(id, "", "")
	if !ok || len(first.Tracks) != 1 {
		t.Fatal(first)
	}
	fn.songs = append(fn.songs, song(2, "第二章", "演播", "/vol2/other-private/Books/A/2.mp3"))
	fn.total++
	if err := l.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	check := func() {
		n, ok := l.Folder(id, "", "")
		if !ok || len(n.Tracks) != 1 || n.Tracks[0].ID != first.Tracks[0].ID {
			t.Fatal("folder moved", n)
		}
		for _, node := range l.FolderTree().Nodes {
			if strings.Contains(node.RelPath, "private") || strings.Contains(node.RelPath, "vol") {
				t.Fatal(node)
			}
		}
	}
	check()
	l = New(l.Dir(), l.st, l.log)
	l.Servers = []Server{Feiniu{fn}}
	if err := l.Load(ctx); err != nil {
		t.Fatal(err)
	}
	l.idx.folders = func(*index) *folderTree { t.Fatal("availability built the tree"); return nil }
	if _, _, ok := l.TrackFolderInfo(first.Tracks[0].ID); !ok {
		t.Fatal("missing path without tree")
	}
	if names := l.Snapshot().FeiniuFolderNames(); len(names) != 1 || names[FolderID(KindFeiniu, "媒体库 2")] != "Books（2）" {
		t.Fatal("mount names without tree", names)
	}
	if !l.FoldersAvailable() {
		t.Fatal("missing folders")
	}
	if err := l.Load(ctx); err != nil {
		t.Fatal(err)
	}
	check()
}

func TestFeiniuFolderMountNames(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	l, _ := newLib(t, nil)
	const share = "/vol98765432101234567890123/mount-opaque/海上电台/"
	fn := &fakeRemote{linked: true, songs: []feiniu.Song{
		song(1, "清晨", "甲", "/vol1/1000/晨间/现场/1.mp3"),
	}, total: 1}
	l.Servers = []Server{Feiniu{fn}}
	if err := l.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	first := l.Snapshot()
	root, ok := first.Folder("", "", "")
	if !ok || first.FolderDisplayPath(root.Folder) != "晨间" || len(root.Children) != 1 ||
		root.Children[0].ID != FolderID(KindFeiniu, "现场") || first.FolderDisplayPath(root.Children[0]) != "晨间/现场" {
		t.Fatalf("single mount changed hierarchy: %+v", root)
	}

	fn.songs = append(fn.songs,
		song(2, "午后", "甲", "/vol2/1000/现场/1.mp3"),
		song(3, "远洋", "乙", share+"媒体库 2.mp3"),
		song(4, "潮汐", "乙", share+"专题/海岛/10.mp3"),
		song(5, "北风", "乙", share+"专题/海岛/2.mp3"),
		song(6, "晚潮", "丙", "/vol3/1000/海上电台/1.mp3"),
	)
	fn.total = len(fn.songs)
	if err := l.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	version := l.IndexVersion()
	mountID := FolderID(KindFeiniu, "媒体库 3")
	l.SetRandomExcludedFolders(map[string]bool{mountID: true})
	check := func() {
		t.Helper()
		view := l.Snapshot()
		root, ok := view.Folder("", "", "")
		if !ok || len(root.Children) != 4 || root.Folder.TotalTracks != 6 || view.FolderDisplayPath(root.Folder) != "" {
			t.Fatal(root)
		}
		want := map[string]string{"现场": "现场", "媒体库 2": "现场（2）", "媒体库 3": "海上电台", "媒体库 4": "海上电台（2）"}
		for _, node := range root.Children {
			if node.Name != want[node.RelPath] || node.ID != FolderID(KindFeiniu, node.RelPath) || node.ParentID != root.Folder.ID ||
				node.RelPath != "现场" && view.FolderDisplayPath(node) != node.Name {
				t.Fatal(node)
			}
		}
		named, ok := view.Folder(root.Folder.ID, "name", "")
		if !ok || len(named.Children) != len(root.Children) {
			t.Fatal(named)
		}
		for i, rel := range []string{"媒体库 3", "媒体库 4", "现场", "媒体库 2"} {
			if child := named.Children[i]; child.ID != FolderID(KindFeiniu, rel) || child.Name != want[rel] {
				t.Fatal("expected display name order", named.Children)
			}
		}
		var ordered []string
		for row := range view.FolderRows(root.Folder.ID, true, "") {
			if l.RandomExcluded(row.ID) != strings.HasPrefix(row.FilePath, share) {
				t.Fatal("wrong mount excluded", row.GUID)
			}
			if row.GUID != "g1" {
				ordered = append(ordered, row.GUID)
			}
		}
		if !slices.Equal(ordered, []string{"g2", "g3", "g5", "g4", "g6"}) {
			t.Fatal("mount labels changed playback order", ordered)
		}
		mount, ok := view.Folder(mountID, "", "")
		if !ok || mount.Folder.Name != "海上电台" || mount.Folder.TotalTracks != 3 || len(mount.Tracks) != 1 ||
			view.FolderDisplayPath(mount.Folder) != mount.Folder.Name {
			t.Fatal(mount)
		}
		if ref, _, ok := view.TrackFolderInfo(mount.Tracks[0].ID); !ok || ref.FolderRel != "媒体库 3/媒体库 2.mp3" {
			t.Fatal("file name or sync key changed", ref)
		}
		for _, name := range []string{"媒体库 3", "海上电台"} {
			if found := view.FindFolders(name); len(found) == 0 || found[0].ID != mountID {
				t.Fatal(name, found)
			}
		}
		const rel = "媒体库 3/专题/海岛"
		d, ok := view.Folder(FolderID(KindFeiniu, rel), "", "")
		if !ok || d.Folder.RelPath != rel || view.FolderDisplayPath(d.Folder) != "海上电台/专题/海岛" ||
			len(d.Breadcrumbs) != 4 || d.Breadcrumbs[1].Name != mount.Folder.Name || d.Breadcrumbs[1].ID != mountID ||
			len(d.Tracks) != 2 || d.Tracks[0].GUID != "g5" || d.Tracks[1].GUID != "g4" {
			t.Fatal(d)
		}
		if parent, ok := view.FolderOfTrack(d.Tracks[0].ID); !ok || parent.ID != d.Folder.ID {
			t.Fatal(parent)
		}
		if raw, err := json.Marshal(l.FolderTree()); err != nil || strings.Contains(string(raw), "mount-opaque") || strings.Contains(string(raw), "vol987") {
			t.Fatal("private mount in folder tree", err)
		}
	}
	check()
	slices.Reverse(fn.songs)
	if err := l.Scan(ctx); err != nil {
		t.Fatal(err)
	}
	if err := l.Load(ctx); err != nil || l.IndexVersion() != version {
		t.Fatal("unchanged rescan invalidated the index", err)
	}
	check()
}

func TestFeiniuFolderVoiceKeepsOriginalExactMatches(t *testing.T) {
	t.Parallel()
	l, _ := newLib(t, nil)
	fn := &fakeRemote{linked: true, songs: []feiniu.Song{
		song(1, "清晨", "甲", "/vol1/1000/现场/现场2/1.mp3"),
		song(2, "日出", "甲", "/vol1/1000/现场/夜间精选/电台/2.mp3"),
		song(3, "潮汐", "乙", "/vol2/1000/现场/1.mp3"),
		song(4, "海风", "乙", "/vol2/1000/现场/2.mp3"),
		song(5, "星光", "丙", "/vol3/1000/夜间/1.mp3"),
		song(6, "夏日", "丁", "/vol4/1000/媒体库3/1.mp3"),
		song(7, "冬日", "丁", "/vol4/1000/媒体库3/2.mp3"),
		song(8, "午后", "戊", "/vol5/1000/电台/1.mp3"),
		song(9, "晨雾", "甲", "/vol1/1000/现场/夜间精选/3.mp3"),
	}}
	fn.total = len(fn.songs)
	l.Servers = []Server{Feiniu{fn}}
	if err := l.Scan(t.Context()); err != nil {
		t.Fatal(err)
	}
	view := l.Snapshot()
	// 新共享名可以命中，但不能因歌更多或层级更浅抢走原来的精确点播。
	for _, tc := range []struct{ query, first, second string }{
		{"媒体库 3", "媒体库 3", "媒体库 4"},
		{"现场2", "现场2", "媒体库 2"},
		{"电台", "夜间精选/电台", "媒体库 5"},
		{"夜间", "媒体库 3", "夜间精选"},
	} {
		found := view.FindFolders(tc.query)
		if len(found) != 2 || found[0].ID != FolderID(KindFeiniu, tc.first) || found[1].ID != FolderID(KindFeiniu, tc.second) {
			t.Errorf("%q: %+v", tc.query, found)
		}
	}
}

func TestFeiniuFolderNamesUseSimpleLowercase(t *testing.T) {
	t.Parallel()
	l, _ := newLib(t, nil)
	fn := &fakeRemote{linked: true, songs: []feiniu.Song{
		song(1, "清晨", "甲", "/vol1/1000/晨间/1.mp3"),
		song(2, "午后", "甲", "/vol2/1000/ΟΣ/2.mp3"),
		song(3, "晚霞", "甲", "/vol3/1000/ος/3.mp3"),
		song(4, "星光", "甲", "/vol4/1000/οσ/4.mp3"),
		song(5, "夜色", "甲", "/vol5/homes/隐去上层/5.mp3"),
	}}
	fn.total = len(fn.songs)
	l.Servers = []Server{Feiniu{fn}}
	if err := l.Scan(t.Context()); err != nil {
		t.Fatal(err)
	}
	view := l.Snapshot()
	names := view.FeiniuFolderNames()
	if len(names) != 3 || names[FolderID(KindFeiniu, "媒体库 2")] != "ΟΣ" ||
		names[FolderID(KindFeiniu, "媒体库 3")] != "ος" || names[FolderID(KindFeiniu, "媒体库 4")] != "οσ（2）" {
		t.Fatal(names)
	}
	if found := view.FindFolders("隐去上层"); len(found) != 0 {
		t.Fatal("unconfirmed name searchable", found)
	}
	if found := view.FindFolders("媒体库 5"); len(found) != 1 || found[0].Name != "媒体库 5" {
		t.Fatal("missing fallback label", found)
	}
}

func TestFeiniuFolderRejectsUnconfirmedRoots(t *testing.T) {
	t.Parallel()
	for _, p := range []string{
		"/vol123/homes/demo/唱片/1.flac", "/vol1/Users/demo/1.flac", "/vol2/demo/demo/1.flac",
		"/vol1/demo/vol987/1.flac", "/vol1/demo/1000/1.flac", "/vol1/demo/Homes/user/1.flac",
		"/vol1/demo/ /1.flac", "/vol1/demo//1.flac", "/vol1/demo/../1.flac", "/vol1/demo/.hidden/1.flac",
		"/vol1/demo/etc/1.flac", "/vol1/demo/盘?x=1/1.flac", "/vol1/demo/D:/1.flac",
		"/vol1/demo/换\n行/1.flac", "/vol1/demo/名\u202e称/1.flac", "/vol1/demo/a%2Fb/1.flac",
		"/vol1/demo/账号@example.com/1.flac", "/vol1/demo/唱片/../1.flac", "/volX/demo/唱片/1.flac",
		"/vol1/demo/唱片", "/home/demo/唱片/1.flac", "https://music.example.com/唱片/1.flac",
	} {
		if got := FeiniuShareName(store.TrackRow{FilePath: p, Root: libraryOf(p)}); got != "" {
			t.Errorf("%q exposed %q", p, got)
		}
	}
}

func TestFeiniuFolderNamesWithRemoteTwins(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	l, _ := newLib(t, nil)
	l.Servers = []Server{Feiniu{&fakeRemote{linked: true}}, &fakeServer{linked: true}}
	if err := l.st.SetSetting(ctx, SettingOrder, "navidrome,feiniu"); err != nil {
		t.Fatal(err)
	}
	var rows []store.TrackRow
	for _, prefix := range []string{"nd:", "fn:"} {
		for i, root := range []string{"晨间", "夜间"} {
			id := fmt.Sprint(i)
			rows = append(rows, store.TrackRow{Path: prefix + id, GUID: id, Title: root, Artist: "乙",
				DurationMS: 180000, Root: root, FilePath: "/vol1/1000/" + root + "/专辑/1.flac"})
		}
	}
	if err := l.st.SaveTracks(ctx, 1, rows, nil); err != nil {
		t.Fatal(err)
	}
	if err := l.Load(ctx); err != nil {
		t.Fatal(err)
	}
	for source, name := range map[string]string{KindFeiniu: "夜间", KindNavidrome: "媒体库 2"} {
		n, tracks, ok := l.FolderTracks(FolderID(source, "媒体库 2"), true, "")
		if !ok || n.Name != name || len(tracks) != 1 || tracks[0].Path != "nd:1" {
			t.Fatal(n, tracks)
		}
		ref, alts, ok := l.TrackFolderInfo(tracks[0].ID)
		if !ok || ref.SourceKind != KindNavidrome || len(alts) != 1 || alts[0].SourceKind != KindFeiniu ||
			ref.FolderRel != "媒体库 2/专辑/1.flac" || alts[0].FolderRel != ref.FolderRel {
			t.Fatal(ref, alts)
		}
	}
	if names := l.Snapshot().FeiniuFolderNames(); len(names) != 1 || names[FolderID(KindFeiniu, "媒体库 2")] != "夜间" {
		t.Fatal("wrong source for twin", names)
	}
	if n, tracks, ok := l.FolderTracks(FolderRootAll, true, ""); !ok || n.TotalTracks != 2 || len(tracks) != 2 {
		t.Fatal(n, tracks)
	}
}

func TestValidateFolderDir(t *testing.T) {
	t.Parallel()
	for _, bad := range []string{"relative/path", "/", "/etc", "/proc/1", "/sys/kernel", "/usr"} {
		if _, err := ValidateFolderDir(bad); err == nil {
			t.Errorf("expected error for %q", bad)
		}
	}
	for _, good := range []string{"", "/vol1/1000/Music", "/vol2/share/音乐/"} {
		if _, err := ValidateFolderDir(good); err != nil {
			t.Errorf("unexpected error for %q: %v", good, err)
		}
	}
}

func TestFolderDistinctNames(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	for _, paths := range [][]string{
		{"/mnt/demo/Custom/Artist A/Record/1.mp3", "/mnt/demo/Custom/Artist B/Record/2.mp3", "/mnt/demo/Custom/Artist C/Record/3.mp3"},
		{"/vol1/demo/Music/媒体库 2/流行/a.mp3", "/vol2/demo/Music/流行/b.mp3"},
		{"/vol1/demo/Music/Show/a.mp3", "/vol1/demo/Music/Show /b.mp3"},
	} {
		l, _ := newLib(t, nil)
		fn := &fakeRemote{linked: true, songs: []feiniu.Song{}}
		for i, p := range paths {
			fn.songs = append(fn.songs, song(i, fmt.Sprint("章节", i), "虚构演播", p))
		}
		fn.total = len(paths)
		l.Servers = []Server{Feiniu{fn}}
		if err := l.Scan(ctx); err != nil {
			t.Fatal(err)
		}
		seen := map[string]bool{}
		for _, r := range l.AllTracks() {
			ref, _, ok := l.TrackFolderInfo(r.ID)
			if !ok {
				t.Fatal("missing folder reference")
			}
			folder := path.Dir(ref.FolderRel)
			if seen[folder] {
				t.Errorf("two distinct folders merged under %s", folder)
			}
			seen[folder] = true
		}
	}
}

func TestFolderVideosSeparateFromTracks(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	clip := mp4(200, "avc1", "mp4a", 1920, 1080)
	l, dir := newLib(t, map[string][]byte{
		"专辑/远山.flac":     flac("远山", "歌手甲", 200),
		"专辑/远山.mp4":      clip,
		"专辑/花絮/第10集.mp4": clip,
		"专辑/花絮/第2集.mp4":  clip,
		"专辑/仅音频.mp4":     mp4(120, "", "mp4a", 0, 0),
		"专辑/空.mp4":       nil,
	})
	extra := filepath.Join(t.TempDir(), "影片")
	put(t, extra, "演出/夜场.mkv", mkv(60))
	added, err := l.AddFolder(ctx, extra)
	if err != nil {
		t.Fatal(err)
	}
	scan(t, l, 1)
	id := FolderID(SourceFiles, "专辑")
	before, ok := l.Folder(id, "", "")
	if !ok || before.Folder.DirectMVs != 2 {
		t.Fatal(before)
	}
	if err := l.ReadVideoHeads(ctx); err != nil {
		t.Fatal(err)
	}
	if total, roots := l.FolderMVCounts(); total != 4 || roots["专辑"] != 3 || roots[added.Name] != 1 {
		t.Fatal(total, roots)
	}
	album, ok := l.Folder(id, "", "")
	if !ok || album.Folder.DirectMVs != 1 || album.Folder.TotalMVs != 3 || album.Folder.DirectTracks != 1 || album.Folder.TotalTracks != 1 || len(album.Tracks) != 1 {
		t.Fatal(album)
	}
	vs, err := l.FolderVideos(ctx, album.VideoIDs)
	if err != nil || len(vs) != 1 || vs[0].TrackID != album.Tracks[0].ID || vs[0].Name() != "远山" {
		t.Fatal(vs, err)
	}
	clips, ok := l.Folder(FolderID(SourceFiles, "专辑/花絮"), "", "added")
	if !ok || clips.Folder.TotalTracks != 0 || clips.Folder.DirectMVs != 2 {
		t.Fatal(clips)
	}
	vs, err = l.FolderVideos(ctx, clips.VideoIDs)
	if err != nil || len(vs) != 2 || vs[0].Name() != "第2集" || vs[1].Name() != "第10集" || vs[0].TrackID != 0 || vs[0].Height != 1080 {
		t.Fatal(vs, err)
	}
	other, ok := l.Folder(FolderID(SourceFiles, added.Name+"/演出"), "", "")
	if !ok || other.Folder.DirectMVs != 1 || len(other.VideoIDs) != 1 {
		t.Fatal(other)
	}
	if f, _, err := l.OpenVideo(ctx, other.VideoIDs[0]); err != nil {
		t.Fatal(err)
	} else {
		f.Close()
	}
	root, tracks, ok := l.FolderTracks("", true, "")
	if !ok || root.TotalTracks != 1 || root.TotalMVs != 4 || len(tracks) != 1 || tracks[0].ID != album.Tracks[0].ID {
		t.Fatal(root, tracks)
	}
	if paths, ok := l.FolderSubtreePaths(root.ID); !ok || !slices.Equal(paths, []string{album.Tracks[0].ListPath()}) {
		t.Fatal(paths)
	}
	l.SetRandomExcludedFolders(map[string]bool{clips.Folder.ID: true})
	if got := l.RandomIDs(10); !slices.Equal(got, []int64{tracks[0].ID}) {
		t.Fatal(got)
	}
	l.SetRandomExcludedFolders(map[string]bool{id: true})
	if got := l.RandomIDs(10); len(got) != 0 {
		t.Fatal(got)
	}
	if err := l.RemoveFolder(ctx, added.Name); err != nil {
		t.Fatal(err)
	}
	if f, _, err := l.OpenVideo(ctx, other.VideoIDs[0]); !errors.Is(err, ErrNoMV) {
		t.Fatal(f, err)
	}
	if err := os.Remove(filepath.Join(dir, "专辑/花絮/第2集.mp4")); err != nil {
		t.Fatal(err)
	}
	scan(t, l, 1)
	if got, _ := l.Folder("", "", ""); got.Folder.TotalMVs != 2 || got.Folder.TotalTracks != 1 {
		t.Fatal(got)
	}
}

func TestFolderVideosWhenAllMusicSourcesStop(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	clip := mp4(200, "avc1", "mp4a", 1280, 720)
	l, main := serverLib(t, map[string][]byte{"合集/乙 - 远山.mp4": clip}, "远山")
	extra := filepath.Join(t.TempDir(), "另加")
	put(t, extra, "手选.mp4", clip)
	added, err := l.AddFolder(ctx, extra)
	if err != nil {
		t.Fatal(err)
	}
	scan(t, l, 1)
	wantMV(t, l, "nd:a", "乙 - 远山")
	album, ok := l.Folder(FolderID(SourceFiles, "合集"), "", "")
	other, found := l.Folder(FolderID(SourceFiles, added.Name), "", "")
	if !ok || !found || len(album.VideoIDs) != 1 || len(other.VideoIDs) != 1 {
		t.Fatal(album, other)
	}
	track, _ := at(l, "nd:a")
	if err := l.SetMV(ctx, track.ID, &other.VideoIDs[0]); err != nil {
		t.Fatal(err)
	}
	if err := l.SetServer(ctx, KindNavidrome, false); err != nil {
		t.Fatal(err)
	}
	if err := l.Load(ctx); err != nil {
		t.Fatal(err)
	}
	if l.FoldersAvailable() || l.FolderTree().Available {
		t.Fatal("停扫目录不应靠缓存撑起文件夹视图")
	}
	oldIDs := slices.Concat(album.VideoIDs, other.VideoIDs)
	if vs, err := l.FolderVideos(ctx, oldIDs); err != nil || len(vs) != 0 {
		t.Fatal("旧目录详情仍可见", vs, err)
	}

	// 关源期间只扫描独立目录。原有记录不删，新增的音乐目录视频不入库。
	put(t, main, "合集/新主片.mp4", clip)
	put(t, extra, "新副片.mp4", clip)
	independent := t.TempDir()
	put(t, independent, "独立.mp4", clip)
	if _, err := l.SetMVFolders(ctx, []string{independent}); err != nil {
		t.Fatal(err)
	}
	scan(t, l, 0)
	root, ok := l.Folder("", "", "")
	if !ok || root.Folder.Source != KindMV || root.Folder.TotalMVs != 1 || len(root.VideoIDs) != 1 {
		t.Fatal(root)
	}
	if total, music := l.FolderMVCounts(); total != 1 || len(music) != 0 {
		t.Fatal(total, music)
	}
	if f, v, err := l.OpenVideo(ctx, root.VideoIDs[0]); err != nil {
		t.Fatal(err)
	} else {
		f.Close()
		if v.Name() != "独立" {
			t.Fatal(v)
		}
	}
	vs, err := l.st.Videos(ctx)
	if err != nil || len(vs) != 3 {
		t.Fatal(vs, err)
	}
	for _, v := range vs {
		if !slices.Contains(oldIDs, v.ID) && v.ID != root.VideoIDs[0] {
			t.Fatal("停扫目录不该入库新视频", v)
		}
	}

	// 只开服务器也恢复主、附加音乐目录。先从缓存找回旧编号和手选，再补扫新片。
	if err := l.SetServer(ctx, KindNavidrome, true); err != nil {
		t.Fatal(err)
	}
	if err := l.Load(ctx); err != nil {
		t.Fatal(err)
	}
	wantMV(t, l, "nd:a", "*手选")
	if vs, err := l.FolderVideos(ctx, oldIDs); err != nil || len(vs) != 2 || vs[0].Name() != "乙 - 远山" || vs[1].TrackID != track.ID {
		t.Fatal(vs, err)
	}
	scan(t, l, 1)
	wantMV(t, l, "nd:a", "*手选")
	if total, music := l.FolderMVCounts(); total != 5 || music["合集"] != 2 || music[added.Name] != 2 {
		t.Fatal(total, music)
	}
}

func TestFolderVideosWithoutMusic(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	l, main := newLib(t, nil)
	if err := l.SetFolder(ctx, false); err != nil {
		t.Fatal(err)
	}
	scan(t, l, 0)
	if l.FoldersAvailable() || l.FolderTree().Available {
		t.Fatal("空曲库不该有目录")
	}
	a, b := filepath.Join(t.TempDir(), "现场"), filepath.Join(t.TempDir(), "现场")
	put(t, a, "开场.mp4", mp4(120, "avc1", "mp4a", 1280, 720))
	put(t, b, "演出/返场.mkv", mkv(200))
	if _, err := l.SetMVFolders(ctx, []string{a}); err != nil {
		t.Fatal(err)
	}
	scan(t, l, 0)
	one, ok := l.Folder("", "", "")
	if !ok || !l.FoldersAvailable() || one.Folder.ID != "fld:mv:root" || one.Folder.Name != "MV 文件夹" || one.Folder.DirectMVs != 1 || len(one.VideoIDs) != 1 {
		t.Fatal(one)
	}
	if err := l.SetDeployMVDir(b); err != nil {
		t.Fatal(err)
	}
	scan(t, l, 0)
	check := func(lib *Library) {
		t.Helper()
		root, ok := lib.Folder("", "", "")
		if !ok || root.Folder.TotalMVs != 2 || root.Folder.DirectMVs != 0 || len(root.Children) != 2 || root.Children[0].Name == root.Children[1].Name || root.Children[0].TotalMVs != 1 || root.Children[1].TotalMVs != 1 {
			t.Fatal(root)
		}
		tree := lib.FolderTree()
		for _, node := range tree.Nodes {
			if node.Source != KindMV || node.TotalTracks != 0 || node.DirectTracks != 0 || strings.HasPrefix(node.RelPath, "/") {
				t.Fatal(node)
			}
		}
		raw, _ := json.Marshal(tree)
		for _, private := range []string{filepath.Dir(a), filepath.Dir(b), main} {
			if strings.Contains(string(raw), private) {
				t.Fatal("暴露目录", string(raw))
			}
		}
	}
	check(l)
	reloaded := New(main, l.st, l.log)
	if err := reloaded.SetDeployMVDir(b); err != nil {
		t.Fatal(err)
	}
	if err := reloaded.Load(ctx); err != nil {
		t.Fatal(err)
	}
	check(reloaded)
	if _, err := l.SetMVFolders(ctx, nil); err != nil {
		t.Fatal(err)
	}
	if root, _ := l.Folder("", "", ""); root.Folder.TotalMVs != 1 || len(root.Children) != 1 || root.Children[0].Name != "演出" {
		t.Fatal(root)
	}
	if _, _, err := l.OpenVideo(ctx, one.VideoIDs[0]); !errors.Is(err, ErrNoMV) {
		t.Fatal("移除目录仍能取流", err)
	}
	if err := l.SetDeployMVDir(""); err != nil {
		t.Fatal(err)
	}
	if l.FoldersAvailable() || l.FolderTree().Available {
		t.Fatal("移除最后一个目录后仍可见")
	}
}

func TestOpenVideoChecksRoot(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	clip := mp4(120, "avc1", "mp4a", 1280, 720)
	l, dir := newLib(t, map[string][]byte{"演出/片段.mp4": clip})
	scan(t, l, 0)
	d, ok := l.Folder(FolderID(SourceFiles, "演出"), "", "")
	if !ok || len(d.VideoIDs) != 1 {
		t.Fatal(d)
	}
	id := d.VideoIDs[0]
	if f, mv, err := l.OpenVideo(ctx, id); err != nil || mv.ID != id {
		t.Fatal(err)
	} else {
		f.Close()
	}
	outside := t.TempDir()
	put(t, outside, "别处.mp4", clip)
	file := filepath.Join(dir, "演出/片段.mp4")
	if err := os.Remove(file); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join(outside, "别处.mp4"), file); err != nil {
		t.Fatal(err)
	}
	if _, _, err := l.OpenVideo(ctx, id); !errors.Is(err, ErrNoMV) {
		t.Fatal("链接跑到配置根外", err)
	}
}

// 从目录的编号取详情并打开，不借用配歌取流。
func onlyFolderVideo(t *testing.T, l *Library, source, folder string) FolderVideo {
	t.Helper()
	if total, _ := l.FolderMVCounts(); total != 1 {
		t.Fatal("目录中的视频数", total)
	}
	d, ok := l.Folder(FolderID(source, folder), "", "")
	if !ok || d.Folder.DirectMVs != 1 || len(d.VideoIDs) != 1 {
		t.Fatal(folder, d)
	}
	vs, err := l.FolderVideos(t.Context(), d.VideoIDs)
	if err != nil || len(vs) != 1 || vs[0].ID != d.VideoIDs[0] {
		t.Fatal(vs, err)
	}
	f, v, err := l.OpenVideo(t.Context(), d.VideoIDs[0])
	if err != nil {
		t.Fatal(err)
	}
	f.Close()
	if v.ID != vs[0].ID || v.Path != vs[0].Path {
		t.Fatal(v, vs)
	}
	return vs[0]
}

func TestFolderVideoAcrossMVRoots(t *testing.T) {
	t.Parallel()
	for _, first := range []string{"别名", "原件"} {
		t.Run(first, func(t *testing.T) {
			ctx := t.Context()
			l, main := newLib(t, map[string][]byte{"a.flac": flac("远山", "歌手甲", 120)})
			alias, original := t.TempDir(), filepath.Join(t.TempDir(), "影片")
			put(t, original, "合集/歌手甲 - 远山.mp4", mp4(120, "avc1", "mp4a", 1280, 720))
			if err := os.Symlink(filepath.Join(original, "合集"), filepath.Join(alias, "映射")); err != nil {
				t.Fatal(err)
			}
			dirs := []string{alias, original}
			if first == "原件" {
				slices.Reverse(dirs)
			}
			var id, choice int64
			for range 2 {
				if _, err := l.SetMVFolders(ctx, dirs); err != nil {
					t.Fatal(err)
				}
				scan(t, l, 1)
				track, _ := at(l, "a.flac")
				if choice == 0 {
					wantMV(t, l, "a.flac", "歌手甲 - 远山")
					mvs, _ := l.MVOf(ctx, track.ID)
					choice = mvs[0].ID
					if err := l.SetMV(ctx, track.ID, &choice); err != nil {
						t.Fatal(err)
					}
				}
				wantMV(t, l, "a.flac", "*歌手甲 - 远山")
				if mvs, _ := l.MVOf(ctx, track.ID); mvs[0].ID != choice {
					t.Fatal(choice, mvs)
				}
				v := onlyFolderVideo(t, l, KindMV, "影片/合集")
				if v.Root != original || v.TrackID != track.ID || id != 0 && v.ID != id {
					t.Fatal(id, v)
				}
				id = v.ID
				slices.Reverse(dirs)
			}
			reloaded := New(main, l.st, l.log)
			if err := reloaded.Load(ctx); err != nil {
				t.Fatal(err)
			}
			if v := onlyFolderVideo(t, reloaded, KindMV, "影片/合集"); v.ID != id {
				t.Fatal(id, v)
			}
		})
	}
}

func TestFolderVideoAcrossOfflineMVRoots(t *testing.T) {
	t.Parallel()
	for _, tc := range []struct {
		name  string
		alias bool // 离线的是别名目录
		dir   bool // 链接指向目录
		empty bool // 挂载点还在，但读出来是空的
	}{
		{name: "别名目录暂离", alias: true},
		{name: "原件目录暂离", dir: true},
		{name: "原件目录读空", empty: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ctx := t.Context()
			l, _ := newLib(t, map[string][]byte{"歌.flac": flac("远山", "歌手甲", 120)})
			base := t.TempDir()
			a, b := filepath.Join(base, "别名"), filepath.Join(base, "原件")
			clip := mp4(120, "avc1", "mp4a", 1280, 720)
			put(t, a, ".素材/片段.mp4", clip)
			link, target := filepath.Join(a, "手选.mp4"), "../原件/合集/片段.mp4"
			if tc.dir {
				link, target = filepath.Join(a, "映射"), "../原件/合集"
				// 根本身也经过软链接，离线重载时不能把原件当作越界链接。
				put(t, base, "介质/合集/片段.mp4", clip)
				if err := os.Symlink("介质", b); err != nil {
					t.Fatal(err)
				}
			} else {
				put(t, b, "合集/片段.mp4", clip)
			}
			if err := os.Symlink(target, link); err != nil {
				t.Fatal(err)
			}
			if _, err := l.SetMVFolders(ctx, []string{a, b}); err != nil {
				t.Fatal(err)
			}
			scan(t, l, 1)
			track, _ := at(l, "歌.flac")
			original := onlyFolderVideo(t, l, KindMV, "原件/合集")
			rows, err := l.st.Videos(ctx)
			var alias int64
			for _, v := range rows {
				if v.Root == a {
					alias = v.ID
				}
			}
			if err != nil || alias == 0 {
				t.Fatal(rows, err)
			}
			if err := l.SetMV(ctx, track.ID, &alias); err != nil {
				t.Fatal(err)
			}
			check := func(song int64) {
				t.Helper()
				d, ok := l.Folder(FolderID(KindMV, "原件/合集"), "", "")
				if total, _ := l.FolderMVCounts(); total != 1 || !ok || !slices.Equal(d.VideoIDs, []int64{original.ID}) {
					t.Fatal(total, d)
				}
				vs, err := l.FolderVideos(ctx, []int64{alias, original.ID})
				if err != nil || len(vs) != 1 || vs[0].ID != original.ID || vs[0].TrackID != song {
					t.Fatal(vs, err)
				}
				if song != 0 {
					mvs, err := l.MVOf(ctx, song)
					if err != nil || len(mvs) != 1 || mvs[0].Auto || mvs[0].ID != alias {
						t.Fatal(mvs, err)
					}
				}
			}
			check(track.ID)
			root, away := b, filepath.Join(base, "暂离")
			if tc.alias {
				root = a
			}
			if err := os.Rename(root, away); err != nil {
				t.Fatal(err)
			}
			if tc.empty {
				if err := os.Mkdir(root, 0o755); err != nil {
					t.Fatal(err)
				}
			}
			scan(t, l, 1)
			check(track.ID)
			if _, _, err := l.OpenVideo(ctx, alias); !errors.Is(err, ErrNoMV) {
				t.Fatal("不能从别名编号借用原件", err)
			}
			if _, _, err := l.OpenMV(ctx, track.ID, alias); !errors.Is(err, ErrNoMV) {
				t.Fatal("手选不能借用上次的路径", err)
			}
			if tc.alias {
				onlyFolderVideo(t, l, KindMV, "原件/合集")
			} else if _, _, err := l.OpenVideo(ctx, original.ID); !errors.Is(err, ErrNoMV) {
				t.Fatal("离线原件仍可打开", err)
			}
			if err := l.SetFolder(ctx, false); err != nil {
				t.Fatal(err)
			}
			scan(t, l, 0)
			check(0)
			if err := l.SetFolder(ctx, true); err != nil {
				t.Fatal(err)
			}
			scan(t, l, 1)
			check(track.ID)
			if tc.empty {
				if err := os.Remove(root); err != nil {
					t.Fatal(err)
				}
			}
			if err := os.Rename(away, root); err != nil {
				t.Fatal(err)
			}
			scan(t, l, 1)
			check(track.ID)
			onlyFolderVideo(t, l, KindMV, "原件/合集")
			if f, _, err := l.OpenMV(ctx, track.ID, alias); err != nil {
				t.Fatal(err)
			} else {
				f.Close()
			}

			if tc.empty {
				// 再次离线后移除原件来源，旧编号和已断开的别名都不能撑起目录。
				if err := os.Rename(b, away); err != nil {
					t.Fatal(err)
				}
				scan(t, l, 1)
				check(track.ID)
				if _, err := l.SetMVFolders(ctx, []string{a}); err != nil {
					t.Fatal(err)
				}
				if vs, err := l.FolderVideos(ctx, []int64{alias, original.ID}); err != nil || len(vs) != 0 {
					t.Fatal(vs, err)
				}
				scan(t, l, 1)
				if total, _ := l.FolderMVCounts(); total != 0 {
					t.Fatal(total)
				}
				return
			}

			// 同一编号改成根内链接或普通文件，下次扫描要列出两份，配歌跟着手选走。
			if err := os.Remove(link); err != nil {
				t.Fatal(err)
			}
			if tc.dir {
				put(t, a, "映射/片段.mp4", clip)
			} else if err := os.Symlink(".素材/片段.mp4", link); err != nil {
				t.Fatal(err)
			}
			scan(t, l, 1)
			vs, err := l.FolderVideos(ctx, []int64{alias, original.ID})
			if total, _ := l.FolderMVCounts(); err != nil || total != 2 || len(vs) != 2 || vs[0].TrackID != track.ID || vs[1].TrackID != 0 {
				t.Fatal(total, vs, err)
			}
		})
	}
}

func TestFolderVideoKeepsMusicLinkChoice(t *testing.T) {
	t.Parallel()
	for _, source := range []string{KindMV, SourceFiles} {
		t.Run(source, func(t *testing.T) {
			ctx := t.Context()
			const song = "专辑/远山.flac"
			l, main := newLib(t, map[string][]byte{song: flac("远山", "歌手甲", 200)})
			original := filepath.Join(t.TempDir(), "影片")
			put(t, original, "合集/歌手甲 - 远山.mp4", mp4(200, "avc1", "mp4a", 1280, 720))
			if err := os.Symlink(filepath.Join(original, "合集/歌手甲 - 远山.mp4"), filepath.Join(main, "专辑/远山.mp4")); err != nil {
				t.Fatal(err)
			}
			scan(t, l, 1)
			wantMV(t, l, song, "远山")
			track, _ := at(l, song)
			mvs, _ := l.MVOf(ctx, track.ID)
			alias := mvs[0].ID
			if err := l.SetMV(ctx, track.ID, &alias); err != nil {
				t.Fatal(err)
			}
			folder := "合集"
			if source == SourceFiles {
				added, err := l.AddFolder(ctx, original)
				if err != nil {
					t.Fatal(err)
				}
				folder = added.Name + "/" + folder
			} else if _, err := l.SetMVFolders(ctx, []string{original}); err != nil {
				t.Fatal(err)
			}
			scan(t, l, 1)
			wantMV(t, l, song, "*远山")
			v := onlyFolderVideo(t, l, source, folder)
			if v.TrackID != track.ID || v.ID == alias || v.Name() != "歌手甲 - 远山" {
				t.Fatal(v, alias)
			}
			if f, _, err := l.OpenMV(ctx, track.ID, alias); err != nil {
				t.Fatal(err)
			} else {
				f.Close()
			}
			if _, _, err := l.OpenVideo(ctx, alias); !errors.Is(err, ErrNoMV) {
				t.Fatal("跨根链接不能用来按编号播放", err)
			}
			if err := l.SetMV(ctx, track.ID, nil); err != nil {
				t.Fatal(err)
			}
			wantMV(t, l, song, "远山")
			if again := onlyFolderVideo(t, l, source, folder); again.ID != v.ID || again.TrackID != track.ID {
				t.Fatal(v, again)
			}
		})
	}
}

func TestFolderVideoWithinRootAndOffline(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	l, _ := newLib(t, nil)
	dir := t.TempDir()
	put(t, dir, ".原件/片段.mp4", mp4(120, "avc1", "mp4a", 1280, 720))
	if err := os.Symlink(".原件/片段.mp4", filepath.Join(dir, "别名.mp4")); err != nil {
		t.Fatal(err)
	}
	if _, err := l.SetMVFolders(ctx, []string{dir}); err != nil {
		t.Fatal(err)
	}
	scan(t, l, 0)
	v := onlyFolderVideo(t, l, KindMV, "")
	away := filepath.Join(t.TempDir(), "暂离")
	if err := os.Rename(dir, away); err != nil {
		t.Fatal(err)
	}
	scan(t, l, 0)
	if d, ok := l.Folder("", "", ""); !ok || !slices.Equal(d.VideoIDs, []int64{v.ID}) {
		t.Fatal(d)
	}
	if err := os.Rename(away, dir); err != nil {
		t.Fatal(err)
	}
	scan(t, l, 0)
	if again := onlyFolderVideo(t, l, KindMV, ""); again.ID != v.ID || again.Name() != "别名" {
		t.Fatal(again)
	}
}

func TestLargeFolderTitlesMatchFolderOrder(t *testing.T) {
	x := &index{}
	var entries []folderEntry
	for i, title := range []string{"歌10", "歌2", "a", "A", "星光", "歌2", "歌2", "歌02", "A", "歌2", "É", "É", ""} {
		x.rows = append(x.rows, store.TrackRow{ID: int64(i + 1), Title: title})
		entries = append(entries, folderEntry{rowIdx: i, fileName: fmt.Sprintf("单曲%d", i%5)})
	}
	got := largeFolderTitles(x, entries)
	sortFolderEntries(x, entries, "title", nil)
	if !slices.Equal(got, entries) {
		t.Fatal(got, entries)
	}
}
