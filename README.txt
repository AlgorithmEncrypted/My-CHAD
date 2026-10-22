MY CHAD - lean project (about 1 MB). Keep this on a SHORT path like C:\chad

BUILD THE APK ANY TIME
1. Double-click BUILD.bat   (installs + syncs; first time takes a few minutes)
2. Open the chad_app\android folder in Android Studio
3. Build > Generate Signed App Bundle / APK > APK > pick your SAME keystore > release
   (same key + package com.chad.contacts = installs over the old app, contacts stay)

UPDATE THE APP LATER
- Replace chad_app\www\index.html with the new one, then run BUILD.bat again.
- If I send a new MainActivity.java, put it in
  chad_app\android\app\src\main\java\com\chad\contacts\

AI SUMMARIES (server) - only when functions\index.js changes
- Open cmd in chad_ai and run:  firebase deploy --only functions --project my-chad-510418
  (needs npm install inside chad_ai\functions first if you moved folders)

KEEP YOUR KEYSTORE FILE SAFE (not in this zip). Without it you cannot update the app.
