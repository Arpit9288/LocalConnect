/**
 * @format
 */

import React from 'react';
import ReactTestRenderer from 'react-test-renderer';

// The native module only exists on a device; provide a stub with the same surface.
jest.mock('../src/native/LocalConnect', () => {
  const noop = jest.fn(() => Promise.resolve());
  return {
    on: jest.fn(() => jest.fn()),
    LocalConnect: {
      getSnapshot: jest.fn(() => Promise.resolve({})),
      startLocalServer: noop,
      stopLocalServer: noop,
      startDiscovery: noop,
      stopDiscovery: noop,
      connectToHost: noop,
      reconnect: noop,
      disconnect: noop,
      startVideoCall: noop,
      acceptCall: noop,
      rejectCall: noop,
      endCall: noop,
      switchCamera: noop,
      toggleMicrophone: noop,
      toggleCamera: noop,
      setSpeakerphone: noop,
    },
  };
});
jest.mock('../src/native/VideoView', () => 'VideoView');
jest.mock('react-native-safe-area-context', () =>
  require('react-native-safe-area-context/jest/mock').default,
);

import App from '../App';

test('renders the role picker', async () => {
  let tree!: ReactTestRenderer.ReactTestRenderer;
  await ReactTestRenderer.act(() => {
    tree = ReactTestRenderer.create(<App />);
  });
  const text = JSON.stringify(tree.toJSON());
  expect(text).toContain('Start as Host');
  expect(text).toContain('Join as Client');
});
