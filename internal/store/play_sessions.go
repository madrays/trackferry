package store

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"time"
)

// 一台设备最多留几张播放列表（当前这张也算），一个账号所有设备加起来最多几张。
const (
	PlaySessionsPerDevice = 3
	PlaySessionsPerUser   = 60
)

// PlayOwner 是一份播放会话归谁：账号，加上哪一次登录。
type PlayOwner struct {
	User   int64
	Device string
}

func WebOwner(user int64, token string) PlayOwner {
	return PlayOwner{user, fmt.Sprintf("web:%X", hashToken(token))}
}

func AppOwner(user int64, device string) PlayOwner { return PlayOwner{user, "app:" + device} }

// PlaySession 是存下来的一份播放会话。
type PlaySession struct {
	ID        string
	Owner     PlayOwner
	CreateKey string
	Slot      int // 列表空了是 -1
	Round     int
	Position  int64
	Seq       int64
	UsedMS    int64
	Path      string // 当前这首的曲库路径
	Origin    string // 列表从哪来，和清单一起写
	List      []byte // 保存时为 nil 表示清单没变
	Done      string
}

// AddPlaySession 存一份新会话，同一设备和账号多出来的旧会话一起删掉，返回删了哪些。
// 同一个 CreateKey 已经建过时不再建，返回原来那份的编号。登录已经失效时返回 ErrNotFound。
func (s *Store) AddPlaySession(ctx context.Context, p PlaySession) (id string, dropped []string, err error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return "", nil, err
	}
	defer tx.Rollback()
	err = tx.QueryRowContext(ctx, `SELECT id FROM play_sessions WHERE user_id = ? AND device = ? AND create_key = ?`,
		p.Owner.User, p.Owner.Device, p.CreateKey).Scan(&id)
	if err == nil || !errors.Is(err, sql.ErrNoRows) {
		return id, nil, err
	}
	res, err := tx.ExecContext(ctx, `INSERT INTO play_sessions(id, user_id, device, create_key, slot, round, position_ms, seq, used_ms, path)
		SELECT ?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10
		WHERE EXISTS (SELECT 1 FROM sessions WHERE user_id = ?2 AND 'web:' || hex(token_hash) = ?3)
		   OR EXISTS (SELECT 1 FROM client_devices WHERE user_id = ?2 AND 'app:' || id = ?3 AND revoked_at = '')`,
		p.ID, p.Owner.User, p.Owner.Device, p.CreateKey, p.Slot, p.Round, p.Position, p.Seq, p.UsedMS, p.Path)
	if err != nil {
		return "", nil, err
	}
	if n, err := res.RowsAffected(); err != nil || n == 0 {
		return "", nil, errors.Join(err, ErrNotFound)
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO play_session_lists(id, list, origin, done) VALUES (?, ?, ?, ?)`, p.ID, p.List, p.Origin, p.Done); err != nil {
		return "", nil, err
	}
	if dropped, err = playIDs(tx.QueryContext(ctx, `DELETE FROM play_sessions WHERE user_id = ?1 AND id <> ?3 AND (
		id IN (SELECT id FROM play_sessions WHERE user_id = ?1 AND device = ?2 AND id <> ?3 ORDER BY used_ms DESC LIMIT -1 OFFSET ?4) OR
		id IN (SELECT id FROM play_sessions WHERE user_id = ?1 AND id <> ?3 ORDER BY used_ms DESC LIMIT -1 OFFSET ?5)) RETURNING id`,
		p.Owner.User, p.Owner.Device, p.ID, PlaySessionsPerDevice-1, PlaySessionsPerUser-1)); err != nil {
		return "", nil, err
	}
	return p.ID, dropped, tx.Commit()
}

// PlaySession 读回一份会话。不是 owner 的一律当作没有。
func (s *Store) PlaySession(ctx context.Context, owner PlayOwner, id string) (PlaySession, error) {
	p := PlaySession{ID: id, Owner: owner}
	err := s.rd.QueryRowContext(ctx, `SELECT p.create_key, p.slot, p.round, p.position_ms, p.seq, p.used_ms, p.path, l.origin, l.list, l.done
		FROM play_sessions p JOIN play_session_lists l ON l.id = p.id
		WHERE p.id = ? AND p.user_id = ? AND p.device = ?`, id, owner.User, owner.Device).
		Scan(&p.CreateKey, &p.Slot, &p.Round, &p.Position, &p.Seq, &p.UsedMS, &p.Path, &p.Origin, &p.List, &p.Done)
	if errors.Is(err, sql.ErrNoRows) {
		err = ErrNotFound
	}
	return p, err
}

// SavePlaySession 写下位置；清单变了时在同一个事务里一起写。已经被删掉的不会写回来，返回 ErrNotFound。
func (s *Store) SavePlaySession(ctx context.Context, p PlaySession) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	res, err := tx.ExecContext(ctx, `UPDATE play_sessions SET slot = ?, round = ?, position_ms = ?, seq = ?, used_ms = ?, path = ? WHERE id = ?`,
		p.Slot, p.Round, p.Position, p.Seq, p.UsedMS, p.Path, p.ID)
	if err != nil {
		return err
	}
	if n, err := res.RowsAffected(); err != nil || n == 0 {
		return errors.Join(err, ErrNotFound)
	}
	if p.List != nil {
		if _, err := tx.ExecContext(ctx, `UPDATE play_session_lists SET list = ?, origin = ?, done = ? WHERE id = ?`, p.List, p.Origin, p.Done, p.ID); err != nil {
			return err
		}
	}
	return tx.Commit()
}

// PlaySessionIDs 是一台设备留着的会话，最近用的在前。
func (s *Store) PlaySessionIDs(ctx context.Context, owner PlayOwner) ([]string, error) {
	return playIDs(s.rd.QueryContext(ctx, `SELECT id FROM play_sessions WHERE user_id = ? AND device = ? ORDER BY used_ms DESC`, owner.User, owner.Device))
}

// AllPlaySessionIDs 是全部还在的会话，用来核对内存里的。
func (s *Store) AllPlaySessionIDs(ctx context.Context) ([]string, error) {
	return playIDs(s.rd.QueryContext(ctx, `SELECT id FROM play_sessions`))
}

// DeletePlaySession 删掉 owner 的一份会话；id 为空时删掉这台设备的全部。返回删了哪些。
func (s *Store) DeletePlaySession(ctx context.Context, owner PlayOwner, id string) ([]string, error) {
	return playIDs(s.db.QueryContext(ctx, `DELETE FROM play_sessions WHERE user_id = ?1 AND device = ?2 AND (?3 = '' OR id = ?3) RETURNING id`,
		owner.User, owner.Device, id))
}

// PrunePlaySessions 删掉 cutoff 之后没用过的会话。
func (s *Store) PrunePlaySessions(ctx context.Context, cutoff time.Time) error {
	_, err := s.db.ExecContext(ctx, `DELETE FROM play_sessions WHERE used_ms < ?`, cutoff.UnixMilli())
	return err
}

func playIDs(rows *sql.Rows, err error) ([]string, error) {
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []string
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			return nil, err
		}
		out = append(out, id)
	}
	return out, rows.Err()
}
