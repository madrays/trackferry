import type { Session, SessionCan, SessionUser } from './api.ts';

/** 判断登录页是否显示用户名输入框。 */
export function shouldShowUsernameField(session: Pick<Session, 'multi_user'> | null | undefined): boolean {
  return !!session?.multi_user;
}

export interface SessionCapabilities {
  session: Session | null;
  user: SessionUser | null;
  can: SessionCan;
  isAdmin: boolean;
  canSettings: boolean;
  canManageAnyAlarm: boolean;
  canManageSpeakerAlarm: (deviceId: string) => boolean;
}

const defaultCan: SessionCan = {
  settings: true,
  alarm_devices: '*',
  manage_lists: 'all',
};

export function resolveSessionCapabilities(session: Session | null): SessionCapabilities {
  const can: SessionCan = session?.can ?? defaultCan;
  const user = session?.user ?? null;
  const isAdmin = user ? user.role === 'admin' : can.settings;
  const canSettings = !!can.settings && session?.experience?.mode !== 'local_player';
  const canManageAnyAlarm = can.alarm_devices === '*' || (Array.isArray(can.alarm_devices) && can.alarm_devices.length > 0);
  const canManageSpeakerAlarm = (deviceId: string) =>
    can.alarm_devices === '*' || (Array.isArray(can.alarm_devices) && can.alarm_devices.includes(deviceId));
  return { session, user, can, isAdmin, canSettings, canManageAnyAlarm, canManageSpeakerAlarm };
}

/**
 * 「此刻」能不能画出来。听歌状态和点歌记录只有能进设置的人拿得到；家人账号拿不到，
 * 只等记录（给的是空的）。本机已经有歌时，封面和播放控制不用等音箱记录。
 */
export function homeReady(p: { listen: boolean; tv: boolean; playingHere: boolean; canSettings: boolean; observer: boolean; commands: boolean }): boolean {
  if (p.listen || p.tv || p.playingHere) return true;
  return p.commands && (p.observer || !p.canSettings);
}
