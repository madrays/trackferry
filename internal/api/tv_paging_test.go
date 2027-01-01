package api

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http/httptest"
	"runtime"
	"testing"
	"time"

	"trackferry/internal/library"
)

func TestTVFolderPagingCost(t *testing.T) {
	s, _, _ := listServer(t, 170005)
	for _, sort := range []string{"source", "title"} {
		for _, offset := range []int{0, 85000, 169500} {
			r := httptest.NewRequest("GET", fmt.Sprintf("/?sort=%s&track_from=%d", sort, offset), nil)
			r.SetPathValue("id", library.FolderID("files", "长/大目录"))
			r = r.WithContext(context.WithValue(r.Context(), tvDeviceKey{}, "paired"))
			w := httptest.NewRecorder()
			var before, after runtime.MemStats
			runtime.ReadMemStats(&before)
			start := time.Now()
			s.tvFolderDetail(w, r)
			elapsed := time.Since(start)
			runtime.ReadMemStats(&after)
			var page struct {
				Tracks []tvTrack
				From   int `json:"track_from"`
			}
			if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &page) != nil || len(page.Tracks) != 500 || page.From != offset {
				t.Fatal(w.Code, offset, page.From, len(page.Tracks))
			}
			t.Logf("%s %d: %v, %.2f MiB allocated, %d bytes", sort, offset, elapsed, float64(after.TotalAlloc-before.TotalAlloc)/(1<<20), w.Body.Len())
		}
	}
}
