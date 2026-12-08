# Family Safety Tracker (Android)

A lightweight Android location-sharing application built with **Jetpack Compose**, **Foreground Service + AlarmManager + WorkManager**, **Room Local Database**, **Encrypted MQTT Sync**, **QR / Invite Code Pairing**, and **Google Maps Route Launch**.

---

## Features Implemented

1. **Reliable 15-Minute Background Check-In:**
   - Combines `BackgroundCheckInService` (foreground location keep-alive monitor), an **AlarmManager** Doze-resistant exact scheduler (`CheckInAlarmScheduler` + `CheckInAlarmReceiver` + `BootAlarmReceiver`), and **WorkManager** (`PeriodicLocationWorker`) to capture GPS coordinates, speed-derived activity state, and battery level every 15 minutes even when the screen is off or after device reboot.
   - Publishes live updates while the app is open, provides one-tap **Sync Now** / **Send Location Now** triggers, and includes a **Keep-Alive Background Monitor** toggle in Settings plus a guided **Background 15-Min Setup** checklist when any background permission or battery/alarm setting is missing.

2. **Connect via Invite Code or QR Code:**
   - Every user has a private Family Invite Code (e.g. `FS-XXXX-XXXX`) and scannable QR Code.
   - Share your **My QR** code or invite code, or pair with family members using the built-in **Scan QR** camera scanner or **Enter Code** dialog.

3. **Online / Offline Presence & Last-Known Coordinates:**
   - Displays live **`Online`** (green) or **`Offline`** (grey) status for every connected family member via AES-256-GCM encrypted MQTT presence and Last Will and Testament (LWT).
   - When a member goes offline or disconnects after a periodic check-in, their **last-known coordinates** (`lat, lng`), battery level, activity state, and timestamp (`Last online: ...`) remain visible and persisted locally in Room DB.

4. **24-Hour Offline Location Log & Auto-Sync Sharing:**
   - Stores location check-ins locally for 24 hours in **Room SQLite Database** (`member_location_logs` alongside the `offline_location_points` sync queue).
   - When internet connectivity is unavailable, recorded coordinates queue locally and automatically upload and share 24-hour log batches with connected family members via **WorkManager** (`LocationSyncWorker`) and encrypted MQTT sync once connectivity is restored.
   - Each member card includes a **`24h Log`** button to browse that member's 24-hour history (newest first, with timestamp, coordinates, battery status, and activity) and a one-tap **Route** button on every log entry.

5. **One-Tap Google Maps Route Launch:**
   - Both the main member card and every entry inside the **24h Log** dialog provide a **Route** button that launches Google Maps directly with turn-by-turn directions to those coordinates (falling back to a generic map/browser chooser if Google Maps is not installed).

---

## Building the APK via GitHub Actions

GitHub Actions (`.github/workflows/build-apk.yml`) automatically builds the APK on every push to `main`:
1. Open the **Actions** tab on GitHub.
2. Select the latest **Build Android APK** run.
3. Download **`FamilySafety-Debug-APK`** from the **Artifacts** section and extract `app-debug.apk`.
