package com.chad.contacts;

import android.content.Context;
import android.os.Build;
import android.webkit.JavascriptInterface;
import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanner;
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

// Share files with a PC (or any browser) on the same Wi-Fi / hotspot. The phone runs a tiny web server.
// The web page itself is sent from JS (start(html, code)), so it can be changed without touching this file.
// JS side: window.ChadPc. Events come back through window.chadPcEvt(obj).
public class PcShare {
  private final MainActivity act;
  private volatile ServerSocket ss;
  private final ArrayList<ServerSocket> extra = new ArrayList<ServerSocket>();
  private volatile boolean running = false;
  private String html = "", token = "";
  private final HashSet<String> pending = new HashSet<String>();
  private final HashSet<String> approved = new HashSet<String>();
  private final java.util.LinkedHashMap<String, String[]> pend = new java.util.LinkedHashMap<String, String[]>(); // nonce -> {code, time}
  private final HashSet<String> seen = new HashSet<String>();
  private final java.util.concurrent.ConcurrentHashMap<Long, Socket> active = new java.util.concurrent.ConcurrentHashMap<Long, Socket>();
  private final java.util.Set<Long> cancelled = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<Long, Boolean>());
  private final java.util.concurrent.atomic.AtomicLong ids = new java.util.concurrent.atomic.AtomicLong(1);
  private final ArrayList<File> files = new ArrayList<File>();
  private final ArrayList<String> names = new ArrayList<String>();
  private final ArrayList<android.net.Uri> uris = new ArrayList<android.net.Uri>(); // null for plain files; set for files picked from the phone (served in place, no copy)
  private final ArrayList<Long> sizes = new ArrayList<Long>();
  private String devName = "Phone";

  private static PcShare cur;
  public PcShare(MainActivity a) { act = a; try { if (cur != null && cur != this) cur.stop(); } catch (Throwable e) { } cur = this; }

  private void ev(String t, Object... kv) {
    note(t, kv);
    try {
      JSONObject o = new JSONObject(); o.put("t", t);
      for (int i = 0; i + 1 < kv.length; i += 2) o.put(String.valueOf(kv[i]), kv[i + 1]);
      final String js = "try{window.chadPcEvt&&window.chadPcEvt(" + o.toString() + ");}catch(e){}";
      act.runOnUiThread(new Runnable() { public void run() {
        try { act.getBridge().getWebView().evaluateJavascript(js, null); } catch (Throwable e) { }
      }});
    } catch (Throwable e) { }
  }

  // Mirror transfer progress into the notification (works while CHAD is minimized or closed).
  private void note(String t, Object[] kv) {
    try {
      if (!"down".equals(t) && !"up".equals(t) && !"cancelled".equals(t)) return;
      long id = 0, done = 0, total = 0; String nm = ""; boolean end = false;
      for (int i = 0; i + 1 < kv.length; i += 2) {
        String k = String.valueOf(kv[i]); Object v = kv[i + 1];
        if ("id".equals(k)) id = ((Number) v).longValue();
        else if ("name".equals(k)) nm = String.valueOf(v);
        else if ("done".equals(k)) done = ((Number) v).longValue();
        else if ("total".equals(k)) total = ((Number) v).longValue();
        else if ("end".equals(k)) end = Boolean.TRUE.equals(v);
      }
      if ("cancelled".equals(t)) { PcService.drop(id); return; }
      PcService.progress("up".equals(t), id, nm, done, total, end);
      if (end && "down".equals(t) && !MainActivity.fg) PcService.notice(act, "Sent to PC", nm);
    } catch (Throwable e) { }
  }
  static void stopFromNotification() {
    PcShare c = cur;
    if (c == null) return;
    c.stop();
    c.ev("stopped");
  }
  // Copy a received file into Downloads/CHAD without the web page (used when CHAD was closed during the transfer).
  private static String saveNative(Context c, File src, String name) {
    try {
      File dir = new File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), "CHAD");
      if (!dir.exists()) dir.mkdirs();
      String safe = (name == null ? src.getName() : name).replaceAll("[\\\\/:*?\"<>|]", "_");
      File out = new File(dir, safe); int k = 1;
      while (out.exists()) {
        int dot = safe.lastIndexOf('.');
        String base = dot > 0 ? safe.substring(0, dot) : safe, ext = dot > 0 ? safe.substring(dot) : "";
        out = new File(dir, base + " (" + (k++) + ")" + ext);
      }
      java.io.FileInputStream in = new java.io.FileInputStream(src);
      FileOutputStream o = new FileOutputStream(out);
      byte[] buf = new byte[65536]; int n;
      while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
      o.close(); in.close(); src.delete();
      try { android.media.MediaScannerConnection.scanFile(c, new String[]{out.getAbsolutePath()}, null, null); } catch (Throwable e2) { }
      return out.getAbsolutePath();
    } catch (Throwable e) { return ""; }
  }

  // Every private IPv4 address of this phone, best first: hotspot (ap0, swlan0...) then Wi-Fi / Ethernet. Mobile-data and VPN interfaces are skipped.
  private static JSONArray lanIps() {
    ArrayList<String[]> l = new ArrayList<String[]>();
    try {
      for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
        if (!ni.isUp() || ni.isLoopback()) continue;
        String nm = ni.getName() == null ? "" : ni.getName().toLowerCase();
        if (nm.contains("rmnet") || nm.contains("ccmni") || nm.contains("data") || nm.contains("tun") || nm.contains("ppp") || nm.contains("dummy") || nm.contains("clat") || nm.contains("p2p") || nm.startsWith("v4-") || nm.startsWith("lo")) continue;
        int rank = (nm.startsWith("ap") || nm.startsWith("swlan") || nm.startsWith("softap") || nm.startsWith("wlan1") || nm.startsWith("wigig")) ? 0 : (nm.startsWith("wlan") || nm.startsWith("eth")) ? 1 : 2;
        for (InetAddress a : Collections.list(ni.getInetAddresses())) {
          if (!(a instanceof Inet4Address) || a.isLoopbackAddress() || !a.isSiteLocalAddress()) continue;
          String ip = a.getHostAddress();
          if (ip.endsWith(".1")) rank = Math.min(rank, 0);
          l.add(new String[]{String.valueOf(rank), ip, nm, rank == 0 ? "hotspot" : rank == 1 ? "wifi" : "other"});
        }
      }
    } catch (Throwable e) { }
    Collections.sort(l, new java.util.Comparator<String[]>() { public int compare(String[] x, String[] y) { return x[0].compareTo(y[0]); } });
    JSONArray out = new JSONArray();
    try { for (String[] r : l) { JSONObject o = new JSONObject(); o.put("ip", r[1]); o.put("name", r[2]); o.put("kind", r[3]); out.put(o); } } catch (Throwable e) { }
    return out;
  }

  // Returns {"ok":true,"ip":"..","port":8080} or {"ok":false,"err":".."}
  @JavascriptInterface public synchronized String start(String pageHtml, String code, String deviceName) {
    JSONObject r = new JSONObject();
    try {
      stopInner();
      html = pageHtml == null ? "" : pageHtml; token = code == null ? "" : code;
      if (deviceName != null && deviceName.length() > 0) devName = deviceName;
      synchronized (pending) { pending.clear(); pend.clear(); approved.clear(); seen.clear(); }
      JSONArray all = lanIps();
      String ip = all.length() > 0 ? all.getJSONObject(0).getString("ip") : "";
      if (ip.length() == 0) { r.put("ok", false); r.put("err", "Not on Wi-Fi. Connect to Wi-Fi or turn on this phone's hotspot first."); return r.toString(); }
      ServerSocket s = null;
      for (int p = 8080; p < 8090 && s == null; p++) { s = bind4(p); }
      if (s == null) { s = bind4(0); }
      if (s == null) { r.put("ok", false); r.put("err", "Could not start the sharing server."); return r.toString(); }
      ss = s; running = true;
      serve(s);
      PcService.begin(act);
      try { if (Build.VERSION.SDK_INT >= 33 && act.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED) act.requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 91); } catch (Throwable e3) { }
      JSONArray ports = new JSONArray(); ports.put(s.getLocalPort());
      for (int xp : new int[]{8000, 8888, 5000}) {
        if (xp == s.getLocalPort()) continue;
        ServerSocket x = bind4(xp);
        if (x != null) { synchronized (extra) { extra.add(x); } serve(x); ports.put(xp); }
      }
      r.put("ok", true); r.put("ip", ip); r.put("port", s.getLocalPort()); r.put("all", all); r.put("ports", ports);
      return r.toString();
    } catch (Throwable e) { try { r.put("ok", false); r.put("err", "Could not start: " + e.getMessage()); } catch (Exception e2) { } return r.toString(); }
  }
  // Plain IPv4 listening socket (some phones mishandle hotspot clients on Android's default dual-stack socket)
  private static ServerSocket bind4(int port) {
    try {
      ServerSocket s = new ServerSocket();
      s.setReuseAddress(true);
      s.bind(new java.net.InetSocketAddress(InetAddress.getByName("0.0.0.0"), port), 50);
      return s;
    } catch (Throwable e) { return null; }
  }
  private void serve(final ServerSocket srv) {
    Thread t = new Thread(new Runnable() { public void run() {
      while (running && !srv.isClosed()) {
        try {
          final Socket c = srv.accept();
          new Thread(new Runnable() { public void run() { handle(c); } }).start();
        } catch (Throwable e) { if (srv.isClosed()) break; }
      }
    }});
    t.setDaemon(true); t.start();
  }
  private void stopInner() {
    running = false;
    try { if (ss != null) ss.close(); } catch (Throwable e) { }
    ss = null;
    synchronized (extra) { for (ServerSocket x : extra) { try { x.close(); } catch (Throwable e) { } } extra.clear(); }
  }
  @JavascriptInterface public synchronized void stop() {
    stopInner();
    try { PcService.end(act); } catch (Throwable e0) { }
    synchronized (pending) { pending.clear(); pend.clear(); approved.clear(); seen.clear(); }
    cancelled.clear();
    synchronized (files) { files.clear(); names.clear(); uris.clear(); sizes.clear(); }
    try {
      File[] fs = new File(act.getCacheDir(), "pc_in").listFiles();
      if (fs != null) for (File f : fs) f.delete();
    } catch (Throwable e) { }
  }
  // Self-check: can this phone reach its own server (on 127.0.0.1 and on the shown address)? Result comes back as event "selftest".
  @JavascriptInterface public void selfTest(final String ip, final int port) {
    new Thread(new Runnable() { public void run() {
      boolean local = probe("127.0.0.1", port), viaIp = ip != null && ip.length() > 0 && probe(ip, port);
      ev("selftest", "local", local, "viaIp", viaIp, "ip", ip == null ? "" : ip);
    }}).start();
  }
  private boolean probe(String host, int port) {
    Socket c = null;
    try {
      c = new Socket(); c.connect(new java.net.InetSocketAddress(host, port), 2500); c.setSoTimeout(2500);
      c.getOutputStream().write("GET /n HTTP/1.0\r\n\r\n".getBytes("UTF-8")); c.getOutputStream().flush();
      String l = readLine(c.getInputStream());
      return l != null && l.indexOf("200") > 0;
    } catch (Throwable e) { return false; }
    finally { try { if (c != null) c.close(); } catch (Throwable e) { } }
  }
  @JavascriptInterface public boolean isOn() { return running; }
  // items: [{"path":"..","name":".."}]
  @JavascriptInterface public void setFiles(String itemsJson) {
    synchronized (files) {
      files.clear(); names.clear(); uris.clear(); sizes.clear();
      try {
        JSONArray a = new JSONArray(itemsJson);
        for (int i = 0; i < a.length(); i++) {
          JSONObject it = a.getJSONObject(i);
          File f = new File(it.getString("path"));
          if (f.isFile()) { files.add(f); names.add(it.optString("name", f.getName())); uris.add(null); sizes.add(f.length()); }
        }
      } catch (Throwable e) { }
    }
  }
  // ---- open a file's location in the Files app ----
  private static android.net.Uri folderUri(String docId) {
    return android.net.Uri.parse("content://com.android.externalstorage.documents/document/" + android.net.Uri.encode(docId));
  }
  private boolean startFolder(final android.net.Uri target) {
    try {
      final android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW);
      i.setDataAndType(target, "vnd.android.document/directory");
      i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
      act.runOnUiThread(new Runnable() { public void run() {
        try { act.startActivity(i); }
        catch (Throwable e) {
          try { android.content.Intent d = new android.content.Intent("android.intent.action.VIEW_DOWNLOADS"); d.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK); act.startActivity(d); } catch (Throwable e2) { ev("error", "msg", "No Files app found to open the folder."); }
        }
      }});
      return true;
    } catch (Throwable e) { return false; }
  }
  // loc: the path (or custom-folder label) returned when a received file was saved
  @JavascriptInterface public boolean openFolder(String loc) {
    try {
      android.net.Uri target = null;
      String root = "/storage/emulated/0/";
      if (loc != null && loc.startsWith(root)) {
        String rel = loc.substring(root.length()); int sl = rel.lastIndexOf('/');
        target = folderUri("primary:" + (sl > 0 ? rel.substring(0, sl) : ""));
      } else {
        String ts = act.getSharedPreferences("chad_near", 0).getString("tree", "");
        if (ts != null && ts.length() > 0) { android.net.Uri tree = android.net.Uri.parse(ts); target = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, android.provider.DocumentsContract.getTreeDocumentId(tree)); }
      }
      return target != null && startFolder(target);
    } catch (Throwable e) { return false; }
  }
  // A file sent from the phone: open the folder it lives in when that is known, otherwise open the file itself
  @JavascriptInterface public boolean openSent(String name) {
    android.net.Uri u = null;
    synchronized (files) { for (int i = 0; i < names.size(); i++) { if (names.get(i).equals(name)) { u = uris.get(i); break; } } }
    if (u == null) return false;
    try {
      if ("com.android.externalstorage.documents".equals(u.getAuthority())) {
        String id = android.provider.DocumentsContract.getDocumentId(u); int c = id.lastIndexOf('/');
        if (c > 0) return startFolder(folderUri(id.substring(0, c)));
      }
      final android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW);
      String mt = null; try { mt = act.getContentResolver().getType(u); } catch (Throwable e) { }
      i.setDataAndType(u, mt == null ? "*/*" : mt);
      i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
      act.runOnUiThread(new Runnable() { public void run() { try { act.startActivity(i); } catch (Throwable e) { ev("error", "msg", "No app found to open this file."); } } });
      return true;
    } catch (Throwable e) { return false; }
  }
  // Cancel one running transfer (id comes from the "down"/"up" events)
  @JavascriptInterface public void cancel(String idStr) {
    try {
      long id = Long.parseLong(idStr);
      cancelled.add(id);
      Socket k = active.get(id);
      if (k != null) { try { k.close(); } catch (Throwable e) { } }
      ev("cancelled", "id", id);
    } catch (Throwable e) { }
  }
  // Pick files straight from the phone (no copy): the PC downloads them from where they are
  @JavascriptInterface public void pickFiles() {
    act.runOnUiThread(new Runnable() { public void run() {
      try { if (act.pickLauncher != null) act.pickLauncher.launch(new String[]{"*/*"}); else ev("error", "msg", "The file picker is not available."); } catch (Throwable e) { ev("error", "msg", "Could not open the file picker."); }
    }});
  }
  static void onPicked(MainActivity a, java.util.List<android.net.Uri> l) {
    try { if (cur != null && l != null) cur.addUris(l); } catch (Throwable e) { }
  }
  private void addUris(java.util.List<android.net.Uri> l) {
    for (android.net.Uri u : l) {
      String nm = "file"; long sz = -1;
      try { act.getContentResolver().takePersistableUriPermission(u, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Throwable e) { }
      android.database.Cursor c = null;
      try {
        c = act.getContentResolver().query(u, null, null, null, null);
        if (c != null && c.moveToFirst()) {
          int ni = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME), si = c.getColumnIndex(android.provider.OpenableColumns.SIZE);
          if (ni >= 0 && !c.isNull(ni)) nm = c.getString(ni);
          if (si >= 0 && !c.isNull(si)) sz = c.getLong(si);
        }
      } catch (Throwable e) { } finally { try { if (c != null) c.close(); } catch (Throwable e) { } }
      synchronized (files) { files.add(null); uris.add(u); names.add(nm); sizes.add(Long.valueOf(sz)); }
    }
    ev("files", "list", listJson());
  }
  private String listJson() {
    JSONArray a = new JSONArray();
    try { synchronized (files) { for (int i = 0; i < files.size(); i++) { JSONObject o = new JSONObject(); o.put("name", names.get(i)); o.put("size", sizes.get(i).longValue()); a.put(o); } } } catch (Throwable e) { }
    return a.toString();
  }
  @JavascriptInterface public void clearFiles() {
    synchronized (files) { files.clear(); names.clear(); uris.clear(); sizes.clear(); }
    ev("files", "list", "[]");
  }
  // Phone scanned the QR shown on the PC page (or typed the 6-digit code shown there): let that PC in
  @JavascriptInterface public boolean approve(String nonce) {
    if (nonce == null) return false;
    synchronized (pending) {
      if (!pend.containsKey(nonce)) return false;
      pend.remove(nonce); approved.add(nonce);
    }
    ev("paired");
    return true;
  }
  @JavascriptInterface public boolean approveCode(String code) {
    if (code == null) return false;
    String d = code.replaceAll("\\D", ""), hit = null;
    if (d.length() != 6) return false;
    synchronized (pending) {
      purge();
      for (java.util.Map.Entry<String, String[]> e : pend.entrySet()) { if (e.getValue()[0].equals(d)) { hit = e.getKey(); break; } }
    }
    return hit != null && approve(hit);
  }
  private void purge() { // codes live 10 minutes
    long now = System.currentTimeMillis();
    java.util.Iterator<java.util.Map.Entry<String, String[]>> it = pend.entrySet().iterator();
    while (it.hasNext()) { if (now - Long.parseLong(it.next().getValue()[1]) > 600000L) it.remove(); }
  }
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
            @Override public void onFailure(Exception e) { ev("error", "msg", "Could not open the QR scanner. Type the code on the PC instead."); }
          });
      } catch (Throwable e) { ev("error", "msg", "QR scanner is not available. Type the code on the PC instead."); }
    }});
  }

  // ---------------- tiny HTTP server ----------------
  private static String readLine(InputStream in) throws Exception {
    StringBuilder sb = new StringBuilder();
    int c;
    while ((c = in.read()) != -1) {
      if (c == '\n') break;
      if (c != '\r') sb.append((char) c);
      if (sb.length() > 8192) throw new Exception("line too long");
    }
    if (c == -1 && sb.length() == 0) return null;
    return sb.toString();
  }
  private static void send(OutputStream out, int code, String type, byte[] body, String extra) throws Exception {
    String st = code == 200 ? "OK" : code == 403 ? "Forbidden" : code == 404 ? "Not Found" : code == 411 ? "Length Required" : "Error";
    String h = "HTTP/1.1 " + code + " " + st + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length + "\r\nCache-Control: no-store\r\nConnection: close\r\n" + (extra == null ? "" : extra) + "\r\n";
    out.write(h.getBytes("UTF-8")); out.write(body); out.flush();
  }
  private static void json(OutputStream out, int code, JSONObject o) throws Exception { send(out, code, "application/json; charset=utf-8", o.toString().getBytes("UTF-8"), null); }

  private void handle(Socket s) {
    try {
      s.setSoTimeout(60000);
      InputStream in = new BufferedInputStream(s.getInputStream(), 65536);
      OutputStream out = s.getOutputStream();
      String rl = readLine(in);
      if (rl == null) { s.close(); return; }
      String[] parts = rl.split(" ");
      if (parts.length < 2) { s.close(); return; }
      String method = parts[0], target = parts[1];
      HashMap<String, String> hd = new HashMap<String, String>();
      String line;
      while ((line = readLine(in)) != null && line.length() > 0) {
        int k = line.indexOf(':');
        if (k > 0) hd.put(line.substring(0, k).trim().toLowerCase(), line.substring(k + 1).trim());
      }
      String path = target, qs = "";
      int qi = target.indexOf('?');
      if (qi >= 0) { path = target.substring(0, qi); qs = target.substring(qi + 1); }
      HashMap<String, String> q = new HashMap<String, String>();
      for (String kv : qs.split("&")) {
        if (kv.length() == 0) continue;
        int e = kv.indexOf('=');
        try { q.put(URLDecoder.decode(e < 0 ? kv : kv.substring(0, e), "UTF-8"), e < 0 ? "" : URLDecoder.decode(kv.substring(e + 1), "UTF-8")); } catch (Exception x) { }
      }
      String ip = s.getInetAddress() == null ? "?" : s.getInetAddress().getHostAddress();

      if (path.equals("/") || path.equals("/index.html")) { send(out, 200, "text/html; charset=utf-8", html.getBytes("UTF-8"), null); s.close(); return; }
      if (path.equals("/n")) {
        java.security.SecureRandom sr = new java.security.SecureRandom();
        String n = Long.toString(Math.abs(sr.nextLong()), 36), code;
        synchronized (pending) {
          purge();
          String old = q.get("old"); if (old != null) pend.remove(old);
          while (pend.size() > 40) { pend.remove(pend.keySet().iterator().next()); }
          boolean clash;
          do {
            code = String.valueOf(100000 + sr.nextInt(900000)); clash = false;
            for (String[] v : pend.values()) if (v[0].equals(code)) clash = true;
          } while (clash);
          pend.put(n, new String[]{code, String.valueOf(System.currentTimeMillis())});
        }
        JSONObject o = new JSONObject(); o.put("n", n); o.put("c", code); json(out, 200, o); s.close(); return;
      }
      if (path.equals("/a")) {
        String n = q.get("n"); boolean ok, known;
        synchronized (pending) { ok = n != null && approved.contains(n); if (ok) approved.remove(n); known = n != null && pend.containsKey(n); }
        JSONObject o = new JSONObject(); o.put("k", ok ? token : ""); if (!ok && !known) o.put("gone", true); json(out, 200, o); s.close(); return;
      }
      String k = q.get("k");
      if (k == null || token.length() == 0 || !token.equals(k)) { ev("bad", "ip", ip, "k", k == null ? "" : k); JSONObject o = new JSONObject(); o.put("err", "code"); json(out, 403, o); s.close(); return; }
      boolean first; synchronized (pending) { first = seen.add(ip); }
      if (first) ev("client", "ip", ip);

      if (path.equals("/l")) {
        JSONObject o = new JSONObject(); JSONArray a = new JSONArray();
        synchronized (files) { for (int i = 0; i < files.size(); i++) { JSONObject f = new JSONObject(); f.put("i", i); f.put("name", names.get(i)); f.put("size", sizes.get(i).longValue()); a.put(f); } }
        o.put("name", devName); o.put("files", a); json(out, 200, o); s.close(); return;
      }
      if (path.startsWith("/d/")) {
        File f = null; android.net.Uri uri = null; String nm = "file"; long total = -1; boolean have = false;
        try { int i = Integer.parseInt(path.substring(3)); synchronized (files) { if (i >= 0 && i < files.size()) { f = files.get(i); uri = uris.get(i); nm = names.get(i); total = sizes.get(i).longValue(); have = true; } } } catch (Exception e) { }
        if (!have || (uri == null && (f == null || !f.isFile()))) { JSONObject o = new JSONObject(); o.put("err", "gone"); json(out, 404, o); s.close(); return; }
        final long tid = ids.getAndIncrement(); active.put(tid, s);
        InputStream fi = null;
        try { fi = uri != null ? act.getContentResolver().openInputStream(uri) : new FileInputStream(f); } catch (Throwable e) { fi = null; }
        if (fi == null) { JSONObject o = new JSONObject(); o.put("err", "gone"); json(out, 404, o); s.close(); return; }
        String enc = URLEncoder.encode(nm, "UTF-8").replace("+", "%20");
        String h = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" + (total > 0 ? "Content-Length: " + total + "\r\n" : "") + "Content-Disposition: attachment; filename*=UTF-8''" + enc + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
        out.write(h.getBytes("UTF-8"));
        byte[] buf = new byte[262144]; int n; long sent = 0, lastT = 0;
        try {
          while ((n = fi.read(buf)) > 0) {
            out.write(buf, 0, n); sent += n;
            long now = System.currentTimeMillis();
            if (now - lastT > 300) { lastT = now; ev("down", "id", tid, "name", nm, "done", sent, "total", total > 0 ? total : sent); }
          }
          out.flush();
          ev("down", "id", tid, "name", nm, "done", sent, "total", sent, "end", true);
        } finally { active.remove(tid); PcService.drop(tid); try { fi.close(); } catch (Throwable e) { } }
        s.close(); return;
      }
      if (path.equals("/u") && method.equals("POST")) {
        String cl = hd.get("content-length");
        if (cl == null) { JSONObject o = new JSONObject(); o.put("err", "len"); json(out, 411, o); s.close(); return; }
        long total = Long.parseLong(cl.trim());
        String nm = q.get("name"); if (nm == null || nm.length() == 0) nm = "file";
        nm = nm.replaceAll("[\\\\/:*?\"<>|]", "_");
        File dir = new File(act.getCacheDir(), "pc_in"); if (!dir.exists()) dir.mkdirs();
        File dst = new File(dir, System.currentTimeMillis() + "_" + nm);
        final long tid = ids.getAndIncrement(); active.put(tid, s);
        FileOutputStream fo = new FileOutputStream(dst);
        byte[] buf = new byte[262144]; long got = 0, lastT = 0; boolean ioFail = false;
        try {
          while (got < total) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, total - got));
            if (n < 0) break;
            fo.write(buf, 0, n); got += n;
            long now = System.currentTimeMillis();
            if (now - lastT > 300) { lastT = now; ev("up", "id", tid, "name", nm, "done", got, "total", total); }
          }
        } catch (Throwable e) { ioFail = true; }
        finally { try { fo.close(); } catch (Throwable e) { } active.remove(tid); }
        if (ioFail || got < total) PcService.drop(tid);
        if (ioFail || got < total) {
          dst.delete();
          if (!cancelled.contains(tid)) ev("error", "msg", "Upload from the PC was cut off: " + nm);
          try { JSONObject o = new JSONObject(); o.put("err", "cut"); json(out, 500, o); } catch (Throwable e) { }
          s.close(); return;
        }
        PcService.drop(tid);
        if (MainActivity.cur != null) {
          ev("got", "id", tid, "path", dst.getAbsolutePath(), "name", nm, "size", total);
          if (!MainActivity.fg) PcService.notice(act, "Received from PC", nm);
        } else {
          String sv = saveNative(act, dst, nm);
          PcService.notice(act, sv.length() > 0 ? "Received from PC" : "Could not save", sv.length() > 0 ? nm + " \u00B7 Downloads/CHAD" : nm);
        }
        JSONObject o = new JSONObject(); o.put("ok", true); json(out, 200, o); s.close(); return;
      }
      JSONObject o = new JSONObject(); o.put("err", "nf"); json(out, 404, o); s.close();
    } catch (Throwable e) {
      try { s.close(); } catch (Throwable e2) { }
    }
  }
}
