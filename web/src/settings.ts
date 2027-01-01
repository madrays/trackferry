import type { Place } from './nav.ts';

export interface SettingItem {
  id: string;
  title: string;
  aliases: string[];
  tabs?: SettingItem[];
  fields?: SettingItem[];
  page?: Place['page'];
}
export type SettingGroup = { title: string; items: SettingItem[] };
type Access = {
  admin: boolean; alarms: boolean; mode?: boolean; local?: boolean;
  eq: boolean; timer: boolean; order?: boolean; editAddress?: boolean;
};

const item = (id: string, title: string, words = '', extra?: Partial<SettingItem>): SettingItem =>
  ({ id, title, aliases: words ? words.split('|') : [], ...extra });

/** 先选出能用的条目，再从同一顺序生成正文、导航和搜索。组名为空的是固定页尾。 */
export function visibleSettingGroups({ admin, alarms, mode, local, eq, timer, order, editAddress }: Access): SettingGroup[] {
  const manage = admin && !local;
  const account = item('password', '我的账号', '账号与成员|account-family|管理密码|修改密码|退出登录|个人资料|播放与账号|播放设置', {
    fields: [item('sessions', '登录设备', '我的设备|踢下线|移除登录设备')],
  });
  const groups: SettingGroup[] = [
    { title: '曲库', items: manage ? [
      item('library-sources', '曲库来源', '曲库服务器|更多曲库|音乐服务器|Subsonic|servers|整库接入', { tabs: [
        item('feiniu', '飞牛音乐', '飞牛|局域网发现|访问码'), item('navidrome', 'Navidrome'),
        item('jellyfin', 'Jellyfin', 'API 密钥'), item('emby', 'Emby', 'API 密钥'),
      ] }),
      item('folder', '音乐文件夹', '主文件夹|添加文件夹|整体搬迁|恢复安装路径|未收录文件'),
      item('sync', '同步与扫描', '定时扫描|自动扫描|自动同步|立即扫描|立即同步|同步周期'),
      ...(order ? [item('order', '来源顺序', '同一首歌几处都有时|重复|优先顺序')] : []),
      item('lists', '收藏和歌单', '收藏与歌单|新歌单默认位置|复制收藏'),
      item('folders-view', '文件夹视图', '按文件夹浏览'),
      item('mv', 'MV 文件夹', 'MV|视频文件夹'),
    ] : [] },
    { title: '播放', items: [
      ...(mode ? [item('experience', '使用模式', '体验模式|纯听|全功能')] : []),
      item('quality', '音质', '音质与音效|本机音质|网页播放|在家音质|在外音质|原文件|码率|播放设置|播放与账号', { fields: [
        ...(!local ? [item('codec', '转码格式', '编码|转成|AAC|MP3')] : []),
        ...(manage ? [item('cast-format', '投屏格式', '电视|投屏|投放|无损转 MP3'), item('online-quality', '在线音质', '省流量')] : []),
      ] }),
      ...(eq ? [item('eq', '均衡器', '音效|音质与音效|音效预设')] : []),
      item('preload', '预加载与缓存', '网络状况|提前准备下一首|临时缓存上限|清理临时缓存', {
        fields: [item('preload-time', '预加载时机', '弱网|常规')],
      }),
      ...(manage ? [item('playing', '连续播放', '语音与点歌|speaker-voice|单曲播完|随机音乐来源|按列表播放', {
        fields: [item('hours', '音箱自动续播时长', '最长放多久')],
      })] : []),
      ...(timer ? [item('timer', '睡眠定时', '定时关闭|倒计时|取消定时')] : []),
      item('lyrics', '歌词与画面', local ? '歌词大小|字号|热评气泡|飘在画面上' : '热评气泡|飘在画面上'),
    ] },
    { title: '小爱音箱', items: local ? [] : [
      ...(manage ? [
        item('xiaomi', '小米账号', '音箱连接|小米账号与取歌地址|speaker-link|关联账号|扫码登录'),
        item('address', '音箱取歌地址', '取歌地址|音箱地址|音箱连接|小米账号与取歌地址|speaker-link|回连检测'),
        item('speakers', '音箱', '音箱与接管|压制|接管模式|接入模式|压住小爱|取歌线路|WMA 转 MP3|无损转 MP3|接管测试', { page: 'speakers' }),
        item('stereo', '立体声组合', '主副音箱|立体声|配对音箱', { page: 'speakers' }),
      ] : []),
      ...(alarms ? [item('alarms', '音乐闹钟', '闹钟|响铃|工作日|调休|法定节假日', { page: 'speakers' })] : []),
      ...(manage ? [
        item('speaker-voice', '语音与点歌', '', { tabs: [
          item('listen', '听歌识别', '睡眠时段|读取间隔|多久读一次|限流'),
          item('voice-format', '点歌格式', '点歌优先格式|无损优先|MP3 优先'),
          item('non-music', '非音乐放行词', '非音乐放行|放行关键词|内置放行词'),
        ] }),
        item('ai', 'AI 问答', '语音问答|大模型|MiMo|回答模型', { page: 'speakers', fields: [
          item('ai-prompt', '说话方式', '说话风格|助手身份'), item('ai-voice', '播报声音', '语音模型|音色'),
          item('ai-music', '找歌与点歌', 'AI 点歌'), item('ai-devices', '启用音箱', '进入口令|继续收音'), item('ai-history', '运行记录'),
        ] }),
      ] : []),
      item('say', '怎么说', 'AI 点歌|口令|点歌示例', { page: 'say' }),
      ...(manage ? [item('flow', '流转', '听歌动态|实时点歌流转|点歌记录|试一句', { page: 'flow' })] : []),
      item('announce', '传声', '对讲|播报|提示音|传声音量'),
    ] },
    { title: '找歌', items: [
      ...(manage ? [item('sources', '在线音源', '外部找歌|find-sources|在线音源与热评|comments|会员|VIP|会员优先|网易云音乐|补全封面和歌词')] : []),
      item('members', '显示会员歌曲', '会员|VIP'),
      ...(manage ? [
        item('servers', 'Subsonic 服务器', '音乐服务器|Subsonic|外部找歌|find-sources|sources|添加服务器|自定义角标|缓存格式'),
        item('acquire', '转存', '下载转存|转存与热评|find-extra|转存任务|存到哪里|转存音质|内嵌封面|内嵌歌词'),
        item('comments', '歌曲热评', '转存与热评|find-extra|在线音源与热评|翻唱版'),
      ] : []),
    ] },
    { title: '设备与安全', items: [
      item('connection', '连接', '当前线路' + (manage && editAddress ? '|在外连接|在外面也想听|公网地址|服务器与成员|曲库连接|在家地址|在外地址' : '')),
      item('me', '这台设备', local ? '设备名称' : '设备名称|清空本机播放列表'),
      item('appearance', '外观', '外观与窗口|外观与主题|日间主题|夜间主题|跟随系统'),
      ...(manage ? [
        item('account-family', '账号与成员', '', { tabs: [account, item('family', '家庭成员', '家庭成员与权限|闹钟授权|添加成员|重设密码' + (mode ? '|成员播放权限' : ''))] }),
        item('brand', '界面形象', '家庭形象|自定义图片'),
        item('tv', '电视和投放', '电视|投屏|投放|配对码|DLNA|Chromecast', { page: 'tv' }),
        item('automation-push', '联动与推送', '联动与推送音频', { tabs: [
          item('home', 'Home Assistant', 'HA|家庭联动'), item('hooks', '事件推送', 'Webhook|推送目标|消息模板'),
          item('push', '推送音频', '插播音频|对讲|播报|免打扰'),
        ] }),
        item('ops-storage', '空间与维护', 'storage', { tabs: [
          item('storage', '缓存与空间', '服务器缓存上限|线上听过的歌留一份|转码文件|清空缓存'),
          item('logs', '运行日志与诊断', '运行日志|日志与诊断|服务端诊断|日志级别|诊断包'),
          item('backup', '备份与恢复', '配置备份与恢复|导出备份|导入恢复'),
        ] }),
      ] : [account]),
    ] },
    { title: '', items: [item('about', '关于', '关于 TrackFerry|版本与更新|当前版本|应用更新|赞赏与交流|微信群|QQ群', { fields: [
      ...(manage ? [item('update-proxy', '更新代理', '设置代理'), item('update', '服务端更新', '检查更新|抢先更新')] : []),
      item('downloads', '下载客户端', '所有版本|iOS 内测'), item('partners', '同路人', '登船证', { page: 'partners' }),
    ] })] },
  ];
  return groups.filter((group) => group.items.length);
}

const normalize = (s: string) => s.normalize('NFKC').toLowerCase().replace(/[\s_\-‐‑–—]+/g, '');

export function settingTargets(groups: SettingGroup[]) {
  return groups.flatMap(({ title: group, items }) => items.flatMap((row) => {
    const deck = row.tabs && row.id !== 'library-sources';
    const entries = deck ? row.tabs! : [row, ...row.tabs ?? []];
    return entries.flatMap((entry) => [entry, ...entry.fields ?? []].map((field) => {
      const context = deck ? [row.id, row.title, ...row.aliases] : [];
      const aliases = [field.id, ...field.aliases, ...context];
      const path = [group, row.title, entry !== row && entry.title, field !== entry && field.title].filter(Boolean).join(' › ');
      const words = [path, ...aliases, group === '小爱音箱' ? '音箱与语音' : ''].map(normalize);
      const page = field.page ?? entry.page ?? 'account';
      const place: Place = { page, id: page === 'account' || page === 'speakers' && field.id !== 'speakers' ? field.id : undefined };
      return { id: field.id, title: field.title, group, row: row.id, entry: entry.id, path, words, aliases, place };
    }));
  }));
}
export type SettingTarget = ReturnType<typeof settingTargets>[number];

export function findSetting(targets: SettingTarget[], id: string) {
  id = id.replaceAll('_', '-');
  return targets.find((t) => t.id === id) ?? targets.find((t) => t.row === id) ?? targets.find((t) => t.aliases.includes(id));
}

export function searchSettings(targets: SettingTarget[], query: string) {
  const keys = query.trim().split(/\s+/).map(normalize).filter(Boolean);
  if (!keys.length) return [];
  const exact = keys.join('');
  return targets.flatMap((target) => {
    const title = normalize(target.title);
    const aliases = target.aliases.map(normalize);
    if (!keys.every((key) => target.words.some((word) => word.includes(key)))) return [];
    const score = title === exact ? 0 : aliases.includes(exact) ? 1
      : [title, ...aliases].some((s) => s.startsWith(exact)) ? 2 : 3;
    return [{ target, score }];
  }).sort((a, b) => a.score - b.score).map(({ target }) => target);
}
