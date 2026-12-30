package store

import (
	"database/sql"
	"path/filepath"
	"testing"
	"time"
)

func TestCueRetryUpgradePreservesRejectionsAndReport(t *testing.T) {
	ctx := t.Context()
	path := filepath.Join(t.TempDir(), "old.db")
	raw, err := sql.Open("sqlite", path)
	must(t, err)
	defer raw.Close()
	old := &Store{db: raw, rd: raw}
	_, err = raw.Exec(`CREATE TABLE schema_migrations (version INTEGER PRIMARY KEY, name TEXT NOT NULL, applied_at TEXT NOT NULL)`)
	must(t, err)
	migrations, err := loadMigrations()
	must(t, err)
	for _, m := range migrations {
		if m.version < 40 {
			must(t, old.apply(ctx, m))
		}
	}
	const reason = "CUE 分轨时长不符，请核对整轨文件"
	const report = `{"cue_pending":2,"skipped":1,"skipped_by":{"CUE 分轨时长不符，请核对整轨文件":1}}`
	const insert = "INSERT OR REPLACE INTO cue_rejections(fingerprint,reason) VALUES(?,?)"
	_, err = raw.Exec(insert, "first", reason)
	must(t, err)
	id, err := old.StartScan(ctx, time.Now())
	must(t, err)
	must(t, old.FinishScan(ctx, id, "done", report, time.Now()))
	must(t, raw.Close())

	st, err := Open(ctx, path)
	must(t, err)
	defer st.Close()
	rows, err := st.CueRejections(ctx)
	must(t, err)
	if len(rows) != 1 || rows["first"] != (CueRejection{Reason: reason}) {
		t.Fatal(rows)
	}
	after := CueRejection{Reason: reason, RetryAfterMS: time.Now().Add(time.Hour).UnixMilli()}
	must(t, st.SaveCueChecks(ctx, id, CueChecks{Reject: map[string]CueRejection{"first": after}}))
	// The previous version can still read and write the two original columns.
	var text string
	must(t, st.rd.QueryRow("SELECT reason FROM cue_rejections WHERE fingerprint='first'").Scan(&text))
	if text != reason {
		t.Fatal(text)
	}
	_, err = st.db.Exec(insert, "second", reason)
	must(t, err)
	must(t, st.Close())
	reopened, err := Open(ctx, path)
	must(t, err)
	defer reopened.Close()
	rows, err = reopened.CueRejections(ctx)
	must(t, err)
	if rows["first"] != after || rows["second"] != (CueRejection{Reason: reason}) {
		t.Fatal(rows)
	}
	if got, err := reopened.LastScan(ctx); err != nil || got != report {
		t.Fatal(err, got)
	}
}

func TestCueRetryPublicationRollsBackTogether(t *testing.T) {
	ctx, st := t.Context(), openTest(t)
	must(t, st.SaveTracks(ctx, 1, []TrackRow{{Path: "fn:old", GUID: "old", Favorite: true}}, nil))
	rows, version, err := st.TrackSnapshot(ctx)
	must(t, err)
	old := map[string]CueRejection{"retry": {Reason: "原拒绝"}}
	must(t, st.SaveCueChecks(ctx, 1, CueChecks{Reject: old}))
	_, err = st.db.Exec(`CREATE TRIGGER fail_forget BEFORE DELETE ON cue_rejections BEGIN SELECT RAISE(ABORT,'stop'); END`)
	must(t, err)
	err = st.SaveCueChecks(ctx, 2, CueChecks{
		Verified: []TrackRow{{Path: "fn:new", GUID: "new"}},
		Drop:     []int64{rows[0].ID},
		Forget:   old,
	})
	if err == nil {
		t.Fatal("expected the rejection write to fail")
	}
	after, v, err := st.TrackSnapshot(ctx)
	must(t, err)
	left, err := st.CueRejections(ctx)
	must(t, err)
	if v != version || len(after) != 1 || after[0] != rows[0] || left["retry"] != old["retry"] {
		t.Fatal(v, after, left)
	}
}
