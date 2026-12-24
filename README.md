# Parental Control — Child App + Parent Website

Monorepo containing both parts of the parental-control system:

| Folder | What it is |
|---|---|
| `Parents_control_website1-main/` | Parent website (Node.js + Express + Socket.IO server, `parent/` dashboard pages) |
| `childapp/` | Android child app (WebRTC P2P + Socket.IO relay: screen, gallery, camera, storage, mic, SMS, calls, location) |

## Transport design (current)
- **P2P (WebRTC DataChannel) is PRIMARY** for screen, gallery, camera, storage.
- **Socket.IO relay is the FALLBACK** for screen (binary `screen-frame` events) and
  gallery (`gallery-relay-*` events) — fast + reliable even when TURN/NAT blocks P2P.
- Camera and storage keep pure P2P. Mic defaults to OFF and turns on only when the
  parent unmutes the speaker on the website.

See `SOCKETIO_UPDATE.md` in each folder for the full changelog, Android 15/16
fixes, and security notes.

## Quick start (server)
```bash
cd Parents_control_website1-main
cp ENV.example .env    # fill MONGODB_URI, JWT_SECRET, JWT_REFRESH_SECRET
npm install
npm start              # default port 3000
```

## Quick start (child app)
Open `childapp/childapp` in Android Studio (compileSdk 36 / targetSdk 36), set the
server URL in `app/src/main/cpp/server_config.cpp`, then build the APK.
