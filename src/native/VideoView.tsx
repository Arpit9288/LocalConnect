import React from 'react';
import { requireNativeComponent, StyleProp, ViewStyle } from 'react-native';

interface NativeProps {
  style?: StyleProp<ViewStyle>;
  streamType: 'local' | 'remote';
  mirror?: boolean;
  /** Draw above other SurfaceViews (needed for the local picture-in-picture). */
  zOrderOnTop?: boolean;
}

const NativeVideoView = requireNativeComponent<NativeProps>('LCVideoView');

export default function VideoView(props: NativeProps) {
  return <NativeVideoView {...props} />;
}
