package acquire

import (
	"errors"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"trackferry/internal/library"
	"trackferry/internal/store"
)

func TestSavedTaskWithoutIndex(t *testing.T) {
	t.Parallel()
	ctx := t.Context()
	st, err := store.Open(ctx, filepath.Join(t.TempDir(), "empty.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	// 空索引，没有远端服务器，也不扫描磁盘。
	lib := library.New("", st, nil)
	lib.FolderBlock = func() string { return library.FolderUnconfigured }
	s := &Service{Library: lib, ScanWait: time.Nanosecond}
	save := func(scan bool, lists ...string) Task {
		task := &Task{ID: "song", WantPlaylists: lists}
		s.byID = map[string]*Task{task.ID: task}
		s.afterSaved(ctx, task.ID, Settings{AutoScan: scan}, "纸风车", "虚构歌手", "song.flac", 1234)
		if task.SavedPath != "song.flac" || task.TrackID != 0 || !strings.Contains(task.Message, "已存好") {
			t.Fatalf("保存和入库应分开报告：%+v", task)
		}
		return *task
	}

	wait := save(true, "demo~list")
	check, retry := strings.Index(wait.Message, "扫描范围"), strings.Index(wait.Message, "重试")
	if wait.Status != StatusFailed || check < 0 || retry <= check || !strings.Contains(wait.Message, "歌单") || strings.Contains(wait.Message, "收藏") {
		t.Fatalf("应先核对扫描范围，再重试所选歌单：%+v", wait)
	}
	plain := save(true)
	if plain.Status != StatusDone || !strings.Contains(plain.Message, "还没扫到") || strings.Contains(plain.Message, "重试") {
		t.Fatalf("没有回写目标的任务不能重试：%+v", plain)
	}
	off := save(false, "demo~list")
	if off.Status != StatusDone || !strings.Contains(off.Message, "自动扫描已关闭") || !strings.Contains(off.Message, "歌单未同步") || strings.Contains(off.Message, "重试") {
		t.Fatalf("只保存时没有自动回写：%+v", off)
	}
	s.Library = nil
	if only := save(true); only.Status != StatusDone || strings.Contains(only.Message, "已关闭") {
		t.Fatalf("未连接曲库不能推断开关状态：%+v", only)
	}
}

func TestAcquireFailureStageAndTargets(t *testing.T) {
	t.Parallel()
	task := &Task{ID: "song", Bytes: 1234}
	s := &Service{byID: map[string]*Task{task.ID: task}}
	s.failTask(task.ID, "示例文件不完整")
	if task.Status != StatusFailed || !strings.Contains(task.Message, "下载失败") || !strings.Contains(task.Message, "不完整") || strings.Contains(task.Message, "扫描范围") {
		t.Fatalf("保存前应保留具体失败原因：%+v", task)
	}
	failed := errors.New("模拟内部错误")
	msg := importedMessage("已入库", []string{"demo"}, nil, failed)
	if !strings.Contains(msg, "已入库") || !strings.Contains(msg, "收藏未同步") || !strings.Contains(msg, "重试") || strings.Contains(msg, "歌单") || strings.Contains(msg, failed.Error()) {
		t.Fatalf("已入库时只说明实际回写目标：%s", msg)
	}
	part := importedMessage("曲库里已经有了", []string{"demo"}, []string{"demo~list"}, failed)
	if !strings.Contains(part, "未全部同步") || !strings.Contains(part, "写入权限") {
		t.Fatalf("已有歌曲也可能只写入部分目标：%s", part)
	}
	ok := importedMessage("已入库", nil, []string{"demo~list"}, nil)
	if !strings.Contains(ok, "歌单已同步") || strings.Contains(ok, "扫描范围") || strings.Contains(ok, "收藏") {
		t.Fatalf("同步成功时不再提醒：%s", ok)
	}
}
