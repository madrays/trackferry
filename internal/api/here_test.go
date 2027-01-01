package api

import (
	"errors"
	"net/http"
	"strings"
	"testing"

	"trackferry/internal/routing"
)

func TestHereTakesAnOnlineSongOnce(t *testing.T) {
	t.Parallel()
	var h here
	n := 0
	find := func() (*routing.Route, error) { n++; return routing.ForTest("歌", ""), nil }
	a, b := h.take("kuwo:1", find), h.take("kuwo:1", find)
	if n != 1 || a != b || a.rt.Label() != "歌" {
		t.Fatal(n)
	}
	h.drop("kuwo:1", a)
	if h.take("kuwo:1", find); n != 2 {
		t.Fatal(n)
	}
	bad := errors.New("x")
	for range 2 { // what failed is asked for again
		if x := h.take("kuwo:2", func() (*routing.Route, error) { n++; return nil, bad }); x.err != bad {
			t.Fatal(x.err)
		}
	}
	if n != 4 {
		t.Fatal(n)
	}
}

func TestSeekAsksForAPosition(t *testing.T) {
	t.Parallel()
	s, tok, _ := homeServer(t)
	for body, want := range map[string]string{`{"action":"seek"}`: "bad_position", `{"action":"seek","position":-1}`: "bad_position"} {
		if rec := call(s.Handler(), "POST", "/api/devices/d1/control", tok, body); rec.Code != http.StatusBadRequest || !strings.Contains(rec.Body.String(), want) {
			t.Fatal(body, rec.Code, rec.Body)
		}
	}
}
