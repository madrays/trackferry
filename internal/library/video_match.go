package library

import (
	"path"
	"regexp"
	"slices"
	"strings"

	"golang.org/x/text/width"

	"trackferry/internal/audio"
	"trackferry/internal/names"
	"trackferry/internal/store"
)

// 视频配歌，宁可不配也不配错。依次试四条，前一条对上就停：
// 和歌同目录同名；在歌旁边的 MV 子目录里同名；「歌手 - 歌名」或反过来；上级文件夹是歌手。
// 每条都要版本一致，长度也要合理。只有歌名、没写歌手的不配，差一个字的也不配。

// 文件名里和歌名无关的字样。
var videoNoise = regexp.MustCompile(`(?i)\bofficial\s*(?:music\s*|lyrics?\s*|hd\s*|4k\s*)?(?:video|mv)\b|\b(?:music|lyrics?)\s+video\b|\bofficial\b|\bmv\b|` +
	`官方|完整版|高清|超清|蓝光|字幕版?|中字|` +
	`\b\d{3,4}x\d{3,4}\b|\b\d{3,4}[pi]\b|\b[248]k\b|\b\d{2,3}\s?fps\b|\b(?:u|f)?hd\b|\bhdr(?:10)?\b|` +
	`\b[hx]\.?26[45]\b|\b(?:hevc|avc|av1|vp9|aac|e?ac3|dts|flac|10bit|web-?dl|web-?rip|blu-?ray)\b`)

// KTV 文件名的尾巴：歌手-歌名-国语-流行。
var ktvTail = regexp.MustCompile(`-\s*(?:流行|摇滚|民谣|民歌|舞曲|经典|影视|对唱)(?:歌曲)?\s*$`)

var emptyBrackets = regexp.MustCompile(`[(\[{【《「]\s*[)\]}】》」]`)

var dashes = strings.NewReplacer("_", "-", "–", "-", "—", "-")

// tidyName 去掉无关字样，各种横线写成一种。
func tidyName(s string) string {
	s = videoNoise.ReplaceAllString(dashes.Replace(width.Narrow.String(s)), " ")
	for emptyBrackets.MatchString(s) {
		s = emptyBrackets.ReplaceAllString(s, " ")
	}
	return strings.Trim(strings.Join(strings.Fields(s), " "), " -")
}

func tidyStem(stem string) string {
	return tidyName(ktvTail.ReplaceAllString(tidyName(audio.StripTrackNo(stem)), ""))
}

// 同一种版本的几种说法。
var versionAlias = map[string]string{"现场": "live", "演唱会": "live", "翻唱": "cover", "翻自": "cover", "钢琴": "piano", "混音": "remix",
	"instrumental": "伴奏", "karaoke": "伴奏", "卡拉ok": "伴奏", "消音": "伴奏"}

// versionWords 找出版本词。英文的要单独成词，Discovery 里的 cover、Demons 里的 demo 不算。
func versionWords(s string) []string {
	s = strings.ToLower(width.Narrow.String(s))
	letter := func(i int) bool {
		return i >= 0 && i < len(s) && (s[i] >= 'a' && s[i] <= 'z' || s[i] >= '0' && s[i] <= '9')
	}
	return slices.DeleteFunc(names.Versions(s), func(w string) bool {
		if w[0] >= 0x80 {
			return false
		}
		for i := 0; ; {
			j := strings.Index(s[i:], w)
			if j < 0 {
				return true
			}
			if i += j; !letter(i-1) && !letter(i+len(w)) {
				return false
			}
			i += len(w)
		}
	})
}

// versionsOf 是一段文字的版本，写法统一后拼成一个键。
func versionsOf(s string) string {
	ws := versionWords(s)
	for i, w := range ws {
		if one := versionAlias[w]; one != "" {
			ws[i] = one
		}
	}
	slices.Sort(ws)
	return strings.Join(slices.Compact(ws), " ")
}

var languages = map[string]string{"国语": "国", "普通话": "国", "华语": "国", "粤语": "粤", "广东话": "粤", "闽南语": "闽", "台语": "闽",
	"英语": "英", "英文": "英", "日语": "日", "日文": "日", "韩语": "韩", "韩文": "韩"}

// songTitle 是拆开的歌名：说的是哪首、哪个版本、什么语言，rest 是括号里认不得的字。
type songTitle struct {
	core, rest, versions, lang string
}

// credits 是括号里不改变歌曲本身的说明。
var credits = regexp.MustCompile(`(?i)^\s*(?:feat|ft|with)\b|主题曲|片头曲|片尾曲|插曲|推广曲|宣传曲`)

// known 报告一小段是不是版本、语言这类认得的说明，顺便记下语言。
func (t *songTitle) known(s string) bool {
	left := strings.ToLower(width.Narrow.String(s))
	for _, w := range versionWords(s) {
		left = strings.ReplaceAll(left, w, " ")
	}
	left = names.Norm(left)
	for _, tail := range []string{"version", "ver", "版"} {
		left = strings.TrimSuffix(left, tail)
	}
	if lang := languages[left]; lang != "" {
		t.lang = lang
		return true
	}
	return left == ""
}

func readTitle(s string) songTitle {
	s = tidyName(s)
	t := songTitle{versions: versionsOf(s)}
	plain, extra := splitBrackets(s)
	for _, e := range extra {
		if !credits.MatchString(e) && !t.known(e) {
			t.rest += names.Norm(e)
		}
	}
	for _, feat := range []string{" feat. ", " feat ", " ft. ", " ft "} {
		if i := strings.Index(strings.ToLower(plain), feat); i > 0 && i < len(plain) {
			plain = plain[:i]
		}
	}
	// 「后来 钢琴版」「晴天 - Live」：版本写在末尾，没有括号。
	words := strings.FieldsFunc(plain, func(r rune) bool { return r == ' ' || r == '-' })
	for len(words) > 1 && t.known(words[len(words)-1]) {
		words = words[:len(words)-1]
	}
	t.core = names.Norm(strings.Join(words, ""))
	return t
}

// splitBrackets 把括号里的几段拿出来。开头就是括号的，括号里才是歌名。
func splitBrackets(s string) (plain string, extra []string) {
	const open, shut = "([{【《「", ")]}】》」"
	var p, e strings.Builder
	depth := 0
	for _, r := range s {
		switch {
		case strings.ContainsRune(open, r) && (depth > 0 || strings.TrimSpace(p.String()) != ""):
			depth++
		case strings.ContainsRune(shut, r) && depth > 0:
			if depth--; depth == 0 {
				extra = append(extra, e.String())
				e.Reset()
			}
		case depth > 0:
			e.WriteRune(r)
		default:
			p.WriteRune(r)
		}
	}
	if depth > 0 {
		extra = append(extra, e.String())
	}
	return p.String(), extra
}

// 谁都可能是的署名，同名歌多半不是同一首。
var anyone = map[string]bool{"": true, "群星": true, "华语群星": true, "未知": true, "未知歌手": true, "未知艺术家": true, "佚名": true,
	"variousartists": true, "various": true, "va": true, "unknown": true, "unknownartist": true}

// mvDirs 是歌旁边放视频的文件夹名。
var mvDirs = map[string]bool{"mv": true, "mvs": true, "video": true, "videos": true, "视频": true, "musicvideo": true, "musicvideos": true}

type songFile struct {
	i    int // 在 index.rows 里的位置
	stem string
}

// mvMatcher 用现成的曲库索引配歌，不另建整份表。
type mvMatcher struct {
	x      *index
	beside map[string][]songFile // 视频所在的和上一级的目录里有哪些歌
	titles map[int]songTitle
}

func newMVMatcher(x *index, vs []store.VideoRow) *mvMatcher {
	m := &mvMatcher{x: x, beside: map[string][]songFile{}, titles: map[int]songTitle{}}
	for _, v := range vs {
		if !strings.HasPrefix(v.Path, "/") {
			dir := path.Dir(v.Path)
			m.beside[dir] = nil
			if mvDirs[names.Norm(path.Base(dir))] {
				m.beside[path.Dir(dir)] = nil
			}
		}
	}
	if len(m.beside) == 0 {
		return m
	}
	add := func(i int, t store.TrackRow) {
		if t.GUID != "" {
			return
		}
		if dir := path.Dir(t.Path); m.wants(dir) {
			m.beside[dir] = append(m.beside[dir], songFile{i, audio.StripMediaExt(path.Base(t.Path))})
		}
	}
	for i, t := range x.rows {
		add(i, t)
		for _, twin := range x.twins[t.ID] {
			add(i, twin)
		}
	}
	return m
}

func (m *mvMatcher) wants(dir string) bool { _, ok := m.beside[dir]; return ok }

func videoStem(p string) string {
	base := path.Base(p)
	return strings.TrimSuffix(base, path.Ext(base))
}

// match 返回视频配上的歌，是 index.rows 里的位置。
func (m *mvMatcher) match(v store.VideoRow) []int {
	if v.Head == store.HeadRead && v.Video == "" {
		return nil // 只有声音
	}
	stem := videoStem(v.Path)
	dir := path.Dir(v.Path)
	hits := m.sameName(dir, stem)
	inMV := mvDirs[names.Norm(path.Base(dir))]
	if len(hits) == 0 && inMV {
		hits = m.sameName(path.Dir(dir), stem)
	}
	tidy := tidyStem(stem)
	if len(hits) == 0 {
		hits = m.credited(tidy)
	}
	if len(hits) == 0 {
		if inMV {
			dir = path.Dir(dir)
		}
		hits = m.sung(tidyName(path.Base(dir)), tidy)
	}
	return slices.DeleteFunc(hits, func(i int) bool { return !lengthFits(v.DurationMS, m.x.rows[i].DurationMS) })
}

// lengthFits：太短多半是预告，太长多半是整场。不知道长度的不拦。
func lengthFits(video, song int64) bool {
	if video <= 0 {
		return true
	}
	return video*2 >= song && video <= max(song*3, 15*60*1000)
}

// sameName 找目录里和视频同名的歌，再带上这首歌的其他几份。
func (m *mvMatcher) sameName(dir, stem string) []int {
	files := m.beside[dir]
	var hits []int
	fits := func(f songFile) bool { return versionsOf(m.x.rows[f.i].Title+" "+f.stem) == versionsOf(stem) }
	for _, f := range files {
		if strings.EqualFold(f.stem, stem) && fits(f) {
			hits = append(hits, f.i)
		}
	}
	if len(hits) == 0 {
		want := names.Norm(tidyStem(stem))
		for _, f := range files {
			if want != "" && names.Norm(tidyStem(f.stem)) == want && fits(f) {
				hits = append(hits, f.i)
			}
		}
		if !m.oneSong(hits) {
			return nil // 「01 后来」「09 后来」是两个人唱的
		}
	}
	out := slices.Clone(hits)
	for _, i := range hits {
		out = append(out, m.copies(i)...)
	}
	slices.Sort(out)
	return slices.Compact(out)
}

// copies 是同一首歌的其他几份：歌名、版本、歌手都一样。
func (m *mvMatcher) copies(i int) []int {
	a := m.x.rows[i]
	if anyone[names.Norm(a.Artist)] {
		return nil
	}
	var out []int
	for _, j := range m.x.byTitle[names.Norm(a.Title)] {
		b := m.x.rows[j]
		if m.title(i) == m.title(j) && names.SameArtist(a.Artist, b.Artist) && singers(a.Artist) == singers(b.Artist) {
			out = append(out, j)
		}
	}
	return out
}

func singers(credit string) (n int) {
	for range names.ArtistCredits(credit) {
		n++
	}
	return n
}

// title 是曲库里一首歌拆开的歌名。现场专辑里的歌常常只在专辑名上写着现场，也算现场。
func (m *mvMatcher) title(i int) songTitle {
	t, ok := m.titles[i]
	if !ok {
		title := m.x.rows[i].Title
		if strings.Contains(versionsOf(m.x.rows[i].Album), "live") {
			title += " (live)"
		}
		t = readTitle(title)
		m.titles[i] = t
	}
	return t
}

// oneSong 报告这些是不是同一首歌：歌名相同，唱的是同一位。
func (m *mvMatcher) oneSong(hits []int) bool {
	if len(hits) < 2 {
		return true
	}
	artists := make([]string, len(hits))
	for n, i := range hits {
		if m.title(i).core != m.title(hits[0]).core {
			return false
		}
		artists[n] = m.x.rows[i].Artist
	}
	return len(names.GroupSingers(artists)) <= 1
}

// credited 按「歌手 - 歌名」和「歌名 - 歌手」读文件名。名字里可能带横线，每个位置都试。
func (m *mvMatcher) credited(stem string) []int {
	var hits []int
	for i, r := range stem {
		if r == '-' {
			a, b := strings.TrimSpace(stem[:i]), strings.TrimSpace(stem[i+1:])
			hits = append(append(hits, m.sung(a, b)...), m.sung(b, a)...)
		}
	}
	slices.Sort(hits)
	if hits = slices.Compact(hits); !m.oneSong(hits) {
		return nil // 两种读法是两首歌
	}
	return hits
}

// sung 找这位歌手唱的这首歌。
func (m *mvMatcher) sung(artist, title string) []int {
	if anyone[names.Norm(artist)] || names.Norm(title) == "" {
		return nil
	}
	want := readTitle(title)
	rows := slices.Clone(m.x.byTitle[want.core])
	if full := names.Norm(title); full != want.core {
		rows = append(rows, m.x.byTitle[full]...)
	}
	slices.Sort(rows)
	var hits []int
	for _, i := range slices.Compact(rows) {
		got := m.title(i)
		if got.core == want.core && got.rest == want.rest && got.versions == want.versions &&
			(got.lang == "" || want.lang == "" || got.lang == want.lang) && names.SameArtist(m.x.rows[i].Artist, artist) {
			hits = append(hits, i)
		}
	}
	hits = m.sameLanguage(hits, want.lang)
	if !m.oneSong(hits) { // 「小鱼」可能是 DJ小鱼，也可能是 MC小鱼：只要名字一字不差的
		hits = slices.DeleteFunc(hits, func(i int) bool { return !names.ArtistMatchExact(m.x.rows[i].Artist, artist) })
		if !m.oneSong(hits) {
			return nil
		}
	}
	return hits
}

// sameLanguage 处理一首歌有几种语言的：写法完全一样的优先；分不清就不配。
func (m *mvMatcher) sameLanguage(hits []int, lang string) []int {
	langs := map[string]bool{}
	for _, i := range hits {
		langs[m.title(i).lang] = true
	}
	if len(langs) < 2 {
		return hits
	}
	return slices.DeleteFunc(hits, func(i int) bool { return m.title(i).lang != lang })
}
