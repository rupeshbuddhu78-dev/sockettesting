# App + Screen + Security package notes

## Live screen (HD-er)
- Long edge: 640 → **960**
- JPEG budget: 18 KB → **48 KB** (preferred ~36 KB)
- Quality start: 75 → **82**
- FPS: up to **5** (start 3)

Still P2P-only frames (no Render bandwidth for screen JPEG).

## Release hardening (not 100% unbreakable)
No app can be made impossible to reverse. This package makes casual RE / copy much harder:

1. **R8 minify + shrink** enabled on `release` builds
2. Strong **ProGuard** rules (obfuscate classes, strip Log, repackage)
3. `android:allowBackup="false"`
4. **Keep only components Android must resolve by class name**

5. **Native endpoint wrapper**
   - The production base URL is reconstructed at runtime by `libserver_config.so`.
   - Java callers use `NativeServerConfig`; no production URL is stored in Java or resources.
   - The native payload is XOR-obfuscated and the release build packages the library for
     `arm64-v8a`, `armeabi-v7a`, and `x86_64`.

### You must
- Build **release** APK/AAB with your **keystore** (debug builds stay readable)
- Never publish debug APK
- Rotate any secrets if they were ever in an old public APK.

### Important limitation
Native obfuscation is not encryption-at-rest against a determined reverse engineer: the
running app must eventually produce the URL, so an attacker can recover it by instrumenting
the process. Do not put passwords, API keys, or permanent login tokens in the APK or `.so`.
Use HTTPS, server-side authentication with short-lived tokens, and certificate pinning if
you control certificate rotation. The `.so` change protects against casual string scans,
not against a compromised device or a modified client.

## Website
- Helmet tightened (frameguard deny, noSniff, hide powered-by, no-referrer)
- Prefer setting `CORS_ORIGINS=https://your-domain` on Render

Absolute “source never visible / never duplicated” is not possible against a determined attacker with the APK; R8 + private signing is the industry standard protection.
