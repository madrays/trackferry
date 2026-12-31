package intent

import "testing"

func TestVoiceSleepTimer(t *testing.T) {
	for query, want := range map[string]int{
		"小爱同学，十五分钟后停止播放":        15,
		"15分钟后暂停":               15,
		"半小时后关音乐":               30,
		"一小时后停止播放":              60,
		"请在五分钟之后关闭音乐":           5,
		"小爱，请帮我 ２０ 分钟以后，暂停播放吧。": 20,
		"一个小时后把音乐关掉":            60,
		"一个半小时后关闭音乐":            90,
		"一小时半后暂停":               90,
		"两小时五分钟后停止播放音乐":         125,
		"一刻钟后暂停音乐":              15,
		"1分钟后停止播放":              1,
		"十分钟后暂停":                10,
		"一百零一分钟后停止播放":           101,
		"一千零一十分钟后暂停":            1010,
		"二十三小时五十九分钟后暂停":         1439,
		"24小时后关掉音乐":             1440,
		"一千四百四十分钟后暂停":           1440,
		"1440分钟后暂停":             1440,
		"取消睡眠定时":                0,
		"小爱同学，帮我取消睡眠定时器！":       0,
		"立刻取消睡眠定时":              0,
		"小爱，请帮我现在取消睡眠定时吧。":      0,
	} {
		if got, ok := VoiceSleepMinutes(query); !ok || got != want {
			t.Errorf("%q: minutes=%d, ok=%v, want %d", query, got, ok, want)
		}
		in := Spoken(query)
		if !in.Music() || in.Kind != KindControl || in.Control != ControlSleepTimer || in.Follow || Enough(query) || Silences(query) || IsAlarmDismiss(query) {
			t.Errorf("%q: unexpected control or immediate stop: %+v", query, in)
		}
		if Parse(query).Music() {
			t.Errorf("%q: typed title was treated as a command", query)
		}
	}
}

func TestVoiceSleepTimerRequiresExplicitAudioRequest(t *testing.T) {
	for _, query := range []string{
		"0分钟后暂停", "零小时后停止播放", "1441分钟后暂停", "25小时后暂停", "24小时1分钟后暂停",
		"一小时六十分钟后暂停", "999999999999999999999分钟后暂停", "一千四百四十一分钟后暂停",
		"一百五分钟后暂停", "一千二分钟后暂停", "十十分钟后暂停", "一十十分钟后暂停",
		"1.5分钟后暂停", "-5分钟后暂停", "小爱，－１５分钟后暂停", "1 5分钟后暂停", "5到10分钟后暂停",
		"十五分钟后停止", "十五分钟后关闭", "十五分钟后关机", "十五分钟后停止播放电视",
		"十五分钟后暂停客厅的音乐", "让卧室音箱十五分钟后暂停", "关掉电视的睡眠定时",
		"十五分钟后提醒我停止播放", "设置十五分钟倒计时", "十五分钟后叫我起床",
		"关闭闹钟", "取消十五分钟后响的闹钟", "十五分钟后暂停闹钟", "关闭睡眠时段",
		"睡眠时间段", "取消睡眠模式", "取消定时", "取消倒计时", "取消定时关机", "睡眠定时",
		"不要十五分钟后停止播放", "十五分钟后不要停止播放", "别取消睡眠定时", "不要关闭睡眠定时",
		"十五分钟后暂停吗", "15分钟后暂停？", "为什么取消睡眠定时", "取消睡眠定时以后",
		"待会儿暂停", "一会儿后停止播放", "十几分钟后暂停", "今晚十点后暂停", "十五分钟暂停",
		"《取消睡眠定时》", "《十五分钟后停止播放》", "播放十五分钟后停止播放", "我想听取消睡眠定时",
	} {
		if _, ok := VoiceSleepMinutes(query); ok || Spoken(query).Control == ControlSleepTimer {
			t.Errorf("unexpected timer for %q", query)
		}
	}
	for query, control := range map[string]string{"暂停": "pause", "停止播放": "stop", "关音乐": "stop", "晚安": "stop"} {
		if got := Spoken(query); got.Kind != KindControl || got.Control != control {
			t.Errorf("%q: %+v", query, got)
		}
	}
	for _, title := range []string{"十五分钟后停止播放", "取消睡眠定时", "立刻取消睡眠定时", "晚安", "五分钟后别放了"} {
		if got := Spoken("播放《" + title + "》"); got.Kind != KindSong || got.Title != title {
			t.Errorf("song title %q: %+v", title, got)
		}
	}
	if !IsAlarmDismiss("关闭闹钟") || !Silences("安静一点") || !Silences("暂停五分钟") {
		t.Error("lost immediate alarm or quiet command")
	}
}

func TestOnOtherKeepsImmediateCommands(t *testing.T) {
	for _, query := range []string{
		"停一下", "暂停五分钟", "小爱同学，先暂停 5 分钟吧", "暂停一个半小时", "停一会儿",
		"别放歌了", "不要放歌了", "把音乐停下来", "把音乐停一下", "把音乐停了", "停掉音乐", "我不想听了",
	} {
		if in := Spoken(query); in.Music() || !Silences(query) || IsAlarmDismiss(query) {
			t.Errorf("%q: want immediate quiet via OnOther, got %+v", query, in)
		}
	}
	for _, query := range []string{
		"闹钟别响了", "小爱同学关闭闹钟", "麻烦帮我把闹钟关了吧", "现在停掉闹钟", "别响了", "不要响了", "我知道了", "我起床了", "我起来了",
	} {
		if in := Spoken(query); in.Music() || !IsAlarmDismiss(query) {
			t.Errorf("%q: want immediate dismissal via OnOther, got %+v", query, in)
		}
	}
}
