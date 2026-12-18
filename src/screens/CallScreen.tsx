import React, { useState } from 'react';
import { Pressable, StyleSheet, Text, View } from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';
import { Button, colors } from '../components/ui';
import { LocalConnect } from '../native/LocalConnect';
import VideoView from '../native/VideoView';
import { useLocalConnect } from '../state/LocalConnectProvider';
import { ensureCallPermissions, openAppSettings } from '../utils/permissions';

export default function CallScreen() {
  const { state } = useLocalConnect();
  const { call, media, role } = state;
  const [permBlocked, setPermBlocked] = useState(false);
  const [permMsg, setPermMsg] = useState<string | null>(null);

  if (call.state === 'incoming') {
    const accept = async () => {
      setPermMsg(null);
      const perm = await ensureCallPermissions();
      if (perm !== 'granted') {
        setPermBlocked(perm === 'blocked');
        setPermMsg('Camera and microphone permission are required to answer.');
        return;
      }
      LocalConnect.acceptCall().catch(() => {});
    };
    return (
      <SafeAreaView style={s.incoming}>
        <Text style={s.big}>Incoming video call</Text>
        <Text style={s.sub}>
          {state.peer.name ?? state.peer.address ?? 'Client'} is calling...
        </Text>
        {permMsg && <Text style={s.warn}>{permMsg}</Text>}
        {permBlocked && (
          <Button title="Open app settings" kind="secondary" onPress={openAppSettings} />
        )}
        <View style={s.row}>
          <Button
            title="Reject"
            kind="danger"
            style={s.flex}
            onPress={() => LocalConnect.rejectCall().catch(() => {})}
          />
          <View style={{ width: 14 }} />
          <Button title="Accept" kind="success" style={s.flex} onPress={accept} />
        </View>
      </SafeAreaView>
    );
  }

  const status =
    call.state === 'outgoing'
      ? 'Calling... waiting for host to answer'
      : call.state === 'connecting'
      ? 'Connecting...'
      : call.state === 'reconnecting'
      ? 'Connection lost - reconnecting...'
      : null;

  return (
    <View style={s.root}>
      <VideoView streamType="remote" style={StyleSheet.absoluteFill} />
      {(!media.hasRemoteVideo || !media.remoteVideoOn) && (
        <View style={[StyleSheet.absoluteFill, s.center]} pointerEvents="none">
          <Text style={s.sub}>
            {call.state === 'connected' && !media.remoteVideoOn
              ? 'Remote camera is off'
              : role === 'client' && call.state === 'outgoing'
              ? 'Ringing...'
              : ' '}
          </Text>
        </View>
      )}

      <SafeAreaView style={s.top} pointerEvents="box-none">
        {status && <Text style={s.banner}>{status}</Text>}
        {!media.remoteAudioOn && call.state === 'connected' && (
          <Text style={s.banner}>Remote microphone is muted</Text>
        )}
      </SafeAreaView>

      <SafeAreaView style={s.pipWrap} pointerEvents="box-none">
        <View style={s.pip}>
          <VideoView
            streamType="local"
            mirror={media.facing === 'front'}
            zOrderOnTop
            style={StyleSheet.absoluteFill}
          />
          {media.cameraOff && (
            <View style={[StyleSheet.absoluteFill, s.center, { backgroundColor: '#000a' }]}>
              <Text style={s.pipText}>Camera off</Text>
            </View>
          )}
        </View>
      </SafeAreaView>

      <SafeAreaView style={s.controlsWrap} edges={['bottom']}>
        <View style={s.controls}>
          <Ctl
            label={media.micMuted ? 'Unmute' : 'Mute'}
            active={media.micMuted}
            onPress={() => LocalConnect.toggleMicrophone().catch(() => {})}
          />
          <Ctl
            label={media.cameraOff ? 'Cam on' : 'Cam off'}
            active={media.cameraOff}
            onPress={() => LocalConnect.toggleCamera().catch(() => {})}
          />
          <Ctl
            label="Flip"
            disabled={media.cameraOff}
            onPress={() => LocalConnect.switchCamera().catch(() => {})}
          />
          <Ctl
            label={media.speakerOn ? 'Speaker' : 'Earpiece'}
            onPress={() => LocalConnect.setSpeakerphone(!media.speakerOn).catch(() => {})}
          />
          <Ctl
            label="End"
            danger
            onPress={() => LocalConnect.endCall().catch(() => {})}
          />
        </View>
      </SafeAreaView>
    </View>
  );
}

function Ctl({
  label,
  onPress,
  active,
  danger,
  disabled,
}: {
  label: string;
  onPress(): void;
  active?: boolean;
  danger?: boolean;
  disabled?: boolean;
}) {
  return (
    <Pressable
      accessibilityRole="button"
      accessibilityLabel={label}
      onPress={onPress}
      disabled={disabled}
      style={[
        s.ctl,
        active && { backgroundColor: '#fff' },
        danger && { backgroundColor: colors.red },
        disabled && { opacity: 0.4 },
      ]}>
      <Text style={[s.ctlText, active && { color: '#000' }]}>{label}</Text>
    </Pressable>
  );
}

const s = StyleSheet.create({
  root: { flex: 1, backgroundColor: '#000' },
  incoming: {
    flex: 1,
    backgroundColor: colors.bg,
    alignItems: 'center',
    justifyContent: 'center',
    padding: 24,
  },
  big: { color: colors.text, fontSize: 28, fontWeight: '700' },
  sub: { color: colors.muted, fontSize: 16, marginTop: 8, textAlign: 'center' },
  warn: { color: colors.amber, marginTop: 14, textAlign: 'center' },
  row: { flexDirection: 'row', marginTop: 40, width: '100%' },
  flex: { flex: 1 },
  center: { alignItems: 'center', justifyContent: 'center' },
  top: { position: 'absolute', top: 0, left: 0, right: 0, alignItems: 'center' },
  banner: {
    marginTop: 12,
    color: '#fff',
    backgroundColor: '#000a',
    paddingHorizontal: 14,
    paddingVertical: 6,
    borderRadius: 16,
    overflow: 'hidden',
  },
  pipWrap: { position: 'absolute', top: 0, right: 12 },
  pip: {
    width: 110,
    height: 160,
    marginTop: 56,
    borderRadius: 12,
    overflow: 'hidden',
    backgroundColor: '#222',
    borderWidth: 1,
    borderColor: '#fff4',
  },
  pipText: { color: '#fff', fontSize: 12 },
  controlsWrap: { position: 'absolute', bottom: 0, left: 0, right: 0 },
  controls: {
    flexDirection: 'row',
    justifyContent: 'space-evenly',
    paddingVertical: 14,
    backgroundColor: '#000a',
  },
  ctl: {
    minWidth: 58,
    height: 58,
    paddingHorizontal: 8,
    borderRadius: 29,
    backgroundColor: '#ffffff30',
    alignItems: 'center',
    justifyContent: 'center',
  },
  ctlText: { color: '#fff', fontSize: 12, fontWeight: '600' },
});
