# Socket.IO Reliability Update (P2P + Server Relay)

## What changed

### Screen Share (view_screen.html + ScreenShareService.java)
- **P2P (WebRTC DataChannel) stays the PRIMARY transport** — no changes to the P2P path.
- **Restored Socket.IO fallback**: when the child's P2P DataChannel is not open
  (negotiating / TURN blocked / NAT failure), the child now emits every JPEG frame
  via Socket.IO `screen-frame` (metadata + binary JPEG). The parent page already
  renders these frames, so the screen is NEVER blank while P2P is connecting.
- Fresh `parentSocketId` (received within the last 2 minutes) is used for direct
  socket delivery (fastest); otherwise frames go through device-room fan-out so a
  reloaded parent browser still receives them.
- Parent now de-duplicates frames delivered to multiple rooms (`timestamp <= last`)
  and shows "Live · Server Relay" status while on the Socket.IO path.

### Gallery (view_gallery.html + GalleryUploader.java)
- **P2P (WebRTC DataChannel) stays the PRIMARY transport** for photos.
- **Restored Socket.IO server relay** (`gallery-relay-start / manifest / file-start /
  chunk / file-end / complete`):
  - Child auto-switches to the relay when P2P fails (ICE FAILED, DataChannel
    timeout/closed, offer failure) — gallery always loads.
  - Parent's timeout fallback now asks the child to stream via the relay
    (`triggerFallback` emits `gallery-relay-start` with requestId/offset/limit).
- Relay chunks are base64 (~16 KB each, ~12 ms pacing ≈ 1.3 MB/s) with a `seq`
  number; the parent de-duplicates by `seq` so multi-room delivery cannot corrupt
  files. Duplicate `file-start` events are also ignored.
- Smart Pause preserved: gallery relay yields bandwidth while screen share is active.

### Camera + Mic fixes
- **Camera "sometimes doesn't start" fixed**: if the pre-initialized capturer went
  stale (another app used the camera / HAL reset / OEM power saving), the service
  now releases it, creates a FRESH capturer and retries at 720p, then 480p.
  On a full failure it also auto-retries the whole start up to 2 times (1.2s apart).
- **Camera pre-initialized at boot** (unchanged, verified): BootReceiver starts
  CameraService ~30s after boot; WebRTC stack + capturer are pre-warmed so
  `start_video` opens the camera almost instantly.
- **Mic is DEFAULT OFF**: the camera's audio track is created muted. It only turns
  on when the parent unmutes the speaker on the website (`unmute_mic`), and mutes
  again with `mute_mic`. Hardware mic mute is never used (it would silence phone
  calls and the live-mic feature).
- **Camera opens even when the mic is busy**: all mic/audio code is fully isolated
  in try/catch — audio failure can never block the camera video stream.
- **No media ducking**: the live mic no longer sets MODE_IN_COMMUNICATION or
  requests audio focus (that was what lowered YouTube/Instagram volume when the
  mic turned on). Communication mode is only used during phone-call recording.
- Android 15/16 (Vivo/Samsung/Redmi/Realme): FGS timeouts handled gracefully,
  camera never gets stuck in a start loop (stale START guard + attempt caps).

### Android 16 (API 35/36) crash fixes

- Added `onTimeout(int)` and `onTimeout(int, int)` overrides on
  `ScreenShareService`, `MyBackgroundService`, and `CameraService`.
  Android 15/16 enforces a ~6h/day quota on `FOREGROUND_SERVICE_TYPE_DATA_SYNC`;
  without these overrides the system crashes/ANRs the app when the quota is hit.
  Services now stop gracefully and restart via `Restarter` + AlarmManager.
- `ScreenShareService.startForeground()` is now guarded — if the FGS type is not
  allowed (quota exhausted), the service stops itself instead of crashing.
- Camera/Storage features are untouched (P2P preserved).

## Security notes (please review)
1. **Socket.IO rooms are unauthenticated**: anyone who knows a device ID and your
   server URL can join the device room and receive live screen frames / gallery
   relay data. Commands are JWT-protected, media relay is not. Recommended next
   step: require the parent JWT in the socket handshake (`auth: { token }`) and
   verify ownership in the `join-room` handler on the server.
2. **Socket.IO CORS defaults to `*`** — set the `CORS_ORIGINS` environment
   variable to your real domain(s) in production.
3. **`app/v58-release.jks` (release keystore) is inside the repo** — keep it out
   of version control and provide passwords via `local.properties` / env vars only.
4. Hardcoded public TURN credentials (OpenRelay community secret) are shared with
   everyone — consider your own TURN server for production privacy.

## Server
No server code changes were required — `server/server.js` already relays
`screen-frame`, all `gallery-relay-*` events, and WebRTC signaling. Deploy as usual.
