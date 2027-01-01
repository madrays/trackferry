package alarm

import (
	"context"
	"io"
	"net/http"
	"strings"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"
)

type calendarTransport func(*http.Request) string

func (f calendarTransport) RoundTrip(r *http.Request) (*http.Response, error) {
	return &http.Response{StatusCode: http.StatusOK, Body: io.NopCloser(strings.NewReader(f(r)))}, nil
}

func TestCalendarUnpublishedNextYear(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		cal := NewCalendar(t.TempDir())
		cal.Now = func() time.Time { return time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC) }
		cal.Sources = []string{"https://first.invalid/{year}", "https://second.invalid/{year}"}
		const empty = `{"year":2027,"days":[]}`
		const published = `{"year":2027,"days":[{"date":"2027-01-01","isOffDay":true}]}`
		var checks atomic.Int32
		cal.Client.Transport = calendarTransport(func(r *http.Request) string {
			if r.URL.Path == "/2026" {
				checks.Add(1)
				return fixture2026
			}
			if checks.Load() == 2 && r.URL.Host == "second.invalid" {
				return published
			}
			return empty
		})
		ctx, stop := context.WithCancel(t.Context())
		defer stop()
		go cal.Run(ctx, nil)
		time.Sleep(2 * time.Hour)
		synctest.Wait()
		if checks.Load() != 1 || cal.Status().Error != "" || !cal.HasYear(2026) || cal.HasYear(2027) {
			t.Fatal("empty future year triggered retry or was saved", checks.Load(), cal.Status())
		}
		time.Sleep(11 * time.Hour)
		synctest.Wait()
		if checks.Load() != 2 || !cal.HasYear(2027) {
			t.Fatal("missed published data at second source", checks.Load(), cal.Status())
		}
		time.Sleep(12 * time.Hour)
		synctest.Wait()
		if checks.Load() != 3 || cal.Status().Error != "" || !cal.HasYear(2027) || !NewCalendar(cal.dir).HasYear(2027) {
			t.Fatal("empty update replaced saved calendar", checks.Load(), cal.Status())
		}
	})
}

func TestCalendarRejectsInvalidYearOnRefresh(t *testing.T) {
	cal := NewCalendar("")
	cal.Now = func() time.Time { return time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC) }
	cal.Sources = []string{"https://test.invalid/{year}"}
	if err := cal.Load(2026, []byte(fixture2026)); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct{ current, next string }{
		{`{"year":2026,"days":[]}`, `{"year":2027,"days":[]}`},
		{fixture2026, `{"year":2028,"days":[]}`},
		{fixture2026, `{"year":2027}`},
		{fixture2026, `{"year":2027,"days":null}`},
	} {
		cal.Client.Transport = calendarTransport(func(r *http.Request) string {
			if r.URL.Path == "/2026" {
				return tc.current
			}
			return tc.next
		})
		if err := cal.Refresh(t.Context()); err == nil || cal.Status().Error == "" || !cal.HasYear(2026) || cal.HasYear(2027) {
			t.Fatal(tc, err, cal.Status())
		}
	}
}
