import React, { useState } from 'react';
import { ScrollView, Text, View } from 'react-native';
import { Button, Card, StatusPill, styles } from '../components/ui';
import { LocalConnect } from '../native/LocalConnect';
import { useLocalConnect } from '../state/LocalConnectProvider';

const DEFAULT_PORT = 8765;

export default function HostScreen({ onBack }: { onBack(): void }) {
  const { state } = useLocalConnect();
  const { server, peer, network } = state;
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);

  const toggle = async () => {
    setBusy(true);
    setErr(null);
    try {
      if (server.running) {
        await LocalConnect.stopLocalServer();
      } else {
        await LocalConnect.startLocalServer(DEFAULT_PORT);
      }
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(false);
    }
  };

  const back = async () => {
    if (server.running) {
      await LocalConnect.stopLocalServer().catch(() => {});
    }
    onBack();
  };

  return (
    <ScrollView style={styles.screen} contentContainerStyle={{ paddingBottom: 40 }}>
      <Text style={styles.title}>Host</Text>
      <View style={{ marginTop: 10 }}>
        <StatusPill
          label={server.running ? 'Server running' : 'Server stopped'}
          tone={server.running ? 'ok' : 'idle'}
        />
      </View>

      {!network.connected && (
        <Card>
          <Text style={{ color: '#f59e0b' }}>
            No Wi-Fi / hotspot network detected. Connect to Wi-Fi or turn on
            your hotspot so the client can reach you.
          </Text>
        </Card>
      )}

      {server.running && (
        <Card>
          <Text style={styles.label}>Room ID</Text>
          <Text style={[styles.value, { fontSize: 32, letterSpacing: 4 }]}>
            {server.roomId}
          </Text>
          <Text style={[styles.label, { marginTop: 14 }]}>IP address</Text>
          {server.addresses.length === 0 ? (
            <Text style={styles.subtitle}>No local IPv4 address found</Text>
          ) : (
            server.addresses.map(a => (
              <Text key={a} style={styles.value}>
                {a}
              </Text>
            ))
          )}
          <Text style={[styles.label, { marginTop: 14 }]}>Port</Text>
          <Text style={styles.value}>{server.port}</Text>
        </Card>
      )}

      {server.running && (
        <Card>
          <Text style={styles.label}>Client</Text>
          <View style={{ marginTop: 8 }}>
            <StatusPill
              label={
                peer.connected
                  ? `Connected: ${peer.name ?? peer.address ?? 'client'}`
                  : 'Waiting for a client to connect...'
              }
              tone={peer.connected ? 'ok' : 'warn'}
            />
          </View>
          <Text style={[styles.subtitle, { marginTop: 10 }]}>
            Incoming calls will appear as a full-screen prompt.
          </Text>
        </Card>
      )}

      {err && <Text style={{ color: '#ef4444', marginTop: 12 }}>{err}</Text>}
      <Button
        title={server.running ? 'Stop server' : 'Start server'}
        kind={server.running ? 'danger' : 'primary'}
        onPress={toggle}
        busy={busy}
      />
      <Button title="Back" kind="secondary" onPress={back} />
    </ScrollView>
  );
}
