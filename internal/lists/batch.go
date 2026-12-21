package lists

import (
	"context"
	"errors"
	"fmt"
	"slices"
	"strings"
	"sync"
	"time"

	"trackferry/internal/library"
	"trackferry/internal/store"
)

// BatchWriteTarget describes the outcome of adding a batch of songs to one playlist.
type BatchWriteTarget struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	Status    string `json:"status"` // changed | unchanged | queued | failed
	Added     int    `json:"added,omitempty"`
	Unchanged int    `json:"unchanged,omitempty"`
	Queued    int    `json:"queued,omitempty"`
	Failed    int    `json:"failed,omitempty"`
	Message   string `json:"message,omitempty"`
}

func dedupBatchSongs(songs []Song) []Song {
	out := make([]Song, 0, len(songs))
	seenTrack := make(map[int64]bool, len(songs))
	seenKey := make(map[string]bool, len(songs))
	for _, sg := range songs {
		if sg.Track > 0 {
			if seenTrack[sg.Track] {
				continue
			}
			seenTrack[sg.Track] = true
			out = append(out, sg)
			continue
		}
		key := strings.TrimSpace(sg.Key)
		if key == "" {
			continue
		}
		if seenKey[key] {
			continue
		}
		seenKey[key] = true
		sg.Key = key
		out = append(out, sg)
	}
	return out
}

// WritePlaylistsBatch adds a batch of songs to one or more playlists, isolating failures per target.
func (s *Service) WritePlaylistsBatch(ctx context.Context, songs []Song, ids []string) []BatchWriteTarget {
	songs = dedupBatchSongs(songs)
	ids = slices.Compact(slices.Sorted(slices.Values(ids)))
	out := make([]BatchWriteTarget, len(ids))
	var wg sync.WaitGroup
	for i, id := range ids {
		if err := readOnly(id); err != nil {
			out[i] = BatchWriteTarget{
				ID:      id,
				Name:    s.playlistLocation(id),
				Status:  "failed",
				Failed:  len(songs),
				Message: err.Error(),
			}
			continue
		}
		if n, local := localID(id); local {
			out[i] = s.writeLocalPlaylistBatch(ctx, id, n, songs)
			continue
		}
		wg.Go(func() {
			budget := time.Duration(len(songs)) * 2 * time.Second
			if budget < 15*time.Second {
				budget = 15 * time.Second
			}
			if budget > 90*time.Second {
				budget = 90 * time.Second
			}
			c, cancel := context.WithTimeout(ctx, budget)
			defer cancel()
			out[i] = s.writeRemotePlaylistBatch(c, id, songs)
		})
	}
	wg.Wait()
	return out
}

func (s *Service) writeLocalPlaylistBatch(ctx context.Context, id string, n int64, songs []Song) BatchWriteTarget {
	res := BatchWriteTarget{ID: id, Name: favoriteLocalName, Status: "unchanged"}
	l, err := s.St.List(ctx, n)
	if errors.Is(err, store.ErrNoList) || err == nil && l.Kind != store.ListPlaylist {
		res.Status, res.Failed, res.Message = "failed", len(songs), ErrNoList.Error()
		return res
	}
	if err != nil {
		res.Status, res.Failed, res.Message = "failed", len(songs), err.Error()
		return res
	}
	items := make([]store.ListItem, 0, len(songs))
	var firstErr error
	for _, sg := range songs {
		it, ierr := s.item(ctx, sg)
		if ierr != nil {
			res.Failed++
			if firstErr == nil {
				firstErr = ierr
			}
			continue
		}
		items = append(items, it)
	}
	if len(items) == 0 {
		if res.Failed > 0 {
			res.Status = "failed"
			res.Message = firstErr.Error()
		}
		return res
	}
	added, err := s.St.AddListItems(ctx, n, items)
	if added > 0 {
		s.refreshRandomRule(ctx, id)
	}
	if errors.Is(err, store.ErrListFull) {
		res.Added = added
		res.Failed += len(items) - added
		res.Status = "failed"
		if added > 0 {
			res.Message = fmt.Sprintf("歌单最多 %d 首，已加入 %d 首，其余未能加入", store.MaxListItems, added)
		} else {
			res.Message = err.Error()
		}
		return res
	}
	if err != nil {
		res.Status, res.Failed, res.Message = "failed", len(songs), err.Error()
		return res
	}
	res.Added = added
	res.Unchanged = len(items) - added
	return finalizeBatchTarget(res, firstErr)
}

func (s *Service) writeRemotePlaylistBatch(ctx context.Context, id string, songs []Song) BatchWriteTarget {
	res := BatchWriteTarget{ID: id, Name: s.playlistLocation(id), Status: "unchanged"}
	if s.local() && !strings.Contains(id, "~") {
		res.Status, res.Failed, res.Message = "failed", len(songs), ErrNoList.Error()
		return res
	}
	r, raw, err := s.listOn(ctx, id)
	if err != nil {
		res.Status, res.Failed, res.Message = "failed", len(songs), err.Error()
		return res
	}
	res.Name = r.Name()
	var firstErr error
	for _, sg := range songs {
		if ctx.Err() != nil {
			remaining := len(songs) - res.Added - res.Unchanged - res.Queued - res.Failed
			if remaining > 0 {
				res.Failed += remaining
			}
			if firstErr == nil {
				firstErr = ctx.Err()
			}
			break
		}
		changed, perr := s.putRemoteSong(ctx, r, raw, sg)
		switch {
		case errors.Is(perr, ErrQueued):
			res.Queued++
		case perr != nil:
			res.Failed++
			if firstErr == nil {
				firstErr = perr
			}
		case changed:
			res.Added++
		default:
			res.Unchanged++
		}
	}
	if res.Added > 0 {
		s.refreshRandomRule(ctx, id)
	}
	return finalizeBatchTarget(res, firstErr)
}

func (s *Service) putRemoteSong(ctx context.Context, r library.Server, raw string, sg Song) (bool, error) {
	trackID := sg.Track
	var onlineItem store.ListItem
	if trackID == 0 {
		it, ierr := s.item(ctx, sg)
		if ierr != nil {
			return false, ierr
		}
		onlineItem = it
		if strings.TrimSpace(it.Title) != "" {
			if found, ok := s.Lib.Locate(it.Title, it.Artist); ok {
				trackID = found.ID
			}
		}
	}
	if trackID == 0 {
		if s.Acquire != nil && s.Acquire.CanAutoPlaylist(ctx) {
			canonicalID := r.Kind() + "~" + raw
			if qerr := s.Acquire.EnqueueForLists(ctx, sg.Key, onlineItem.Title, onlineItem.Artist, onlineItem.Album, nil, []string{canonicalID}); qerr == nil {
				return false, ErrQueued
			}
		}
		return false, ErrOnline
	}
	t, ok := s.copyOn(r, trackID)
	if !ok {
		if sg.Track == 0 && s.Acquire != nil && s.Acquire.CanAutoPlaylist(ctx) {
			canonicalID := r.Kind() + "~" + raw
			if qerr := s.Acquire.EnqueueForLists(ctx, sg.Key, onlineItem.Title, onlineItem.Artist, onlineItem.Album, nil, []string{canonicalID}); qerr == nil {
				return false, ErrQueued
			}
		}
		return false, fmt.Errorf("%s里没有这首歌，进不了那边的歌单", r.Name())
	}
	return r.PutInPlaylist(ctx, raw, t.GUID, true)
}

func finalizeBatchTarget(res BatchWriteTarget, firstErr error) BatchWriteTarget {
	if res.Failed > 0 {
		res.Status = "failed"
		var parts []string
		if res.Added > 0 {
			parts = append(parts, fmt.Sprintf("新增 %d 首", res.Added))
		}
		if res.Unchanged > 0 {
			parts = append(parts, fmt.Sprintf("%d 首已在歌单", res.Unchanged))
		}
		if res.Queued > 0 {
			parts = append(parts, fmt.Sprintf("%d 首正在转存", res.Queued))
		}
		if len(parts) == 0 && firstErr != nil {
			res.Message = firstErr.Error()
		} else {
			tail := fmt.Sprintf("%d 首未加入", res.Failed)
			if firstErr != nil {
				tail += "：" + firstErr.Error()
			}
			parts = append(parts, tail)
			res.Message = strings.Join(parts, "，")
		}
		return res
	}
	var parts []string
	if res.Added > 0 {
		parts = append(parts, fmt.Sprintf("新增 %d 首", res.Added))
	}
	if res.Queued > 0 {
		parts = append(parts, fmt.Sprintf("%d 首正在转存，完成后自动同步", res.Queued))
	}
	if res.Unchanged > 0 {
		parts = append(parts, fmt.Sprintf("%d 首已在歌单中", res.Unchanged))
	}
	switch {
	case res.Added > 0:
		res.Status = "changed"
	case res.Queued > 0:
		res.Status = "queued"
	default:
		res.Status = "unchanged"
	}
	res.Message = strings.Join(parts, "，")
	return res
}
