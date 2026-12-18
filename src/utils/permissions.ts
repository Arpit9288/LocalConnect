import { Linking, PermissionsAndroid, Platform } from 'react-native';

export type PermissionResult = 'granted' | 'denied' | 'blocked';

/**
 * Requests camera + microphone (+ notifications on Android 13+, needed for the
 * foreground-service notification that keeps a call alive in the background).
 * `blocked` means the user ticked "don't ask again": only Settings can fix it.
 */
export async function ensureCallPermissions(): Promise<PermissionResult> {
  const wanted = [
    PermissionsAndroid.PERMISSIONS.CAMERA,
    PermissionsAndroid.PERMISSIONS.RECORD_AUDIO,
  ];
  const res = await PermissionsAndroid.requestMultiple(wanted);
  const values = wanted.map(p => res[p]);
  if (values.every(v => v === PermissionsAndroid.RESULTS.GRANTED)) {
    // Notification permission is best-effort; the call works without it.
    if (Platform.OS === 'android' && Number(Platform.Version) >= 33) {
      await PermissionsAndroid.request(
        PermissionsAndroid.PERMISSIONS.POST_NOTIFICATIONS,
      ).catch(() => {});
    }
    return 'granted';
  }
  if (values.some(v => v === PermissionsAndroid.RESULTS.NEVER_ASK_AGAIN)) {
    return 'blocked';
  }
  return 'denied';
}

export async function hasCallPermissions(): Promise<boolean> {
  const [c, m] = await Promise.all([
    PermissionsAndroid.check(PermissionsAndroid.PERMISSIONS.CAMERA),
    PermissionsAndroid.check(PermissionsAndroid.PERMISSIONS.RECORD_AUDIO),
  ]);
  return c && m;
}

export function openAppSettings() {
  return Linking.openSettings();
}
