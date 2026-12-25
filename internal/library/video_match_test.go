package library

import (
	"path"
	"slices"
	"strings"
	"testing"

	"trackferry/internal/store"
)

// 方案里的例子表：曲库和视频都是虚构的路径，歌手歌名只用来核对规则。
func matchIndex() *index {
	rows := []store.TrackRow{}
	for _, s := range []struct {
		path, title, artist, album string
		secs                       int64
	}{
		{"周杰伦/叶惠美/03 晴天.flac", "晴天", "周杰伦", "叶惠美", 269},
		{"合集/晴天.mp3", "晴天", "周杰伦", "华语精选", 268},
		{"周杰伦/现场/晴天 (Live).flac", "晴天 (Live)", "周杰伦", "现场", 290},
		{"周杰伦/叶惠美/05 七里香.flac", "七里香", "周杰伦", "叶惠美", 299},
		{"刘瑞琦/晴天.mp3", "晴天", "刘瑞琦", "翻唱集", 250},
		{"Beyond/海阔天空.flac", "海阔天空", "Beyond", "乐与怒", 326},
		{"信乐团/海阔天空.flac", "海阔天空", "信乐团", "海阔天空", 330},
		{"周杰伦/依然范特西/千里之外.flac", "千里之外", "周杰伦/费玉清", "依然范特西", 255},
		{"刘若英/后来.flac", "后来", "刘若英", "我等你", 341},
		{"刘若英/后来 (伴奏).flac", "后来 (伴奏)", "刘若英", "我等你", 341},
		{"五月天/倔强.flac", "倔强", "五月天", "神的孩子都在跳舞", 262},
		{"A-Lin/给我一个理由忘记.flac", "给我一个理由忘记", "A-Lin", "寂寞不痛", 283},
		{"邓紫棋/泡沫.flac", "泡沫", "G.E.M.邓紫棋", "Xposed", 258},
		{"张学友/吻别.flac", "吻别", "张学友", "吻别", 300},
		{"Imagine Dragons/Demons.flac", "Demons", "Imagine Dragons", "Night Visions", 177},
		// 表以外的几种
		{"Daft Punk/One More Time.flac", "One More Time", "Daft Punk", "Discovery", 320},
		{"某某/双语(国语).flac", "双语(国语)", "某某", "", 200},
		{"某某/双语(粤语).flac", "双语(粤语)", "某某", "", 200},
		{"甲/01 同名.flac", "同名", "歌手甲", "合辑", 200},
		{"甲/09 同名.flac", "同名", "歌手乙", "合辑", 200},
		{"现场/倔强.flac", "倔强", "五月天", "诺亚方舟演唱会", 262},
		{"DJ小鱼/夜路.flac", "夜路", "DJ小鱼", "", 200},
		{"MC小鱼/夜路.flac", "夜路", "MC小鱼", "", 200},
		{"群星/祝福.flac", "祝福", "群星", "", 200},
		{"互换/a.flac", "南风", "北岸", "", 200},
		{"互换/b.flac", "北岸", "南风", "", 200},
		{"影视/远山.flac", "远山 (电视剧《虚构》主题曲)", "歌手甲", "", 200},
	} {
		rows = append(rows, store.TrackRow{ID: int64(len(rows) + 1), Path: s.path, Root: path.Dir(s.path), Title: s.title, Artist: s.artist, Album: s.album, DurationMS: s.secs * 1000, Tagged: true})
	}
	return newIndex(rows)
}

func TestMatchVideos(t *testing.T) {
	x := matchIndex()
	min := int64(60 * 1000)
	for _, c := range []struct {
		video  string
		length int64
		want   []string
	}{
		{"周杰伦/叶惠美/03 晴天.mp4", 0, []string{"周杰伦/叶惠美/03 晴天.flac", "合集/晴天.mp3"}},
		{"周杰伦/叶惠美/MV/03 晴天.mkv", 0, []string{"周杰伦/叶惠美/03 晴天.flac", "合集/晴天.mp3"}},
		{"MV/周杰伦 - 晴天.mp4", 5 * min, []string{"周杰伦/叶惠美/03 晴天.flac", "合集/晴天.mp3"}},
		{"MV/晴天-周杰伦【官方MV】1080P.mp4", 0, []string{"周杰伦/叶惠美/03 晴天.flac", "合集/晴天.mp3"}},
		{"MV/周杰伦/晴天.mp4", 0, []string{"周杰伦/叶惠美/03 晴天.flac", "合集/晴天.mp3"}},
		{"MV/周杰伦 - 晴天 (Live).mp4", 0, []string{"周杰伦/现场/晴天 (Live).flac"}},
		{"合集/晴天 (Live).mp4", 0, nil},
		{"MV/晴天.mp4", 0, nil},
		{"MV/海阔天空.mp4", 0, nil},
		{"MV/刘瑞琦 - 晴天.mp4", 0, []string{"刘瑞琦/晴天.mp3"}},
		{"MV/A-Lin-给我一个理由忘记.mp4", 0, []string{"A-Lin/给我一个理由忘记.flac"}},
		{"MV/Beyond - 海阔天空 4K 60fps.mkv", 0, []string{"Beyond/海阔天空.flac"}},
		{"MV/费玉清 - 千里之外.mp4", 0, []string{"周杰伦/依然范特西/千里之外.flac"}},
		{"MV/邓紫棋 - 泡沫 Official Music Video.webm", 0, []string{"邓紫棋/泡沫.flac"}},
		{"KTV/张学友-吻别-国语-流行.mpg", 0, []string{"张学友/吻别.flac"}},
		{"MV/刘若英 - 后来 (伴奏).mp4", 0, []string{"刘若英/后来 (伴奏).flac"}},
		{"MV/刘若英 - 后来 钢琴版.mp4", 0, nil},
		{"MV/Imagine Dragons - Demons (Official Video).mp4", 0, []string{"Imagine Dragons/Demons.flac"}},
		{"MV/五月天 - 倔强.mp4", 130 * min, nil},
		{"MV/五月天 - 倔强.mp4", 20 * 1000, nil},
		{"演唱会/五月天 诺亚方舟演唱会.mkv", 0, nil},
		{"MV/周杰伦 - 晴天+七里香.mp4", 0, nil},
		{"MV/周杰伦 - 七里香 预告.mp4", 0, nil},
		{"MV/五月天 - 倔犟.mp4", 0, nil},
		// 表以外：容易配错的几种
		{"MV/Daft Punk - One More Time.mp4", 0, []string{"Daft Punk/One More Time.flac"}},
		{"MV/某某 - 双语.mp4", 0, nil},
		{"MV/某某 - 双语 粤语.mp4", 0, []string{"某某/双语(粤语).flac"}},
		{"甲/同名.mp4", 0, nil},
		{"甲/09 同名.mp4", 0, []string{"甲/09 同名.flac"}},
		{"现场/倔强.mp4", 0, []string{"现场/倔强.flac"}},
		{"MV/五月天 - 倔强.mp4", 0, []string{"五月天/倔强.flac"}},
		{"MV/小鱼 - 夜路.mp4", 0, nil},
		{"MV/群星 - 祝福.mp4", 0, nil},
		{"MV/南风 - 北岸.mp4", 0, nil},
		{"MV/歌手甲 - 远山.mp4", 0, []string{"影视/远山.flac"}},
		{"/vol1/我的视频/周杰伦/晴天.mp4", 0, []string{"周杰伦/叶惠美/03 晴天.flac", "合集/晴天.mp3"}},
		{"MV/.mp4", 0, nil},
		{"MV/ - .mp4", 0, nil},
	} {
		v := store.VideoRow{Path: c.video, DurationMS: c.length}
		var got []string
		for _, i := range newMVMatcher(x, []store.VideoRow{v}).match(v) {
			got = append(got, x.rows[i].Path)
		}
		if !slices.Equal(got, c.want) {
			t.Errorf("%s（%d 秒）\n  配到 %s\n  应是 %s", c.video, c.length/1000, strings.Join(got, "、"), strings.Join(c.want, "、"))
		}
	}
}
