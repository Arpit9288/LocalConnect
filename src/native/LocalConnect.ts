import {
  NativeEventEmitter,
  NativeModules,
  EmitterSubscription,
} from 'react-native';
import { EVENT_NAMES, EventMap, EventName, ServerInfo, Snapshot } from './types';

interface NativeLocalConnect {
  // Host
  startLocalServer(port: number): Promise<ServerInfo>;
  stopLocalServer(): Promise<void>;
  // Client
  startDiscovery(): Promise<void>;
  stopDiscovery(): Promise<void>;
  connectToHost(ip: string, port: number): Promise<void>;
  reconnect(): Promise<void>;
  disconnect(): Promise<void>;
  // Call
  startVideoCall(): Promise<void>;
  acceptCall(): Promise<void>;
  rejectCall(): Promise<void>;
  endCall(): Promise<void>;
  // Media
  switchCamera(): Promise<string>;
  toggleMicrophone(): Promise<boolean>;
  toggleCamera(): Promise<boolean>;
  setSpeakerphone(on: boolean): Promise<void>;
  // State
  getSnapshot(): Promise<Snapshot>;
  // NativeEventEmitter plumbing
  addListener(eventName: string): void;
  removeListeners(count: number): void;
}

const native = NativeModules.LocalConnect as NativeLocalConnect | undefined;

if (!native) {
  throw new Error(
    'LocalConnect native module is not linked. Rebuild the Android app.',
  );
}

type Listener<K extends EventName> = (payload: EventMap[K]) => void;

/**
 * One native subscription per event for the whole JS runtime; consumers attach
 * to a plain Set. This makes duplicate native listeners impossible (even with
 * Fast Refresh or multiple mounted hooks) and gives unsubscribe-by-closure.
 */
const emitter = new NativeEventEmitter(NativeModules.LocalConnect);
const listeners: { [K in EventName]: Set<Listener<K>> } = {
  serverState: new Set(),
  connectionState: new Set(),
  peerState: new Set(),
  callState: new Set(),
  mediaState: new Set(),
  hostFound: new Set(),
  hostLost: new Set(),
  networkState: new Set(),
  audioInterruption: new Set(),
  error: new Set(),
};

const nativeSubs: EmitterSubscription[] = [];
function ensureNativeSubscriptions() {
  if (nativeSubs.length > 0) {
    return;
  }
  for (const name of EVENT_NAMES) {
    nativeSubs.push(
      emitter.addListener(name, (payload: unknown) => {
        (listeners[name] as Set<Listener<typeof name>>).forEach(l =>
          l(payload as never),
        );
      }),
    );
  }
}
// Fast Refresh safety: drop subscriptions made by a previous module instance.
if (__DEV__) {
  const g = globalThis as { __lcSubs?: EmitterSubscription[] };
  g.__lcSubs?.forEach(s => s.remove());
  g.__lcSubs = nativeSubs;
}

export function on<K extends EventName>(
  name: K,
  listener: Listener<K>,
): () => void {
  ensureNativeSubscriptions();
  const set = listeners[name] as Set<Listener<K>>;
  set.add(listener);
  return () => {
    set.delete(listener);
  };
}

export const LocalConnect = native;
