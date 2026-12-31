package intent

import (
	"regexp"
	"strconv"
	"strings"
)

// ControlSleepTimer is voice-only. The command already stores the words needed
// to recover the delay, so neither a song title nor a new field is needed.
const ControlSleepTimer = "sleep_timer"

var (
	sleepPrefix = regexp.MustCompile(`^(?:小爱(?:同学)?[,，]?)?(?:请|麻烦)?(?:帮我|给我)?`)
	sleepAction = regexp.MustCompile(`[以之]?后[,，]?请?(?:帮我|给我)?(?:停止播放(?:音乐|歌曲)?|暂停(?:播放)?(?:音乐|歌曲)?|停止音乐|关[掉闭]?音乐|把音乐关[掉了]?)(?:吧|啊|呀)?$`)
	sleepCancel = regexp.MustCompile(`^(?:取消|关闭|关掉)(?:音乐)?睡眠定时(?:器)?(?:吧|啊|呀)?$`)
	sleepDigits = regexp.MustCompile(`[0-9] [0-9]`)
	// Time expressions before the action are different from “暂停五分钟”.
	deferredStop = regexp.MustCompile(`(?:分钟|小时|刻钟|秒钟?|点后|一会|待会|等会|定时|倒计时|提醒我).*(?:停|关音乐|关掉音乐|关闭音乐|关机)|(?:不要|别|不想)(?:暂停|停|关音乐|关掉音乐|关闭音乐)`)
)

// VoiceSleepMinutes accepts only a complete instruction. Zero is reserved for
// explicit cancellation. Keep signs, decimal points and title quotes intact.
func VoiceSleepMinutes(query string) (int, bool) {
	if !strings.Contains(query, "后") && !strings.Contains(query, "定时") {
		return 0, false
	}
	q := strings.Map(func(r rune) rune {
		if r >= '０' && r <= '９' {
			return r - '０' + '0'
		}
		return r
	}, query)
	q = strings.Join(strings.Fields(q), " ")
	if sleepDigits.MatchString(q) {
		return 0, false
	}
	q = strings.TrimRight(strings.ReplaceAll(q, " ", ""), "。.!！")
	q = sleepPrefix.ReplaceAllString(q, "")
	if sleepCancel.MatchString(q) {
		return 0, true
	}
	at := sleepAction.FindStringIndex(q)
	if at == nil {
		return 0, false
	}
	duration := strings.TrimPrefix(q[:at[0]], "在")
	switch duration {
	case "半小时", "半个小时":
		return 30, true
	case "一刻钟":
		return 15, true
	}
	hours, rest, ok := strings.Cut(duration, "小时")
	if !ok {
		return sleepMinutes(duration, 1440)
	}
	hours, half := strings.CutSuffix(hours, "个半")
	if !half {
		hours = strings.TrimSuffix(hours, "个")
	}
	h := sleepNumber(hours)
	if h < 1 || h > 24 {
		return 0, false
	}
	switch {
	case half && rest != "":
		return 0, false
	case half || rest == "半":
		return h*60 + 30, h < 24
	case rest == "":
		return h * 60, true
	default:
		m, valid := sleepMinutes(rest, 59)
		return h*60 + m, valid && h < 24
	}
}

func sleepMinutes(s string, limit int) (int, bool) {
	n, ok := strings.CutSuffix(s, "分钟")
	if !ok {
		return 0, false
	}
	m := sleepNumber(n)
	return m, m > 0 && m <= limit
}

var (
	sleepArabic  = regexp.MustCompile(`^[0-9]{1,4}$`)
	sleepChinese = regexp.MustCompile(`^(一千)?([一二两三四五六七八九]百)?(零)?([一二三四五六七八九]?十)?([一二两三四五六七八九])?$`)
)

// Reject ambiguous short forms such as 一百五 and 一千二.
func sleepNumber(s string) int {
	if sleepArabic.MatchString(s) {
		n, _ := strconv.Atoi(s)
		return n
	}
	m := sleepChinese.FindStringSubmatch(s)
	if m == nil {
		return 0
	}
	thousand, hundred, zero, ten, one := m[1], m[2], m[3], m[4], m[5]
	gap := thousand != "" && hundred == "" && (ten != "" || one != "") ||
		hundred != "" && ten == "" && one != ""
	if gap != (zero != "") || ten == "十" && (thousand != "" || hundred != "") || one == "两" && s != "两" {
		return 0
	}
	return sleepDigit(thousand)*1000 + sleepDigit(hundred)*100 + sleepDigit(ten)*10 + sleepDigit(one)
}

func sleepDigit(part string) int {
	for _, r := range part {
		return sleepValues[r]
	}
	return 0
}

var sleepValues = map[rune]int{'一': 1, '二': 2, '两': 2, '三': 3, '四': 4, '五': 5, '六': 6, '七': 7, '八': 8, '九': 9, '十': 1}
