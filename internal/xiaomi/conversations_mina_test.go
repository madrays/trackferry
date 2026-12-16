package xiaomi

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestConversationsM01UsesMinaNLPResult(t *testing.T) {
	nlp := func(id string, ts any, query, speak, domain string) string {
		v := map[string]any{
			"meta": map[string]any{"request_id": id, "timestamp": ts},
			"response": map[string]any{"answer": []any{map[string]any{
				"domain": domain, "action": "play",
				"content":   map[string]any{"to_speak": speak},
				"intention": map[string]any{"query": query},
			}}},
		}
		b, _ := json.Marshal(v)
		return string(b)
	}
	result := []any{
		map[string]any{"nlp": nlp("old", int64(1000), "播放晴天", "好的", "music")},
		map[string]any{"other": "ignored"},
		map[string]any{"nlp": nlp("new", "2000", "播放稻香", "为你播放", "music")},
	}
	info, _ := json.Marshal(map[string]any{"result": result})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/remote/ubus" || r.Method != http.MethodPost {
			http.Error(w, "bad request", 400)
			return
		}
		if err := r.ParseForm(); err != nil {
			t.Error(err)
			return
		}
		if r.PostForm.Get("deviceId") != "d1" || r.PostForm.Get("path") != "mibrain" || r.PostForm.Get("method") != "nlp_result_get" {
			t.Errorf("form = %v", r.PostForm)
		}
		raw, _ := json.Marshal(map[string]any{"code": 0, "data": map[string]any{"code": 0, "info": string(info)}})
		w.Write(raw)
	}))
	defer srv.Close()

	c := NewClient(Endpoints{Mina: srv.URL})
	recs, err := c.Conversations(context.Background(), Session{UserID: "u", ServiceToken: "t"}, "d1", "m01", 5)
	if err != nil {
		t.Fatal(err)
	}
	if len(recs) != 2 {
		t.Fatalf("records = %+v", recs)
	}
	if recs[0].RequestID != "new" || recs[0].Time != 2000 || recs[0].Query != "播放稻香" || recs[0].Answer != "为你播放" {
		t.Fatalf("newest record = %+v", recs[0])
	}
	if len(recs[0].AnswerTypes) != 2 || recs[0].AnswerTypes[0] != "AUDIO" || recs[0].AnswerTypes[1] != "TTS" {
		t.Fatalf("answer types = %v", recs[0].AnswerTypes)
	}
	recs, err = c.Conversations(context.Background(), Session{UserID: "u", ServiceToken: "t"}, "d1", "M01", 1)
	if err != nil || len(recs) != 1 || recs[0].RequestID != "new" {
		t.Fatalf("limited records = %+v, err = %v", recs, err)
	}
}

func TestConversationsM01EmptyDeviceReply(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Write([]byte(`{"code":0,"data":{"code":-1}}`))
	}))
	defer srv.Close()
	c := NewClient(Endpoints{Mina: srv.URL})
	recs, err := c.Conversations(context.Background(), Session{UserID: "u", ServiceToken: "t"}, "d1", "M01", 5)
	if err != nil || len(recs) != 0 {
		t.Fatalf("records = %+v, err = %v", recs, err)
	}
}
