import type { Place } from './nav.ts';

/** 设置目录的行图标，统一使用 24 × 24 线稿。 */
export const settingIcons: Record<string, string> = {
  'library-sources': 'M4 5v14m4-14v14m4-14v14m3-13 5 12M3 20h18',
  folder: 'M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z M15 14.5V10l3 1m-3 3.5a2.2 1.8 0 1 1-4.4 0 2.2 1.8 0 1 1 4.4 0Z',
  sync: 'M4 10a8 8 0 0 1 14-4l2 2m0-5v5h-5M20 14a8 8 0 0 1-14 4l-2-2m0 5v-5h5',
  order: 'M7 20V4m-4 4 4-4 4 4m6-4v16m-4-4 4 4 4-4',
  lists: 'M3 6h16M3 11h8M3 16h6m7 4-4-4.5c-2.5-3.5 2-6 4-3 2-3 6.5-.5 4 3.0Z',
  'folders-view': 'M4 4h6v5H4zM7 9v9h6M7 12h6m0-3h7v5h-7zm0 7h7v5h-7z',
  mv: 'M3 6h18v13H3zM3 10h18M7 6l2 4m3-4 2 4m3-4 2 4m-9 2v5l4-2.5z',
  experience: 'M4 7h16l-4-4m4 14H4l4 4',
  quality: 'M3 10v4m4-8v12m5-15v18m5-15v12m4-8v4',
  eq: 'M5 3v9m0 5v4m7-18v4m0 5v9m7-18v10m0 5v3M2.5 12h5v5h-5zM9.5 7h5v5h-5zM16.5 13h5v5h-5z',
  preload: 'M4 12V6.5a8 3 0 0 1 16 0v4M4 6.5a8 3 0 0 0 16 0M4 12a8 3 0 0 0 7 3M4 12v5.5a8 3 0 0 0 7 3M17 12v9m-3-3 3 3 3-3',
  playing: 'M4 12V9a3 3 0 0 1 3-3h12l-3-3m4 9v3a3 3 0 0 1-3 3H5l3 3m2-12v6l5-3z',
  timer: 'M20.5 14A9 9 0 0 1 10 3.5 9 9 0 1 0 20.5 14ZM15 5h4l-4 4h4',
  lyrics: 'M5 4h14a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2ZM6 12h4m3 0h5M6 16h7m3 0h2',
  xiaomi: 'M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18ZM12 13a3 3 0 1 0 0-6 3 3 0 0 0 0 6Zm-6 5a6.5 6.5 0 0 1 12 0',
  address: 'M10 14a4.5 4.5 0 0 0 6.4 0l3-3a4.5 4.5 0 0 0-6.4-6.4l-1.2 1.2M14 10a4.5 4.5 0 0 0-6.4 0l-3 3a4.5 4.5 0 0 0 6.4 6.4l1.2-1.2',
  speakers: 'M7 3h10a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2ZM12 7h.01M12 17.5a3.5 3.5 0 1 0 0-7 3.5 3.5 0 0 0 0 7Z',
  stereo: 'M3 5h7v14H3zM14 5h7v14h-7zM6.5 9h.01M17.5 9h.01M8 14a1.5 1.5 0 1 1-3 0 1.5 1.5 0 1 1 3 0ZM19 14a1.5 1.5 0 1 1-3 0 1.5 1.5 0 1 1 3 0Z',
  alarms: 'M12 20a7.5 7.5 0 1 0 0-15 7.5 7.5 0 1 0 0 15ZM12 9v4l2.5 1.5M3 7l4-4m10 0 4 4M7 19l-1 2m11-2 1 2',
  'speaker-voice': 'M9 6a3 3 0 0 1 6 0v6a3 3 0 0 1-6 0ZM5 11a7 7 0 0 0 14 0m-7 7v3m-3 0h6',
  ai: 'M10 5c.5 5 2.5 7 8 8-5.5 1-7.5 3-8 8-1-5-3-7-8-8 5-1 7-3 8-8ZM18 2v6m-3-3h6m-2 12v4m-2-2h4',
  say: 'M5 4h14a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2h-8l-5 4v-4H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2ZM7 10h.1m4.9 0h.1m4.9 0h.1',
  flow: 'M6 8a2 2 0 1 0 0-4 2 2 0 0 0 0 4ZM8 6h9a3 3 0 0 1 0 6H7a3 3 0 0 0 0 6h12m-3-3 3 3-3 3',
  announce: 'M3 10h5l10-6v16L8 14H3zM8 10v4l2 6H7l-2-6m16-4v4',
  sources: 'M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18ZM3 12h18M12 3c-5 5-5 13 0 18 5-5 5-13 0-18Z',
  members: 'M3 7l5 4 4-7 4 7 5-4-2 10H5zM6 20h12',
  servers: 'M4 4h16v6H4zM4 14h16v6H4zM7 7h.1M7 17h.1M11 7h6m-6 10h6',
  acquire: 'M12 3v12m-5-5 5 5 5-5M4 15v3a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-3',
  comments: 'M5 4h14a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2h-4l-3 3-3-3H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2Zm7 11-4-4c-2-3 2-5 4-2 2-3 6-1 4 2z',
  connection: 'M2 9a16 16 0 0 1 20 0M5 12.5a11.5 11.5 0 0 1 14 0M8 16a6.5 6.5 0 0 1 8 0m-4 3h.1',
  me: 'M8 3h8a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2ZM11 17.5h2',
  appearance: 'M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18ZM12 3v18m3-15v12m3-10v8',
  password: 'M5 10h14v10H5zM8 10V7a4 4 0 0 1 8 0v3M12 14v2',
  'account-family': 'M9 12a4 4 0 1 0 0-8 4 4 0 0 0 0 8Zm-7 8a7 6 0 0 1 14 0M16 5a3.5 3.5 0 0 1 0 7m1 3a5 5 0 0 1 5 5',
  brand: 'M3 7l5 3c4-6 10-5 14 2-4 7-10 8-14 2l-5 3 1-5zm13 0c-3 3-3 7 0 10m1-6h.1',
  tv: 'M4 5h16a1 1 0 0 1 1 1v10a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V6a1 1 0 0 1 1-1ZM12 17v3m-4 0h8',
  'automation-push': 'M8 5h8v6a4 4 0 0 1-8 0ZM10 5V2m4 3V2m-2 13v2a4 4 0 0 0 8 0v-3M6 8h12',
  'ops-storage': 'M20 5a5 5 0 0 1-6 7l-7.5 7.5a2 2 0 0 1-3-3L11 9a5 5 0 0 1 7-6l-3 3 3 2z',
  about: 'M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18ZM12 7.5h.1M11 11h1v5m-1 0h2',
};

export interface SettingItem {
  note?: string;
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
  const account = item('password', '我的账号', '账号与成员|account-family|管理密码|修改密码|退出登录|个人资料|本机头像|播放与账号|播放设置', {
    fields: [item('sessions', '登录设备', '我的设备|踢下线|移除登录设备')],
  });
  const groups: SettingGroup[] = [
    { title: '曲库', items: manage ? [
      item('library-sources', '曲库来源', '曲库服务器|更多曲库|音乐服务器|Subsonic|servers|整库接入', { note: '接入飞牛等曲库服务器', tabs: [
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
      ...(mode ? [item('experience', '使用模式', '体验模式|纯听|全功能', { note: '选择全功能或纯听模式' })] : []),
      item('quality', '音质', '音质与音效|本机音质|网页播放|在家音质|在外音质|原文件|码率|播放设置|播放与账号', { fields: [
        ...(!local ? [item('codec', '转码格式', '编码|转成|AAC|MP3')] : []),
        ...(manage ? [item('cast-format', '投屏格式', '电视|投屏|投放|无损转 MP3'), item('online-quality', '在线音质', '省流量'), item('cache-format', '服务器缓存格式', '存到本机的格式')] : []),
      ] }),
      ...(eq ? [item('eq', '均衡器', '音效|音质与音效|音效预设|响度均衡|切歌淡化|实时音波')] : []),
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
        item('speakers', '音箱', '音箱与接管|压制|接管模式|接入模式|压住小爱|取歌线路|WMA 转 MP3|无损转 MP3|接管测试', { note: '接入、接管和逐台转码', page: 'speakers' }),
        item('stereo', '立体声组合', '主副音箱|立体声|配对音箱', { note: '配对音箱，试听左右声道', page: 'speakers' }),
      ] : []),
      ...(alarms ? [item('alarms', '音乐闹钟', '闹钟|响铃|工作日|调休|法定节假日', { note: '设置响铃时间和音乐', page: 'speakers' })] : []),
      ...(manage ? [
        item('speaker-voice', '语音与点歌', '', { note: '识别、格式与放行词', tabs: [
          item('listen', '听歌识别', '睡眠时段|读取间隔|多久读一次|限流'),
          item('voice-format', '点歌格式', '点歌优先格式|无损优先|MP3 优先'),
          item('non-music', '非音乐放行词', '非音乐放行|放行关键词|内置放行词'),
        ] }),
        item('ai', 'AI 问答', '语音问答|大模型|MiMo|回答模型', { note: '回答模型、播报声音和口令', page: 'speakers', fields: [
          item('ai-prompt', '说话方式', '说话风格|助手身份'), item('ai-voice', '播报声音', '语音模型|音色'),
          item('ai-music', '找歌与点歌', 'AI 点歌'), item('ai-devices', '启用音箱', '进入口令|继续收音'), item('ai-history', '运行记录'),
        ] }),
      ] : []),
      item('say', '怎么说', 'AI 点歌|口令|点歌示例', { note: '口令示例，写一句试试', page: 'say' }),
      ...(manage ? [item('flow', '流转', '听歌动态|实时点歌流转|点歌记录|试一句', { note: '查看每次点歌的处理经过', page: 'flow' })] : []),
      item('announce', '传声', '对讲|播报|提示音|传声音量', { note: '选好音箱，按住说话' }),
    ] },
    { title: '找歌', items: [
      ...(manage ? [item('sources', '在线音源', '外部找歌|find-sources|在线音源与热评|comments|会员|VIP|会员优先|网易云音乐|补全封面和歌词')] : []),
      item('members', '显示会员歌曲', '会员|VIP'),
      ...(manage ? [
        item('servers', 'Subsonic 服务器', '音乐服务器|Subsonic|外部找歌|find-sources|sources|添加服务器|自定义角标|缓存格式|听过的存到本机|存到本机'),
        item('acquire', '转存到曲库', '转存|全部转存|全部补齐|下载转存|转存与热评|find-extra|转存任务|存到哪里|转存音质|内嵌封面|内嵌歌词'),
        item('comments', '歌曲热评', '转存与热评|find-extra|在线音源与热评|翻唱版'),
      ] : []),
    ] },
    { title: '设备与安全', items: [
      item('connection', '连接', '当前线路' + (manage && editAddress ? '|在外连接|在外面也想听|公网地址|服务器与成员|曲库连接|在家地址|在外地址' : '')),
      item('me', '这台设备', local ? '设备名称' : '设备名称|清空本机播放列表'),
      item('appearance', '外观', '外观与窗口|外观与主题|日间主题|夜间主题|跟随系统'),
      ...(manage ? [
        item('account-family', '账号与成员', '', { note: '密码与权限', tabs: [account, item('family', '家庭成员', '家庭成员与权限|闹钟授权|添加成员|重设密码' + (mode ? '|成员播放权限' : ''))] }),
        item('brand', '界面形象', '家庭形象|自定义图片'),
        item('tv', '电视和投放', '电视|投屏|投放|配对码|DLNA|Chromecast', { note: '配对电视，管理投放设备', page: 'tv' }),
        item('automation-push', '联动与推送', '联动与推送音频', { note: '家庭联动和消息通知', tabs: [
          item('home', 'Home Assistant', 'HA|家庭联动'), item('hooks', '事件推送', 'Webhook|推送目标|消息模板'),
          item('push', '推送音频', '插播音频|对讲|播报|免打扰'),
        ] }),
        item('ops-storage', '空间与维护', 'storage', { note: '缓存、日志和备份', tabs: [
          item('storage', '缓存与空间', '服务器缓存|离线缓存|服务器缓存上限|线上听过的歌留一份|转码文件|清空缓存'),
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
