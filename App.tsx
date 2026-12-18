import React, { useEffect, useState } from 'react';
import { Alert, BackHandler, StatusBar } from 'react-native';
import { SafeAreaProvider, SafeAreaView } from 'react-native-safe-area-context';
import { colors } from './src/components/ui';
import { LocalConnect } from './src/native/LocalConnect';
import CallScreen from './src/screens/CallScreen';
import ClientScreen from './src/screens/ClientScreen';
import HomeScreen from './src/screens/HomeScreen';
import HostScreen from './src/screens/HostScreen';
import {
  LocalConnectProvider,
  useLocalConnect,
} from './src/state/LocalConnectProvider';

type Mode = 'home' | 'host' | 'client';

function Root() {
  const { state, notice, clearNotice, lastError, clearError } = useLocalConnect();
  const [mode, setMode] = useState<Mode>('home');

  // If native was already running a role (JS reload / process kept alive), adopt it.
  useEffect(() => {
    if (state.role === 'host' || state.role === 'client') {
      const adopted: Mode = state.role;
      setMode(m => (m === 'home' ? adopted : m));
    }
  }, [state.role]);

  const inCall = ['outgoing', 'incoming', 'connecting', 'connected', 'reconnecting'].includes(
    state.call.state,
  );

  // Surface call end reasons and native errors once.
  useEffect(() => {
    if (notice) {
      Alert.alert('Call', notice, [{ text: 'OK', onPress: clearNotice }]);
    }
  }, [notice, clearNotice]);
  useEffect(() => {
    if (lastError) {
      Alert.alert('Error', lastError.message, [{ text: 'OK', onPress: clearError }]);
    }
  }, [lastError, clearError]);

  // Hardware back: confirm hang-up in a call, otherwise leave the role screen.
  useEffect(() => {
    const sub = BackHandler.addEventListener('hardwareBackPress', () => {
      if (inCall) {
        Alert.alert('End call?', undefined, [
          { text: 'Cancel', style: 'cancel' },
          { text: 'End', style: 'destructive', onPress: () => LocalConnect.endCall().catch(() => {}) },
        ]);
        return true;
      }
      if (mode !== 'home') {
        const stop =
          mode === 'host' ? LocalConnect.stopLocalServer() : LocalConnect.disconnect();
        stop.catch(() => {}).finally(() => setMode('home'));
        return true;
      }
      return false;
    });
    return () => sub.remove();
  }, [inCall, mode]);

  if (inCall) {
    return <CallScreen />;
  }
  return (
    <SafeAreaView style={{ flex: 1, backgroundColor: colors.bg }}>
      {mode === 'home' && (
        <HomeScreen onHost={() => setMode('host')} onClient={() => setMode('client')} />
      )}
      {mode === 'host' && <HostScreen onBack={() => setMode('home')} />}
      {mode === 'client' && <ClientScreen onBack={() => setMode('home')} />}
    </SafeAreaView>
  );
}

export default function App() {
  return (
    <SafeAreaProvider>
      <StatusBar barStyle="light-content" />
      <LocalConnectProvider>
        <Root />
      </LocalConnectProvider>
    </SafeAreaProvider>
  );
}
