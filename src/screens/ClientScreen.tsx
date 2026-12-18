import React, { useEffect, useState } from 'react';
import {
  FlatList,
  Pressable,
  Text,
  TextInput,
  View,
} from 'react-native';
import { Button, Card, StatusPill, colors, styles } from '../components/ui';
import { LocalConnect } from '../native/LocalConnect';
import { useLocalConnect } from '../state/LocalConnectProvider';
import { ensureCallPermissions, openAppSettings } from '../utils/permissions';

const DEFAULT_PORT = '8765';
const IPV4 = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/;

function validIp(ip: string) {
  const m = IPV4.exec(ip.trim());
  return !!m && m.slice(1).every(n => Number(n) <= 255);
}

export default function ClientScreen({ onBack }: { onBack(): void }) {
  const { state } = useLocalConnect();
  const { connection, hosts, discovering } = state;
  const [ip, setIp] = useState('');
  const [port, setPort] = useState(DEFAULT_PORT);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const [permBlocked, setPermBlocked] = useState(false);

  // Start NSD discovery while this screen is mounted; always stop on unmount.
  useEffect(() => {
    LocalConnect.startDiscovery().catch(e => setErr((e as Error).message));
    return () => {
      LocalConnect.stopDiscovery().catch(() => {});
    };
  }, []);

  const connect = async (host: string, p: number) => {
    setErr(null);
    setBusy(true);
    try {
      await LocalConnect.connectToHost(host, p);
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(false);
    }
  };

  const call = async () => {
    setErr(null);
    setPermBlocked(false);
    const perm = await ensureCallPermissions();
    if (perm !== 'granted') {
      setPermBlocked(perm === 'blocked');
      setErr('Camera and microphone permission are required to place a call.');
      return;
    }
    LocalConnect.startVideoCall().catch(e => setErr((e as Error).message));
  };

  const back = async () => {
    await LocalConnect.disconnect().catch(() => {});
    onBack();
  };

  const connected = connection.state === 'connected';
  const tone =
    connection.state === 'connected'
      ? 'ok'
      : connection.state === 'connecting' || connection.state === 'reconnecting'
      ? 'warn'
      : connection.state === 'failed'
      ? 'bad'
      : 'idle';
  const statusLabel =
    connection.state === 'reconnecting'
      ? `Reconnecting (${connection.attempt ?? 1}/${connection.maxAttempts ?? '?'})...`
      : connection.state === 'connected'
      ? `Connected to ${connection.host} (room ${connection.roomId})`
      : connection.state === 'failed'
      ? `Failed: ${connection.reason ?? 'unknown error'}`
      : connection.state === 'disconnected'
      ? `Disconnected${connection.reason ? `: ${connection.reason}` : ''}`
      : connection.state === 'connecting'
      ? 'Connecting...'
      : 'Not connected';

  return (
    <View style={styles.screen}>
      <Text style={styles.title}>Client</Text>
      <View style={{ marginTop: 10 }}>
        <StatusPill label={statusLabel} tone={tone} />
      </View>

      {connected ? (
        <Card>
          <Text style={styles.label}>Host</Text>
          <Text style={styles.value}>
            {connection.host}:{connection.port}
          </Text>
          <Text style={[styles.label, { marginTop: 12 }]}>Room</Text>
          <Text style={styles.value}>{connection.roomId}</Text>
          <Button title="Start video call" kind="success" onPress={call} />
          <Button
            title="Disconnect"
            kind="secondary"
            onPress={() => LocalConnect.disconnect().catch(() => {})}
          />
        </Card>
      ) : (
        <>
          <Card>
            <Text style={styles.label}>
              Nearby hosts {discovering ? '(scanning...)' : ''}
            </Text>
            {hosts.length === 0 ? (
              <Text style={[styles.subtitle, { marginTop: 8 }]}>
                None found yet. Make sure both devices are on the same Wi-Fi /
                hotspot, or enter the IP manually below.
              </Text>
            ) : (
              <FlatList
                data={hosts}
                keyExtractor={h => h.name}
                scrollEnabled={false}
                renderItem={({ item }) => (
                  <Pressable
                    onPress={() => connect(item.ip, item.port)}
                    style={{
                      paddingVertical: 12,
                      borderBottomWidth: 1,
                      borderColor: colors.border,
                    }}>
                    <Text style={styles.value}>Room {item.roomId}</Text>
                    <Text style={styles.subtitle}>
                      {item.ip}:{item.port} · tap to connect
                    </Text>
                  </Pressable>
                )}
              />
            )}
          </Card>
          <Card>
            <Text style={styles.label}>Or connect by IP</Text>
            <TextInput
              value={ip}
              onChangeText={setIp}
              placeholder="192.168.1.20"
              placeholderTextColor={colors.muted}
              keyboardType="numbers-and-punctuation"
              autoCapitalize="none"
              style={inputStyle}
            />
            <TextInput
              value={port}
              onChangeText={setPort}
              placeholder="Port"
              placeholderTextColor={colors.muted}
              keyboardType="number-pad"
              style={inputStyle}
            />
            <Button
              title="Connect"
              busy={busy || connection.state === 'connecting'}
              disabled={!validIp(ip) || !/^\d{2,5}$/.test(port)}
              onPress={() => connect(ip.trim(), Number(port))}
            />
          </Card>
        </>
      )}

      {(connection.state === 'failed' || connection.state === 'disconnected') &&
        connection.host && (
          <Button
            title={`Reconnect to ${connection.host}`}
            onPress={() => LocalConnect.reconnect().catch(e => setErr((e as Error).message))}
          />
        )}
      {err && <Text style={{ color: colors.red, marginTop: 12 }}>{err}</Text>}
      {permBlocked && (
        <Button title="Open app settings" kind="secondary" onPress={openAppSettings} />
      )}
      <Button title="Back" kind="secondary" onPress={back} />
    </View>
  );
}

const inputStyle = {
  color: colors.text,
  borderWidth: 1,
  borderColor: colors.border,
  borderRadius: 10,
  paddingHorizontal: 12,
  paddingVertical: 10,
  marginTop: 10,
  fontSize: 16,
} as const;
