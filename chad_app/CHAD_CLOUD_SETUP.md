# CHAD encrypted cloud backup: Google setup (one time, ~15 min)

Code is already in chad_stable.html. It needs a Google OAuth client ID.

## 1. Google Cloud project
1. console.cloud.google.com -> create project "CHAD".
2. APIs & Services -> Library -> enable "Google Drive API".
3. OAuth consent screen -> External -> app name CHAD, your email.
   Add scope: .../auth/drive.appdata   (only this one; it is the hidden app folder).
   Add yourself and testers as Test users while in Testing mode.
4. Credentials -> Create credentials -> OAuth client ID -> Web application.
   Authorized JavaScript origins: https://my-chad.netlify.app
   Copy the Client ID.

## 2. Put the ID in the app
In chad_stable.html find:   var GOOGLE_CLIENT_ID='';
and paste the ID between the quotes. Redeploy to Netlify.
NOTE: Google sign-in does NOT work from a local file (file://). Test on the Netlify URL.

## 3. Android APK (Capacitor)
Browser sign-in popups don't work inside the app WebView, so use the native plugin:
   npm i @codetrix-studio/capacitor-google-auth
   npx cap sync
In capacitor.config.json add:
   "plugins": { "GoogleAuth": { "scopes": ["https://www.googleapis.com/auth/drive.appdata"],
                                "serverClientId": "<your WEB client id>",
                                "forceCodeForRefreshToken": true } }
In Google Cloud also create an OAuth client of type ANDROID:
   package name com.inoster.chad + the SHA-1 of your signing key
   (debug key: cd android && ./gradlew signingReport).
Before the public launch, submit the consent screen for verification (drive.appdata is a low-risk scope).

## What users see
Settings -> Cloud backup (encrypted):
 - first time: choose passphrase (8+ chars) -> app shows a RECOVERY KEY once. Save it.
 - Back up now / Restore (merge) / Forgot passphrase -> use recovery key.
Contacts (with photos) are encrypted on the phone with AES-256-GCM before upload.
Google stores only ciphertext. Lose passphrase AND recovery key = backup is unreadable.

## Not built yet
 - Media (photos/videos/docs) upload: same encryption, chunked + resumable (next step).
 - Automatic daily backup.
