# CHAD AI call summary: server setup (one time, ~15 min)

Needs: Firebase project `my-chad-510418` on the **Blaze** (pay-as-you-go) plan. Cloud Functions require it.
Cost is tiny: a summary of a 2-minute call is a fraction of a cent. Summaries are unlimited for now (a 500/day runaway guard only). Usage is counted per user so it can become a paid feature later.

1. Get a Gemini API key: https://aistudio.google.com/apikey  (create key, copy it).
2. Firebase console -> Upgrade project to Blaze (set a budget alert, e.g. Rs 500).
3. On your PC (Node 20+):
   npm i -g firebase-tools
   firebase login
   cd chad_ai
   firebase use my-chad-510418
   firebase functions:secrets:set GEMINI_API_KEY      (paste the key when asked)
   firebase deploy --only functions
4. The deploy prints a URL like https://summarizecall-xxxxx-uc.a.run.app. Copy it.
5. In chad_stable.html (and www/index.html) set:   var CHAD_AI_URL='THAT_URL';
   Rebuild the APK / redeploy the site.

Your Firestore rules stay the same (the server uses admin access).
The key lives only on the server, never in the app.
