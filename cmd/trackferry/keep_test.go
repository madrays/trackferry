package main

import (
	"bytes"
	"encoding/json"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sync/atomic"
	"testing"

	"trackferry/internal/cache"
	"trackferry/internal/online"
	"trackferry/internal/routing"
	"trackferry/internal/subsonic"
	"trackferry/internal/takeover"
)

func TestKeepUsesCurrentServerPreferences(t *testing.T) {
	var original, converted atomic.Int32
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b := bytes.Repeat([]byte{1}, 128<<10)
		if r.URL.Query().Get("format") == "raw" {
			original.Add(1)
			copy(b, "fLaC")
			w.Header().Set("Content-Type", "audio/flac")
		} else {
			converted.Add(1)
			copy(b, "ID3")
			w.Header().Set("Content-Type", "audio/mpeg")
		}
		_, _ = w.Write(b)
	}))
	defer up.Close()
	log := slog.New(slog.DiscardHandler)
	sources := online.New(log, up.Client())
	path := filepath.Join(t.TempDir(), "servers.json")
	raw, err := json.Marshal([]subsonic.Server{{ID: "demo", Name: "示例", URL: up.URL, User: "demo"}})
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, raw, 0600); err != nil {
		t.Fatal(err)
	}
	servers, err := subsonic.Open(path, sources)
	if err != nil {
		t.Fatal(err)
	}
	kept, err := cache.Open(t.TempDir(), "", true, log)
	if err != nil {
		t.Fatal(err)
	}
	d := &takeover.Dispatcher{Log: log}
	configureSongKeeper(t.Context(), d, kept, sources, servers)
	src := subsonic.Prefix + "demo"
	route := func(id string) *routing.Route {
		return routing.FromOnline(&online.Found{
			Candidate: online.Candidate{Source: src, ID: id, Title: "示例" + id, Format: "flac"},
			Stream:    online.Stream{URL: up.URL + "/stream?id=" + id + "&format=mp3"},
		})
	}
	first, second := route("1"), route("2")
	d.Keep(first)
	if kept.Status().Last != nil || original.Load()+converted.Load() != 0 {
		t.Fatal("没有单独打开的来源不应保存")
	}
	if _, err := servers.SetKeep("demo", true); err != nil {
		t.Fatal(err)
	}
	d.Keep(first)
	d.Keep(first)
	if original.Load() != 1 || converted.Load() != 0 {
		t.Fatal("应只取一次原文件")
	}
	if _, err := servers.SetKeepMP3("demo", true); err != nil {
		t.Fatal(err)
	}
	d.Keep(second)
	if kept.Status().By[src].Songs != 2 || converted.Load() != 1 {
		t.Fatal("未按这台服务器的设置留存 MP3")
	}
	third := route("3")
	if _, err := servers.SetKeep("demo", false); err != nil {
		t.Fatal(err)
	}
	d.Keep(third)
	if _, err := servers.SetKeep("demo", true); err != nil {
		t.Fatal(err)
	}
	sources.SetEnabled(src, false)
	d.Keep(third)
	if err := servers.Delete("demo"); err != nil {
		t.Fatal(err)
	}
	d.Keep(third)
	if kept.Status().Songs != 2 || original.Load()+converted.Load() != 2 {
		t.Fatal("留存关闭或服务器移除后不应再取流")
	}
}
