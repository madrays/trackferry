package api

import (
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"sync/atomic"
	"testing"
	"time"

	"trackferry/internal/aimode"
	"trackferry/internal/store"
	"trackferry/internal/takeover"
	"trackferry/internal/xiaomi"
)

func TestHomeAssistantSayUsesModelAction(t *testing.T) {
	t.Parallel()
	for _, tc := range []struct {
		name, model, did, homeReply, minaReply string
		siid, want                             int
	}{
		{"OH2", "OH2", "9", `{"code":0,"result":{"code":0}}`, "", 5, 204},
		{"L05B", "L05B", "9", `{"code":0,"result":{"code":0}}`, "", 5, 204},
		{"L17A", "L17A", "9", `{"code":0,"result":{"code":0}}`, "", 7, 204},
		{"refused", "OH2", "9", `{"code":0,"result":{"code":-704040005}}`, `{"code":0}`, 5, 204},
		{"cloud refused", "OH2", "9", `{"code":-8}`, `{"code":0}`, 5, 204},
		{"both refused", "OH2", "9", `{"code":-8}`, `{"code":0,"data":{"code":-32768}}`, 5, 502},
		{"login failed", "OH2", "9", "", `{"code":0}`, 0, 204},
		{"unknown model", "unknown", "9", "", `{"code":0}`, 0, 204},
		{"no receipt", "OH2", "9", `{"code":0,"result":{"code":-704083036}}`, "", 5, 204},
		{"legacy without did", "L17A", "", "", `{"code":0}`, 0, 204},
		{"legacy refused", "L17A", "", "", `{"code":0,"data":{"code":-32768}}`, 0, 502},
		{"legacy no receipt", "L17A", "", "", `{"code":0,"data":{"code":3012}}`, 0, 204},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s, _, _, _, key := haServer(t)
			ctx := t.Context()
			if _, err := s.Store.SyncDevices(ctx, []store.DiscoveredDevice{{DeviceID: "d1", Name: "试音", Hardware: tc.model, MiotDID: tc.did}}, time.Now()); err != nil {
				t.Fatal(err)
			}
			calls := make(chan string, 12)
			fake := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path == "/remote/ubus" && r.FormValue("method") == "player_get_play_status" {
					// AI checks for an idle speaker before speaking.
					io.WriteString(w, `{"code":0,"data":{"info":"{\"status\":0}"}}`)
					return
				}
				calls <- r.URL.Path
				switch r.URL.Path {
				case "/pass/serviceLogin":
					if tc.name == "login failed" {
						io.WriteString(w, `{"code":70016}`)
						return
					}
					fmt.Fprintf(w, `{"code":0,"location":%q,"ssecurity":%q,"nonce":"1"}`, "http://"+r.Host+"/sts", base64.StdEncoding.EncodeToString([]byte("fake test key")))
				case "/sts":
					http.SetCookie(w, &http.Cookie{Name: "serviceToken", Value: "fake-home"})
				case "/miotspec/action":
					var want struct {
						Params struct {
							DID        string
							Siid, Aiid int
							In         []string
						}
					}
					if err := json.Unmarshal([]byte(r.FormValue("data")), &want); err != nil || want.Params.DID != tc.did || want.Params.Siid != tc.siid || want.Params.Aiid != 3 || !slices.Equal(want.Params.In, []string{"试音"}) {
						t.Errorf("MIoT action %+v, %v", want, err)
					}
					io.WriteString(w, tc.homeReply)
				case "/remote/ubus":
					if r.FormValue("method") != "text_to_speech" || r.FormValue("deviceId") != "d1" {
						t.Errorf("ubus form %v", r.Form)
					}
					// On affected speakers the old API can accept the call without making a sound.
					fmt.Fprint(w, tc.minaReply)
					if tc.minaReply == "" {
						fmt.Fprint(w, `{"code":0}`)
					}
				default:
					t.Errorf("unexpected call %s", r.URL.Path)
					http.NotFound(w, r)
				}
			}))
			defer fake.Close()
			cred := filepath.Join(t.TempDir(), "xiaomi.json")
			if err := os.WriteFile(cred, []byte(`{"user_id":"1","pass_token":"fake","service_token":"fake-mina","device_id":"x"}`), 0o600); err != nil {
				t.Fatal(err)
			}
			var err error
			s.Xiaomi, err = xiaomi.NewManager(xiaomi.NewClient(xiaomi.Endpoints{Account: fake.URL, Mina: fake.URL, Miot: fake.URL}), cred, nil, s.Log)
			if err != nil {
				t.Fatal(err)
			}
			s.Engine = takeover.New(s.Xiaomi, s.Store, s.Log, takeover.DefaultTiming)
			h := s.Handler()
			// Consecutive sentences should both be sent once, reusing the Mi Home login.
			for range 2 {
				if r := call(h, "POST", "/api/ha/speakers/d1/say", key, `{"text":"试音"}`); r.Code != tc.want {
					t.Errorf("HTTP %d, want %d: %s", r.Code, tc.want, r.Body)
				}
			}
			ai, err := aimode.New(filepath.Join(t.TempDir(), "ai.json"), s.Xiaomi, nil, s.Store.Device)
			if err != nil {
				t.Fatal(err)
			}
			if err := ai.Preview(ctx, "d1", aimode.Voice{Provider: aimode.Provider{Kind: "xiaoai"}}, "试音"); (err != nil) != (tc.want != 204) {
				t.Errorf("AI speech: %v, say expected HTTP %d", err, tc.want)
			}
			close(calls)
			var got []string
			for p := range calls {
				got = append(got, p)
			}
			var want []string
			if tc.name == "login failed" {
				want = append(want, "/pass/serviceLogin")
			} else if tc.siid != 0 {
				want = append(want, "/pass/serviceLogin", "/sts")
			}
			for range 3 {
				if tc.siid != 0 {
					want = append(want, "/miotspec/action")
				}
				if tc.minaReply != "" {
					want = append(want, "/remote/ubus")
				}
			}
			if !slices.Equal(got, want) {
				t.Errorf("sent %v, want %v", got, want)
			}
		})
	}
}

// Mi Home can take longer than five seconds to log in. A four-second reply from
// Mina is still within the original speaker timeout and must reach HA.
func TestHomeAssistantSaySlowLogin(t *testing.T) {
	t.Parallel()
	s, _, _, _, key := haServer(t)
	if _, err := s.Store.SyncDevices(t.Context(), []store.DiscoveredDevice{{DeviceID: "d1", Hardware: "L17A", MiotDID: "9"}}, time.Now()); err != nil {
		t.Fatal(err)
	}
	login := make(chan struct{})
	release := make(chan struct{})
	var calls atomic.Int32
	fake := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/pass/serviceLogin":
			close(login)
			<-release
			io.WriteString(w, `{"code":70016}`)
		case "/remote/ubus":
			select {
			case <-login:
			default:
				t.Error("no Mi Home login")
			}
			if r.FormValue("method") != "text_to_speech" || calls.Add(1) != 1 {
				t.Error("expected a single legacy speech request")
			}
			select {
			case <-time.After(4 * time.Second):
				io.WriteString(w, `{"code":0}`)
			case <-r.Context().Done():
				t.Error("speaker call was cancelled early")
			}
		default:
			t.Errorf("unexpected request %s", r.URL.Path)
			http.NotFound(w, r)
		}
	}))
	defer fake.Close()
	defer close(release)
	cred := filepath.Join(t.TempDir(), "xiaomi.json")
	b, err := json.Marshal(xiaomi.Session{UserID: "1", PassToken: "fake", ServiceToken: "fake", DeviceID: "x"})
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(cred, b, 0o600); err != nil {
		t.Fatal(err)
	}
	s.Xiaomi, err = xiaomi.NewManager(xiaomi.NewClient(xiaomi.Endpoints{Account: fake.URL, Mina: fake.URL, Miot: fake.URL}), cred, nil, s.Log)
	if err != nil {
		t.Fatal(err)
	}
	s.Engine = takeover.New(s.Xiaomi, s.Store, s.Log, takeover.DefaultTiming)
	r := call(s.Handler(), "POST", "/api/ha/speakers/d1/say", key, `{"text":"试音"}`)
	if r.Code != http.StatusNoContent || calls.Load() != 1 {
		t.Fatalf("HTTP %d: %s, legacy calls %d", r.Code, r.Body, calls.Load())
	}
}
