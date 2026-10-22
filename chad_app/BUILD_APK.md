# Build CHAD APK

1. Install Android Studio (includes the SDK + Java).
2. Google sign-in for Drive backup (see CHAD_CLOUD_SETUP.md): in Google Cloud Console create
   - a **Web** OAuth client -> put its ID in `capacitor.config.json` (`serverClientId`) AND in `GOOGLE_CLIENT_ID` in `www/index.html`
   - an **Android** OAuth client: package `com.chad.contacts` + your SHA-1 (Android Studio: Gradle > signingReport)
   - enable the Google Drive API; add your Gmail as a test user on the consent screen.
3. In this folder:  `npm install --legacy-peer-deps && npx cap sync android`
4. `npx cap open android` -> Build > Build APK(s). Output: android/app/build/outputs/apk/debug/app-debug.apk
5. Updating the app later: replace www/index.html, run `npx cap sync android`, rebuild.
   IMPORTANT: sign with the SAME key and keep package `com.chad.contacts`, otherwise Android treats it as a new app.
   To keep your existing contacts, install over your old APK only if it used the same package id + signing key;
   otherwise first do Backup in the old app (or vCard export).

## App lock
Settings (gear) -> "App lock & authenticator": 6-digit PIN, fingerprint/face unlock (APK only),
authenticator (Google Authenticator) to reset a forgotten PIN. Emergency button works from the lock screen.
Without an authenticator, a forgotten PIN means erasing the phone's CHAD data and restoring from the Drive backup.
