package com.chad.contacts;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import org.json.JSONArray;
import org.json.JSONObject;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.webkit.JavascriptInterface;
import java.io.File;
import java.io.RandomAccessFile;
import java.util.Locale;
import android.Manifest;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.content.Context;
import android.content.SharedPreferences;
import android.telecom.TelecomManager;
import android.view.WindowManager;
import com.getcapacitor.BridgeActivity;

// Opens .vcf files shared/tapped from WhatsApp etc. and hands the text to the web app (window.chadIncomingVCF).
public class MainActivity extends BridgeActivity {
  static MainActivity cur;
  static volatile boolean fg = false;
  androidx.activity.result.ActivityResultLauncher<Uri> folderLauncher;
  androidx.activity.result.ActivityResultLauncher<String[]> pickLauncher;
  @Override
  public void onCreate(Bundle b) {
    super.onCreate(b);
    cur = this;
    startDiag();
    try { getBridge().getWebView().addJavascriptInterface(new RecBridge(), "ChadNative"); } catch (Exception e) { }
    try { getBridge().getWebView().addJavascriptInterface(new NearShare(this), "ChadNear"); } catch (Throwable e) { }
    try { getBridge().getWebView().addJavascriptInterface(new PcShare(this), "ChadPc"); } catch (Throwable e) { }
    try {
      folderLauncher = registerForActivityResult(new androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree(), new androidx.activity.result.ActivityResultCallback<Uri>() {
        @Override public void onActivityResult(Uri u) { try { NearShare.onFolderResult(MainActivity.this, u); } catch (Throwable e2) { } }
      });
    } catch (Throwable e) { }
    try {
      pickLauncher = registerForActivityResult(new androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments(), new androidx.activity.result.ActivityResultCallback<java.util.List<Uri>>() {
        @Override public void onActivityResult(java.util.List<Uri> l) { try { PcShare.onPicked(MainActivity.this, l); } catch (Throwable e2) { } }
      });
    } catch (Throwable e) { }
    // Back button: let the web app close an open card / overlay first; only exit when nothing is open.
    final androidx.activity.OnBackPressedCallback cb = new androidx.activity.OnBackPressedCallback(true) {
      @Override public void handleOnBackPressed() {
        final androidx.activity.OnBackPressedCallback self = this;
        try {
          getBridge().getWebView().evaluateJavascript("(function(){try{return window.chadBack&&window.chadBack()?'1':'0';}catch(e){return '0';}})()", new android.webkit.ValueCallback<String>() {
            @Override public void onReceiveValue(String v) {
              if (v != null && v.contains("1")) return;
              self.setEnabled(false);
              getOnBackPressedDispatcher().onBackPressed();
              self.setEnabled(true);
            }
          });
        } catch (Exception e) { self.setEnabled(false); getOnBackPressedDispatcher().onBackPressed(); self.setEnabled(true); }
      }
    };
    getOnBackPressedDispatcher().addCallback(this, cb);
    handle(getIntent());
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    handle(intent);
  }

  private void handle(Intent intent) {
    if (intent == null) return;
    if (intent.hasExtra("chad_in")) { handleCall(intent); return; }
    String action = intent.getAction();
    Uri uri = null;
    if (Intent.ACTION_VIEW.equals(action)) uri = intent.getData();
    else if (Intent.ACTION_SEND.equals(action)) uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
    if (uri == null) return;
    String sch = uri.getScheme();
    if ("chad".equals(sch) || "https".equals(sch) || "http".equals(sch)) {
      final String js2 = "(typeof window.chadOpenLink==='function')?(window.chadOpenLink(" + JSONObject.quote(uri.toString()) + "),true):false";
      deliver(js2, 0);
      return;
    }
    try {
      InputStream in = getContentResolver().openInputStream(uri);
      if (in == null) return;
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[8192];
      int n;
      while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
      in.close();
      final String js = "(typeof window.chadIncomingVCF==='function')?(window.chadIncomingVCF(" + JSONObject.quote(out.toString("UTF-8")) + "),true):false";
      deliver(js, 0);
    } catch (Exception e) { /* ignore unreadable file */ }
  }


  // ---- Incoming call card: CallReceiver starts this activity with "chad_in" (the caller's number, may be empty) ----
  private void handleCall(Intent intent) {
    try {
      String num = intent.getStringExtra("chad_in");
      if (num == null) num = "";
      intent.removeExtra("chad_in");
      try {
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true); }
        else getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
      } catch (Throwable e) { }
      deliver("(typeof window.chadIncoming==='function')?(window.chadIncoming(" + JSONObject.quote(num) + "),true):false", 0);
    } catch (Throwable e) { }
  }
  // Called by CallReceiver when the call was answered / ended / missed.
  void callEnded() {
    runOnUiThread(new Runnable() { public void run() {
      try {
        if (getBridge() != null && getBridge().getWebView() != null)
          getBridge().getWebView().evaluateJavascript("(function(){try{window.chadIncomingEnd&&window.chadIncomingEnd();}catch(e){}})()", null);
      } catch (Throwable e) { }
    }});
  }
  @Override public void onDestroy() {
    if (cur == this) cur = null;
    super.onDestroy();
  }

  // The page may still be loading on a cold start, so retry until the JS handler exists.
  private void deliver(final String js, final int tries) {
    new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
      public void run() {
        if (getBridge() == null || getBridge().getWebView() == null) { if (tries < 20) deliver(js, tries + 1); return; }
        getBridge().getWebView().evaluateJavascript(js, value -> {
          if (!"true".equals(value) && tries < 20) deliver(js, tries + 1);
        });
      }
    }, tries == 0 ? 600 : 500);
  }

  // DIAGNOSTIC: logs the bar colours and window focus for 25 s after start (Logcat tag CHADDBG). Safe to leave in.
  private final long diagT0 = android.os.SystemClock.elapsedRealtime();
  private boolean diagFocus = true;
  private void startDiag() {
    final Handler h = new Handler(Looper.getMainLooper());
    h.post(new Runnable() { public void run() {
      try {
        long dt = android.os.SystemClock.elapsedRealtime() - diagT0;
        String nav = String.format("#%08X", getWindow().getNavigationBarColor());
        String deco = "n/a";
        try { android.graphics.drawable.Drawable d = getWindow().getDecorView().getBackground(); if (d instanceof android.graphics.drawable.ColorDrawable) deco = String.format("#%08X", ((android.graphics.drawable.ColorDrawable) d).getColor()); } catch (Throwable e) { }
        Log.d("CHADDBG", "t=" + dt + "ms nav=" + nav + " decor=" + deco + " focus=" + diagFocus + " lastBar=" + (haveBar ? String.format("#%08X", lastBar) : "none"));
        if (dt < 25000) h.postDelayed(this, 250);
      } catch (Throwable e) { }
    }});
  }
  private int lastBar = 0;
  private boolean haveBar = false;
  // Paints the window behind the status/navigation bars with the page colour and re-applies it whenever Android resets it.
  private void applyBars() {
    if (!haveBar) return;
    try {
      getWindow().getDecorView().setBackgroundColor(lastBar);
      try { getWindow().setNavigationBarColor(lastBar); getWindow().setStatusBarColor(lastBar); } catch (Throwable e) { }
      try { if (Build.VERSION.SDK_INT >= 29) getWindow().setNavigationBarContrastEnforced(false); } catch (Throwable e) { }
    } catch (Throwable e) { }
  }
  @Override public void onWindowFocusChanged(boolean hasFocus) {
    super.onWindowFocusChanged(hasFocus);
    diagFocus = hasFocus;
    Log.d("CHADDBG", "t=" + (android.os.SystemClock.elapsedRealtime() - diagT0) + "ms FOCUS " + hasFocus);
    if (hasFocus) applyBars();
  }
  @Override public void onPause() { fg = false; super.onPause(); }
  @Override public void onResume() {
    super.onResume();
    fg = true;
    applyBars();
  }

  // Asks for location permission, then asks the person to switch GPS on if it is off (at most once every 10 minutes).
  private long gpsAsked = 0;
  private boolean gpsDlgShowing = false, locPermAsked = false;
  private void checkGps() {
    try {
      if (gpsDlgShowing || isFinishing()) return;
      if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
        if (!locPermAsked) {
          locPermAsked = true;
          requestPermissions(new String[] { Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION }, 91);
        }
        return;
      }
      android.location.LocationManager lm = (android.location.LocationManager) getSystemService(Context.LOCATION_SERVICE);
      if (lm == null) return;
      boolean on;
      if (Build.VERSION.SDK_INT >= 28) on = lm.isLocationEnabled();
      else on = lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER);
      if (on) return;
      long now = android.os.SystemClock.elapsedRealtime();
      if (gpsAsked != 0 && now - gpsAsked < 600000L) return;
      gpsAsked = now;
      gpsDlgShowing = true;
      new android.app.AlertDialog.Builder(this)
        .setTitle("Turn on location (GPS)")
        .setMessage("CHAD uses your location to tag where you met a contact and for emergency messages. Turn on location now?")
        .setPositiveButton("Turn on", new android.content.DialogInterface.OnClickListener() {
          public void onClick(android.content.DialogInterface d, int w) {
            try { startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)); } catch (Throwable t) { }
          }
        })
        .setNegativeButton("Not now", null)
        .setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
          public void onDismiss(android.content.DialogInterface d) { gpsDlgShowing = false; }
        })
        .show();
    } catch (Throwable t) { gpsDlgShowing = false; }
  }

  // Finds call recordings on shared storage (needs "All files access") and lets the web app read them.
  public class RecBridge {
    // Paints the area behind the status bar / navigation bar so it matches the web page (no white strips).
    @JavascriptInterface public void dbg(String msg) {
      Log.d("CHADDBG", "t=" + (android.os.SystemClock.elapsedRealtime() - diagT0) + "ms JS: " + msg);
    }
    @JavascriptInterface public void bars(final String hex) {
      runOnUiThread(new Runnable() {
        public void run() {
          try { lastBar = android.graphics.Color.parseColor(hex); haveBar = true; applyBars(); } catch (Exception e) { }
        }
      });
    }
    // Share a file (built in chunks by the web app) through the Android share sheet.
    private File shF = null;
    @JavascriptInterface public boolean shareStart(String name) {
      try {
        File dir = new File(getCacheDir(), "share"); if (!dir.exists()) dir.mkdirs();
        String safe = name == null ? "file" : name.replaceAll("[\\\\/:*?\"<>|]", "_");
        shF = new File(dir, safe); if (shF.exists()) shF.delete();
        return shF.createNewFile();
      } catch (Exception e) { shF = null; return false; }
    }
    @JavascriptInterface public boolean shareChunk(String b64) {
      try {
        if (shF == null) return false;
        byte[] d = Base64.decode(b64, Base64.DEFAULT);
        java.io.FileOutputStream o = new java.io.FileOutputStream(shF, true); o.write(d); o.close();
        return true;
      } catch (Exception e) { return false; }
    }
    @JavascriptInterface public boolean shareEnd(final String mime, final String title) {
      try {
        if (shF == null) return false;
        final File f = shF; shF = null;
        final Uri u = androidx.core.content.FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".fileprovider", f);
        runOnUiThread(new Runnable() { public void run() {
          try {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType(mime == null || mime.length() == 0 ? "*/*" : mime);
            i.putExtra(Intent.EXTRA_STREAM, u);
            i.putExtra(Intent.EXTRA_SUBJECT, title);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent c = Intent.createChooser(i, title == null ? "Share" : title);
            c.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(c);
          } catch (Exception e) { }
        } });
        return true;
      } catch (Exception e) { return false; }
    }
    // Opens the phone's own "new contact" screen, pre-filled. The user taps Save there.
    @JavascriptInterface public boolean saveToPhone(String json) {
      try {
        JSONObject o = new JSONObject(json);
        Intent i = new Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI);
        i.setType(ContactsContract.Contacts.CONTENT_TYPE);
        i.putExtra(ContactsContract.Intents.Insert.NAME, o.optString("name", ""));
        JSONArray ph = o.optJSONArray("phones");
        if (ph != null && ph.length() > 0) {
          i.putExtra(ContactsContract.Intents.Insert.PHONE, ph.optString(0));
          i.putExtra(ContactsContract.Intents.Insert.PHONE_TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE);
        }
        if (ph != null && ph.length() > 1) {
          i.putExtra(ContactsContract.Intents.Insert.SECONDARY_PHONE, ph.optString(1));
          i.putExtra(ContactsContract.Intents.Insert.SECONDARY_PHONE_TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_WORK);
        }
        if (ph != null && ph.length() > 2) {
          i.putExtra(ContactsContract.Intents.Insert.TERTIARY_PHONE, ph.optString(2));
        }
        String em = o.optString("email", ""); if (em.length() > 0) i.putExtra(ContactsContract.Intents.Insert.EMAIL, em);
        String co = o.optString("company", ""); if (co.length() > 0) i.putExtra(ContactsContract.Intents.Insert.COMPANY, co);
        String nt = o.optString("notes", ""); if (nt.length() > 0) i.putExtra(ContactsContract.Intents.Insert.NOTES, nt);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
        return true;
      } catch (Exception e) { return false; }
    }
    // WhatsApp video call to a number that is saved in the phone contacts (needs the Contacts permission).
    // Cellular (carrier) video call: ViLTE / VoLTE video through the phone's dialer

    // ---- Dialer / incoming card ----
    @JavascriptInterface public boolean dial(String number) {
      try {
        if (number == null) return false;
        String num = number.replaceAll("[^0-9+*#]", "");
        if (num.length() < 3) return false;
        Uri tel = Uri.fromParts("tel", num, null);
        boolean can = Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED;
        // go straight to the system phone, so Android never shows an "Open with" list (Zoom etc.)
        if (can && Build.VERSION.SDK_INT >= 23) {
          try {
            ((android.telecom.TelecomManager) getSystemService(Context.TELECOM_SERVICE)).placeCall(tel, new Bundle());
            return true;
          } catch (Exception e0) { }
        }
        Intent i = new Intent(can ? Intent.ACTION_CALL : Intent.ACTION_DIAL, tel);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
          android.telecom.TelecomManager tm = (android.telecom.TelecomManager) getSystemService(Context.TELECOM_SERVICE);
          String dp = tm.getDefaultDialerPackage();
          if (dp != null) i.setPackage(dp);
        } catch (Exception e1) { }
        startActivity(i);
        if (!can) {
          runOnUiThread(new Runnable() { public void run() {
            try { requestPermissions(new String[]{Manifest.permission.CALL_PHONE}, 80); } catch (Exception e) { }
          }});
        }
        return true;
      } catch (Exception e) { return false; }
    }
    private boolean has(String p) { return Build.VERSION.SDK_INT < 23 || checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }
    // JSON: which pieces of the incoming-call card are ready
    @JavascriptInterface public String callSetup() {
      try {
        JSONObject o = new JSONObject();
        o.put("phone", has(Manifest.permission.READ_PHONE_STATE));
        o.put("answer", Build.VERSION.SDK_INT < 26 || has(Manifest.permission.ANSWER_PHONE_CALLS));
        o.put("log", has(Manifest.permission.READ_CALL_LOG));
        o.put("overlay", Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(MainActivity.this));
        try { o.put("batt", Build.VERSION.SDK_INT < 23 || ((android.os.PowerManager) getSystemService(Context.POWER_SERVICE)).isIgnoringBatteryOptimizations(getPackageName())); } catch (Exception e2) { }
        o.put("on", getSharedPreferences("chad", Context.MODE_PRIVATE).getBoolean("cardOn", true));
        return o.toString();
      } catch (Exception e) { return "{}"; }
    }
    @JavascriptInterface public void askCallPerms() {
      runOnUiThread(new Runnable() { public void run() {
        try {
          java.util.ArrayList<String> need = new java.util.ArrayList<String>();
          String[] all = Build.VERSION.SDK_INT >= 26
            ? new String[]{Manifest.permission.READ_PHONE_STATE, Manifest.permission.ANSWER_PHONE_CALLS, Manifest.permission.READ_CALL_LOG, Manifest.permission.CALL_PHONE}
            : new String[]{Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CALL_LOG, Manifest.permission.CALL_PHONE};
          for (String p : all) if (!has(p)) need.add(p);
          if (need.size() > 0) requestPermissions(need.toArray(new String[0]), 81);
        } catch (Exception e) { }
      }});
    }
    @JavascriptInterface public void askOverlay() {
      runOnUiThread(new Runnable() { public void run() {
        try {
          Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()));
          startActivity(i);
        } catch (Exception e) { }
      }});
    }
    @JavascriptInterface public void askBattery() {
      runOnUiThread(new Runnable() { public void run() {
        try {
          Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()));
          startActivity(i);
        } catch (Exception e) {
          try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); } catch (Exception e2) { }
        }
      }});
    }
    @JavascriptInterface public void openAppInfo() {
      runOnUiThread(new Runnable() { public void run() {
        try {
          startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
        } catch (Exception e) { }
      }});
    }
    @JavascriptInterface public void setCardOn(boolean on) {
      try { getSharedPreferences("chad", Context.MODE_PRIVATE).edit().putBoolean("cardOn", on).apply(); } catch (Exception e) { }
    }
    // JSON array of 10-digit numbers CHAD should decline automatically
    @JavascriptInterface public void setBlocked(String json) {
      try { getSharedPreferences("chad", Context.MODE_PRIVATE).edit().putString("blocked", json == null ? "[]" : json).apply(); } catch (Exception e) { }
    }
    @JavascriptInterface public boolean answerCall() {
      try {
        if (Build.VERSION.SDK_INT < 26) return false;
        TelecomManager tm = (TelecomManager) getSystemService(Context.TELECOM_SERVICE);
        tm.acceptRingingCall();
        return true;
      } catch (Throwable e) { return false; }
    }
    @JavascriptInterface public boolean declineCall() {
      try {
        if (Build.VERSION.SDK_INT < 28) return false;
        TelecomManager tm = (TelecomManager) getSystemService(Context.TELECOM_SERVICE);
        return tm.endCall();
      } catch (Throwable e) { return false; }
    }
    // Hide CHAD again after the card was used (keeps the phone's own call screen on top)
    @JavascriptInterface public void cardDone(final boolean back) {
      runOnUiThread(new Runnable() { public void run() {
        try {
          if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(false); setTurnScreenOn(false); }
          else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        } catch (Throwable e) { }
        if (back) { try { moveTaskToBack(true); } catch (Throwable e) { } }
      }});
    }
    @JavascriptInterface public boolean videoCall(String number) {
      try {
        if (number == null) return false;
        String num = number.replaceAll("[^0-9+]", "");
        if (num.length() < 3) return false;
        Uri tel = Uri.fromParts("tel", num, null);
        boolean can = Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED;
        Intent i = new Intent(can ? Intent.ACTION_CALL : Intent.ACTION_DIAL, tel);
        i.putExtra("android.telecom.extra.START_CALL_WITH_VIDEO_STATE", 3);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
        if (!can) {
          runOnUiThread(new Runnable() { public void run() {
            try { requestPermissions(new String[]{Manifest.permission.CALL_PHONE}, 80); } catch (Exception e) { }
          }});
        }
        return true;
      } catch (Exception e) { return false; }
    }
    // ---- Truecaller: pick the best way to hand the number to the Truecaller app.
    // "view" = app opens the search link itself, "send" = app accepts shared text, "text" = app accepts selected text,
    // "launch" = app is installed but can only be opened (number must be pasted), "none" = not installed ----
    private Intent tcIntent(String mode, String url) {
      String pkg = "com.truecaller";
      String num = url == null ? "" : url.substring(url.lastIndexOf('/') + 1);
      Intent v;
      if ("view".equals(mode)) { v = new Intent(Intent.ACTION_VIEW, Uri.parse(url)); }
      else if ("send".equals(mode)) { v = new Intent(Intent.ACTION_SEND); v.setType("text/plain"); v.putExtra(Intent.EXTRA_TEXT, num); }
      else if ("text".equals(mode)) { v = new Intent(Intent.ACTION_PROCESS_TEXT); v.setType("text/plain"); v.putExtra(Intent.EXTRA_PROCESS_TEXT, num); v.putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true); }
      else { return getPackageManager().getLaunchIntentForPackage(pkg); }
      v.setPackage(pkg);
      return v;
    }
    @JavascriptInterface public String truecallerMode(String url) {
      try {
        PackageManager pm = getPackageManager();
        try { pm.getPackageInfo("com.truecaller", 0); } catch (Exception e) { return "none"; }
        String[] modes = {"view", "send", "text"};
        for (String m : modes) {
          Intent it = tcIntent(m, url);
          if (it != null && it.resolveActivity(pm) != null) return m;
        }
        return pm.getLaunchIntentForPackage("com.truecaller") != null ? "launch" : "none";
      } catch (Exception e) { return "none"; }
    }
    @JavascriptInterface public boolean openTruecaller(String url) {
      try {
        String m = truecallerMode(url);
        if ("none".equals(m)) return false;
        Intent it = tcIntent(m, url);
        if (it == null) return false;
        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(it);
        return true;
      } catch (Exception e) { return false; }
    }
    // ---- Silent save / update of a contact in the phone's contacts (needs WRITE_CONTACTS) ----
    @JavascriptInterface public boolean hasWriteContacts() {
      return Build.VERSION.SDK_INT < 23 || (checkSelfPermission(Manifest.permission.WRITE_CONTACTS) == PackageManager.PERMISSION_GRANTED
        && checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED);
    }
    @JavascriptInterface public void askWriteContacts() {
      runOnUiThread(new Runnable() { public void run() {
        try { requestPermissions(new String[]{Manifest.permission.WRITE_CONTACTS, Manifest.permission.READ_CONTACTS}, 79); } catch (Exception e) { }
      }});
    }
    private String digitsTail(String s) {
      if (s == null) return "";
      String d = s.replaceAll("[^0-9]", "");
      return d.length() > 10 ? d.substring(d.length() - 10) : d;
    }
    private boolean rawExists(long rawId) {
      Cursor c = null;
      try {
        c = getContentResolver().query(ContactsContract.RawContacts.CONTENT_URI, new String[]{ContactsContract.RawContacts._ID},
          ContactsContract.RawContacts._ID + "=? AND " + ContactsContract.RawContacts.DELETED + "=0", new String[]{String.valueOf(rawId)}, null);
        return c != null && c.moveToFirst();
      } catch (Exception e) { return false; } finally { if (c != null) c.close(); }
    }
    private java.util.HashSet<String> rawPhones(long rawId) {
      java.util.HashSet<String> set = new java.util.HashSet<String>();
      Cursor c = null;
      try {
        c = getContentResolver().query(ContactsContract.Data.CONTENT_URI, new String[]{ContactsContract.CommonDataKinds.Phone.NUMBER},
          ContactsContract.Data.RAW_CONTACT_ID + "=? AND " + ContactsContract.Data.MIMETYPE + "=?",
          new String[]{String.valueOf(rawId), ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE}, null);
        while (c != null && c.moveToNext()) set.add(digitsTail(c.getString(0)));
      } catch (Exception e) { } finally { if (c != null) c.close(); }
      return set;
    }
    private long findRawByNumber(String number) {
      Cursor c = null;
      try {
        Uri lookup = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number));
        c = getContentResolver().query(lookup, new String[]{ContactsContract.PhoneLookup._ID}, null, null, null);
        if (c != null && c.moveToFirst()) {
          long contactId = c.getLong(0);
          Cursor r = getContentResolver().query(ContactsContract.RawContacts.CONTENT_URI, new String[]{ContactsContract.RawContacts._ID},
            ContactsContract.RawContacts.CONTACT_ID + "=? AND " + ContactsContract.RawContacts.DELETED + "=0", new String[]{String.valueOf(contactId)}, null);
          try { if (r != null && r.moveToFirst()) return r.getLong(0); } finally { if (r != null) r.close(); }
        }
      } catch (Exception e) { } finally { if (c != null) c.close(); }
      return -1;
    }
    // json: {name, phones[], email, company, notes, rawId}. Returns {"ok":true,"rawId":N,"status":"created|updated|exists"} or {"ok":false}
    @JavascriptInterface public String saveContactSilent(String json) {
      try {
        if (!hasWriteContacts()) return "{\"ok\":false,\"err\":\"perm\"}";
        JSONObject o = new JSONObject(json);
        String name = o.optString("name", ""), email = o.optString("email", ""), company = o.optString("company", ""), notes = o.optString("notes", "");
        JSONArray ph = o.optJSONArray("phones"); if (ph == null) ph = new JSONArray();
        long rawId = o.optLong("rawId", -1);
        java.util.ArrayList<android.content.ContentProviderOperation> ops = new java.util.ArrayList<android.content.ContentProviderOperation>();
        JSONObject out = new JSONObject();
        if (rawId > 0 && rawExists(rawId)) {
          // update existing phone contact
          android.content.ContentValues nv = new android.content.ContentValues();
          nv.put(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, name);
          int n = getContentResolver().update(ContactsContract.Data.CONTENT_URI, nv,
            ContactsContract.Data.RAW_CONTACT_ID + "=? AND " + ContactsContract.Data.MIMETYPE + "=?",
            new String[]{String.valueOf(rawId), ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE});
          if (n == 0) {
            nv.put(ContactsContract.Data.RAW_CONTACT_ID, rawId);
            nv.put(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE);
            getContentResolver().insert(ContactsContract.Data.CONTENT_URI, nv);
          }
          java.util.HashSet<String> have = rawPhones(rawId);
          for (int k = 0; k < ph.length(); k++) {
            String num = ph.optString(k, ""); String t = digitsTail(num);
            if (t.length() < 5 || have.contains(t)) continue;
            android.content.ContentValues pv = new android.content.ContentValues();
            pv.put(ContactsContract.Data.RAW_CONTACT_ID, rawId);
            pv.put(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE);
            pv.put(ContactsContract.CommonDataKinds.Phone.NUMBER, num);
            pv.put(ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE);
            getContentResolver().insert(ContactsContract.Data.CONTENT_URI, pv);
          }
          if (email.length() > 0) {
            android.content.ContentValues ev = new android.content.ContentValues();
            ev.put(ContactsContract.CommonDataKinds.Email.ADDRESS, email);
            int m = getContentResolver().update(ContactsContract.Data.CONTENT_URI, ev,
              ContactsContract.Data.RAW_CONTACT_ID + "=? AND " + ContactsContract.Data.MIMETYPE + "=?",
              new String[]{String.valueOf(rawId), ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE});
            if (m == 0) {
              ev.put(ContactsContract.Data.RAW_CONTACT_ID, rawId);
              ev.put(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE);
              ev.put(ContactsContract.CommonDataKinds.Email.TYPE, ContactsContract.CommonDataKinds.Email.TYPE_HOME);
              getContentResolver().insert(ContactsContract.Data.CONTENT_URI, ev);
            }
          }
          if (company.length() > 0) {
            android.content.ContentValues cv = new android.content.ContentValues();
            cv.put(ContactsContract.CommonDataKinds.Organization.COMPANY, company);
            int m = getContentResolver().update(ContactsContract.Data.CONTENT_URI, cv,
              ContactsContract.Data.RAW_CONTACT_ID + "=? AND " + ContactsContract.Data.MIMETYPE + "=?",
              new String[]{String.valueOf(rawId), ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE});
            if (m == 0) {
              cv.put(ContactsContract.Data.RAW_CONTACT_ID, rawId);
              cv.put(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE);
              getContentResolver().insert(ContactsContract.Data.CONTENT_URI, cv);
            }
          }
          out.put("ok", true); out.put("rawId", rawId); out.put("status", "updated");
          return out.toString();
        }
        // not linked yet: if any number already exists in the phone, link to it instead of duplicating
        for (int k = 0; k < ph.length(); k++) {
          long ex = findRawByNumber(ph.optString(k, ""));
          if (ex > 0) { out.put("ok", true); out.put("rawId", ex); out.put("status", "exists"); return out.toString(); }
        }
        ops.add(android.content.ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
          .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null).withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null).build());
        ops.add(android.content.ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
          .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
          .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
          .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, name).build());
        for (int k = 0; k < ph.length(); k++) {
          String num = ph.optString(k, ""); if (digitsTail(num).length() < 5) continue;
          ops.add(android.content.ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
            .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
            .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
            .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, num)
            .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, k == 0 ? ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE : ContactsContract.CommonDataKinds.Phone.TYPE_WORK).build());
        }
        if (email.length() > 0) ops.add(android.content.ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
          .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
          .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE)
          .withValue(ContactsContract.CommonDataKinds.Email.ADDRESS, email)
          .withValue(ContactsContract.CommonDataKinds.Email.TYPE, ContactsContract.CommonDataKinds.Email.TYPE_HOME).build());
        if (company.length() > 0) ops.add(android.content.ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
          .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
          .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE)
          .withValue(ContactsContract.CommonDataKinds.Organization.COMPANY, company).build());
        if (notes.length() > 0) ops.add(android.content.ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
          .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
          .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE)
          .withValue(ContactsContract.CommonDataKinds.Note.NOTE, notes).build());
        android.content.ContentProviderResult[] res = getContentResolver().applyBatch(ContactsContract.AUTHORITY, ops);
        long nid = (res != null && res.length > 0 && res[0].uri != null) ? android.content.ContentUris.parseId(res[0].uri) : -1;
        out.put("ok", nid > 0); out.put("rawId", nid); out.put("status", "created");
        return out.toString();
      } catch (Exception e) { return "{\"ok\":false,\"err\":\"" + String.valueOf(e.getMessage()).replace("\"", "'") + "\"}"; }
    }
    @JavascriptInterface public boolean hasAll() {
      return Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager();
    }
    @JavascriptInterface public void askAll() {
      try {
        Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName()));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
      } catch (Exception e) {
        try { Intent i = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION); i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(i); } catch (Exception e2) { }
      }
    }
    // Runs a slow scan on a worker thread and hands the result back to the page, so the UI never freezes.
    // what: "list" | "contacts" | "callLog" | "read" (arg for read = "path|offset|len").
    @JavascriptInterface public void fetchAsync(final String what, final String arg, final String id) {
      new Thread(new Runnable() { public void run() {
        String r;
        try {
          if ("list".equals(what)) r = list();
          else if ("contacts".equals(what)) r = contacts();
          else if ("callLog".equals(what)) r = callLog(arg == null || arg.length() == 0 ? 0 : Double.parseDouble(arg));
          else if ("read".equals(what)) { String[] q = arg.split("\\|"); r = read(q[0], Double.parseDouble(q[1]), Integer.parseInt(q[2])); }
          else r = "[]";
        } catch (Throwable t) { r = "read".equals(what) ? "" : "[]"; }
        if (r == null) r = "read".equals(what) ? "" : "[]";
        final String js = "window.__chadNa&&window.__chadNa(" + JSONObject.quote(id) + "," + JSONObject.quote(r) + ")";
        runOnUiThread(new Runnable() { public void run() {
          try { getBridge().getWebView().evaluateJavascript(js, null); } catch (Throwable t) { }
        }});
      }}).start();
    }
    @JavascriptInterface public String list() {
      JSONArray out = new JSONArray();
      try {
        File root = Environment.getExternalStorageDirectory();
        java.util.HashSet<String> seen = new java.util.HashSet<String>();
        String[] known = {"Recordings/Call Recordings", "Recordings/Call", "Music/Recordings/Call Recordings", "Recordings", "Call", "CallRecordings", "Sounds/CallRecordings", "MIUI/sound_recorder/call_rec", "Music/Recordings", "DCIM/CallRecordings", "Download/CallRecordings"};
        for (String k : known) scan(new File(root, k), 0, out, seen);
        File[] top = root.listFiles();
        if (top != null) for (File f : top) {
          String n = f.getName().toLowerCase(Locale.ROOT);
          if (f.isDirectory() && (n.contains("record") || n.contains("call"))) scan(f, 0, out, seen);
        }
        // Universal pass: every audio file on the phone and SD card whose path or name looks like a call recording.
        int[] budget = new int[] { 60000 };
        wide(root, 0, out, seen, budget);
        File st = new File("/storage");
        File[] vols = st.listFiles();
        if (vols != null) for (File v : vols) {
          String vn = v.getName();
          if (vn.equals("emulated") || vn.equals("self") || !v.isDirectory()) continue;
          wide(v, 0, out, seen, budget);
        }
      } catch (Exception e) { }
      return out.toString();
    }
    private boolean isAudioName(String n) {
      return n.endsWith(".m4a") || n.endsWith(".amr") || n.endsWith(".mp3") || n.endsWith(".wav") || n.endsWith(".aac") || n.endsWith(".3gp") || n.endsWith(".ogg") || n.endsWith(".opus") || n.endsWith(".mp4") || n.endsWith(".awb");
    }
    private boolean looksLikeCall(String path, String name) {
      String p = path.toLowerCase(Locale.ROOT);
      if (p.contains("whatsapp") || p.contains("telegram") || p.contains("/ringtones") || p.contains("/notifications") || p.contains("/alarms") || p.contains("voice notes") || p.contains("/podcasts")) return false;
      if (p.contains("call") || p.contains("record") || p.contains("/rec") || p.contains("rec_") || p.contains("/voice")) return true;
      int run = 0, best = 0;
      for (int i = 0; i < name.length(); i++) {
        char c = name.charAt(i);
        if (c >= '0' && c <= '9') { run++; if (run > best) best = run; } else run = 0;
      }
      return best >= 10;
    }
    private void wide(File dir, int depth, JSONArray out, java.util.HashSet<String> seen, int[] budget) {
      try {
        if (dir == null || !dir.isDirectory() || depth > 6 || budget[0] <= 0) return;
        String dn = dir.getName();
        if (depth == 1 && (dn.equals("Android") || dn.startsWith("."))) return;
        if (dn.startsWith(".") || dn.equals("cache") || dn.equals(".thumbnails")) return;
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
          budget[0]--;
          if (budget[0] <= 0) return;
          if (f.isDirectory()) { wide(f, depth + 1, out, seen, budget); continue; }
          String n = f.getName().toLowerCase(Locale.ROOT);
          if (!isAudioName(n)) continue;
          String path = f.getAbsolutePath();
          if (seen.contains(path)) continue;
          String lp = path.toLowerCase(Locale.ROOT);
          if (n.endsWith(".mp4") && !lp.contains("call")) continue;          // videos / screen recordings are not calls
          if (lp.contains("screen") || lp.contains("/movies") || lp.contains("/dcim/camera")) continue;
          if (!looksLikeCall(path, n)) continue;
          long sz = f.length();
          if (sz < 2048 || sz > 80L * 1024 * 1024) continue;                   // skip tiny files and anything over 80 MB
          seen.add(path);
          JSONObject o = new JSONObject();
          o.put("path", path); o.put("name", f.getName()); o.put("size", f.length()); o.put("mtime", f.lastModified());
          out.put(o);
        }
      } catch (Exception e) { }
    }
    private void scan(File dir, int depth, JSONArray out, java.util.HashSet<String> seen) {
      try {
        if (dir == null || !dir.isDirectory() || depth > 3) return;
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
          if (f.isDirectory()) { scan(f, depth + 1, out, seen); continue; }
          String n = f.getName().toLowerCase(Locale.ROOT);
          if (!(n.endsWith(".m4a") || n.endsWith(".amr") || n.endsWith(".mp3") || n.endsWith(".wav") || n.endsWith(".aac") || n.endsWith(".3gp") || n.endsWith(".ogg") || n.endsWith(".opus") || n.endsWith(".mp4"))) continue;
          String path = f.getAbsolutePath();
          if (!seen.add(path)) continue;
          JSONObject o = new JSONObject();
          o.put("path", path); o.put("name", f.getName()); o.put("size", f.length()); o.put("mtime", f.lastModified());
          out.put(o);
        }
      } catch (Exception e) { }
    }


    @JavascriptInterface public boolean gpsOn() {
      try {
        android.location.LocationManager lm = (android.location.LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return true;
        if (Build.VERSION.SDK_INT >= 28) return lm.isLocationEnabled();
        return lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER);
      } catch (Throwable t) { return true; }
    }
    @JavascriptInterface public void askGps() {
      runOnUiThread(new Runnable() { public void run() {
        try { startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)); } catch (Throwable t) { }
      }});
    }
    @JavascriptInterface public boolean hasContacts() {
      return Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED;
    }
    @JavascriptInterface public void askContacts() {
      runOnUiThread(new Runnable() { public void run() {
        try { requestPermissions(new String[]{Manifest.permission.READ_CONTACTS}, 78); } catch (Exception e) { }
      }});
    }
    // Returns [{name, numbers:[{val,label}], emails:[], bd:"YYYY-MM-DD", org, addr, note, photo:"data:image/..."}]
    @JavascriptInterface public String contacts() {
      java.util.LinkedHashMap<Long, JSONObject> map = new java.util.LinkedHashMap<Long, JSONObject>();
      Cursor c = null;
      try {
        c = getContentResolver().query(ContactsContract.Data.CONTENT_URI,
          new String[]{ContactsContract.Data.CONTACT_ID, ContactsContract.Data.MIMETYPE, ContactsContract.Data.DISPLAY_NAME,
            ContactsContract.Data.DATA1, ContactsContract.Data.DATA2, ContactsContract.Data.PHOTO_THUMBNAIL_URI},
          ContactsContract.Data.IN_VISIBLE_GROUP + "=1", null, ContactsContract.Data.CONTACT_ID);
        if (c != null) {
          while (c.moveToNext()) {
            long id = c.getLong(0);
            String mt = c.getString(1);
            String d1 = c.getString(3);
            JSONObject o = map.get(id);
            if (o == null) {
              o = new JSONObject();
              o.put("name", c.getString(2) == null ? "" : c.getString(2));
              o.put("numbers", new JSONArray());
              o.put("emails", new JSONArray());
              String ph = c.getString(5);
              if (ph != null) o.put("photoUri", ph);
              map.put(id, o);
            }
            if (mt == null || d1 == null || d1.trim().length() == 0) continue;
            if (mt.equals(ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)) {
              int t = c.getInt(4);
              String lb = t == 1 ? "Home" : t == 3 ? "Work" : t == 2 ? "Mobile" : "Other";
              JSONObject n = new JSONObject(); n.put("val", d1.trim()); n.put("label", lb);
              o.getJSONArray("numbers").put(n);
            } else if (mt.equals(ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE)) {
              o.getJSONArray("emails").put(d1.trim());
            } else if (mt.equals(ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE)) {
              if (c.getInt(4) == ContactsContract.CommonDataKinds.Event.TYPE_BIRTHDAY && !o.has("bd")) o.put("bd", d1.trim());
            } else if (mt.equals(ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE)) {
              if (!o.has("org")) o.put("org", d1.trim());
            } else if (mt.equals(ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE)) {
              if (!o.has("addr")) o.put("addr", d1.trim());
            } else if (mt.equals(ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE)) {
              if (!o.has("note")) o.put("note", d1.trim());
            }
          }
        }
      } catch (Exception e) {
      } finally { try { if (c != null) c.close(); } catch (Exception e) { } }
      JSONArray out = new JSONArray();
      for (JSONObject o : map.values()) {
        try {
          if (o.optString("name").length() == 0 && o.getJSONArray("numbers").length() == 0) continue;
          String pu = o.optString("photoUri", "");
          if (pu.length() > 0) {
            InputStream in = null;
            try {
              in = getContentResolver().openInputStream(Uri.parse(pu));
              if (in != null) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[4096]; int n;
                while ((n = in.read(buf)) > 0 && bo.size() < 200000) bo.write(buf, 0, n);
                if (bo.size() > 0 && bo.size() < 200000) o.put("photo", "data:image/jpeg;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP));
              }
            } catch (Exception e) { } finally { try { if (in != null) in.close(); } catch (Exception e) { } }
          }
          o.remove("photoUri");
          out.put(o);
        } catch (Exception e) { }
      }
      return out.toString();
    }

    @JavascriptInterface public boolean hasLog() {
      return Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED;
    }
    @JavascriptInterface public void askLog() {
      runOnUiThread(new Runnable() { public void run() {
        try { requestPermissions(new String[]{Manifest.permission.READ_CALL_LOG}, 77); } catch (Exception e) { }
      }});
    }
    @JavascriptInterface public String callLog(double since) {
      JSONArray out = new JSONArray();
      Cursor c = null;
      try {
        c = getContentResolver().query(CallLog.Calls.CONTENT_URI,
          new String[]{CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION},
          CallLog.Calls.DATE + " > ?", new String[]{String.valueOf((long) since)}, CallLog.Calls.DATE + " DESC");
        if (c != null) {
          int n = 0;
          while (c.moveToNext() && n < 3000) {
            JSONObject o = new JSONObject();
            o.put("n", c.getString(0)); o.put("t", c.getInt(1)); o.put("d", c.getLong(2)); o.put("s", c.getLong(3));
            out.put(o); n++;
          }
        }
      } catch (Exception e) { }
      finally { if (c != null) c.close(); }
      return out.toString();
    }
    // Deletes one recording file from the phone. Only audio files inside shared storage are allowed.
    @JavascriptInterface public boolean deleteFile(String path) {
      try {
        if (path == null) return false;
        File f = new File(path).getCanonicalFile();
        String root = Environment.getExternalStorageDirectory().getCanonicalPath();
        String n = f.getName().toLowerCase(Locale.ROOT);
        if (!f.getPath().startsWith(root + "/")) return false;
        if (!(n.endsWith(".m4a") || n.endsWith(".amr") || n.endsWith(".mp3") || n.endsWith(".wav") || n.endsWith(".aac") || n.endsWith(".3gp") || n.endsWith(".ogg") || n.endsWith(".opus") || n.endsWith(".mp4"))) return false;
        if (!f.exists()) return true;
        boolean ok = f.delete();
        if (ok) { try { android.media.MediaScannerConnection.scanFile(MainActivity.this, new String[]{f.getPath()}, null, null); } catch (Exception e2) { } }
        return ok;
      } catch (Exception e) { return false; }
    }
    @JavascriptInterface public String read(String path, double offset, int len) {
      try {
        RandomAccessFile r = new RandomAccessFile(new File(path), "r");
        r.seek((long) offset);
        byte[] buf = new byte[len];
        int n = 0;
        while (n < len) { int k = r.read(buf, n, len - n); if (k <= 0) break; n += k; }
        r.close();
        if (n <= 0) return "";
        if (n < len) { byte[] t = new byte[n]; System.arraycopy(buf, 0, t, 0, n); buf = t; }
        return Base64.encodeToString(buf, Base64.NO_WRAP);
      } catch (Exception e) { return ""; }
    }
  }
}
