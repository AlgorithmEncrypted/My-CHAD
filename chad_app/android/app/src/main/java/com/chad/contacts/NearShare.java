package com.chad.contacts;

import android.Manifest;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import com.google.android.gms.nearby.Nearby;
import com.google.android.gms.nearby.connection.AdvertisingOptions;
import com.google.android.gms.nearby.connection.ConnectionInfo;
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback;
import com.google.android.gms.nearby.connection.ConnectionResolution;
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes;
import com.google.android.gms.nearby.connection.ConnectionsClient;
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo;
import com.google.android.gms.nearby.connection.DiscoveryOptions;
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback;
import com.google.android.gms.nearby.connection.Payload;
import com.google.android.gms.nearby.connection.PayloadCallback;
import com.google.android.gms.nearby.connection.PayloadTransferUpdate;
import com.google.android.gms.nearby.connection.Strategy;
import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanner;
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import org.json.JSONArray;
import org.json.JSONObject;

// CHAD to CHAD sharing with no internet: Google Nearby Connections (Bluetooth finds the phone, Wi-Fi Direct / hotspot moves big files; P2P_POINT_TO_POINT strategy).
// JS side: window.ChadNear. Events come back through window.chadNearEvt(obj).
public class NearShare {
  private static final String SVC = "com.chad.contacts.near";
  private static NearShare self;
  private final MainActivity act;
  private ConnectionsClient cc;
  private String myName = "CHAD";
  private boolean running = false;
  private final LinkedHashMap<String, String> peers = new LinkedHashMap<String, String>();
  private final HashMap<String, String> peerName = new HashMap<String, String>();
  private final HashSet<String> conn = new HashSet<String>();
  private final HashMap<String, String> pendingOffer = new HashMap<String, String>();
  private final HashSet<Long> outPids = new HashSet<Long>();
  private final HashMap<String, Integer> txLeft = new HashMap<String, Integer>();
  private final HashMap<String, Rx> rx = new HashMap<String, Rx>();
  private File stF;
  private long lastProg = 0;

  private static class Rx {
    int expect = 0;
    final HashMap<Long, String> names = new HashMap<Long, String>();
    final HashMap<Long, Payload> got = new HashMap<Long, Payload>();
    final HashSet<Long> ok = new HashSet<Long>();
    final JSONArray done = new JSONArray();
    boolean fin = false;
  }

  NearShare(MainActivity a) {
    act = a;
    self = this;
    try { cc = Nearby.getConnectionsClient(a); } catch (Throwable e) { cc = null; }
  }

  private void emit(final JSONObject o) {
    try {
      final String js = "try{window.chadNearEvt&&window.chadNearEvt(" + o.toString() + ");}catch(e){}";
      act.runOnUiThread(new Runnable() { public void run() {
        try { act.getBridge().getWebView().evaluateJavascript(js, null); } catch (Throwable e) { }
      }});
    } catch (Throwable e) { }
  }
  private void ev(String t, String k, Object v) {
    try { JSONObject o = new JSONObject(); o.put("t", t); if (k != null) o.put(k, v); emit(o); } catch (Exception e) { }
  }
  // Called when the user taps the "nearby share is on" notification: switch sharing off and tell the web app.
  static void offFromNotification() {
    NearShare s = self;
    if (s == null) return;
    s.stop();
    s.ev("off", null, null);
  }
  private void err(String m) { ev("error", "msg", m); }

  private String[] needed() {
    if (Build.VERSION.SDK_INT >= 33) return new String[]{Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.NEARBY_WIFI_DEVICES};
    if (Build.VERSION.SDK_INT >= 31) return new String[]{Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.ACCESS_FINE_LOCATION};
    return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
  }
  private boolean has(String p) { return Build.VERSION.SDK_INT < 23 || act.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }

  @JavascriptInterface public boolean available() { return cc != null; }
  @JavascriptInterface public boolean hasPerms() {
    for (String p : needed()) if (!has(p)) return false;
    return true;
  }
  @JavascriptInterface public void askPerms() {
    act.runOnUiThread(new Runnable() { public void run() {
      try {
        ArrayList<String> need = new ArrayList<String>();
        for (String p : needed()) if (!has(p)) need.add(p);
        if (need.size() > 0) act.requestPermissions(need.toArray(new String[0]), 90);
      } catch (Exception e) { }
    }});
  }

  private final ConnectionLifecycleCallback life = new ConnectionLifecycleCallback() {
    @Override public void onConnectionInitiated(String id, ConnectionInfo info) {
      peerName.put(id, info.getEndpointName());
      try { cc.acceptConnection(id, pcb); } catch (Exception e) { }
    }
    @Override public void onConnectionResult(String id, ConnectionResolution r) {
      if (r.getStatus().isSuccess()) {
        conn.add(id);
        try { JSONObject o = new JSONObject(); o.put("t", "connected"); o.put("id", id); o.put("name", peerName.get(id)); emit(o); } catch (Exception e) { }
        String m = pendingOffer.remove(id);
        if (m != null) sendBytes(id, m);
      } else {
        pendingOffer.remove(id);
        err("Could not connect (code " + r.getStatus().getStatusCode() + "). Keep both phones close, turn Wi-Fi, Bluetooth and Location on, and try again.");
      }
    }
    @Override public void onDisconnected(String id) { conn.remove(id); ev("disconnected", "id", id); }
  };

  private final EndpointDiscoveryCallback disc = new EndpointDiscoveryCallback() {
    @Override public void onEndpointFound(String id, DiscoveredEndpointInfo info) {
      peers.put(id, info.getEndpointName());
      ev("peers", null, null);
    }
    @Override public void onEndpointLost(String id) {
      peers.remove(id);
      ev("peers", null, null);
    }
  };

  private void sendBytes(String id, String s) {
    try { cc.sendPayload(id, Payload.fromBytes(s.getBytes("UTF-8"))); } catch (Exception e) { err("Send failed"); }
  }

  private final PayloadCallback pcb = new PayloadCallback() {
    @Override public void onPayloadReceived(String id, Payload p) {
      try {
        if (p.getType() == Payload.Type.BYTES) {
          JSONObject o = new JSONObject(new String(p.asBytes(), "UTF-8"));
          String t = o.optString("t");
          if ("offer".equals(t)) {
            Rx r = new Rx();
            JSONArray fs = o.optJSONArray("files");
            r.expect = fs == null ? 0 : fs.length();
            rx.put(id, r);
            JSONObject e = new JSONObject();
            e.put("t", "offer"); e.put("from", id); e.put("name", peerName.get(id)); e.put("meta", o);
            emit(e);
          } else if ("rp".equals(t)) {
            try { JSONObject o2 = new JSONObject(); o2.put("t", "prog"); o2.put("id", id); o2.put("pid", o.getLong("pid")); o2.put("dir", "out"); o2.put("pct", o.optInt("pct", 0)); emit(o2); } catch (Exception e2) { }
          } else if ("got".equals(t)) {
            gotFile(id, o.getLong("pid"));
          } else if ("ok".equals(t)) {
            ev("accepted", "id", id);
          } else if ("no".equals(t)) {
            ev("declined", "id", id);
          } else if ("fn".equals(t)) {
            Rx r = rx.get(id);
            if (r != null) {
              r.names.put(o.getLong("pid"), o.optString("name", "file"));
              JSONObject fe = new JSONObject();
              fe.put("t", "fname"); fe.put("id", id); fe.put("pid", o.getLong("pid")); fe.put("name", o.optString("name", "file"));
              emit(fe);
              fin(id, o.getLong("pid"));
            }
          }
        } else if (p.getType() == Payload.Type.FILE) {
          Rx r = rx.get(id);
          if (r != null) r.got.put(p.getId(), p);
        }
      } catch (Exception e) { err("Receive failed"); }
    }
    @Override public void onPayloadTransferUpdate(String id, PayloadTransferUpdate u) {
      long pid = u.getPayloadId();
      int st = u.getStatus();
      boolean out = outPids.contains(pid);
      if (st == PayloadTransferUpdate.Status.SUCCESS) {
        if (out) {
          // Our side finished handing the file over. Wait for the other phone to say "got it" (fallback after 20 s).
          final String fid = id; final long fp = pid;
          try { act.getWindow().getDecorView().postDelayed(new Runnable() { public void run() { gotFile(fid, fp); } }, 20000); } catch (Throwable t2) { }
        } else {
          try { JSONObject fd = new JSONObject(); fd.put("t", "fdone"); fd.put("id", id); fd.put("pid", pid); fd.put("dir", "in"); emit(fd); } catch (Exception e) { }
          try { JSONObject g = new JSONObject(); g.put("t", "got"); g.put("pid", pid); sendBytes(id, g.toString()); } catch (Exception e) { }
          Rx r = rx.get(id);
          if (r != null) { r.ok.add(pid); fin(id, pid); }
        }
      } else if (st == PayloadTransferUpdate.Status.FAILURE || st == PayloadTransferUpdate.Status.CANCELED) {
        err("Transfer failed (status " + st + "). Keep both phones close with Wi-Fi on, then try again.");
      } else if (st == PayloadTransferUpdate.Status.IN_PROGRESS) {
        long now = System.currentTimeMillis();
        if (!out && now - lastProg > 250 && u.getTotalBytes() > 0) {
          lastProg = now;
          int pct = (int) (u.getBytesTransferred() * 100 / u.getTotalBytes());
          try {
            JSONObject o = new JSONObject();
            o.put("t", "prog"); o.put("id", id); o.put("pid", pid); o.put("dir", "in"); o.put("pct", pct);
            emit(o);
            JSONObject rp = new JSONObject();
            rp.put("t", "rp"); rp.put("pid", pid); rp.put("pct", pct);
            sendBytes(id, rp.toString());
          } catch (Exception e) { }
        }
      }
    }
  };

  // Sender: the other phone confirmed it fully received this file
  private void gotFile(String id, long pid) {
    if (!outPids.remove(pid)) return;
    try { JSONObject fd = new JSONObject(); fd.put("t", "fdone"); fd.put("id", id); fd.put("pid", pid); fd.put("dir", "out"); emit(fd); } catch (Exception e) { }
    Integer n = txLeft.get(id);
    if (n != null) {
      n = n - 1;
      if (n <= 0) { txLeft.remove(id); ev("sent", "id", id); } else txLeft.put(id, n);
    }
  }

  private void fin(String id, long pid) {
    try {
      Rx r = rx.get(id);
      if (r == null || r.fin) return;
      if (!r.names.containsKey(pid) || !r.ok.contains(pid) || !r.got.containsKey(pid)) return;
      Payload p = r.got.remove(pid);
      String name = r.names.get(pid).replaceAll("[\\\\/:*?\"<>|]", "_");
      File dir = new File(act.getCacheDir(), "near_in"); if (!dir.exists()) dir.mkdirs();
      File out = new File(dir, System.currentTimeMillis() + "_" + name);
      Payload.File pf = p.asFile();
      InputStream in = null;
      try {
        Uri u = pf == null ? null : pf.asUri();
        if (u != null) in = act.getContentResolver().openInputStream(u);
        else if (pf != null && pf.asJavaFile() != null) in = new java.io.FileInputStream(pf.asJavaFile());
        if (in == null) { err("Could not read the received file"); return; }
        FileOutputStream o = new FileOutputStream(out);
        byte[] buf = new byte[65536]; int n;
        while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
        o.close();
      } finally { try { if (in != null) in.close(); } catch (Exception e) { } }
      JSONObject d = new JSONObject();
      d.put("name", r.names.get(pid)); d.put("path", out.getAbsolutePath()); d.put("size", out.length());
      r.done.put(d);
      if (r.done.length() >= r.expect) {
        r.fin = true;
        JSONObject e = new JSONObject();
        e.put("t", "filesDone"); e.put("from", id); e.put("files", r.done);
        emit(e);
      }
    } catch (Exception e) { err("Could not save the received file"); }
  }

  @JavascriptInterface public boolean start(String name) {
    try {
      if (cc == null || !hasPerms()) return false;
      if (running) stop();
      myName = (name == null || name.trim().length() == 0) ? "CHAD" : name.trim();
      cc.startAdvertising(myName, SVC, life, new AdvertisingOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build());
      cc.startDiscovery(SVC, disc, new DiscoveryOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build());
      running = true;
      try {
        android.content.Intent si = new android.content.Intent(act, NearService.class);
        if (Build.VERSION.SDK_INT >= 26) act.startForegroundService(si); else act.startService(si);
      } catch (Throwable e2) { }
      return true;
    } catch (Throwable e) { return false; }
  }
  @JavascriptInterface public void stop() {
    try {
      if (cc != null) { cc.stopAdvertising(); cc.stopDiscovery(); cc.stopAllEndpoints(); }
    } catch (Throwable e) { }
    running = false;
    try { act.stopService(new android.content.Intent(act, NearService.class)); } catch (Throwable e3) { }
    peers.clear(); conn.clear(); pendingOffer.clear(); outPids.clear(); txLeft.clear(); rx.clear();
  }
  // Scan a CHAD QR with Google's built-in code scanner (no camera permission needed). Result comes back as event t="qr".
  @JavascriptInterface public void scanQr() {
    act.runOnUiThread(new Runnable() { public void run() {
      try {
        GmsBarcodeScannerOptions opt = new GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build();
        GmsBarcodeScanner sc = GmsBarcodeScanning.getClient(act, opt);
        sc.startScan()
          .addOnSuccessListener(new com.google.android.gms.tasks.OnSuccessListener<Barcode>() {
            @Override public void onSuccess(Barcode b) { ev("qr", "text", b == null || b.getRawValue() == null ? "" : b.getRawValue()); }
          })
          .addOnFailureListener(new com.google.android.gms.tasks.OnFailureListener() {
            @Override public void onFailure(Exception e) { err("Could not open the QR scanner. Type the code instead."); }
          });
      } catch (Throwable e) { err("QR scanner is not available. Type the code instead."); }
    }});
  }
  @JavascriptInterface public boolean isOn() { return running; }
  @JavascriptInterface public String peers() {
    JSONArray a = new JSONArray();
    try {
      for (java.util.Map.Entry<String, String> e : peers.entrySet()) {
        JSONObject o = new JSONObject(); o.put("id", e.getKey()); o.put("name", e.getValue()); o.put("c", conn.contains(e.getKey())); a.put(o);
      }
    } catch (Exception e) { }
    return a.toString();
  }

  // Connect first (no files yet). JS then shows "Connected" and lets the user pick what to send.
  @JavascriptInterface public void connectTo(final String id) {
    try {
      if (cc == null) { err("Nearby is not available"); return; }
      if (conn.contains(id)) { try { JSONObject o = new JSONObject(); o.put("t", "connected"); o.put("id", id); o.put("name", peers.get(id)); emit(o); } catch (Exception e) { } return; }
      cc.requestConnection(myName, id, life).addOnFailureListener(new com.google.android.gms.tasks.OnFailureListener() {
        @Override public void onFailure(Exception e) {
          int code = -1;
          try { if (e instanceof com.google.android.gms.common.api.ApiException) code = ((com.google.android.gms.common.api.ApiException) e).getStatusCode(); } catch (Throwable t) { }
          if (code == ConnectionsStatusCodes.STATUS_ALREADY_CONNECTED_TO_ENDPOINT) {
            conn.add(id);
            try { JSONObject o = new JSONObject(); o.put("t", "connected"); o.put("id", id); o.put("name", peers.get(id)); emit(o); } catch (Exception e2) { }
            return;
          }
          err("Could not connect (code " + code + "). Keep both phones close, turn Wi-Fi, Bluetooth and Location on, and try again.");
        }
      });
    } catch (Throwable e) { err("Could not connect"); }
  }
  // Sender: ask the other phone. metaJson = {"t":"offer","title":..,"contact":{..},"files":[{name,size}..]}
  @JavascriptInterface public void offer(final String id, final String metaJson) {
    try {
      if (cc == null) { err("Nearby is not available"); return; }
      if (conn.contains(id)) { sendBytes(id, metaJson); return; }
      pendingOffer.put(id, metaJson);
      cc.requestConnection(myName, id, life).addOnFailureListener(new com.google.android.gms.tasks.OnFailureListener() {
        @Override public void onFailure(Exception e) {
          int code = -1;
          try { if (e instanceof com.google.android.gms.common.api.ApiException) code = ((com.google.android.gms.common.api.ApiException) e).getStatusCode(); } catch (Throwable t) { }
          if (code == ConnectionsStatusCodes.STATUS_ALREADY_CONNECTED_TO_ENDPOINT) {
            conn.add(id);
            String m = pendingOffer.remove(id);
            if (m != null) sendBytes(id, m);
            return;
          }
          pendingOffer.remove(id);
          err("Could not connect (code " + code + "). Keep both phones close, turn Wi-Fi, Bluetooth and Location on, and try again.");
        }
      });
    } catch (Throwable e) { err("Could not connect"); }
  }
  // Receiver: accept or decline the offer
  @JavascriptInterface public void reply(String id, boolean ok) {
    try {
      sendBytes(id, ok ? "{\"t\":\"ok\"}" : "{\"t\":\"no\"}");
      if (!ok) { rx.remove(id); }
    } catch (Throwable e) { }
  }

  // Sender: stage a file in chunks (same idea as the share bridge), then send all staged files
  @JavascriptInterface public boolean stage(String name) {
    try {
      File dir = new File(act.getCacheDir(), "near_out"); if (!dir.exists()) dir.mkdirs();
      String safe = name == null ? "file" : name.replaceAll("[\\\\/:*?\"<>|]", "_");
      stF = new File(dir, System.currentTimeMillis() + "_" + safe);
      return stF.createNewFile();
    } catch (Exception e) { stF = null; return false; }
  }
  @JavascriptInterface public boolean stageChunk(String b64) {
    try {
      if (stF == null) return false;
      byte[] d = Base64.decode(b64, Base64.DEFAULT);
      FileOutputStream o = new FileOutputStream(stF, true); o.write(d); o.close();
      return true;
    } catch (Exception e) { return false; }
  }
  @JavascriptInterface public String stageEnd() {
    String p = stF == null ? "" : stF.getAbsolutePath(); stF = null; return p;
  }
  // items: [{"path":"..","name":".."}]
  @JavascriptInterface public String sendFiles(String id, String itemsJson) {
    JSONArray pids = new JSONArray();
    try {
      JSONArray a = new JSONArray(itemsJson);
      if (a.length() == 0) { ev("sent", "id", id); return pids.toString(); }
      txLeft.put(id, a.length());
      for (int i = 0; i < a.length(); i++) {
        JSONObject it = a.getJSONObject(i);
        File f = new File(it.getString("path"));
        Payload p = Payload.fromFile(f);
        JSONObject fn = new JSONObject();
        fn.put("t", "fn"); fn.put("pid", p.getId()); fn.put("name", it.optString("name", f.getName()));
        sendBytes(id, fn.toString());
        outPids.add(p.getId());
        pids.put(p.getId());
        cc.sendPayload(id, p);
      }
      return pids.toString();
    } catch (Exception e) { err("Send failed"); return pids.toString(); }
  }
  // ---- custom save folder (Android's folder picker) ----
  private String treeStr() { try { return act.getSharedPreferences("chad_near", 0).getString("tree", ""); } catch (Throwable e) { return ""; } }
  @JavascriptInterface public String folderName() {
    try {
      String ts = treeStr(); if (ts == null || ts.length() == 0) return "";
      String id = android.provider.DocumentsContract.getTreeDocumentId(Uri.parse(ts));
      int c = id.indexOf(':');
      String rel = c >= 0 ? id.substring(c + 1) : id;
      if (rel.length() == 0) rel = c > 0 ? id.substring(0, c) : id;
      return rel;
    } catch (Throwable e) { return ""; }
  }
  @JavascriptInterface public void pickFolder() {
    act.runOnUiThread(new Runnable() { public void run() {
      try { if (act.folderLauncher != null) act.folderLauncher.launch(null); else err("Folder picker is not available"); } catch (Throwable e) { err("Could not open the folder picker"); }
    }});
  }
  @JavascriptInterface public void clearFolder() {
    try { act.getSharedPreferences("chad_near", 0).edit().remove("tree").apply(); } catch (Throwable e) { }
  }
  static void onFolderResult(MainActivity a, Uri u) {
    if (self == null) return;
    if (u == null) { self.ev("folder", "name", ""); return; }
    try { a.getContentResolver().takePersistableUriPermission(u, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION | android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION); } catch (Throwable e) { }
    try { a.getSharedPreferences("chad_near", 0).edit().putString("tree", u.toString()).apply(); } catch (Throwable e) { }
    self.ev("folder", "name", self.folderName());
  }
  private String saveToTree(String path, String name) {
    try {
      String ts = treeStr(); if (ts == null || ts.length() == 0) return "";
      Uri tree = Uri.parse(ts);
      Uri parent = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, android.provider.DocumentsContract.getTreeDocumentId(tree));
      String safe = (name == null ? new File(path).getName() : name).replaceAll("[\\\\/:*?\"<>|]", "_");
      String ext = ""; int dot = safe.lastIndexOf('.'); if (dot > 0) ext = safe.substring(dot + 1).toLowerCase();
      String mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
      if (mime == null) mime = "application/octet-stream";
      Uri out = android.provider.DocumentsContract.createDocument(act.getContentResolver(), parent, mime, safe);
      if (out == null) return "";
      java.io.OutputStream os = act.getContentResolver().openOutputStream(out);
      java.io.FileInputStream in = new java.io.FileInputStream(new File(path));
      byte[] buf = new byte[65536]; int n;
      while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
      os.close(); in.close();
      return folderName() + "/" + safe;
    } catch (Throwable e) { return ""; }
  }

  // Receiver: copy a received file into the phone's Download/CHAD folder so it shows in the Files app
  @JavascriptInterface public String saveReceived(String path, String name) { return saveReceivedTo(path, name, "Downloads"); }
  // key: Downloads | Documents | Pictures | Movies | Music | DCIM. Files go into <key>/CHAD
  @JavascriptInterface public String saveReceivedTo(String path, String name, String key) {
    if ("custom".equals(key)) { String r0 = saveToTree(path, name); if (r0 != null && r0.length() > 0) return r0; key = "Downloads"; }
    try {
      String dn = android.os.Environment.DIRECTORY_DOWNLOADS;
      if ("Documents".equals(key)) dn = android.os.Environment.DIRECTORY_DOCUMENTS;
      else if ("Pictures".equals(key)) dn = android.os.Environment.DIRECTORY_PICTURES;
      else if ("Movies".equals(key)) dn = android.os.Environment.DIRECTORY_MOVIES;
      else if ("Music".equals(key)) dn = android.os.Environment.DIRECTORY_MUSIC;
      else if ("DCIM".equals(key)) dn = android.os.Environment.DIRECTORY_DCIM;
      File src = new File(path);
      File dir = new File(android.os.Environment.getExternalStoragePublicDirectory(dn), "CHAD");
      if (!dir.exists()) dir.mkdirs();
      String safe = (name == null ? src.getName() : name).replaceAll("[\\\\/:*?\"<>|]", "_");
      File out = new File(dir, safe);
      int k = 1;
      while (out.exists()) {
        int dot = safe.lastIndexOf('.');
        String base = dot > 0 ? safe.substring(0, dot) : safe, ext = dot > 0 ? safe.substring(dot) : "";
        out = new File(dir, base + " (" + (k++) + ")" + ext);
      }
      java.io.FileInputStream in = new java.io.FileInputStream(src);
      FileOutputStream o = new FileOutputStream(out);
      byte[] buf = new byte[65536]; int n;
      while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
      o.close(); in.close();
      try { android.media.MediaScannerConnection.scanFile(act, new String[]{out.getAbsolutePath()}, null, null); } catch (Exception e2) { }
      return out.getAbsolutePath();
    } catch (Exception e) { return ""; }
  }
  // Keep the screen on while a transfer is running (no permission needed)
  @JavascriptInterface public void keepAwake(final boolean on) {
    act.runOnUiThread(new Runnable() { public void run() {
      try {
        if (on) act.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else act.getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
      } catch (Exception e) { }
    }});
  }
  @JavascriptInterface public void disconnect(String id) {
    try { if (cc != null) cc.disconnectFromEndpoint(id); } catch (Throwable e) { }
    conn.remove(id); rx.remove(id);
  }
  @JavascriptInterface public void clean() {
    try {
      for (String d : new String[]{"near_in", "near_out"}) {
        File dir = new File(act.getCacheDir(), d);
        File[] fs = dir.listFiles();
        if (fs != null) for (File f : fs) f.delete();
      }
    } catch (Throwable e) { }
  }
}
