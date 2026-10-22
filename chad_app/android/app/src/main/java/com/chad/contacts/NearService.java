package com.chad.contacts;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

// Keeps CHAD alive while Nearby share is on, so a transfer is not killed when you switch to another app.
public class NearService extends Service {
  private static final String CH = "chad_near";

  @Override public IBinder onBind(Intent i) { return null; }

  @Override public int onStartCommand(Intent intent, int flags, int startId) {
    if (intent != null && "CHAD_NEAR_OFF".equals(intent.getAction())) {
      try { NearShare.offFromNotification(); } catch (Throwable e) { }
      try { stopForeground(true); } catch (Throwable e) { }
      stopSelf();
      return START_NOT_STICKY;
    }
    try {
      NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
      if (Build.VERSION.SDK_INT >= 26 && nm != null) {
        nm.createNotificationChannel(new NotificationChannel(CH, "Nearby share", NotificationManager.IMPORTANCE_LOW));
      }
      Intent off = new Intent(this, NearService.class);
      off.setAction("CHAD_NEAR_OFF");
      PendingIntent pi = PendingIntent.getService(this, 1, off, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
      Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH) : new Notification.Builder(this);
      b.setContentTitle("CHAD nearby share is on")
       .setContentText("Tap to turn off sharing")
       .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
       .setContentIntent(pi)
       .setOngoing(true);
      if (Build.VERSION.SDK_INT >= 26) { b.setColor(0xFFFFFFFF); b.setColorized(true); }
      Notification n = b.build();
      if (Build.VERSION.SDK_INT >= 29) startForeground(77, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
      else startForeground(77, n);
    } catch (Exception e) { }
    return START_NOT_STICKY;
  }
}
