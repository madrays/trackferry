package api

import (
	"encoding/json"
	"fmt"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"trackferry/internal/stream"
	"trackferry/internal/tv"
)

func TestTVSnapshotAllowsLocalOriginalWithoutConverter(t *testing.T) {
	s, admin, dir := setupClientTestServer(t)
	s.Stream.MP3 = stream.NewMP3("", t.TempDir(), 0)
	if err := os.WriteFile(filepath.Join(dir, "sample.ape"), []byte("original"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := s.Library.Scan(t.Context()); err != nil {
		t.Fatal(err)
	}
	row, ok := s.Library.ByPath("sample.ape")
	if !ok || row.Format != "ape" {
		t.Fatal(row)
	}
	h := s.Handler()
	token := issueTestClientToken(t, h)
	refs := tv.Refs{{ID: row.ID}, {Online: "radio", Title: "节目"}, {ID: row.ID}}
	s.Remote.Sync("tv-demo-1", tv.Heartbeat{Epoch: "e", Sequence: 1, Playback: tv.Playback{
		Phase: "playing", Revision: "r", Entry: "third", Current: refs[2], Count: len(refs), Index: 2, Queue: refs,
	}})
	const path = "/outputs/tv-demo-1/snapshot"
	for route, w := range map[string]*httptest.ResponseRecorder{
		"client": clientCall(h, "GET", clientAPI+path, token, "", nil, ""),
		"web":    call(h, "GET", "/api/tv"+path, admin, ""),
		"page":   call(h, "GET", "/api/tv"+path+"?from=0", admin, ""),
	} {
		var snapshot struct {
			Playback tv.Playback
			Items    []struct {
				ID     int64
				Format string
			}
		}
		if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &snapshot) != nil || strings.Contains(w.Body.String(), `"path"`) ||
			snapshot.Playback.Index != 2 || len(snapshot.Items) != len(refs) || snapshot.Items[1].Format != "" ||
			snapshot.Items[0].Format != "ape" || snapshot.Items[2].Format != "ape" {
			t.Fatalf("%s snapshot %d %s", route, w.Code, w.Body)
		}
		song := snapshot.Items[snapshot.Playback.Index]
		play := fmt.Sprintf("%s/stream/%d?quality=original&originals=%s", clientAPI, song.ID, song.Format)
		if r := clientCall(h, "GET", play, token, "", nil, ""); r.Code != 200 || r.Body.String() != "original" {
			t.Fatalf("play %d %s", r.Code, r.Body)
		}
	}
}
