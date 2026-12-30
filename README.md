# Ertiga Drive OS — Custom Android Head Unit App

A lightweight (**121 KB**), zero-lag, offline-ready **Apple CarPlay & Android Auto Coolwalk** style head unit launcher designed specifically for **every generation, variant, and official color of the Maruti Suzuki Ertiga**.

## What Is Included

- **Installable Signed APK**: `dist/ErtigaHeadUnit.apk` (Android 8.0 / API 26 through Android 15 / API 35, signed with v2 + v3 schemes)
- **Full Native Android Source**:
  - `src/com/ertiga/headunit/MainActivity.java` — Native Wi-Fi, Bluetooth (A2DP/HFP), GPS/GNSS + Trip Computer, AudioManager volume & media keys, Screen Brightness, Permissions, Home Launcher
  - `src/com/ertiga/headunit/AppHelper.java` — Background-threaded installed app scanner with cached PNG icons & safe intent fallbacks
  - `src/com/ertiga/headunit/MediaListenerService.java` — Optional live track metadata sync (Spotify, YouTube Music, JioSaavn, Gaana, Apple Music)
- **Offline Zero-Lag Head Unit UI**: `assets/index.html` (no internet/CDN required)
- **Rebuild Script**: `build.sh` (builds cleanly offline using `aapt2`, `javac`, `d8`, `zipalign`, and `apksigner`)

## Supported Maruti Suzuki Ertiga Models & Variants

1. **Gen 2 Facelift (2022–2026)** — LXi (O) MT, VXi (O) MT, VXi AT, VXi (O) CNG, ZXi (O) MT, ZXi AT, ZXi (O) CNG, ZXi+ MT, ZXi+ AT
2. **Ertiga Tour M (Commercial)** — Tour M Petrol, Tour M S-CNG
3. **Gen 2 Pre-Facelift (2018–2022)** — LXi, VXi, VXi AT, VXi CNG, ZXi, ZXi+, VDi DDiS, ZDi DDiS, ZDi+ DDiS
4. **Gen 1 Facelift (2015–2018)** — LXi, VXi, VXi AT, VXi CNG, ZXi, ZXi+, VDi SHVS, ZDi SHVS, ZDi+ SHVS
5. **Gen 1 Original (2012–2015)** — LXi, LXi CNG, VXi, ZXi, LDi, VDi, ZDi

## All 16 Official Ertiga Colors

- **Current Gen 2 Facelift (7)**: Prime Oxford Blue, Auburn Red, Pearl Arctic White, Splendid Silver, Magma Grey, Dignity Brown, Bluish Black
- **Classic Heritage (9)**: Silky Silver, Radiant Red, Blazing Red, Serene Blue, Granite Grey, Dusky Brown, Ecru Beige, Firebrick Red, Superior White

## How to Install on Your Aftermarket Android Car Screen

1. Copy `dist/ErtigaHeadUnit.apk` to a **USB pen drive** (FAT32 formatted).
2. Plug the USB drive into your car head unit's USB port.
3. Open **File Manager** (or APK Installer) on your Android screen and tap `ErtigaHeadUnit.apk`.
4. If prompted, allow **Install from Unknown Sources** for File Manager.
5. Open **Ertiga Drive OS**.
6. Go to **Settings → Grant All** to allow:
   - **Location / GPS** (live speedometer, compass, trip computer, and Wi-Fi SSID/scanning)
   - **Bluetooth** (paired devices & connected phone display on Android 12+)
7. *(Optional)* Tap **Enable Track Sync** inside the **Media** tab to show live Spotify / YouTube Music song titles.
8. *(Optional)* Tap **Set as Default Car Launcher** inside **Settings** so the screen boots straight into Ertiga Drive OS every time you turn on the ignition!

### Installing via ADB (Optional)

```bash
adb install -r dist/ErtigaHeadUnit.apk
```

## Rebuilding from Source

```bash
chmod +x build.sh
./build.sh
```
