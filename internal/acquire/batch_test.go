package acquire

import "testing"

func TestBatchRetainsOriginalTasks(t *testing.T) {
	s := New("", nil, nil, nil, nil, nil)
	old := &Task{ID: "saved", Title: "云", SavedPath: "song.flac", Status: StatusFailed, Result: "pending_scan", WantPlaylists: []string{"demo"}}
	s.appendTaskLocked(old)
	s.appendTaskLocked(&Task{ID: "busy", Key: "demo:1", Status: StatusScanning})
	b := s.queueBatch(&batchRecord{Batch: Batch{ID: "group"}}, []SongReq{{Title: "雲"}, {Key: "demo:1"}, {Title: "风"}, {Title: "海"}})
	if b.Retained != 1 || b.AlreadyQueued != 1 || b.Submitted != 2 {
		t.Fatal(b)
	}
	first, second := <-s.workCh, <-s.workCh
	s.afterSaved(t.Context(), first, Settings{}, "风", "", "wind.flac", 1)
	s.ClearFinished()
	s.updateTask(second, func(t *Task) { t.Status, t.Result = StatusFailed, "unsynced" })
	for range maxTasksKept {
		s.appendTaskLocked(&Task{ID: newTaskID(), Status: StatusDone, Result: "imported"})
	}
	v, ok := s.Batch(b.ID, "")
	if !ok || !v.Finished || v.PendingScan != 1 || v.Unsynced != 1 || v.Imported != 0 || v.RetainedTasks[0].ID != old.ID || s.byID[old.ID] != old || old.Status != StatusFailed {
		t.Fatal(v)
	}
	s.ClearFinished()
	if _, ok := s.Batch(b.ID, ""); ok {
		t.Fatal("清理后不应再返回历史批次")
	}
}
