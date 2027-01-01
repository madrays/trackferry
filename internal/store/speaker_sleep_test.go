package store

import (
	"database/sql"
	"path/filepath"
	"testing"
	"time"
)

func TestUpgradeFrom41AddsSpeakerSleep(t *testing.T) {
	ctx := t.Context()
	path := filepath.Join(t.TempDir(), "old.db")
	raw, err := sql.Open("sqlite", path)
	must(t, err)
	defer raw.Close()
	old := &Store{db: raw, rd: raw}
	_, err = raw.Exec("CREATE TABLE schema_migrations (version INTEGER PRIMARY KEY, name TEXT NOT NULL, applied_at TEXT NOT NULL)")
	must(t, err)
	migrations, err := loadMigrations()
	must(t, err)
	for _, m := range migrations {
		if m.version <= 41 {
			must(t, old.apply(ctx, m))
		}
	}
	// Prepare the actual v41 layout. Current SyncDevices also writes firmware (v43).
	_, err = raw.Exec(`INSERT INTO devices(device_id,name,first_seen_at,last_seen_at) VALUES('room','room',?,?)`, ts(time.Now()), ts(time.Now()))
	must(t, err)
	must(t, raw.Close())

	s, err := Open(ctx, path)
	must(t, err)
	defer s.Close()
	_, err = s.db.Exec(`INSERT INTO speaker_sleep(device_id,revision,state,deadline_ms,linked_ms)
		VALUES('room','plan','active',900000,1)`)
	must(t, err)
	plan, err := s.SpeakerSleep(ctx, "room")
	must(t, err)
	if plan.Revision != "plan" || plan.State != "active" || plan.DeadlineMS != 900000 || plan.LinkedMS != 1 {
		t.Fatal(plan)
	}
	run := TakeoverRun{DeviceID: "room", Kind: "push"}
	must(t, s.StartRun(ctx, &run))
	got, err := s.SpeakerSleep(ctx, "room")
	must(t, err)
	if got != plan {
		t.Fatal(got)
	}
}
