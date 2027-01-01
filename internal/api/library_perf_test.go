//go:build perf

package api

import (
	"bytes"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"testing"
	"time"

	"trackferry/internal/feiniu"
	"trackferry/internal/lists"
	"trackferry/internal/online"
	"trackferry/internal/sessions"
	"trackferry/internal/store"
	"trackferry/internal/tv"
	"trackferry/internal/webui"
)

// 由 scripts/library-perf.py 启动。每一轮都用空库，复用客户端测试的本地封面和两首歌。
func TestLibraryPerf(t *testing.T) {
	n, err := strconv.Atoi(os.Getenv("TF_PERF_SIZE"))
	if err != nil || n < 1000 {
		t.Fatal("请用 scripts/library-perf.py 指定曲库规模")
	}
	must := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	ctx := t.Context()
	s, admin, root := setupClientTestServer(t)
	s.Router.Online = online.New(s.Log, &http.Client{Transport: noNet{}})
	s.Sessions = sessions.New(s.Store, s.Library, s.Log)
	defer s.Sessions.Close()
	s.TV = tv.NewPairer(strings.Repeat("ab", 32), "测试", s.Store)
	tvToken := strings.Repeat("cd", 32)
	hash := sha256.Sum256([]byte(tvToken))
	_, err = s.Store.AddTV(ctx, "demo", "TV", "2026", hash[:])
	must(err)
	s.Web = webui.Handler()
	s.Feiniu = &feiniu.Manager{} // 仅注册本地封面路由
	h := s.Handler()
	app := issueTestClientToken(t, h)
	// 音频探针只用三首短方波。其余只生成元数据，按专辑分目录。
	cover, _ := s.Library.Track(1)
	var rows []store.TrackRow
	for i := 3; i <= n; i++ {
		album := (i - 3) / 12
		artist := fmt.Sprintf("林舟%04d", album/10)
		title := fmt.Sprintf("%s%06d", []string{"潮声", "飞鸟", "海岸", "夜雨", "初雪", "夏日", "远山", "秋风"}[i%8], i)
		row := store.TrackRow{
			Path:  fmt.Sprintf("%s/唱片%d/%s.wav", artist, album, title),
			Title: title, Artist: artist, Album: fmt.Sprintf("唱片%d", album),
			AddedMS: int64(i), TrackNo: (i-3)%12 + 1, Tagged: true, Format: "wav",
			Cover: cover.Cover, Favorite: i%50 == 0, DurationMS: 200000, Size: 3200044,
		}
		if album%4 != 0 {
			row.AlbumID = fmt.Sprint(album)
		}
		if i > n-3 {
			wav := perfWAV(i)
			row.DurationMS, row.Size = 15000, int64(len(wav))
			file := filepath.Join(root, row.Path)
			must(os.MkdirAll(filepath.Dir(file), 0700))
			must(os.WriteFile(file, wav, 0600))
		}
		rows = append(rows, row)
		if len(rows) == 1000 || i == n {
			must(s.Store.SaveTracks(ctx, 1, rows, nil))
			rows = rows[:0]
		}
	}
	results := map[string]float64{}
	measure := func(name string, f func()) {
		var a, b runtime.MemStats
		runtime.ReadMemStats(&a)
		start := time.Now()
		f()
		results[name] = time.Since(start).Seconds() * 1000
		runtime.ReadMemStats(&b)
		results[name+".MiB"] = float64(b.TotalAlloc-a.TotalAlloc) / (1 << 20)
	}
	runtime.GC()
	measure("load", func() { must(s.Library.Load(ctx)) })
	if s.Library.Size() != n {
		t.Fatal(s.Library.Size())
	}
	pl, err := s.Lists.CreateLocal(ctx, "试音")
	must(err)
	var songs []lists.Song
	for i := range 500 {
		songs = append(songs, lists.Song{Track: int64(n - i)})
	}
	count, err := s.Lists.Add(ctx, pl.ID, songs)
	must(err)
	if count != len(songs) {
		t.Fatal(count)
	}
	get := func(path, token string) []byte {
		t.Helper()
		rec := call(h, "GET", path, token, "")
		if rec.Code != 200 {
			t.Fatalf("%s: %d %.250s", path, rec.Code, rec.Body.String())
		}
		return rec.Body.Bytes()
	}
	for _, route := range []string{
		"", "/shelf", "/shelf?seed=123", "/tracks", "/tracks?page=20", "/tracks?sort=name",
		"/artists", "/artists?page=2", "/artist?name=林舟0000", "/albums", "/albums/1",
		"/folders/tree", "/folders/root", "/playlists", "/playlists/" + pl.ID, "/favorites",
		"/search?q=海", "/search?q=海岸000010", "/search?q=不存在的歌",
	} {
		measure("web"+route, func() { get("/api/library"+route, admin) })
	}
	for _, path := range []string{"/shelf", "/tracks", "/playlists", "/search?q=海"} {
		measure("tv"+path, func() { get(tvAPI+path, tvToken) })
	}
	for _, path := range []string{"/search?q=海", "/folders/tree", "/playlists/" + pl.ID, "/stream/" + strconv.Itoa(n)} {
		measure("app"+path, func() { get(clientAPI+path, app) })
	}
	// 只计处理器，解析游标、写给原生端回放的时间另算。
	pages := filepath.Join(t.TempDir(), "pages")
	file, err := os.Create(pages)
	must(err)
	var page struct {
		Next    int64  `json:"next_cursor"`
		Version int64  `json:"version"`
		Tag     string `json:"catalog_tag"`
	}
	var tag string
	for {
		var raw []byte
		measure("sync.page", func() {
			raw = get(fmt.Sprintf("%s/library/sync?limit=500&cursor=%d", clientAPI, page.Next), app)
		})
		for _, suffix := range []string{"", ".MiB"} {
			results["sync.full"+suffix] += results["sync.page"+suffix]
		}
		var compact bytes.Buffer
		must(json.Compact(&compact, raw))
		_, err := compact.WriteTo(file)
		must(err)
		_, err = file.WriteString("\n")
		must(err)
		must(json.Unmarshal(raw, &page))
		if page.Tag != "" {
			tag = page.Tag
		}
		if page.Next == 0 {
			break
		}
	}
	must(file.Close())
	measure("sync.unchanged", func() {
		get(fmt.Sprintf("%s/library/sync?since=%d&catalog=%s", clientAPI, page.Version, tag), app)
	})
	runtime.GC()
	var mem runtime.MemStats
	runtime.ReadMemStats(&mem)
	results["go.live.MiB"] = float64(mem.HeapAlloc) / (1 << 20)
	data, err := json.Marshal(results)
	must(err)
	fmt.Println("PERF", string(data))
	run := func(cmd *exec.Cmd) {
		cmd.Stdout, cmd.Stderr = os.Stdout, os.Stderr
		must(cmd.Run())
	}
	if os.Getenv("TF_PERF_WEB") != "" {
		// 接口已经用过延迟建立的索引。网页从新快照开始。
		must(s.Library.Load(ctx))
		runtime.GC()
		server := httptest.NewServer(h)
		defer server.Close()
		cmd := exec.CommandContext(ctx, "node", "../../scripts/library-perf.mjs", server.URL, pl.ID)
		cookie := rand.Text()
		must(s.Store.CreateSessionForUser(ctx, 1, cookie, time.Now().Add(time.Hour), "测试"))
		_, err = s.Store.SetSessionExperienceMode(ctx, 1, cookie, store.LocalPlayer)
		must(err)
		cmd.Stdin = strings.NewReader(sessionCookie + "=" + cookie)
		run(cmd)
	}
	if os.Getenv("TF_PERF_CLIENTS") != "" {
		for _, route := range []string{"/shelf", "/playlists?source=all", "/tracks", "/search?q=海", "/folders/root"} {
			name, _, _ := strings.Cut(route, "?")
			file := filepath.Join(filepath.Dir(pages), "tv-"+filepath.Base(name)+".json")
			must(os.WriteFile(file, get(tvAPI+route, tvToken), 0600))
		}
	}
	if lib := os.Getenv("TF_PERF_CORE"); lib != "" {
		run(exec.CommandContext(ctx, "python3", "../../scripts/library-perf.py", "--replay", pages, lib))
	}
}

func perfWAV(id int) []byte {
	const size = 8000 * 2 * 15
	data := make([]byte, 44+size)
	copy(data, "RIFF    WAVEfmt ")
	binary.LittleEndian.PutUint32(data[4:], size+36)
	copy(data[16:], []byte{16, 0, 0, 0, 1, 0, 1, 0, 64, 31, 0, 0, 128, 62, 0, 0, 2, 0, 16, 0})
	copy(data[36:], "data")
	binary.LittleEndian.PutUint32(data[40:], size)
	for i := range size / 2 {
		value := int16(1024)
		if i/(10+id%3)%2 == 0 {
			value = -value
		}
		binary.LittleEndian.PutUint16(data[44+2*i:], uint16(value))
	}
	return data
}
