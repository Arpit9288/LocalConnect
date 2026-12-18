import React from 'react';
import { Text, View } from 'react-native';
import { Button, Card, styles } from '../components/ui';

export default function HomeScreen({
  onHost,
  onClient,
}: {
  onHost(): void;
  onClient(): void;
}) {
  return (
    <View style={styles.screen}>
      <Text style={styles.title}>LocalConnect</Text>
      <Text style={styles.subtitle}>
        Peer-to-peer video calls over your local Wi-Fi or hotspot. No cloud.
      </Text>
      <Card>
        <Text style={styles.label}>Device A</Text>
        <Text style={styles.value}>Host</Text>
        <Text style={[styles.subtitle, { marginBottom: 4 }]}>
          Starts a local server, shows the room ID and IP, and receives calls.
        </Text>
        <Button title="Start as Host" onPress={onHost} />
      </Card>
      <Card>
        <Text style={styles.label}>Device B</Text>
        <Text style={styles.value}>Client</Text>
        <Text style={[styles.subtitle, { marginBottom: 4 }]}>
          Finds a host on the network (or enter its IP) and calls it.
        </Text>
        <Button title="Join as Client" kind="secondary" onPress={onClient} />
      </Card>
    </View>
  );
}
