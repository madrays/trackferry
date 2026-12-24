package store

import (
	"context"
	"database/sql"
	"path/filepath"
	"testing"
	"time"
)

// 从没有播放会话的旧库升级：原来的登录不受影响，马上能建会话，退出时一起清掉。
func TestUpgradeAddsPlaySessions(t *testing.T) {
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "old.db")
	raw, err := sql.Open("sqlite", "file:"+path+"?_pragma=foreign_keys(ON)")
	if err != nil {
		t.Fatal(err)
	}
	raw.SetMaxOpenConns(1)
	old := &Store{db: raw, rd: raw}
	if _, err := raw.Exec(`CREATE TABLE schema_migrations (version INTEGER PRIMARY KEY, name TEXT NOT NULL, applied_at TEXT NOT NULL)`); err != nil {
		t.Fatal(err)
	}
	migs, err := loadMigrations()
	if err != nil {
		t.Fatal(err)
	}
	for _, m := range migs {
		if m.version < 34 {
			if err := old.apply(ctx, m); err != nil {
				t.Fatal(m.name, err)
			}
		}
	}
	if err := old.SetAdminCredential(ctx, AdminCredential{Hash: []byte("h"), Salt: []byte("s"), Iterations: 1}, false); err != nil {
		t.Fatal(err)
	}
	if err := old.CreateSession(ctx, "网页", time.Now().Add(time.Hour), "书房"); err != nil {
		t.Fatal(err)
	}
	if err := old.CreateClientDevice(ctx, ClientDevice{ID: "手机", UserID: 1, Name: "手机", Platform: "phone"}, []byte("x")); err != nil {
		t.Fatal(err)
	}
	raw.Close()

	s, err := Open(ctx, path)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	for i, o := range []PlayOwner{WebOwner(1, "网页"), AppOwner(1, "手机")} {
		if _, _, err := s.AddPlaySession(ctx, PlaySession{ID: string(rune('a' + i)), Owner: o, CreateKey: "k", UsedMS: 1, List: []byte("x")}); err != nil {
			t.Fatal(o, err)
		}
	}
	if err := s.DeleteSession(ctx, "网页"); err != nil {
		t.Fatal(err)
	}
	if ids, err := s.AllPlaySessionIDs(ctx); err != nil || len(ids) != 1 || ids[0] != "b" {
		t.Fatal(ids, err)
	}
	if err := s.ResetAdmin(ctx); err != nil {
		t.Fatal(err)
	}
	var left int
	if err := s.rd.QueryRow(`SELECT (SELECT count(*) FROM play_sessions) + (SELECT count(*) FROM play_session_lists)`).Scan(&left); err != nil || left != 0 {
		t.Fatal("重置管理员后还有剩的", left, err)
	}
}
