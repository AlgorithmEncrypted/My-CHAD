package com.chad.contacts;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;
import android.telecom.TelecomManager;
import android.telephony.TelephonyManager;
import org.json.JSONArray;

// Listens for ringing calls and (1) auto-declines numbers on CHAD's block list, (2) opens the CHAD call card.
public class CallReceiver extends BroadcastReceiver {
  private static boolean ringing = false;
  private static String lastNum = null;

  private static String tail(String s) {
    if (s == null) return "";
    String d = s.replaceAll("[^0-9]", "");
    return d.length() > 10 ? d.substring(d.length() - 10) : d;
  }

  @Override public void onReceive(Context ctx, Intent in) {
    try {
      if (!TelephonyManager.ACTION_PHONE_STATE_CHANGED.equals(in.getAction())) return;
      String st = in.getStringExtra(TelephonyManager.EXTRA_STATE);
      String num = in.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER);
      if (TelephonyManager.EXTRA_STATE_RINGING.equals(st)) {
        if (num == null) num = "";
        if (ringing && (num.length() == 0 || num.equals(lastNum))) return;   // Android sends RINGING twice
        ringing = true; lastNum = num;
        SharedPreferences sp = ctx.getSharedPreferences("chad", Context.MODE_PRIVATE);
        // Block list: decline straight away, no card
        String t = tail(num);
        if (t.length() >= 7) {
          try {
            JSONArray b = new JSONArray(sp.getString("blocked", "[]"));
            for (int i = 0; i < b.length(); i++) {
              if (t.equals(tail(b.optString(i)))) {
                if (Build.VERSION.SDK_INT >= 28) {
                  TelecomManager tm = (TelecomManager) ctx.getSystemService(Context.TELECOM_SERVICE);
                  tm.endCall();
                }
                return;
              }
            }
          } catch (Throwable e) { }
        }
        if (!sp.getBoolean("cardOn", true)) return;
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(ctx)) return;   // Android only lets us open CHAD from the background with this
        Intent i = new Intent(ctx, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        i.putExtra("chad_in", num);
        ctx.startActivity(i);
      } else {
        if (!ringing) return;
        ringing = false; lastNum = null;
        MainActivity a = MainActivity.cur;
        if (a != null) a.callEnded();
      }
    } catch (Throwable e) { }
  }
}
