import type { Session } from './api';

export function avatarKey(session: Session | null) {
  const id = session?.user?.id;
  return session?.authenticated && session.server_id?.trim() && id && id > 0
    ? `trackferry.avatar.${session.server_id}:${id}` : '';
}

export function readAvatar(key: string) {
  try { return key ? localStorage.getItem(key) ?? '' : ''; } catch { return ''; }
}

export function saveAvatar(key: string, value: string) {
  if (!key) return false;
  try {
    if (value) localStorage.setItem(key, value);
    else localStorage.removeItem(key);
    dispatchEvent(new Event('trackferry:avatar'));
    return true;
  } catch { return false; }
}
