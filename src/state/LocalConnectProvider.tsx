import React, {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
} from 'react';
import { AppState } from 'react-native';
import { LocalConnect, on } from '../native/LocalConnect';
import { DiscoveredHost, NativeError, Snapshot } from '../native/types';

const EMPTY: Snapshot = {
  role: 'none',
  server: { running: false, roomId: '', port: 0, addresses: [] },
  connection: { state: 'idle' },
  peer: { connected: false },
  call: { state: 'idle' },
  media: {
    micMuted: false,
    cameraOff: false,
    facing: 'front',
    speakerOn: true,
    remoteVideoOn: true,
    remoteAudioOn: true,
    hasRemoteVideo: false,
  },
  network: { connected: true, type: 'other', addresses: [] },
  discovering: false,
  hosts: [],
};

interface Ctx {
  state: Snapshot;
  lastError: NativeError | null;
  clearError(): void;
  /** Reasons the last call ended (rejected, remote hung up, ...). */
  notice: string | null;
  clearNotice(): void;
}

const LocalConnectContext = createContext<Ctx | null>(null);

export function LocalConnectProvider({ children }: { children: React.ReactNode }) {
  const [state, setState] = useState<Snapshot>(EMPTY);
  const [lastError, setLastError] = useState<NativeError | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const prevCall = useRef(EMPTY.call.state);

  const resync = useCallback(() => {
    LocalConnect.getSnapshot()
      .then(s => setState({ ...EMPTY, ...s }))
      .catch(() => {});
  }, []);

  useEffect(() => {
    resync();
    const offs = [
      on('serverState', server => setState(s => ({ ...s, server }))),
      on('connectionState', connection =>
        setState(s => ({ ...s, connection })),
      ),
      on('peerState', peer => setState(s => ({ ...s, peer }))),
      on('callState', call => {
        setState(s => ({ ...s, call }));
        if (call.state === 'ended' && prevCall.current !== 'idle') {
          setNotice(call.reason ?? 'Call ended');
        }
        prevCall.current = call.state;
      }),
      on('mediaState', media => setState(s => ({ ...s, media }))),
      on('networkState', network => setState(s => ({ ...s, network }))),
      on('hostFound', (h: DiscoveredHost) =>
        setState(s => ({
          ...s,
          hosts: [...s.hosts.filter(x => x.name !== h.name), h],
        })),
      ),
      on('hostLost', ({ name }) =>
        setState(s => ({ ...s, hosts: s.hosts.filter(x => x.name !== name) })),
      ),
      on('audioInterruption', e => {
        if (e.kind === 'lost') {
          setNotice(
            e.transient
              ? 'Audio interrupted (another app is using audio)'
              : 'Audio focus lost',
          );
        }
      }),
      on('error', setLastError),
    ];
    // Foreground/background: native owns the truth, so just resync on resume.
    const appSub = AppState.addEventListener('change', next => {
      if (next === 'active') {
        resync();
      }
    });
    return () => {
      offs.forEach(off => off());
      appSub.remove();
    };
  }, [resync]);

  // Stable identities: consumers use these as effect dependencies.
  const clearError = useCallback(() => setLastError(null), []);
  const clearNotice = useCallback(() => setNotice(null), []);
  const value = useMemo<Ctx>(
    () => ({ state, lastError, clearError, notice, clearNotice }),
    [state, lastError, notice, clearError, clearNotice],
  );
  return (
    <LocalConnectContext.Provider value={value}>
      {children}
    </LocalConnectContext.Provider>
  );
}

export function useLocalConnect(): Ctx {
  const ctx = useContext(LocalConnectContext);
  if (!ctx) {
    throw new Error('useLocalConnect must be used inside LocalConnectProvider');
  }
  return ctx;
}
