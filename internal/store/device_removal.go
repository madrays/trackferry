package store

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"slices"
	"time"
)

// Settings that name speakers; they are kept right when a speaker is deleted or moves.
const (
	SettingPlayMode   = "play.mode." // followed by the device id
	SettingPushConfig = "push.config"
)

// ErrInAccount means the speaker still belongs to the Xiaomi account and cannot be deleted.
var ErrInAccount = errors.New("speaker is still in the account")

func execAll(ctx context.Context, tx *sql.Tx, stmts [][]any) error {
	for _, s := range stmts {
		if _, err := tx.ExecContext(ctx, s[0].(string), s[1:]...); err != nil {
			return err
		}
	}
	return nil
}

// DeleteDevice removes a speaker that is no longer in the account, with its settings, alarms,
// alarm grants and stereo pair. What it heard and played stays, under the name it had. If it
// ever returns to the account it starts as a new speaker.
func (s *Store) DeleteDevice(ctx context.Context, id string, now time.Time) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var in int
	err = tx.QueryRowContext(ctx, "SELECT in_account FROM devices WHERE device_id = ?", id).Scan(&in)
	if errors.Is(err, sql.ErrNoRows) {
		return ErrNotFound
	}
	if err != nil {
		return err
	}
	if in == 1 {
		return ErrInAccount
	}
	if err := execAll(ctx, tx, [][]any{
		{"DELETE FROM alarms WHERE device_id = ?", id},
		{"DELETE FROM stereo_pairs WHERE lead_device_id = ? OR peer_device_id = ?", id, id},
	}); err != nil {
		return err
	}
	if err := replacePushSpeaker(ctx, tx, id, ""); err != nil {
		return err
	}
	if err := dropDevice(ctx, tx, id, "", now); err != nil {
		return err
	}
	return tx.Commit()
}

// dropDevice removes a speaker's own rows and remembers its name for the history.
func dropDevice(ctx context.Context, tx *sql.Tx, id, movedTo string, now time.Time) error {
	return execAll(ctx, tx, [][]any{
		{`INSERT INTO removed_devices(device_id, name, moved_to, removed_at)
			SELECT device_id, COALESCE(NULLIF(alias, ''), name), ?, ? FROM devices WHERE device_id = ?
			ON CONFLICT(device_id) DO UPDATE SET name = excluded.name, moved_to = excluded.moved_to, removed_at = excluded.removed_at`, movedTo, ts(now), id},
		{"DELETE FROM alarm_grants WHERE device_id = ?", id},
		{"DELETE FROM pending_volume WHERE device_id = ?", id},
		{"DELETE FROM settings WHERE key = ?", SettingPlayMode + id},
		{"DELETE FROM devices WHERE device_id = ?", id},
	})
}

// replacePushSpeaker takes a speaker off the list that may be pushed to, or puts another in its
// place. An empty list means every speaker, so when the last one goes pushing is switched off.
func replacePushSpeaker(ctx context.Context, tx *sql.Tx, id, with string) error {
	var raw string
	err := tx.QueryRowContext(ctx, "SELECT value FROM settings WHERE key = ?", SettingPushConfig).Scan(&raw)
	if errors.Is(err, sql.ErrNoRows) {
		return nil
	}
	if err != nil {
		return err
	}
	cfg := map[string]json.RawMessage{}
	var speakers []string
	if json.Unmarshal([]byte(raw), &cfg) != nil || json.Unmarshal(cfg["speakers"], &speakers) != nil {
		return nil // unreadable: nothing in it names a speaker
	}
	at := slices.Index(speakers, id)
	if at < 0 {
		return nil
	}
	if with != "" && !slices.Contains(speakers, with) {
		speakers[at] = with
	} else {
		speakers = slices.Delete(speakers, at, at+1)
	}
	if len(speakers) == 0 {
		cfg["enabled"] = json.RawMessage("false")
	}
	if cfg["speakers"], err = json.Marshal(speakers); err != nil {
		return err
	}
	b, err := json.Marshal(cfg)
	if err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, "UPDATE settings SET value = ? WHERE key = ?", string(b), SettingPushConfig)
	return err
}

// rejoin finds speakers of the account that are an earlier one linked again under a new device
// id, and hands them what belonged to it. The only proof taken is miot_did, the id Xiaomi's
// cloud addresses the hardware by: names and models are not, a home may have several alike.
// added holds the ids that are new in this sync.
func rejoin(ctx context.Context, tx *sql.Tx, found []DiscoveredDevice, added map[string]bool, now time.Time) (int, error) {
	ids := map[string]map[string]bool{} // did → device ids that report it now
	for _, d := range found {
		if d.DeviceID == "" {
			continue
		}
		if ids[d.MiotDID] == nil {
			ids[d.MiotDID] = map[string]bool{}
		}
		ids[d.MiotDID][d.DeviceID] = true
	}
	moved := 0
	for _, d := range found {
		if d.DeviceID == "" || d.MiotDID == "" || d.MiotDID == "0" || d.Hardware == "" || len(ids[d.MiotDID]) != 1 {
			continue
		}
		rows, err := tx.QueryContext(ctx, `SELECT device_id FROM devices WHERE in_account = 0 AND miot_did = ? AND hardware = ? AND device_id <> ?
			ORDER BY last_seen_at DESC, device_id`, d.MiotDID, d.Hardware, d.DeviceID)
		if err != nil {
			return moved, err
		}
		var olds []string
		for rows.Next() {
			var id string
			if err := rows.Scan(&id); err != nil {
				rows.Close()
				return moved, err
			}
			olds = append(olds, id)
		}
		rows.Close()
		if err := rows.Err(); err != nil {
			return moved, err
		}
		for _, old := range olds {
			// Only the latest record, and only onto a speaker nobody has set up yet.
			if err := moveDevice(ctx, tx, old, d.DeviceID, added[d.DeviceID], now); err != nil {
				return moved, err
			}
			added[d.DeviceID] = false
			moved++
		}
	}
	return moved, nil
}

// moveDevice hands what belonged to old over to id and drops old. When id is fresh it takes the
// settings and its alarms go on. Otherwise its own settings stand, and the alarms come over
// switched off: they may have been made anew already and would ring twice. Alarm grants are not
// moved: they ended when the speaker left the account.
func moveDevice(ctx context.Context, tx *sql.Tx, old, id string, fresh bool, now time.Time) error {
	stmts := [][]any{}
	if fresh {
		stmts = append(stmts, []any{`UPDATE devices SET (mode, hush, mp3, cover_audio_id, route_pin, route_learned, route_streak, play_api_learned, play_api_streak) =
			(SELECT mode, hush, mp3, cover_audio_id, route_pin, route_learned, route_streak, play_api_learned, play_api_streak FROM devices WHERE device_id = ?)
			WHERE device_id = ?`, old, id})
	} else {
		stmts = append(stmts, []any{"UPDATE alarms SET enabled = 0 WHERE device_id = ?", old})
	}
	stmts = append(stmts, [][]any{
		{"UPDATE alarms SET device_id = ? WHERE device_id = ?", id, old},
		// A speaker is in one pair at most; the one it is in now stands.
		{`DELETE FROM stereo_pairs WHERE ? IN (lead_device_id, peer_device_id)
			AND EXISTS (SELECT 1 FROM stereo_pairs WHERE ? IN (lead_device_id, peer_device_id))`, old, id},
		{"UPDATE stereo_pairs SET lead_device_id = ? WHERE lead_device_id = ?", id, old},
		{"UPDATE stereo_pairs SET peer_device_id = ? WHERE peer_device_id = ?", id, old},
		{"INSERT OR IGNORE INTO settings(key, value) SELECT ?, value FROM settings WHERE key = ?", SettingPlayMode + id, SettingPlayMode + old},
		{"INSERT OR IGNORE INTO pending_volume(device_id, volume, set_ms) SELECT ?, volume, set_ms FROM pending_volume WHERE device_id = ?", id, old},
		{"UPDATE OR IGNORE commands SET device_id = ? WHERE device_id = ?", id, old},
		{"UPDATE takeover_runs SET device_id = ? WHERE device_id = ?", id, old},
	}...)
	if err := execAll(ctx, tx, stmts); err != nil {
		return err
	}
	if err := replacePushSpeaker(ctx, tx, old, id); err != nil {
		return err
	}
	return dropDevice(ctx, tx, old, id, now)
}

// MovedDevices maps the ids of speakers that were linked again to the ids they have now. What is
// kept outside the database (the AI settings) follows it.
func (s *Store) MovedDevices(ctx context.Context) (map[string]string, error) {
	rows, err := s.rd.QueryContext(ctx, "SELECT device_id, moved_to FROM removed_devices WHERE moved_to <> ''")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := map[string]string{}
	for rows.Next() {
		var from, to string
		if err := rows.Scan(&from, &to); err != nil {
			return nil, err
		}
		out[from] = to
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	for from, to := range out { // linked again more than once
		for n := 0; out[to] != "" && n < len(out); n++ {
			to = out[to]
		}
		out[from] = to
	}
	return out, nil
}
