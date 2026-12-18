# LocalConnect — Local Peer-to-Peer Video Calling (Android)

Two Android phones on the **same Wi-Fi or hotspot** make a two-way video + audio call with **no cloud, no
Firebase/Supabase, no external Node/Python server, no STUN/TURN**. One phone is the **Host** (runs the signaling
server), the other is the **Client**.

* **UI:** React Native 0.89 + TypeScript (new architecture)
* **Native:** Kotlin — WebRTC engine, camera/audio, local WebSocket signaling server, NSD discovery, foreground service
* **Media:** native `libwebrtc` (`io.github.webrtc-sdk:android`), host (LAN) ICE candidates only

> APK for testing: [`dist/LocalConnect-release.apk`](dist/LocalConnect-release.apk) (arm64-v8a + armeabi-v7a, signed with the debug key — for testing only).

---

## 1. Quick start

### Run the APK
1. Install `dist/LocalConnect-release.apk` on **two** Android 7.0+ phones (`adb install -r dist/LocalConnect-release.apk`).
2. Put both phones on the same Wi-Fi, or turn on a hotspot on one and join it from the other.
3. Phone A: **Start as Host → Start server**. It shows the Room ID, its IP address(es) and the port.
4. Phone B: **Join as Client**. The host appears under *Nearby hosts* (NSD) — tap it. If discovery does not show it
   (some routers/hotspots block mDNS), type the IP and port manually and tap **Connect**.
5. Phone B: **Start video call** (grant camera/mic). Phone A gets a full-screen incoming-call screen → **Accept** / **Reject**.

### Build from source
Prerequisites: Node ≥ 22.11, JDK 17, Android SDK (platform 37, build-tools 37, NDK 28.2.13676358 — Gradle auto-installs it).

```bash
npm install
# debug build + Metro
npm start                                   # terminal 1
cd android && JAVA_HOME=<jdk17> ./gradlew assembleDebug -PreactNativeArchitectures=arm64-v8a
adb reverse tcp:8081 tcp:8081 && adb install -r app/build/outputs/apk/debug/app-debug.apk

# standalone release APK (JS bundled, Hermes)
cd android && JAVA_HOME=<jdk17> ./gradlew assembleRelease -PreactNativeArchitectures=arm64-v8a,armeabi-v7a
# -> android/app/build/outputs/apk/release/app-release.apk
```
Checks: `npx tsc --noEmit`, `npx jest`, `npx eslint .`

---

## 2. Architecture

```mermaid
flowchart LR
  subgraph RN["React Native (TypeScript)"]
    UI["Screens: Home / Host / Client / Call"]
    Prov["LocalConnectProvider<br/>(state mirror + AppState resync)"]
    Bridge["native/LocalConnect.ts<br/>(1 subscription per event, typed API)"]
    VV["native/VideoView.tsx<br/>(LCVideoView)"]
    UI --> Prov --> Bridge
    UI --> VV
  end
  subgraph KT["Native Android (Kotlin) - process singleton"]
    Mod["LocalConnectModule<br/>@ReactMethod facade"]
    Ctl["CallController<br/>single HandlerThread, owns ALL state<br/>role - link - reconnect - call state machine"]
    Srv["SignalingServer<br/>(WebSocket, Host)"]
    Cli["SignalingClient<br/>(WebSocket, Client)"]
    Nsd["NsdHelper<br/>register / discover"]
    Rtc["RtcEngine<br/>PeerConnection, Camera2 capturer, mic<br/>(one instance per call)"]
    Aud["AudioController<br/>mode, focus, speaker"]
    Net["NetworkMonitor<br/>LAN address + callbacks"]
    Svc["CallService<br/>foreground service"]
    View["RtcVideoView<br/>SurfaceViewRenderer"]
    Mod --> Ctl
    Ctl --> Srv & Cli & Nsd & Rtc & Aud & Net & Svc
    Rtc -- frames --> View
  end
  Bridge -- "Promises / events" --> Mod
  VV --> View
  Srv <== "ws:// JSON signaling (LAN)" ==> Cli
  Rtc <== "SRTP media, direct (host candidates)" ==> Rtc2["peer's RtcEngine"]
```

### Why this shape (architectural decisions)
| Decision | Reason |
|---|---|
| WebRTC implemented **natively in Kotlin** (not `react-native-webrtc`) | The brief requires the camera/audio/WebRTC to live in native Android and be exposed via Native Modules/UI components. JS never touches media. |
| One `CallController` on one `HandlerThread` | Socket threads, WebRTC threads and RN calls would otherwise race. Every state mutation is serialised; the JS side is a thin mirror. |
| Controller is a **process singleton**, independent of the Activity/React context | A call survives rotation, JS reload and background/foreground. The UI simply calls `getSnapshot()` to resync. |
| Signaling = **WebSocket** (`Java-WebSocket`) on the Host | Real server inside the app (satisfies "Host runs a local signaling server"), built-in ping/pong keep-alive, trivial JSON framing. |
| `RtcEngine` is created per call and fully disposed after | Guarantees camera, mic, codecs and the audio device are released when a call ends. |
| `ProxySink` between tracks and views | Views can mount/unmount freely (screen changes, activity recreation) without rebuilding the WebRTC graph. |
| Empty ICE server list | Only host candidates are gathered → no STUN/TURN is needed or contacted; ideal for same-subnet/hotspot. |
| Caller (client) is always the SDP offerer | No offer glare; the client alone drives ICE restarts. |

### Signaling protocol (JSON text frames: `{"t": <type>, ...}`)
`hello` → `welcome | busy` · `call-request` → `call-accept | call-reject` · `offer` / `answer` · `candidate` ·
`media` (peer's mic/camera on/off) · `call-end`

```mermaid
sequenceDiagram
  autonumber
  participant C as Client (UI + Kotlin)
  participant H as Host (UI + Kotlin)
  Note over H: startLocalServer(): WebSocket server + NSD register _localconnect._tcp, room ID
  C->>H: (NSD discover) or manual IP:port
  C->>H: ws connect + hello{clientId,name}
  H-->>C: welcome{roomId,resumed}
  C->>H: call-request
  Note over H: incoming-call screen (notification if app is backgrounded)
  alt Host rejects
    H-->>C: call-reject
  else Host accepts
    H-->>C: call-accept
    Note over C,H: both: audio focus, foreground svc (camera|mic), RtcEngine.start()
    C->>H: offer{sdp}
    H-->>C: answer{sdp}
    C-->>H: candidate x N (host candidates)
    H-->>C: candidate x N
    Note over C,H: ICE CONNECTED: media flows directly device to device (SRTP)
    C->>H: media{video,audio} (when mic/camera toggled)
  end
  C->>H: call-end (either side can send)
```

### Call state machine (native-owned, mirrored to JS)
```
idle -> outgoing (client dialled) -> connecting -> connected <-> reconnecting
idle -> incoming (host ringing)   -> connecting -> connected <-> reconnecting
any  -> ended(reason) -> idle      (rejected / no answer / remote hung up / network lost / error ...)
```
Link state (client): `idle -> connecting -> connected <-> reconnecting -> failed | disconnected`.

---

## 3. Native API exposed to React Native (`NativeModules.LocalConnect`)

| Method | Notes |
|---|---|
| `startLocalServer(port)` → `{running, roomId, port, addresses[]}` | Starts WebSocket server, generates a 6-char room ID, advertises via NSD |
| `stopLocalServer()` | Ends any call, closes server, unregisters NSD |
| `startDiscovery()` / `stopDiscovery()` | NSD browse; results arrive as `hostFound` / `hostLost` events |
| `connectToHost(ip, port)` | Rejects with a readable error on timeout / unreachable / busy |
| `reconnect()` / `disconnect()` | Manual retry after `failed`; clean leave |
| `startVideoCall()` / `acceptCall()` / `rejectCall()` / `endCall()` | |
| `switchCamera()` / `toggleMicrophone()` / `toggleCamera()` / `setSpeakerphone(on)` | |
| `getSnapshot()` | Full native state, used on mount and on every foreground resume |

Events (one native→JS emitter, one JS subscription per event): `serverState`, `connectionState`, `peerState`,
`callState`, `mediaState`, `hostFound`, `hostLost`, `networkState`, `audioInterruption`, `error`.

Native UI component: `<VideoView streamType="local" | "remote" mirror zOrderOnTop />` (`LCVideoView`, a Kotlin
`SurfaceViewRenderer`).

---

## 4. Connection handling & lifecycle management

**Connection failures** — `connectToHost` has a 5 s connect timeout and a 5 s handshake (`welcome`) timeout; failures
are reported with a specific message (unreachable / invalid address / host busy). A second client gets `busy`.
Port-in-use on the host is reported as a readable error.

**Unexpected disconnections & reconnection** — the socket has ping/pong (8 s) so dead peers are detected even without
a FIN. The client then enters `reconnecting` and retries up to 10 times with exponential back-off (1 s → 8 s cap). It
re-sends `hello` with its stable `clientId`; the host recognises it as the same client (`resumed:true`) and swaps the
socket. `NetworkMonitor` shortcuts the wait: the moment Wi-Fi is lost the UI shows *reconnecting*, and the moment the
network returns the retry fires immediately (no back-off). After 10 failures the state is `failed` and a **Reconnect**
button appears.

**Network loss during a call** — signaling and media are independent. If ICE goes `DISCONNECTED/FAILED` the call goes
`reconnecting`; the client (offerer) performs **ICE restarts** every 5 s while signaling is up (and immediately after
signaling resumes). If the media path is not back within 30 s the call ends with *"Network connection lost"* and all
resources are released. Signaling loss alone does *not* kill a call whose media path is healthy.

**Call termination from either side** — `call-end` (and `call-reject`) are handled symmetrically; every path funnels
through one `endCall(reason, notify)` which cancels timers, releases WebRTC/camera/mic/audio focus, downgrades the
foreground service, and emits `ended(reason)` then `idle`. Timeouts: 45 s unanswered (caller), 60 s ringing (host),
30 s to establish media.

**Background / foreground** — the native controller is independent of the Activity. While a server is running, a client
is connected or a call is active, a **foreground service** keeps the process alive (`connectedDevice` type; upgraded to
`camera|microphone|connectedDevice` for a call, which is what lets Android keep the camera/mic open in the
background). The notification has an *End call* action. If a call arrives while backgrounded the host posts a
high-priority / full-screen-intent notification. On resume JS calls `getSnapshot()` so the UI always matches native
truth.

**Permissions** — camera + mic are requested right before dialling/accepting. *Denied* → inline message, nothing
starts. *Don't ask again* → "Open app settings" button. Native also re-checks before starting a session, and a
`SecurityException` ends the call cleanly. If a device has **no camera**, the call proceeds audio-only.

**Audio interruptions** — `AudioController` runs `MODE_IN_COMMUNICATION` with `USAGE_VOICE_COMMUNICATION` focus. On focus
loss (incoming GSM call, another app) the mic is muted, the peer is notified via `media`, and JS shows a notice; on
regain it is restored (unless the user had muted).

**Resource release & leak prevention** — `RtcEngine.release()` (idempotent) stops/disposes the capturer, surface
helper, tracks, sources, PeerConnection, factory and `JavaAudioDeviceModule`. `RtcVideoView` releases its renderer on
detach. NSD registration/discovery and the multicast lock are released on stop. JS side: exactly **one** native
subscription per event for the whole runtime (fan-out through a `Set`, Fast-Refresh-safe), hooks always unsubscribe,
and discovery stops when the Client screen unmounts. The native module replaces (never adds) its event sink, so
reloads cannot duplicate listeners.

---

## 5. Test scenarios (two physical devices)

| Scenario | Emulator pair¹ | 2 physical devices (✅ = verified in the demo recording, ☐ = implemented, not yet verified on hardware) |
|---|---|---|
| Host starts local server (room ID, IP, port shown, NSD advertised) | ✅ | ✅ |
| Client connects by IP | ✅ | ✅ |
| Client discovers host via NSD | — (emulator mDNS is isolated) | ☐ |
| Client initiates call; Host sees incoming screen | ✅ | ✅ |
| Host rejects → Client informed | ✅ | ✅ |
| Host accepts → negotiation, local camera preview | ✅ | ✅ |
| **Both devices receive live video and audio** | ✗ not possible² | ✅ |
| Camera switch / mic mute / camera off | ✅ UI+native toggles | ✅ |
| Either device ends call | ✅ (timeout path verified both sides) | ✅ |
| Network drops / reconnects (client Wi-Fi off/on) | ✅ reconnect + resume | ☐ |
| Network drop **during** call (ICE restart path) | ✗ | ☐ |
| App background → foreground in call | ✅ | ☐ |
| Permission denied → granted again | ✅ denial UI | ☐ |
| Camera/audio released after call | ✅ camera DISCONNECT, FGS downgraded | ☐ |

¹ Two Android 15 arm64 emulators, signaling bridged with `adb forward`. ² Each emulator sits behind its own NAT
(10.0.2.15), so peer-to-peer media between them cannot connect; this must be demonstrated on real hardware.

---

## 6. Dependencies

**JavaScript:** `react` 19.3, `react-native` 0.89.1, `react-native-safe-area-context` 5.x
(dev: TypeScript, Jest, ESLint, `@react-native/*` presets).

**Android (Gradle):**
* `io.github.webrtc-sdk:android:150.7871.10` — prebuilt native libwebrtc (PeerConnection, Camera2 capturer, codecs, audio device module)
* `org.java-websocket:Java-WebSocket:1.6.0` — WebSocket server/client for local signaling
* AndroidX core (`ServiceCompat`, notifications) — transitive via React Native
* Platform APIs: `NsdManager`, `ConnectivityManager`, `AudioManager`, `WifiManager.MulticastLock`, Camera2 (via WebRTC)

Nothing here is a hosted service; no network access outside the LAN occurs.

---

## 7. Known limitations & unresolved issues

* **Same-subnet only.** With no STUN/TURN, only host candidates exist: both phones must be on the same L2 network or one
  must be the other's hotspot. Guest-Wi-Fi/AP-isolation ("client isolation") networks, VPNs and different subnets will not work.
* **mDNS (NSD) is best-effort.** Some routers/hotspots block multicast; the manual IP path is the guaranteed fallback.
  Discovery only lists IPv4 addresses.
* **One client per host**, one call at a time (a second client is told the host is busy).
* **Hotspot IP:** the host lists every private IPv4 interface; on a hotspot the right one is usually `192.168.43.1` /
  `10.x` on `ap0/swlan0` — pick the one on the client's subnet.
* **No transport encryption on signaling** (`ws://`, LAN only, no authentication beyond the room ID display). Media is
  SRTP/DTLS-encrypted by WebRTC. A shared-secret / pairing code would be the next hardening step.
* **Audio routing** is speaker/earpiece only; Bluetooth headset selection and headset-unplug handling are not implemented.
* **Rotation:** layout adapts, but video orientation metadata is left to WebRTC; unusual device orientations were not
  exhaustively tested.
* **Android 14+ foreground-service rules:** the camera/mic service type can only be started while the app is visible.
  If the host accepts a call strictly from the background notification the app is brought to the foreground first,
  which is the supported path; behaviour on every OEM's battery optimiser (aggressive task killers) is not guaranteed.
* The release APK is signed with the **debug keystore** (test distribution only). R8/ProGuard is off.
* iOS is out of scope (the template's `ios/` folder is untouched and unused).
* Scenarios marked ☐ in §5 (NSD discovery on a real network, network drop/reconnect during a call, background/foreground,
  permission denial/re-grant, resource release) are implemented and were exercised on emulators where possible, but have
  not yet been demonstrated on two physical devices.

---

## 8. Project layout
```
App.tsx                         role routing, back-button, alerts
src/native/                     typed bridge (LocalConnect.ts), contract (types.ts), VideoView.tsx
src/state/LocalConnectProvider  native-state mirror + AppState resync
src/screens/                    Home, Host, Client, Call (incl. incoming call)
src/utils/permissions.ts        camera/mic/notification permission flow
android/app/src/main/java/com/localconnect/
  CallController.kt             state machine, reconnect, ICE watchdog, lifecycle
  RtcEngine.kt                  PeerConnection + capturer + mic, per call
  Signaling.kt / Protocol.kt    WebSocket server/client, wire protocol
  NsdHelper.kt, NetworkUtils.kt discovery, LAN address detection, network monitor, multicast lock
  AudioController.kt            audio mode / focus / speaker
  CallService.kt                foreground service + incoming-call notification
  RtcVideoView.kt               native video view + view manager
  LocalConnectModule.kt         React Native module + package, JsonBridge.kt
```
