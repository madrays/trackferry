package api

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net/http/httptest"
	"strings"
	"testing"

	"trackferry/internal/acquire"
)

func TestTVAcquireShowsScanSettingAndResultWithoutPaths(t *testing.T) {
	t.Parallel()
	const message = "已存好，示例曲库还没扫到"
	for _, scan := range []bool{true, false} {
		v := tvAcquireOf(acquire.Overview{
			Settings: acquire.Settings{AutoScan: scan, AutoPlaylist: true},
			Status:   acquire.DirInfo{Dir: "demo-dir", Ready: true},
			Tasks: []acquire.Task{
				{Status: acquire.StatusFailed, Message: message, SavedPath: "demo.flac"},
				{Status: acquire.StatusFailed, TrackID: 9, Message: "已入库，歌单未同步"},
			},
		}, true)
		if !v.Ready || !v.AutoPlaylist || len(v.Tasks) != 2 || v.Tasks[0].Message != message || v.Tasks[1].TrackID != 9 {
			t.Fatalf("扫描设置不影响转存权限和任务结果：%+v", v)
		}
		b, err := json.Marshal(v)
		if err != nil || !bytes.Contains(b, fmt.Appendf(nil, `"auto_scan":%t`, scan)) || bytes.Contains(b, []byte("demo")) || bytes.Contains(b, []byte("saved_path")) {
			t.Fatalf("电视需要区分关闭和缺字段，不应收到路径：%s, %v", b, err)
		}
	}
}

func TestTVAcquireAcceptsLongMetadata(t *testing.T) {
	t.Parallel()
	var data struct {
		Songs []acquire.SongReq `json:"songs"`
	}
	for i := 0; i < 50; i++ {
		data.Songs = append(data.Songs, acquire.SongReq{Key: fmt.Sprint("demo:", i), Title: strings.Repeat("虚构歌名", 10), Artist: strings.Repeat("测试歌手", 5), Album: strings.Repeat("测试专辑", 10)})
	}

	server := &Server{Acquire: &acquire.Service{Dir: t.TempDir()}}
	post := func(want int, code string) {
		t.Helper()
		b, err := json.Marshal(data)
		if err != nil {
			t.Fatal(err)
		}
		w := httptest.NewRecorder()
		req := httptest.NewRequest("POST", "/api/tv/v1/acquire/tasks", bytes.NewReader(b))
		server.tvAcquireEnqueue(w, req)
		if w.Code != want || !strings.Contains(w.Body.String(), code) {
			t.Fatalf("%d items, %d bytes => %d %s", len(data.Songs), len(b), w.Code, w.Body.String())
		}
	}
	// 50 首应到达服务层，由未配置转存的假服务拒绝。只放宽转存接口，数量和字节上限都要生效。
	post(409, "acquire_unavailable")
	data.Songs = append(data.Songs, data.Songs[0])
	post(400, "bad_songs")
	data.Songs = data.Songs[:1]
	data.Songs[0].Title = strings.Repeat("x", maxAcquireBytes)
	post(413, "too_large")
}
