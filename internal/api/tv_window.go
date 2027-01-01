package api

import (
	"math"
	"math/rand/v2"
	"net/http"
	"slices"
	"strconv"

	"trackferry/internal/lists"
	"trackferry/internal/takeover"
	"trackferry/internal/tv"
)

// 超长接力先移走已失效的非当前曲。保留当前曲交给原来的起播校验，
// 按位置计数，不能按编号查找，否则同曲的第二次出现会跳回第一次。
func tvAvailable[T tv.Ref | takeover.Item](s *Server, items []T, index int) ([]T, int) {
	view := s.Library.Snapshot()
	rows := items[:0]
	start := index
	for i, item := range items {
		id := tv.Ref(item).ID
		if i == index {
			start = len(rows)
		} else if id > 0 {
			if _, exists := view.Track(id); !exists {
				continue
			}
		}
		rows = append(rows, item)
	}
	return rows, start
}

// tvWindow 只用于配对电视。顺序播放在两端补齐，随机从整份不放回抽取。
// index=-1 表示没有指定起点。复用来源展开的临时切片，不改设备或会话持有的队列。
func tvWindow[T any](rows []T, index int, shuffle bool) ([]T, int) {
	if len(rows) <= tv.MaxQueue {
		return rows, max(0, index)
	}
	if shuffle {
		first := 0
		if index >= 0 {
			rows[0], rows[index] = rows[index], rows[0]
			first++
		}
		rand.Shuffle(len(rows)-first, func(i, j int) { rows[first+i], rows[first+j] = rows[first+j], rows[first+i] })
		return rows[:tv.MaxQueue], 0
	}
	from := min(max(index-tv.MaxQueue/2, 0), len(rows)-tv.MaxQueue)
	return rows[from : from+tv.MaxQueue], max(0, index-from)
}

// 旧电视、车机存歌、加入歌单仍要整份。只有明确请求播放窗口或配对电视的 load 才在这里放开上限。
func (s *Server) tvList(w http.ResponseWriter, r *http.Request, source, id, name string, picks []int64, only, order string, window, kept bool) (string, []listSong, *listSource, int, bool) {
	// 手机的曲库随机原来通过播放会话取整轮，小曲库也不受电视首页 500 首限制。
	if window && source == "library_random" && (s.Library.Snapshot().Len() > tv.MaxQueue || r.URL.Query().Get("full_random") == "1") {
		ids := s.Library.RandomIDs(math.MaxInt)
		if len(ids) == 0 {
			writeError(w, 404, "empty", "曲库随机播放里没有可放的歌")
			return "", nil, nil, 0, false
		}
		songs := make([]listSong, min(len(ids), tv.MaxQueue))
		for i := range songs {
			songs[i].ID = ids[i]
		}
		return "曲库随机播放", songs, nil, len(ids), true
	}
	title, songs, from, ok := s.collectList(w, r, source, id, name, picks, only, order, kept || window && (source == "library" || source == "folder"))
	return title, songs, from, len(songs), ok
}

// 浏览列表与实际播放分开：浏览只给一页，点击后用歌曲身份重新定位，不能信任旧页下标。
func tvQueueWindow(w http.ResponseWriter, r *http.Request, songs []listSong, resume *lists.Resume, ordered bool, body map[string]any) ([]listSong, bool) {
	q := r.URL.Query()
	if q.Has("browse") {
		from, ok := queryInt(r, "browse", 0)
		if !ok || from >= len(songs) {
			writeError(w, 409, "moved", "列表已变化，请刷新")
			return nil, false
		}
		body["from"] = from
		return songs[from:min(from+windowMax, len(songs))], true
	}
	at := -1
	switch {
	case q.Has("track_id"):
		id, err := strconv.ParseInt(q.Get("track_id"), 10, 64)
		if err == nil && id > 0 {
			at = slices.IndexFunc(songs, func(x listSong) bool { return x.ID == id })
		}
	case q.Get("online") != "":
		at = slices.IndexFunc(songs, func(x listSong) bool { return x.Online == q.Get("online") })
	case q.Get("from_start") == "1":
		at = 0
	default:
		at, _, _ = resumeStart(songs, resume)
	}
	if at < 0 && (q.Has("track_id") || q.Has("online")) {
		writeError(w, 409, "track_moved", "这首已经不在列表里了，请刷新")
		return nil, false
	}
	songs, at = tvWindow(songs, at, !ordered && q.Get("shuffle") == "1")
	body["index"] = at
	return songs, true
}
