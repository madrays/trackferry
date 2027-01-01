package api

import (
	"encoding/json"
	"net/http"
	"slices"
	"testing"

	"trackferry/internal/intent"
	"trackferry/internal/library"
	"trackferry/internal/routing"
)

func TestNonMusicSettings(t *testing.T) {
	s, admin, member, _ := setupTransferAPIServer(t)
	t.Cleanup(intent.NewNonMusicWords(nil, nil).Apply)
	h := s.Handler()
	const path = "/api/intent/non-music"
	check := func(method, token, body string, off, custom []string) {
		t.Helper()
		res := call(h, method, path, token, body)
		var got intent.NonMusicWords
		if res.Code != 200 || json.Unmarshal(res.Body.Bytes(), &got) != nil || got.Max != 200 ||
			!slices.Contains(got.Builtin, "故事") || got.Custom == nil || got.Off == nil ||
			!slices.Equal(got.Off, off) || !slices.Equal(got.Custom, custom) {
			t.Fatalf("%s: %d %s", method, res.Code, res.Body)
		}
	}
	check("GET", member, "", nil, nil)
	if got := call(h, "PUT", path, member, `{"words":[],"off":["故事"]}`); got.Code != http.StatusForbidden {
		t.Fatal(got.Code, got.Body)
	}
	check("PUT", admin, `{"words":["小熊","小熊"],"off":["相声","故事","未知","故事"]}`, []string{"故事", "相声"}, []string{"小熊"})
	check("PUT", admin, `{"words":["小鹿"]}`, []string{"故事", "相声"}, []string{"小鹿"})
	check("PUT", admin, `{"words":["小鹿","相声"]}`, []string{"故事"}, []string{"小鹿"})
	check("GET", member, "", []string{"故事"}, []string{"小鹿"})
	assertApplied := func() {
		t.Helper()
		for q, word := range map[string]string{"我想听故事": "", "播放睡前故事": "睡前", "播放小鹿": "小鹿", "播放相声": "相声"} {
			res := call(h, "POST", "/api/intent", member, `{"text":"`+q+`"}`)
			var got intent.Reading
			if res.Code != 200 || json.Unmarshal(res.Body.Bytes(), &got) != nil || got.Word != word || got.Music() != (word == "") {
				t.Fatalf("%s: %d %s", q, res.Code, res.Body)
			}
		}
	}
	assertApplied()
	intent.NewNonMusicWords(nil, nil).Apply()
	LoadNonMusicWords(t.Context(), s.Store)
	assertApplied()
	check("PUT", admin, `{"words":["故事","小鹿"],"off":["故事"]}`, nil, []string{"小鹿"})
	if got := intent.Explain("播放故事"); got.Word != "故事" {
		t.Fatal(got)
	}
}

func TestNonMusicBackup(t *testing.T) {
	s, _, st := newOpsTestServer(t)
	s.Library = library.New(t.TempDir(), st, s.Log)
	s.Router = &routing.Router{Library: s.Library}
	h := s.Handler()
	t.Cleanup(intent.NewNonMusicWords(nil, nil).Apply)
	request := func(method, path, body string) string {
		t.Helper()
		res := doAuthReq(h, method, path, []byte(body))
		if res.Code != http.StatusOK {
			t.Fatal(res.Code, res.Body)
		}
		return res.Body.String()
	}
	const path = "/api/intent/non-music"
	request("PUT", path, `{"words":["小鹿"],"off":["故事"]}`)
	backup := request("GET", "/api/config/export", "")
	request("PUT", path, `{"words":[],"off":[]}`)
	request("POST", "/api/config/import?dry_run=1", backup)
	if intent.Spoken("我想听故事").Music() || !intent.Spoken("我想听小鹿").Music() {
		t.Fatal("preview changed settings")
	}
	request("POST", "/api/config/import", backup)
	if !intent.Spoken("我想听故事").Music() || intent.Spoken("我想听小鹿").Music() {
		t.Fatal("restore did not update recognizer")
	}
	intent.NewNonMusicWords(nil, nil).Apply()
	LoadNonMusicWords(t.Context(), st)
	if !intent.Spoken("我想听故事").Music() || intent.Spoken("我想听小鹿").Music() {
		t.Fatal("restored settings lost on restart")
	}
}
