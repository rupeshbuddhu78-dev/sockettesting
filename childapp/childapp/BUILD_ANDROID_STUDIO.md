# Child App — Android Studio me build kaise karein

## Requirements
- Android Studio (Hedgehog / Iguana / newer recommended)
- JDK 17 (Android Studio ke saath aata hai)
- Android SDK 36 (API 36) + build-tools 36+
- NDK `26.3.11579264` and CMake `3.22.1` (SDK Manager → SDK Tools)
- Internet (Gradle dependencies download ke liye)

## Steps

1. **ZIP extract karo**
   - `childApp` folder milna chahiye.

2. **Android Studio open karo**
   - File → Open → `childApp` folder select karo (jo folder me `settings.gradle.kts` hai).
   - “Trust Project” / Gradle Sync allow karo.

3. **SDK path set karo**
   - Agar sync fail ho (SDK not found):
     - `local.properties.example` ko copy karke `local.properties` banao.
     - Apna real SDK path likho, example:
       - Windows: `sdk.dir=C\:\\Users\\Rupesh\\AppData\\Local\\Android\\Sdk`
       - Mac: `sdk.dir=/Users/rupesh/Library/Android/sdk`
   - File → Project Structure → SDK Location se bhi set ho sakta hai.

4. **Gradle Sync**
   - File → Sync Project with Gradle Files
   - Pehli baar dependencies download hongi (time lag sakta hai).

5. **Build APK**
   - Build → Build Bundle(s) / APK(s) → Build APK(s)
   - Ya terminal me:
     ```
     ./gradlew assembleDebug
     ```
     (Windows: `gradlew.bat assembleDebug`)
   - Output: `app/build/outputs/apk/debug/app-debug.apk`

6. **Install on phone**
   - USB debugging ON, phone connect, Run ▶ button
   - Ya APK share karke install (Unknown sources allow).

## Important notes
- Min SDK / target: project ke `app/build.gradle.kts` me dekho.
- Accessibility, Notification Listener, etc. pehli baar manually allow karne padenge (Permissions screen).
- Screen live sirf **parent dashboard CONNECT** se start hota hai (`start_screen`), permissions ke baad automatic nahi.

## Fixes already applied in this build
- Screen JPEG: 720 long-edge, quality 45 (smooth, less freeze)
- FPS target ~4–5 (adaptive)
- Permissions one-by-one + delay (crash kam)
- Web `view_screen.html`: freeze auto-recover
- Production server endpoint is loaded through encrypted/obfuscated bytes in `libserver_config.so`; build all configured ABIs.

Website files (`view_screen.html` + server) parent-full root pe hain — server alag deploy karo.
