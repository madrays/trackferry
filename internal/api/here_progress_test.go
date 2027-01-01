package api

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/cache"
	"trackferry/internal/library"
	"trackferry/internal/online"
	"trackferry/internal/routing"
	"trackferry/internal/store"
	"trackferry/internal/stream"
	"trackferry/internal/takeover"
	"trackferry/internal/tv"
)

func TestLocalListeningNeedsPlayback(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		a, b := store.AppOwner(1, "a"), store.AppOwner(1, "b")
		s := &Server{}
		kept := make(chan *routing.Route, 8)
		s.Dispatcher = &takeover.Dispatcher{Keep: func(rt *routing.Route) { kept <- rt }}
		rt := routing.ForTest("实际播放的版本", "")
		s.here.loaded(localSong{a, "test:1"}, rt, nil, true)
		time.Sleep(time.Minute)
		progress := func(device store.PlayOwner, entry string, after, pos int, playing bool) {
			time.Sleep(time.Duration(after) * time.Second)
			s.localProgress(device, "test:1", entry, int64(pos)*1000, playing)
			synctest.Wait()
			if len(kept) != 0 {
				t.Fatalf("未听满就保存了，位置 %d", pos)
			}
		}
		// 预取、同一账号的另一台设备、从断点起播、跳过一段、等待和补报。
		progress(b, "1", 0, 0, true)
		progress(b, "1", 20, 20, true)
		progress(a, "1", 0, 60, true)
		progress(a, "1", 1, 100, true)
		progress(a, "1", 10, 100, true)
		progress(a, "1", 10, 110, true)
		progress(a, "1", 1, 111, false)
		progress(a, "1", 10, 121, true)
		progress(a, "1", 35, 156, true)
		// 很快换歌，又点回同一首。旧的进度不能接着算。
		s.localProgress(a, "test:2", "2", 0, true)
		progress(a, "3", 0, 0, true)
		progress(a, "3", 10, 10, true)
		progress(a, "3", 9, 19, true)
		time.Sleep(time.Second)
		s.localProgress(a, "test:1", "3", 20000, true)
		synctest.Wait()
		if len(kept) != 1 || <-kept != rt {
			t.Fatal("没有保留实际取到的版本")
		}
		progress(a, "3", 10, 30, true)
	})
}

// 用本地平台、真实 HTTP 取流、缓存文件和原有成员鉴权，只拨快服务端判断听歌时长的时钟。
type listeningTest struct {
	s        *Server
	web, app caller
	now      time.Time
	requests atomic.Int32
	kept     chan error
	audio    []byte
}

func listeningServer(t *testing.T, serve func(http.ResponseWriter, *http.Request) bool) *listeningTest {
	t.Helper()
	s, web, app := sessionServer(t)
	f := &listeningTest{s: s, web: web, app: app, now: time.Now(), kept: make(chan error, 8), audio: bytes.Repeat([]byte{1}, 128<<10)}
	copy(f.audio, "ID3")
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		f.requests.Add(1)
		if serve != nil && serve(w, r) {
			return
		}
		w.Header().Set("Content-Type", "audio/mpeg")
		http.ServeContent(w, r, "test.mp3", time.Time{}, bytes.NewReader(f.audio))
	}))
	t.Cleanup(up.Close)
	src := &recalledPreloadSource{name: "test", base: up.URL}
	svc := online.New(s.Log, up.Client(), src)
	svc.Recall = func(key string) (online.Saved, bool) {
		return online.Saved{Source: "test", ID: "1", Title: "晨雾", Artist: "甲"}, key == "test:1"
	}
	c, err := cache.Open(t.TempDir(), "", true, s.Log)
	if err != nil {
		t.Fatal(err)
	}
	s.Cache = c
	s.Library = library.New(t.TempDir(), s.Store, s.Log) // 空曲库
	s.Stream = stream.New("", t.TempDir())
	s.Router = &routing.Router{Library: s.Library, Online: svc, CachedKey: c.FindKey}
	s.Dispatcher = &takeover.Dispatcher{
		Open: func(rt *routing.Route, p online.Player) stream.Opener {
			return c.Opener(rt.Found(), p, svc.OpenerFor(rt.Found(), p))
		},
		Keep: func(rt *routing.Route) {
			f.kept <- c.Keep(t.Context(), rt.Found(), rt.Asked(), svc.Opener(rt.Found()), "")
		},
	}
	s.here.now = func() time.Time { return f.now }
	f.web.h = s.Handler()
	f.app.h = f.web.h
	return f
}

func (f *listeningTest) wait(t *testing.T, want error) {
	t.Helper()
	select {
	case err := <-f.kept:
		if !errors.Is(err, want) {
			t.Fatal(err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("没有发起保存")
	}
}

const onlineStreamPath = clientAPI + "/stream/online:test:1"

func (f *listeningTest) native(t *testing.T, play, pos int) bool {
	t.Helper()
	w, body := doJSONReq(t, f.app.h, "PUT", clientAPI+"/online/progress", obj{"play": play, "online": "test:1", "position_ms": pos * 1000}, nil, f.app.token)
	if w.Code != 200 {
		t.Fatal(w.Code, w.Body.String())
	}
	return body["done"] == true
}

func TestOnlineMemberProgressAndReplay(t *testing.T) {
	f := listeningServer(t, nil)
	get := func(headers map[string]string) *httptest.ResponseRecorder {
		return clientCall(f.app.h, "GET", onlineStreamPath, f.app.token, "", headers, "")
	}
	if w := get(nil); w.Code != 200 || !bytes.Equal(w.Body.Bytes(), f.audio) {
		t.Fatalf("成员取歌失败 %d", w.Code)
	}
	for i := 0; i <= 20; i += 5 {
		if done := f.native(t, 1, i); done != (i == 20) {
			t.Fatalf("听了 %d 秒时 done=%v", i, done)
		}
		f.now = f.now.Add(5 * time.Second)
	}
	f.wait(t, nil)
	if st := f.s.Cache.Status(); st.Songs != 1 || st.By["test"].Songs != 1 || st.Last == nil || !st.Last.OK {
		t.Fatal(st)
	}
	// 同一次播放的续传仍读原字节流。再次从头播放立即命中本地文件。
	if w := get(map[string]string{"Range": "bytes=5000-"}); w.Code != 206 || !bytes.Equal(w.Body.Bytes(), f.audio[5000:]) || f.requests.Load() != 3 {
		t.Fatalf("续传变了 %d，平台请求 %d", w.Code, f.requests.Load())
	}
	if w := get(nil); w.Code != 200 || !bytes.Equal(w.Body.Bytes(), f.audio) {
		t.Fatal("重播失败", w.Code)
	}
	f.native(t, 2, 0)
	f.now = f.now.Add(20 * time.Second)
	f.native(t, 2, 20)
	f.wait(t, nil)
	if f.requests.Load() != 3 {
		t.Fatal("再次播放或留存又问了平台", f.requests.Load())
	}
}

func TestHereSessionUsesPreloadedSong(t *testing.T) {
	f := listeningServer(t, nil)
	server, _ := f.s.Store.ServerID(t.Context())
	w := clientCall(f.web.h, "GET", "/api/here/audio?preload_online=test:1", "", "", map[string]string{
		"Cookie": f.web.ck.String(), "X-TrackFerry-Preload": server + ":1",
	}, "")
	if w.Code != 200 || !bytes.Equal(w.Body.Bytes(), f.audio) {
		t.Fatal("预取失败", w.Code)
	}
	f.now = f.now.Add(time.Minute)
	v := f.web.do("POST", "", obj{"key": "one", "source": obj{"type": "songs", "songs": []obj{{"online": "test:1", "title": "晨雾"}}}, "start": 0, "mode": "loop"}, 201)
	report := func(seq, pos int, paused bool) {
		f.web.do("POST", "/"+v.ID+"/ops", obj{"rev": v.Rev, "ops": []obj{{"op": "at", "slot": v.At, "round": v.Round, "seq": seq, "position_ms": pos * 1000, "paused": paused}}}, 200)
	}
	report(1, 0, false)
	f.now = f.now.Add(10 * time.Second)
	report(2, 10, false)
	report(1, 0, true) // 晚到的位置被会话丢掉，不能打断正在听的歌
	f.now = f.now.Add(10 * time.Second)
	report(3, 20, false)
	f.wait(t, nil)
	if f.s.Cache.Status().Songs != 1 || f.requests.Load() != 2 {
		t.Fatal("预取转为实际播放后未正确保存")
	}
}

func TestTVProgressAndMemberKeepOnce(t *testing.T) {
	f := listeningServer(t, nil)
	f.s.Remote = tv.NewRemote()
	asTV := func(r *http.Request) *http.Request {
		return r.WithContext(context.WithValue(r.Context(), tvDeviceKey{}, "car"))
	}
	w := httptest.NewRecorder()
	f.s.tvAudio(w, asTV(httptest.NewRequest("GET", tvAPI+"/audio?online=test:1", nil)))
	if w.Code != 200 || clientCall(f.app.h, "GET", onlineStreamPath, f.app.token, "", nil, "").Code != 200 {
		t.Fatal("取流失败")
	}
	sync := func(seq, pos int64) {
		body, _ := json.Marshal(tv.Heartbeat{Epoch: "first", Sequence: seq, Playback: tv.Playback{Current: tv.Ref{Online: "test:1"}, Entry: "car-1", Phase: "playing", Position: pos * 1000}})
		w := httptest.NewRecorder()
		f.s.tvSync(w, asTV(httptest.NewRequest("POST", tvAPI+"/sync", bytes.NewReader(body))))
		if w.Code != 200 {
			t.Fatal(w.Body.String())
		}
	}
	sync(1, 0)
	f.native(t, 1, 0)
	f.now = f.now.Add(10 * time.Second)
	sync(2, 10)
	sync(1, 90)
	f.native(t, 1, 10)
	f.now = f.now.Add(10 * time.Second)
	sync(3, 20)
	f.native(t, 1, 20)
	f.wait(t, nil)
	f.wait(t, nil)
	if f.requests.Load() != 3 || f.s.Cache.Status().Songs != 1 {
		t.Fatal("两个播放请求只能另存一次", f.requests.Load())
	}
}

func TestOnlineKeepOffAndProbes(t *testing.T) {
	f := listeningServer(t, nil)
	for i, tc := range []struct{ method, path, span string }{
		{"HEAD", onlineStreamPath, ""}, {"GET", onlineStreamPath, "bytes=0-1"}, {"GET", clientAPI + "/download/online:test:1", ""},
	} {
		w := clientCall(f.app.h, tc.method, tc.path, f.app.token, "", map[string]string{"Range": tc.span}, "")
		if w.Code != 200 && w.Code != 206 {
			t.Fatal(w.Code)
		}
		f.native(t, i+1, 0)
		f.now = f.now.Add(20 * time.Second)
		if f.native(t, i+1, 20) {
			t.Fatal("试探或下载被算作播放", tc)
		}
	}
	f.s.Cache.SetOn(false)
	clientCall(f.app.h, "GET", onlineStreamPath, f.app.token, "", nil, "")
	n := f.requests.Load()
	f.native(t, 4, 0)
	f.now = f.now.Add(20 * time.Second)
	f.native(t, 4, 20)
	f.wait(t, nil)
	if f.requests.Load() != n || f.s.Cache.Status().Songs != 0 {
		t.Fatal("关闭后仍发起下载")
	}
}

func TestOnlineKeepFailureDoesNotHoldPlayback(t *testing.T) {
	started, release := make(chan struct{}, 1), make(chan struct{})
	f := listeningServer(t, func(w http.ResponseWriter, r *http.Request) bool {
		if r.Header.Get("Range") != "" {
			return false
		}
		select {
		case <-release: // 下一次重播时平台已经恢复。
			return false
		default:
		}
		started <- struct{}{}
		<-release
		w.Header().Set("Content-Type", "audio/mpeg")
		fmt.Fprint(w, "ID3")
		return true
	})
	defer func() {
		select {
		case <-release:
		default:
			close(release)
		}
	}()
	get := func(offset string) {
		w := clientCall(f.app.h, "GET", onlineStreamPath, f.app.token, "", map[string]string{"Range": "bytes=" + offset + "-"}, "")
		if w.Code != 206 || !strings.HasPrefix(w.Header().Get("Content-Type"), "audio/") {
			t.Fatal("现有播放被打断", w.Code)
		}
	}
	get("0")
	f.native(t, 1, 0)
	f.now = f.now.Add(20 * time.Second)
	reported := make(chan bool, 1)
	go func() { reported <- f.native(t, 1, 20) }()
	select {
	case <-reported:
	case <-time.After(3 * time.Second):
		t.Fatal("进度接口在等下载")
	}
	select {
	case <-started:
	case <-time.After(3 * time.Second):
		t.Fatal("保存没开始")
	}
	get("4000")
	close(release)
	f.wait(t, cache.ErrTooSmall)
	if st := f.s.Cache.Status(); st.Songs != 0 || st.Last == nil || st.Last.OK || st.Last.Reason != cache.ErrTooSmall.Error() {
		t.Fatal("缺少最近一次失败原因", st.Last)
	}
	get("8000")
	get("0")
	f.native(t, 2, 0)
	f.now = f.now.Add(20 * time.Second)
	f.native(t, 2, 20)
	f.wait(t, nil)
	if st := f.s.Cache.Status(); st.Songs != 1 || st.Last == nil || !st.Last.OK {
		t.Fatal("重播同一首后没有重新保存", st.Last)
	}
}

func TestHereProgressKeepsTheReplacement(t *testing.T) {
	f := listeningServer(t, nil)
	// 原键失效，实际放的是 test:1。之后把原键恢复为别的版本，留存不能再按原键找一遍。
	r := httptest.NewRequest("GET", "/api/here/audio?online=gone:1&title=晨雾&artist=甲", nil)
	r.AddCookie(f.web.ck)
	w := httptest.NewRecorder()
	f.web.h.ServeHTTP(w, r)
	if w.Code != 200 || !bytes.Equal(w.Body.Bytes(), f.audio) {
		t.Fatal(w.Code, w.Body.Len())
	}
	f.s.Router.Online.Recall = func(key string) (online.Saved, bool) {
		return online.Saved{Source: "test", ID: "2", Title: "晨雾"}, key == "gone:1"
	}
	v := f.web.do("POST", "", obj{"key": "changed", "source": obj{"type": "songs", "songs": []obj{{"online": "gone:1", "title": "晨雾"}}}, "start": 0, "mode": "loop"}, 201)
	for i := 0; i <= 2; i++ {
		f.web.do("POST", "/"+v.ID+"/ops", obj{"rev": v.Rev, "ops": []obj{{"op": "at", "slot": v.At, "round": v.Round, "seq": i + 1, "position_ms": i * 10000}}}, 200)
		f.now = f.now.Add(10 * time.Second)
	}
	f.wait(t, nil)
	if f.s.Cache.FindKey("test:1") == nil || f.s.Cache.FindKey("test:2") != nil || f.requests.Load() != 2 {
		t.Fatal("没有留下实际放过的版本")
	}
}
