package com.chad.contacts;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import java.util.ArrayList;
import java.util.LinkedHashMap;

// Keeps PC sharing alive when CHAD is minimized or swiped away, and shows the running transfers in a notification.
public class PcService extends Service {
  private static final String CH = "chad_pc", CH_DONE = "chad_pc_done";
  private static final int ID = 78;
  private static final LinkedHashMap<Long, Object[]> xf = new LinkedHashMap<Long, Object[]>(); // id -> {Boolean receiving, name, Long done, Long total}
  private static volatile boolean up = false;
  private static Context app;
  private static int doneN = 0;

  @Override public IBinder onBind(Intent i) { return null; }

  static void begin(Context c) {
    try {
      app = c.getApplicationContext();
      Intent i = new Intent(c, PcService.class);
      if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    } catch (Throwable e) { }
  }
  static void end(Context c) {
    synchronized (xf) { xf.clear(); }
    try { c.stopService(new Intent(c, PcService.class)); } catch (Throwable e) { }
  }
  static void progress(boolean receiving, long id, String name, long done, long total, boolean fin) {
    synchronized (xf) { if (fin) xf.remove(id); else xf.put(id, new Object[]{receiving, name, done, total}); }
    refresh();
  }
  static void drop(long id) { synchronized (xf) { xf.remove(id); } refresh(); }

  private static void channels(Context c) {
    if (Build.VERSION.SDK_INT < 26) return;
    NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
    if (nm == null) return;
    nm.createNotificationChannel(new NotificationChannel(CH, "PC sharing", NotificationManager.IMPORTANCE_LOW));
    nm.createNotificationChannel(new NotificationChannel(CH_DONE, "Finished transfers", NotificationManager.IMPORTANCE_LOW));
  }
  private static void refresh() {
    try {
      if (!up || app == null) return;
      NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
      if (nm != null) nm.notify(ID, build(app));
    } catch (Throwable e) { }
  }
  private static String sz(long b) {
    if (b < 1024) return b + " B";
    if (b < 1048576) return String.format(java.util.Locale.US, "%.0f KB", b / 1024.0);
    if (b < 1073741824L) return String.format(java.util.Locale.US, "%.1f MB", b / 1048576.0);
    return String.format(java.util.Locale.US, "%.2f GB", b / 1073741824.0);
  }
  private static PendingIntent openApp(Context c, int rc) {
    Intent open = new Intent(c, MainActivity.class);
    open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    return PendingIntent.getActivity(c, rc, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
  }
  private static Notification build(Context c) {
    channels(c);
    Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, CH) : new Notification.Builder(c);
    ArrayList<Object[]> l;
    synchronized (xf) { l = new ArrayList<Object[]>(xf.values()); }
    String title, text; int icon = android.R.drawable.stat_sys_upload; boolean prog = false; int pct = 0; boolean indet = false;
    if (l.isEmpty()) {
      title = "Sharing with PC"; text = "Ready. Tap to open.";
      icon = android.R.drawable.stat_sys_upload_done;
    } else {
      long d = 0, t = 0; for (Object[] e : l) { d += (Long) e[2]; t += (Long) e[3]; }
      pct = t > 0 ? (int) Math.min(100, d * 100 / t) : 0; indet = t <= 0; prog = true;
      if (l.size() == 1) {
        Object[] e = l.get(0); boolean rec = (Boolean) e[0];
        title = (rec ? "Receiving: " : "Sending: ") + e[1];
        icon = rec ? android.R.drawable.stat_sys_download : android.R.drawable.stat_sys_upload;
        text = t > 0 ? pct + "% · " + sz(d) + " of " + sz(t) : sz(d);
      } else {
        title = l.size() + " files transferring";
        text = t > 0 ? pct + "% · " + sz(d) + " of " + sz(t) : sz(d);
      }
    }
    Intent off = new Intent(c, PcService.class); off.setAction("CHAD_PC_OFF");
    PendingIntent po = PendingIntent.getService(c, 3, off, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    b.setContentTitle(title).setContentText(text).setSmallIcon(icon).setContentIntent(openApp(c, 2)).setOngoing(true).setOnlyAlertOnce(true);
    if (Build.VERSION.SDK_INT >= 26) { b.setColor(0xFFFFFFFF); b.setColorized(true); }
    if (prog) b.setProgress(100, pct, indet);
    b.addAction(0, "Stop sharing", po);
    return b.build();
  }
  // A small "finished" notice (shown when CHAD is not on screen).
  static void notice(Context c, String title, String text) {
    try {
      channels(c);
      NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
      if (nm == null) return;
      Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, CH_DONE) : new Notification.Builder(c);
      b.setContentTitle(title).setContentText(text).setSmallIcon(android.R.drawable.stat_sys_upload_done).setContentIntent(openApp(c, 4)).setAutoCancel(true);
      nm.notify(200 + (doneN++ % 40), b.build());
    } catch (Throwable e) { }
  }

  @Override public int onStartCommand(Intent intent, int flags, int startId) {
    if (intent != null && "CHAD_PC_OFF".equals(intent.getAction())) {
      try { PcShare.stopFromNotification(); } catch (Throwable e) { }
      up = false;
      try { stopForeground(true); } catch (Throwable e) { }
      stopSelf();
      return START_NOT_STICKY;
    }
    try {
      app = getApplicationContext();
      Notification n = build(this);
      if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
      else startForeground(ID, n);
      up = true;
    } catch (Throwable e) { }
    return START_NOT_STICKY;
  }
  @Override public void onDestroy() { up = false; super.onDestroy(); }
}
