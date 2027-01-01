import { useState } from 'react';
import { useSession } from './session';
import { localPlayer, playerScope } from './experience';
import { currentSearchMembers, readSearchMembers, searchMembersKey } from './search-results';

export function useSearchMembers() {
  const { session } = useSession();
  const key = searchMembersKey(session?.server_id, session?.user?.id, localPlayer() ? playerScope() : undefined);
  const [pref, setPref] = useState(() => ({ key, value: readSearchMembers(key) }));
  return [currentSearchMembers(pref, key), (value: boolean) => {
    setPref({ key, value });
    try { localStorage.setItem(key, value ? '1' : '0'); } catch { /* 只在这次生效 */ }
  }] as const;
}
