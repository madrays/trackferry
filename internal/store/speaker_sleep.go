package store

import (
	"context"
	"crypto/rand"
	"database/sql"
	"errors"
	"time"
)

var (
	ErrSleepConflict = errors.New("定时状态已改变，请刷新后再试")
	ErrSleepDevice   = errors.New("这台音箱没有开放接管")
)

// SleepPlayback identifies a confirmed stream, not just a run that was started.
type SleepPlayback struct {
	RunID             int64
	AudioID           string
	UntilMS           int64
	LengthMS, SliceMS int64
}

type SpeakerSleep struct {
	DeviceID, Revision, State, Message string
	DeadlineMS, LinkedMS               int64
	SleepPlayback
}

const sleepColumns = "device_id,revision,state,message,deadline_ms,linked_ms,run_id,audio_id,until_ms,length_ms,slice_ms"

func scanSleep(row scanner) (p SpeakerSleep, err error) {
	err = row.Scan(&p.DeviceID, &p.Revision, &p.State, &p.Message, &p.DeadlineMS, &p.LinkedMS, &p.RunID, &p.AudioID, &p.UntilMS, &p.LengthMS, &p.SliceMS)
	return
}

func (s *Store) SpeakerSleep(ctx context.Context, id string) (SpeakerSleep, error) {
	p, err := scanSleep(s.rd.QueryRowContext(ctx, "SELECT "+sleepColumns+" FROM speaker_sleep WHERE device_id=?", id))
	if errors.Is(err, sql.ErrNoRows) {
		return SpeakerSleep{DeviceID: id, State: "idle", Revision: "0"}, nil
	}
	return p, err
}

func (s *Store) PendingSleeps(ctx context.Context) ([]SpeakerSleep, error) {
	rows, err := s.rd.QueryContext(ctx, "SELECT "+sleepColumns+" FROM speaker_sleep WHERE state IN ('active','stopping')")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []SpeakerSleep
	for rows.Next() {
		p, err := scanSleep(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, p)
	}
	return out, rows.Err()
}

// WriteSleep serializes revision checks, member policy and device binding with
// changes to those records. A cleared timer has the stable revision "0".
func (s *Store) WriteSleep(ctx context.Context, dev Device, p SpeakerSleep, owner string, expected *string, now func() time.Time, retryRevision string) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var allowed bool
	if err = tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM devices WHERE device_id=? AND in_account=1 AND mode='takeover'
 AND account=? AND hardware=? AND miot_did=? AND first_seen_at=?)`, dev.DeviceID, dev.Account, dev.Hardware, dev.MiotDID, ts(dev.FirstSeenAt)).Scan(&allowed); err != nil {
		return err
	}
	if !allowed {
		return ErrSleepDevice
	}
	if owner != "" {
		if err = tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM users WHERE id=? AND disabled=0 AND experience_policy='switchable')`, owner).Scan(&allowed); err != nil {
			return err
		}
		if !allowed {
			return ErrLocalOnly
		}
	}
	var rev, state string
	var deadline int64
	err = tx.QueryRowContext(ctx, "SELECT revision,state,deadline_ms FROM speaker_sleep WHERE device_id=?", dev.DeviceID).Scan(&rev, &state, &deadline)
	if errors.Is(err, sql.ErrNoRows) {
		rev = "0"
	} else if err != nil {
		return err
	}
	// Check after obtaining the SQLite writer, even if the request started
	// before expiry and the callback is still waiting for the device lock.
	due := state == "active" && deadline <= now().UnixMilli() && rev != retryRevision
	if due || state == "stopping" || expected != nil && *expected != rev {
		return ErrSleepConflict
	}
	if p.State == "idle" {
		_, err = tx.ExecContext(ctx, "DELETE FROM speaker_sleep WHERE device_id=?", dev.DeviceID)
	} else {
		_, err = tx.ExecContext(ctx, `INSERT OR REPLACE INTO speaker_sleep (`+sleepColumns+`,owner) VALUES (?,?,?,?,?,?,?,?,?,?,?,NULLIF(?,''))`,
			dev.DeviceID, p.Revision, p.State, p.Message, p.DeadlineMS, p.LinkedMS, p.RunID, p.AudioID, p.UntilMS, p.LengthMS, p.SliceMS, owner)
	}
	if err != nil {
		return err
	}
	return tx.Commit()
}

func (s *Store) ConfirmSleepPlayback(ctx context.Context, id string, p SleepPlayback) error {
	_, err := s.db.ExecContext(ctx, `UPDATE speaker_sleep SET audio_id=?,until_ms=?,length_ms=?,slice_ms=? WHERE device_id=? AND run_id=? AND state='active'`, p.AudioID, p.UntilMS, p.LengthMS, p.SliceMS, id, p.RunID)
	return err
}

// MoveSleep never changes a replacement or a plan invalidated by a trigger.
func (s *Store) MoveSleep(ctx context.Context, p *SpeakerSleep, state, message string) error {
	revision := rand.Text()
	var res sql.Result
	var err error
	if state == "idle" {
		res, err = s.db.ExecContext(ctx, "DELETE FROM speaker_sleep WHERE device_id=? AND revision=? AND state=?", p.DeviceID, p.Revision, p.State)
	} else {
		res, err = s.db.ExecContext(ctx, `UPDATE speaker_sleep SET state=?,message=?,revision=? WHERE device_id=? AND revision=? AND state=?`, state, message, revision, p.DeviceID, p.Revision, p.State)
	}
	if err != nil {
		return err
	}
	if n, err := res.RowsAffected(); err != nil {
		return err
	} else if n == 0 {
		return ErrSleepConflict
	}
	p.Revision, p.State, p.Message = revision, state, message
	return nil
}
