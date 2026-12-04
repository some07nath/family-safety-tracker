# Family Safety & Real-Time Location Tracker (Android)

A modern Android application built with **Jetpack Compose**, **OpenStreetMap (OSMDroid)**, **Room Local Database**, **WorkManager**, **Encrypted MQTT Real-Time Sync**, and **QR / Invite Code Pairing**.

---

## 🌟 Features Implemented

1. **Immediate Real-Time Location on Launch:**
   - Automatically locks your live GPS coordinates as soon as the app opens, centers the map on your position with a live accuracy halo, and updates continuously as you move.

2. **Connect via Invite Code or QR Code:**
   - Every user has a private Family Invite Code (e.g. `FS-XXXX-XXXX`) and scannable QR Code.
   - Scan a family member's QR code using the built-in camera scanner or enter their invite code manually to link accounts and start sharing live location mutually.

3. **Real-Time Multi-User Location Sharing (AES-256-GCM Encrypted):**
   - Connected family members share live GPS coordinates, speed, activity state, and battery level in real time over TLS/WSS with end-to-end payload encryption derived from the circle code.

4. **Online / Offline Presence & Last Known Online Location:**
   - Displays live **`Online`** (green) or **`Offline`** (grey) status for every connected member using MQTT presence + Last Will and Testament (LWT) + heartbeat checks.
   - When a member goes offline, their **last known location while online** and timestamp (`Last online: ...`) remain visible on the map and in the Family list (persisted locally in Room DB).

5. **Offline Storage & Auto-Sync Engine:**
   - When your own internet connection drops, location points queue locally in **Room SQLite Database** and automatically upload via **WorkManager** when connectivity restores.

6. **Emergency SOS with Automatic SMS Fallback:**
   - Broadcasts an instant high-priority SOS alert to all connected family members when online.
   - Automatically sends an emergency SMS with Google Maps coordinates to configured emergency numbers when internet is offline.

7. **Timeline & Route Playback:**
   - Plays back real recorded routes for Today for you or any connected member, including automatic dwell-stop detection.

---

## 🚀 Building the APK via GitHub Actions

GitHub Actions (`.github/workflows/build-apk.yml`) automatically builds the APK on every push to `main`:
1. Open the **Actions** tab on GitHub.
2. Select the latest **Build Android APK** run.
3. Download **`FamilySafety-Debug-APK`** from the **Artifacts** section and extract `app-debug.apk`.
