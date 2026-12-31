package library

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"sync/atomic"
	"syscall"
	"testing"
	"testing/synctest"
	"time"

	"trackferry/internal/feiniu"
)

func TestFeiniuPartialSyncBackoff(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		l, _ := newLib(t, map[string][]byte{"local.flac": flac("本地", "乙", 90)})
		if err := l.st.SetSetting(ctx, SettingOrder, "files,feiniu"); err != nil {
			t.Fatal(err)
		}
		f := &pagedFeiniuRemote{songs: makeSongs(1)}
		l.Servers = []Server{Feiniu{f}}
		var round atomic.Int32
		f.beforePage = func(desc bool, page, size int) error {
			if size == feiniuPageSize {
				round.Add(1)
			}
			switch round.Load() {
			case 1, 2, 4:
				return &feiniu.HTTPError{Status: http.StatusGatewayTimeout}
			case 6:
				return feiniu.ErrAuth
			}
			return nil
		}
		check := func(wait time.Duration, want int32) {
			t.Helper()
			time.Sleep(wait)
			synctest.Wait()
			if got := round.Load(); got != want {
				t.Fatalf("after %v: round %d, want %d", wait, got, want)
			}
		}
		go l.Run(ctx)
		check(0, 1)
		last := l.Status().Last
		if l.Size() != 1 || last.Error != "" || len(last.Parts) != 1 || last.Parts[0].Error == "" {
			t.Fatalf("partial scan lost the folder or the server failure: %+v", last)
		}
		saved, err := l.st.LastScan(ctx)
		var stored Report
		if err != nil || json.Unmarshal([]byte(saved), &stored) != nil || len(stored.Parts) != 1 || stored.Parts[0].Error != last.Parts[0].Error {
			t.Fatal("the failed source must stay in the persisted report")
		}
		check(59*time.Second, 1)
		check(time.Second, 2)
		check(time.Minute, 2)
		check(time.Minute, 3)
		if l.Size() != 2 || l.Status().Last.Parts[0].Error != "" {
			t.Fatal("recovery did not clear the failure")
		}
		check(5*time.Minute, 3)
		if !l.Rescan() {
			t.Fatal("manual scan refused")
		}
		check(0, 4)
		check(time.Minute, 5) // 成功后从第一档重新计时
		if err := l.SetEvery(ctx, 5); err != nil {
			t.Fatal(err)
		}
		check(0, 5)
		check(5*time.Minute, 6)
		check(4*time.Minute, 6) // 登录过期不提前重扫
		check(time.Minute, 7)
	})
}

func TestFeiniuManualSyncAndDisable(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		l, _ := newLib(t, nil)
		f := &pagedFeiniuRemote{songs: makeSongs(1)}
		l.Servers = []Server{Feiniu{f}}
		var calls atomic.Int32
		f.beforePage = func(bool, int, int) error {
			calls.Add(1)
			return fakeTimeoutError{}
		}
		setEvery := func(m int) {
			t.Helper()
			if err := l.SetEvery(ctx, m); err != nil {
				t.Fatal(err)
			}
			synctest.Wait()
		}
		check := func(d time.Duration, want int32) {
			t.Helper()
			time.Sleep(d)
			synctest.Wait()
			if got := calls.Load(); got != want {
				t.Fatalf("after %v: calls %d, want %d", d, got, want)
			}
		}
		setEvery(0)
		go l.Run(ctx)
		check(0, 2)
		check(10*time.Minute, 2)
		if !l.Rescan() {
			t.Fatal("manual scan refused")
		}
		check(0, 4)
		setEvery(5)
		check(time.Minute, 4) // 恢复自动同步不能唤醒手动期间的重试
		check(4*time.Minute, 6)
		setEvery(0)
		check(6*time.Minute, 6)
	})
}

func TestFeiniuPermanentFailureAndSourceChange(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		l, _ := newLib(t, nil)
		f := &pagedFeiniuRemote{songs: makeSongs(1)}
		l.Servers = []Server{Feiniu{f}}
		var calls atomic.Int32
		f.beforePage = func(bool, int, int) error {
			if calls.Add(1) == 1 {
				return feiniu.ErrCert
			}
			return fakeTimeoutError{}
		}
		go l.Run(ctx)
		synctest.Wait()
		time.Sleep(3 * time.Minute)
		synctest.Wait()
		if calls.Load() != 1 {
			t.Fatal("certificate failure scheduled a retry")
		}
		l.Rescan()
		synctest.Wait()
		if err := l.SetFeiniu(ctx, false); err != nil {
			t.Fatal(err)
		}
		synctest.Wait()
		off := l.Status().Last
		time.Sleep(3 * time.Minute)
		synctest.Wait()
		if off.Source != "off" || l.Status().Last != off || calls.Load() != 3 {
			t.Fatal("stale retry after switching the source off")
		}
	})
}

func TestFeiniuStartingWithService(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		l, _ := newLib(t, nil)
		f := &pagedFeiniuRemote{songs: makeSongs(1)}
		l.Servers = []Server{Feiniu{f}}
		f.beforePage = func(bool, int, int) error {
			if len(f.ascSizes) == 1 {
				return &net.OpError{Op: "dial", Err: syscall.ECONNREFUSED}
			}
			return nil
		}
		go l.Run(ctx)
		synctest.Wait()
		if l.Status().Last.Error == "" {
			t.Fatal("connection refusal must stop this scan")
		}
		time.Sleep(time.Minute)
		synctest.Wait()
		if l.Size() != 1 || l.Status().Last.Error != "" {
			t.Fatal("did not recover when the server started later")
		}
	})
}

func TestFeiniuHTTPFailureBackoff(t *testing.T) {
	for _, status := range []int{500, 502, 503, 504} {
		t.Run(fmt.Sprint(status), func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				ctx := t.Context()
				l, _ := newLib(t, nil)
				f := &pagedFeiniuRemote{songs: makeSongs(3), maxSize: 2}
				l.Servers = []Server{Feiniu{f}}
				failure := &feiniu.HTTPError{Status: status}
				f.beforePage = func(desc bool, page, size int) error {
					if page == 2 {
						return fmt.Errorf("page 2: %w", failure)
					}
					return nil
				}
				if retry, err := l.guarded(ctx); !retry || !errors.Is(err, failure) || l.Size() != 2 {
					t.Fatalf("full failure: retry=%t err=%v tracks=%d", retry, err, l.Size())
				}
				timeout := status == http.StatusGatewayTimeout
				if !timeout && len(f.ascSizes) != 2 {
					t.Fatalf("server failure retried the same page: %v", f.ascSizes)
				}
				if err := l.st.SetSetting(ctx, SettingOrder, "feiniu,files"); err != nil {
					t.Fatal(err)
				}
				retry, err := l.guarded(ctx)
				parts := l.Status().Last.Parts
				if retry != timeout || err != nil || len(parts) != 1 || parts[0].Error == "" {
					t.Fatalf("partial failure: retry=%t err=%v", retry, err)
				}
			})
		})
	}
}

type startingFeiniu struct {
	*pagedFeiniuRemote
	ready atomic.Bool
}

func (f *startingFeiniu) Ready() bool { return f.ready.Load() }

func TestFeiniuStartupLoginRecovery(t *testing.T) {
	for _, tc := range []struct {
		name        string
		failure     error
		manual, off bool
		resume      bool
	}{
		{name: "recovered", failure: feiniu.ErrAuth, resume: true},
		{name: "manual only", failure: feiniu.ErrAuth, manual: true},
		{name: "source off", failure: feiniu.ErrAuth, off: true},
		{name: "certificate", failure: feiniu.ErrCert},
		{name: "forbidden", failure: &feiniu.HTTPError{Status: http.StatusForbidden}},
		{name: "gate", failure: feiniu.ErrGate},
		{name: "canceled", failure: context.Canceled},
	} {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				ctx, cancel := context.WithCancel(t.Context())
				defer cancel()
				l, _ := newLib(t, nil)
				f := &startingFeiniu{pagedFeiniuRemote: &pagedFeiniuRemote{songs: makeSongs(1)}}
				l.Servers = []Server{Feiniu{f}}
				f.ready.Store(true)
				f.beforePage = func(bool, int, int) error {
					if len(f.ascSizes) == 1 {
						f.ready.Store(false)
						return tc.failure
					}
					return nil
				}
				go l.Run(ctx)
				synctest.Wait()
				time.Sleep(3 * time.Minute)
				synctest.Wait()
				if len(f.ascSizes) != 1 || l.Status().Last.Error == "" {
					t.Fatal("scanned again before the login recovered")
				}
				if tc.manual {
					if err := l.SetEvery(ctx, 0); err != nil {
						t.Fatal(err)
					}
					synctest.Wait()
				}
				if tc.off {
					if err := l.SetFeiniu(ctx, false); err != nil {
						t.Fatal(err)
					}
					synctest.Wait()
				}
				before := l.Status().Last
				f.ready.Store(true) // 已有登录探测成功
				time.Sleep(time.Minute)
				synctest.Wait()
				after := l.Status().Last
				if tc.resume {
					if len(f.ascSizes) != 2 || l.Size() != 1 || after.Error != "" {
						t.Fatalf("after recovery: calls=%d tracks=%d", len(f.ascSizes), l.Size())
					}
				} else if after != before || len(f.ascSizes) != 1 {
					t.Fatal("unexpected recovery scan")
				}
				if tc.manual {
					if err := l.SetEvery(ctx, 15); err != nil {
						t.Fatal(err)
					}
					synctest.Wait()
				}
				time.Sleep(3 * time.Minute)
				synctest.Wait()
				if l.Status().Last != after {
					t.Fatal("recovery scheduled another scan")
				}
			})
		})
	}
}

func TestSyncFailureReasons(t *testing.T) {
	ctx := t.Context()
	l, _ := newLib(t, nil)
	if err := l.st.SetSetting(ctx, SettingOrder, "feiniu,files"); err != nil {
		t.Fatal(err)
	}
	f := &fakeRemote{linked: true}
	l.Servers = []Server{Feiniu{f}}
	reasons := map[string]bool{}
	for _, failure := range []error{fakeTimeoutError{}, feiniu.ErrAuth, feiniu.ErrCert, syscall.ECONNREFUSED, errors.New("other")} {
		var log bytes.Buffer
		l.log = slog.New(slog.NewJSONHandler(&log, nil))
		f.err = fmt.Errorf("private-detail: %w", failure)
		if err := l.Scan(ctx); err != nil || bytes.Contains(log.Bytes(), []byte("private-detail")) {
			t.Fatalf("failed to isolate a source error or exposed its details: %v", err)
		}
		d := json.NewDecoder(&log)
		for d.More() {
			var event map[string]any
			if err := d.Decode(&event); err != nil {
				t.Fatal(err)
			}
			if reason, ok := event["原因"].(string); ok && reason != "" {
				reasons[reason] = true
			}
		}
	}
	if len(reasons) != 5 {
		t.Fatalf("indistinguishable failure categories: %v", reasons)
	}
}

func TestOtherServerFullFailure(t *testing.T) {
	l, _ := newLib(t, nil)
	srv := &failingServer{fakeServer: fakeServer{linked: true}, err: errors.New("still starting")}
	l.Servers = []Server{srv}
	ctx := t.Context()
	if err := l.st.SetSetting(ctx, SettingOrder, KindNavidrome); err != nil {
		t.Fatal(err)
	}
	if retry, err := l.guarded(ctx); !errors.Is(err, srv.err) || !retry {
		t.Fatalf("lost full scan recovery: %v retry=%t", err, retry)
	}
	srv.err = context.Canceled
	if retry, err := l.guarded(ctx); !errors.Is(err, context.Canceled) || retry {
		t.Fatalf("retried cancellation: %v retry=%t", err, retry)
	}
}
