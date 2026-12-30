package api

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"

	"trackferry/internal/library"
	"trackferry/internal/online"
	"trackferry/internal/routing"
	"trackferry/internal/stream"
)

func TestFolderAddRemove(t *testing.T) {
	t.Parallel()
	s, tok := newServer(t)
	main, other := t.TempDir(), filepath.Join(t.TempDir(), "现场")
	os.Mkdir(other, 0o755)
	os.WriteFile(filepath.Join(other, "后来.mp3"), []byte("sound"), 0o644)
	s.Library = library.New(main, s.Store, s.Log)
	s.Library.FolderBlock = s.Library.FolderCheck(true)
	s.Router = &routing.Router{Library: s.Library, Online: online.New(s.Log, online.Client())}
	s.Stream = stream.New("http://nas", main)
	s.Stream.Place, s.Stream.Extra = s.Library.Place, s.Library.ExtraDirs
	s.Packaged = true
	h := s.Handler()
	call := func(method, path, body string) (int, map[string]any) {
		r := httptest.NewRequest(method, path, strings.NewReader(body))
		r.Header.Set("Authorization", "Bearer "+tok)
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("X-Requested-With", "trackferry")
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		var out map[string]any
		_ = json.Unmarshal(w.Body.Bytes(), &out)
		return w.Code, out
	}
	if code, _ := call("POST", "/api/library/folder/extra", `{"dir":"/etc"}`); code != http.StatusBadRequest {
		t.Fatal(code)
	}
	body, _ := json.Marshal(map[string]string{"dir": other})
	if code, out := call("POST", "/api/library/folder/extra", string(body)); code != 200 || len(out["folder_extra"].([]any)) != 1 {
		t.Fatal(code, out)
	}
	if _, out := call("GET", "/api/library", ""); len(out["folder_extra"].([]any)) != 1 || out["folder_main_dir"] != main {
		t.Fatal(out)
	}

	// What is indexed under the folder's name plays from the folder.
	play, err := s.Stream.File("现场/后来.mp3", "")
	if err != nil {
		t.Fatal(err)
	}
	w := httptest.NewRecorder()
	s.Stream.ServeHTTP(w, httptest.NewRequest("GET", play.Path, nil))
	if w.Body.String() != "sound" {
		t.Fatal(w.Code, w.Body.String())
	}
	if _, err := s.Stream.File("现场/../../x.mp3", ""); err == nil {
		t.Fatal("left the folder")
	}
	if rel, err := s.Stream.RandomFile(); err != nil || rel != "现场/后来.mp3" {
		t.Fatal(rel, err)
	}

	if code, out := call("DELETE", "/api/library/folder/extra/"+url.PathEscape("现场"), ""); code != 200 || len(out["folder_extra"].([]any)) != 0 {
		t.Fatal(code, out)
	}
	if code, _ := call("DELETE", "/api/library/folder/extra/none", ""); code != http.StatusBadRequest {
		t.Fatal(code)
	}
}

// 系统临时目录在浏览黑名单中，在工作目录里建一棵测试目录树。
func browseTestDir(t *testing.T) string {
	t.Helper()
	cwd, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	dir, err := os.MkdirTemp(cwd, ".browse-*")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(dir) })
	return dir
}

func TestFolderBrowse(t *testing.T) {
	t.Parallel()
	dir := browseTestDir(t)
	got := authorizedFolders(dir + "::/etc:" + dir + ":" + dir + "/none")
	if len(got) != 1 || got[0].Path != dir {
		t.Fatalf("%+v", got)
	}
}

func TestFolderBrowseScope(t *testing.T) {
	base := browseTestDir(t)
	mkdir := func(name string) string {
		t.Helper()
		p := filepath.Join(base, name)
		if err := os.MkdirAll(p, 0o755); err != nil {
			t.Fatal(err)
		}
		return p
	}
	music, live := mkdir("music"), mkdir("music/live")
	mv, other := mkdir("mv"), mkdir("music-old")
	locked, lockedRoot := mkdir("music/locked"), mkdir("locked")
	for _, dir := range []string{locked, lockedRoot} {
		if err := os.Chmod(dir, 0); err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { os.Chmod(dir, 0o755) })
	}
	link := filepath.Join(music, "outside")
	if err := os.Symlink("../music-old", link); err != nil {
		t.Fatal(err)
	}
	t.Setenv("TRIM_DATA_ACCESSIBLE_PATHS", strings.Join([]string{music, mv, lockedRoot}, ":"))
	s := &Server{Packaged: true}
	type result struct {
		Dir, Parent, Error, Message string
		Authorized, Dirs            []library.FolderChoice
	}
	browse := func(dir string, status int) result {
		t.Helper()
		w := httptest.NewRecorder()
		s.libraryFolderBrowse(w, httptest.NewRequest("GET", "/api/library/folder/browse?dir="+url.QueryEscape(dir), nil))
		var got result
		if err := json.Unmarshal(w.Body.Bytes(), &got); err != nil || w.Code != status {
			t.Fatalf("browse %q: %d %s (%v)", dir, w.Code, w.Body, err)
		}
		return got
	}
	check := func(got []library.FolderChoice, paths ...string) {
		t.Helper()
		var want []library.FolderChoice
		for _, p := range paths {
			want = append(want, library.FolderChoice{Name: filepath.Base(p), Path: p})
		}
		if got == nil || !slices.Equal(got, want) {
			t.Fatalf("got %#v, want %v", got, want)
		}
	}

	start := browse("", http.StatusOK)
	check(start.Dirs)
	root := browse(music, http.StatusOK)
	check(root.Authorized)
	// 特权进程可能仍能读 000 目录，按实际读取结果核对。
	if _, err := os.ReadDir(locked); err == nil {
		check(start.Authorized, music, mv, lockedRoot)
		check(root.Dirs, live, locked)
	} else {
		check(start.Authorized, music, mv)
		check(root.Dirs, live)
	}
	child := browse(live, http.StatusOK)
	check(child.Dirs)
	if root.Dir != music || root.Parent != "" || child.Dir != live || child.Parent != music {
		t.Fatalf("root %+v, child %+v", root, child)
	}
	for _, dir := range []string{"/", base, other, music + "/../music-old", link} {
		if got := browse(dir, http.StatusForbidden); got.Error != "folder_not_authorized" || got.Message == "" || len(got.Dirs) != 0 {
			t.Fatalf("%q: %+v", dir, got)
		}
	}

	t.Setenv("TRIM_DATA_ACCESSIBLE_PATHS", music+":"+live)
	if nested := browse(live, http.StatusOK); nested.Parent != "" {
		t.Fatalf("nested root: %+v", nested)
	}
	t.Setenv("TRIM_DATA_ACCESSIBLE_PATHS", "")
	start = browse("", http.StatusOK)
	check(start.Dirs)
	check(start.Authorized)
	browse(music, http.StatusForbidden)

	s.Packaged = false
	plain := browse(music, http.StatusOK)
	check(plain.Dirs, live, locked, link)
	if plain.Parent != base {
		t.Fatal(plain)
	}
	browse(other, http.StatusOK)
}
