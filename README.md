# Family Safety Tracker (Android)

A lightweight Android location-sharing application built with **Jetpack Compose**, **WorkManager**, **Room Local Database**, **Encrypted MQTT Sync**, **QR / Invite Code Pairing**, and **Google Maps Route Launch**.

---

## Features Implemented

1. **Lightweight 15-Minute Periodic Check-In:**
   - Uses **WorkManager** (`PeriodicLocationWorker`) to capture GPS coordinates, speed-derived activity state, and battery level every 15 minutes in the background without running a persistent foreground notification service.
   - Publishes updates while the app is open and includes a one-tap **Sync Now** button for immediate location check-ins.

2. **Connect via Invite Code or QR Code:**
   - Every user has a private Family Invite Code (e.g. `FS-XXXX-XXXX`) and scannable QR Code.
   - Share your **My QR** code or invite code, or pair with family members using the built-in **Scan QR** camera scanner or **Enter Code** dialog.

3. **Online / Offline Presence & Last-Known Coordinates:**
   - Displays live **`Online`** (green) or **`Offline`** (grey) status for every connected family member via AES-256-GCM encrypted MQTT presence and Last Will and Testament (LWT).
   - When a member goes offline or disconnects after a periodic check-in, their **last-known coordinates** (`lat, lng`), battery level, activity state, and timestamp (`Last online: ...`) remain visible and persisted locally in Room DB.

4. **One-Tap Google Maps Route Launch:**
   - Each member card provides a **Route** button that launches Google Maps directly with turn-by-turn directions to that member's latest coordinates (falling back to a generic map/browser chooser if Google Maps is not installed).

5. **Offline Storage & Auto-Sync Engine:**
   - When internet connectivity is unavailable, recorded coordinates queue locally in **Room SQLite Database** and upload automatically via **WorkManager** (`LocationSyncWorker`) when connectivity is restored.

---

## Building the APK via GitHub Actions

GitHub Actions (`.github/workflows/build-apk.yml`) automatically builds the APK on every push to `main`:
1. Open the **Actions** tab on GitHub.
2. Select the latest **Build Android APK** run.
3. Download **`FamilySafety-Debug-APK`** from the **Artifacts** section and extract `app-debug.apk`.
