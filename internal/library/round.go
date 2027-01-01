package library

import (
	"cmp"
	"math/rand/v2"
	"slices"

	"trackferry/internal/names"
)

// Round 是「随手翻到的」一整轮的歌曲编号。同一个 seed 总是同一轮；曲库多了几首、少了几首，
// 其余的先后大体不变。
//
// 先放有封面的原版，再放没封面或没写歌手的，最后放其他版本。每一段里先每位歌手一首，再每位
// 歌手第二首，依次往下。排除随机的始终不给；时长和格式的条件和随机播放一样。
func (l *Library) Round(seed uint64) []int64 {
	r := &l.round
	r.mu.Lock()
	defer r.mu.Unlock()
	x, rev := l.index(), l.RandomRevision()
	if r.born == x.born && r.revision == rev && r.seed == seed {
		return slices.Clone(r.ids)
	}
	blocked := l.randomBlocked(x)
	type card struct {
		key    uint64
		id     int64
		artist string
		stage  int8
		turn   int32 // 这位歌手在这一段里的第几首
	}
	cards := make([]card, 0, len(x.rows)-len(blocked))
	deal := func(all bool) {
		for i := range x.rows {
			t := &x.rows[i]
			if blocked[i] || !all && !lasting(*t) {
				continue
			}
			_, artist, _ := x.searchFields(i)
			c := card{key: rand.NewPCG(seed, uint64(t.ID)).Uint64(), id: t.ID, artist: artist}
			switch {
			case names.VersionPenalty(t.Title, "") > 0:
				c.stage = 2
			case t.Cover == "" || artist == "":
				c.stage = 1
			}
			cards = append(cards, c)
		}
	}
	deal(false)
	if len(cards) == 0 { // 一首合适的都没有时不挑，和随机播放一样
		deal(true)
	}
	slices.SortFunc(cards, func(a, b card) int { return cmp.Or(cmp.Compare(a.key, b.key), cmp.Compare(a.id, b.id)) })
	// 先数每一段里各轮有多少首，再按已经洗好的顺序填入对应区间。
	// 同一轮内保持原序，等价于按段、轮次再做一次稳定排序。
	turns := [3]map[string]int32{{}, {}, {}}
	var offsets [3][]int
	for i := range cards {
		c := &cards[i]
		c.turn = turns[c.stage][c.artist]
		turns[c.stage][c.artist]++
		if int(c.turn) == len(offsets[c.stage]) {
			offsets[c.stage] = append(offsets[c.stage], 0)
		}
		offsets[c.stage][c.turn]++
	}
	next := 0
	for _, stage := range offsets {
		for i, count := range stage {
			stage[i] = next
			next += count
		}
	}
	out := make([]int64, len(cards))
	for _, c := range cards {
		out[offsets[c.stage][c.turn]] = c.id
		offsets[c.stage][c.turn]++
	}
	r.born, r.revision, r.seed, r.ids = x.born, rev, seed, out
	return slices.Clone(out)
}
