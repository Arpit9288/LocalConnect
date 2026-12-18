/** Shared contract between the Kotlin native layer and the TypeScript UI. */

export type Role = 'none' | 'host' | 'client';

export type ConnectionStatus =
  | 'idle'
  | 'connecting'
  | 'connected'
  | 'reconnecting'
  | 'disconnected'
  | 'failed';

export type CallStatus =
  | 'idle'
  | 'outgoing' // client dialled, waiting for host to accept
  | 'incoming' // host is ringing
  | 'connecting' // accepted, WebRTC negotiating
  | 'connected'
  | 'reconnecting' // media path lost, trying ICE restart
  | 'ended';

export type CameraFacing = 'front' | 'back';

export interface ServerInfo {
  running: boolean;
  roomId: string;
  port: number;
  addresses: string[];
}

export interface ConnectionInfo {
  state: ConnectionStatus;
  reason?: string;
  host?: string;
  port?: number;
  roomId?: string;
  attempt?: number;
  maxAttempts?: number;
}

export interface PeerInfo {
  connected: boolean;
  name?: string;
  address?: string;
}

export interface CallInfo {
  state: CallStatus;
  reason?: string;
}

export interface MediaState {
  micMuted: boolean;
  cameraOff: boolean;
  facing: CameraFacing;
  speakerOn: boolean;
  remoteVideoOn: boolean;
  remoteAudioOn: boolean;
  hasRemoteVideo: boolean;
}

export interface DiscoveredHost {
  name: string;
  ip: string;
  port: number;
  roomId: string;
}

export interface NetworkInfo {
  connected: boolean;
  type: 'wifi' | 'cellular' | 'ethernet' | 'other' | 'none';
  addresses: string[];
}

export interface AudioInterruption {
  kind: 'lost' | 'gained';
  transient: boolean;
}

export interface NativeError {
  code: string;
  message: string;
}

export interface Snapshot {
  role: Role;
  server: ServerInfo;
  connection: ConnectionInfo;
  peer: PeerInfo;
  call: CallInfo;
  media: MediaState;
  network: NetworkInfo;
  discovering: boolean;
  hosts: DiscoveredHost[];
}

export interface EventMap {
  serverState: ServerInfo;
  connectionState: ConnectionInfo;
  peerState: PeerInfo;
  callState: CallInfo;
  mediaState: MediaState;
  hostFound: DiscoveredHost;
  hostLost: { name: string };
  networkState: NetworkInfo;
  audioInterruption: AudioInterruption;
  error: NativeError;
}

export type EventName = keyof EventMap;
export const EVENT_NAMES: EventName[] = [
  'serverState',
  'connectionState',
  'peerState',
  'callState',
  'mediaState',
  'hostFound',
  'hostLost',
  'networkState',
  'audioInterruption',
  'error',
];
