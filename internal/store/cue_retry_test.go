package store

import (
	"database/sql"
	"path/filepath"
	"testing"
	"time"

	"trackferry/internal/media"
)

func insertOldRejections(t *testing.T, st *Store, rejected map[string]CueRejection) {
	t.Helper()
	for key, r := range rejected {
		_, err := st.db.Exec("INSERT OR REPLACE INTO cue_rejections(fingerprint,reason,retry_after_ms,scope,track_id) VALUES(?,?,?,?,?)", key, r.Reason, r.RetryAfterMS, r.Scope, r.TrackID)
		must(t, err)
	}
}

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
	after := CueRejection{Reason: reason, RetryAfterMS: time.Now().Add(time.Hour).UnixMilli(), Scope: "one", TrackID: 17}
	insertOldRejections(t, st, map[string]CueRejection{"first": after})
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
	other, err := reopened.CueRejectionsForScope(ctx, "two")
	must(t, err)
	if len(other) != 1 || other["second"] != (CueRejection{Reason: reason}) {
		t.Fatal("another account may only match the unclaimed row", other)
	}
	if got, err := reopened.LastScan(ctx); err != nil || got != report {
		t.Fatal(err, got)
	}
}

func TestCueRetryRestoresOnlyItsOwnFreeID(t *testing.T) {
	for _, mode := range []string{"free", "occupied", "another reservation", "changed file", "changed account"} {
		t.Run(mode, func(t *testing.T) {
			ctx, st := t.Context(), openTest(t)
			track := TrackRow{Path: "fn:a", GUID: "a", FilePath: "a.wav", Cue: &media.Cue{
				Source: media.CueSource{Scope: "one", DTS: true, DeclaredMS: 3960}, CacheID: "first", Version: "first",
			}}
			must(t, st.SaveTracks(ctx, 1, []TrackRow{track, {Path: "fn:b", GUID: "b", Favorite: true}}, nil))
			before, err := st.Tracks(ctx)
			must(t, err)
			old, other := before[0].ID, before[1]
			key := track.CueFingerprint()
			r := CueRejection{Reason: "时长不符", Scope: "one", TrackID: old}
			if mode == "occupied" {
				r.TrackID = other.ID
			}
			rejected := map[string]CueRejection{key: r}
			if mode == "another reservation" {
				rejected["other"] = CueRejection{Reason: r.Reason, Scope: "two", TrackID: old}
			}
			must(t, st.DropTracks(ctx, []int64{old}))
			insertOldRejections(t, st, rejected)
			track.Cue.CacheID, track.Cue.Version = "new", "new"
			switch mode {
			case "changed file":
				track.Cue.Source.Size++
			case "changed account":
				track.Cue.Source.Scope = "two"
			}
			must(t, st.SaveFeiniuCues(ctx, 3, "one", FeiniuCueChanges{Retire: map[string]CueRejection{key: r}}, []TrackRow{track}, nil))
			got, err := st.ServerTracks(ctx, "fn:", nil)
			must(t, err)
			a := got.Get(track.Path)
			if len(got) != 2 || got.Get(other.Path) != other || a.ID == 0 || (a.ID == old) != (mode == "free") {
				t.Fatal(old, other, got)
			}
			left, err := st.CueRejections(ctx)
			must(t, err)
			if mode == "another reservation" {
				if len(left) != 1 || left["other"] != rejected["other"] {
					t.Fatal(left)
				}
			} else if len(left) != 0 {
				t.Fatal(left)
			}
		})
	}
}

func TestCueRetryPublicationRollsBackTogether(t *testing.T) {
	ctx, st := t.Context(), openTest(t)
	must(t, st.SaveTracks(ctx, 1, []TrackRow{{Path: "fn:old", GUID: "old", Favorite: true}}, nil))
	rows, version, err := st.TrackSnapshot(ctx)
	must(t, err)
	old := map[string]CueRejection{"retry": {Reason: "原拒绝"}}
	insertOldRejections(t, st, old)
	_, err = st.db.Exec(`CREATE TRIGGER fail_forget BEFORE DELETE ON cue_rejections BEGIN SELECT RAISE(ABORT,'stop'); END`)
	must(t, err)
	err = st.SaveFeiniuCues(ctx, 2, "one", FeiniuCueChanges{Retire: old}, []TrackRow{{Path: "fn:new", GUID: "new"}}, []int64{rows[0].ID})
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
