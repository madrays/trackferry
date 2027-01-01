import { createContext, useContext, useEffect, type ReactNode } from 'react';
import { PlaylistToast, useToast } from './components/Toast';
import type { Session } from './api';
import { resolveSessionCapabilities, type SessionCapabilities } from './permissions';

export type SessionInfo = SessionCapabilities;
export const buildSessionInfo = resolveSessionCapabilities;

const SessionCtx = createContext<SessionInfo>(resolveSessionCapabilities(null));

export function SessionProvider({ session, children }: { session: Session | null; children: ReactNode }) {
  const [toast, say] = useToast('batch-progress');
  useEffect(() => say(null), [say, session?.server_id, session?.user?.id, session?.experience?.mode]);
  return <SessionCtx.Provider value={resolveSessionCapabilities(session)}>
    <PlaylistToast.Provider value={say}>{children}{toast}</PlaylistToast.Provider>
  </SessionCtx.Provider>;
}

export function useSession(): SessionInfo {
  return useContext(SessionCtx);
}
