# Project Rules

## APK Versioning & Naming
- Always include the app's `versionName` in both the compiled APK filename and the GitHub Actions artifact name:
  - APK output (`app/build.gradle.kts`): `FamilySafety-v<versionName>-<buildType>.apk` (for example, `FamilySafety-v1.3.0-debug.apk`).
  - GitHub Actions artifact (`.github/workflows/build-apk.yml`): `FamilySafety-v<versionName>-Debug-APK`.
- Whenever making functional changes for a new APK build, increment `versionCode` and `versionName` in `app/build.gradle.kts` so every APK and artifact automatically reflects the new version.
- Do not commit local downloaded `.zip` or `.apk` artifacts to git.
