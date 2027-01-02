package acquire

import (
	"context"
	"errors"
	"slices"

	"trackferry/internal/names"
)

// Batch 的四个终态互斥，只统计这次提交的任务。原来已保存或待回写的另列。
type Batch struct {
	ID            string     `json:"batch_id"`
	Name          string     `json:"name"`
	Total         int        `json:"total"`
	Existing      int        `json:"existing"`
	AlreadyQueued int        `json:"already_queued"`
	Duplicates    int        `json:"duplicates"`
	Skipped       int        `json:"skipped"`
	Retained      int        `json:"retained"`
	Submitted     int        `json:"submitted"`
	Imported      int        `json:"imported"`
	PendingScan   int        `json:"pending_scan"`
	Unsynced      int        `json:"unsynced"`
	Failed        int        `json:"failed"`
	Finished      bool       `json:"finished"`
	Tasks         []TaskView `json:"tasks,omitempty"`
	RetainedTasks []TaskView `json:"retained_tasks,omitempty"`
}

type batchRecord struct {
	Batch
	device              string
	submitted, retained []*Task
}

func (b *batchRecord) view(details bool) Batch {
	v := b.Batch
	for _, t := range b.submitted {
		switch t.Result {
		case "imported":
			v.Imported++
		case "pending_scan":
			v.PendingScan++
		case "unsynced":
			v.Unsynced++
		case "failed":
			v.Failed++
		}
		if details {
			v.Tasks = append(v.Tasks, t.View())
		}
	}
	if details {
		for _, t := range b.retained {
			v.RetainedTasks = append(v.RetainedTasks, t.View())
		}
	}
	v.Finished = v.Imported+v.PendingScan+v.Unsynced+v.Failed == v.Submitted
	return v
}

func (s *Service) Batch(id, device string) (Batch, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, b := range s.batches {
		if b.ID == id && (device == "" || b.device == device) {
			return b.view(true), true
		}
	}
	return Batch{}, false
}

// 清历史不丢活动批次的结果。普通队列裁剪时，仍要能重试近期批次里的原任务。
func (s *Service) trimBatchesLocked(keep int) {
	s.batches = slices.DeleteFunc(s.batches, func(b *batchRecord) bool {
		if !b.view(false).Finished {
			return false
		}
		keep--
		if keep >= 0 {
			return false
		}
		for _, group := range [][]*Task{b.submitted, b.retained} {
			for _, t := range group {
				t.batchRefs--
			}
		}
		return true
	})
}

// 与 findLocked 同一套匹配规则，整份清单只建一次索引。
func songName(title, artist string) string {
	if key := names.Norm(title); key != "" {
		return key + "\x00" + names.Norm(artist)
	}
	return ""
}

func (s *Service) SubmitBatch(ctx context.Context, device string, source Batch, songs []SongReq) (Batch, error) {
	if st := s.DirStatusWithContext(ctx); !st.Ready {
		return Batch{}, errors.New(st.Error)
	}
	s.Start(context.Background())
	b := &batchRecord{Batch: source, device: device}
	b.ID = newTaskID()
	b.Total = b.Existing + b.Skipped + len(songs)
	seen := map[string]bool{}
	var pending []SongReq
	for _, raw := range songs {
		req := s.enrichReq(ctx, raw)
		name := songName(req.Title, req.Artist)
		switch {
		case name == "" && req.Key == "":
			b.Skipped++
		case seen[req.Key] || seen[name]:
			b.Duplicates++
		case name != "" && s.Library != nil && s.Library.Has(req.Title, req.Artist):
			b.Existing++
		default:
			pending = append(pending, req)
		}
		seen[req.Key], seen[name] = req.Key != "", name != ""
	}
	if err := ctx.Err(); err != nil {
		return Batch{}, err
	}
	return s.queueBatch(b, pending), nil
}

func (s *Service) queueBatch(b *batchRecord, songs []SongReq) Batch {
	s.mu.Lock()
	index := map[string]*Task{}
	for _, t := range s.tasks {
		if t.active() || t.Status == StatusFailed || t.Result == "pending_scan" {
			index[t.Key], index[songName(t.Title, t.Artist)] = t, t
		}
	}
	delete(index, "")
	var ids []string
	for _, req := range songs {
		t := index[req.Key]
		if t == nil {
			t = index[songName(req.Title, req.Artist)]
		}
		switch {
		case t == nil:
			t = s.queuedTask(req, nil, nil)
			s.tasks = append(s.tasks, t)
			s.byID[t.ID] = t
		case t.active():
			b.AlreadyQueued++
			continue
		case t.SavedPath != "" || len(t.WantPlaylists)+len(t.WantFavorites) > 0:
			t.batchRefs++
			b.retained = append(b.retained, t)
			continue
		default:
			t.retry()
		}
		t.batchRefs++
		b.submitted = append(b.submitted, t)
		ids = append(ids, t.ID)
	}
	b.Submitted, b.Retained = len(ids), len(b.retained)
	s.batches = append([]*batchRecord{b}, s.batches...)
	s.trimBatchesLocked(12)
	s.trimTasksLocked()
	v := b.view(false)
	// 先登记整份以便并发去重。每段最后一首开始处理时，再让下一段进入工作通道。
	for start := 50; start < len(ids); start += 50 {
		b.submitted[start-1].nextGroup = ids[start:min(start+50, len(ids))]
	}
	s.mu.Unlock()
	s.wake(ids[:min(len(ids), 50)])
	return v
}
