package com.saath.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;

import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Finds the addresses friends can reach this phone on.
 * Every interface is read on its own, so one interface that Android refuses to describe
 * never hides the others (that used to hide the hotspot address on some phones).
 */
final class Net {
  private Net() {}

  /** One address this phone has on a local network. */
  static final class Addr {
    final String iface, ip;
    final int score;
    final boolean tethered;

    Addr(String iface, String ip, int score, boolean tethered) {
      this.iface = iface;
      this.ip = ip;
      this.score = score;
      this.tethered = tethered;
    }
  }

  /** What one scan found, plus notes for the Network details screen. */
  static final class Scan {
    final List<Addr> all = new ArrayList<>();
    final List<String> notes = new ArrayList<>();
  }

  private static final String[] AP_NAMES = {"ap0", "ap1", "swlan0", "softap0", "wlan1", "wlan2", "ap_br_wlan2", "ap_br_wlan1", "wifi-aware0"};

  /** IPv4 address of the Wi-Fi network this phone is connected to, or null. */
  @SuppressWarnings("deprecation")
  static String wifiIp(Context c) {
    try {
      ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
      for (Network n : cm.getAllNetworks()) {
        NetworkCapabilities caps = cm.getNetworkCapabilities(n);
        if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
        LinkProperties lp = cm.getLinkProperties(n);
        if (lp == null) continue;
        for (LinkAddress la : lp.getLinkAddresses()) {
          InetAddress a = la.getAddress();
          if (a instanceof Inet4Address && !a.isLoopbackAddress()) return a.getHostAddress();
        }
      }
    } catch (Exception ignored) {}
    return null;
  }

  static boolean mobileName(String n) {
    return n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("tun") || n.startsWith("v4-")
        || n.startsWith("dummy") || n.startsWith("ppp") || n.startsWith("ims") || n.startsWith("ipsec")
        || n.startsWith("clat") || n.startsWith("lo") || n.startsWith("rev_rmnet") || n.startsWith("r_rmnet");
  }

  /** Usable IPv4 address: not loopback, not 169.254.x.x, not 0.0.0.0. */
  static boolean usable(InetAddress a) {
    return a instanceof Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress() && !a.isAnyLocalAddress();
  }

  /** Higher score = more likely to be this phone's own hotspot. Package-visible for tests. */
  static int score(String iface, String ip, boolean tethered) {
    int s = 1;
    if (tethered) s += 6;
    if (iface.startsWith("ap") || iface.contains("softap") || iface.startsWith("swlan")) s += 4;
    else if (iface.startsWith("wlan")) s += 3;
    else if (iface.startsWith("rndis") || iface.startsWith("usb") || iface.startsWith("bt-pan")) s -= 1;
    else if (iface.startsWith("eth")) s += 0;
    if (ip.endsWith(".1")) s += 1;
    if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) s += 1;
    return s;
  }

  /** Reads every interface separately. Never throws. */
  static Scan scan(Context c) {
    Scan sc = new Scan();
    List<String> tethered = tetheredInterfaces(c, sc.notes);
    Map<String, NetworkInterface> seen = new LinkedHashMap<>();
    try {
      Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
      if (en == null) sc.notes.add("Android returned no network interfaces");
      else for (NetworkInterface ni : Collections.list(en)) {
        try { seen.put(ni.getName(), ni); } catch (Exception e) { sc.notes.add("Skipped an interface: " + e); }
      }
    } catch (Throwable e) {
      sc.notes.add("Listing interfaces failed: " + e);
    }
    // Look up likely hotspot interfaces by name too, in case the list above missed them.
    List<String> extra = new ArrayList<>();
    Collections.addAll(extra, AP_NAMES);
    extra.addAll(tethered);
    for (String n : extra) {
      if (seen.containsKey(n)) continue;
      try {
        NetworkInterface ni = NetworkInterface.getByName(n);
        if (ni != null) seen.put(n, ni);
      } catch (Throwable ignored) {}
    }
    for (Map.Entry<String, NetworkInterface> e : seen.entrySet()) {
      String name = e.getKey();
      String lname = name.toLowerCase(Locale.ROOT);
      NetworkInterface ni = e.getValue();
      List<String> ips = new ArrayList<>();
      try {
        for (InetAddress a : Collections.list(ni.getInetAddresses())) if (usable(a)) ips.add(a.getHostAddress());
      } catch (Throwable t) {
        sc.notes.add(name + ": couldn't read its addresses (" + t.getClass().getSimpleName() + ")");
        continue;
      }
      if (ips.isEmpty()) continue;
      String up;
      try { up = ni.isUp() ? "up" : "down"; } catch (Throwable t) { up = "state unknown"; }
      boolean teth = tethered.contains(name);
      boolean mobile = mobileName(lname);
      sc.notes.add(name + " " + String.join(", ", ips) + " (" + up + (teth ? ", shared by this phone" : "") + (mobile ? ", mobile data" : "") + ")");
      if (mobile) continue;
      for (String ip : ips) sc.all.add(new Addr(name, ip, score(lname, ip, teth), teth));
    }
    // Some phones hide interfaces from apps; ask the system's own tools as well.
    if (sc.all.size() <= 1 || BuildConfig.DEBUG) shellScan(sc, tethered); // debug builds always try, so CI shows whether they work
    if (sc.all.isEmpty()) sc.notes.add("No local network address found");
    return sc;
  }

  private static final java.util.regex.Pattern IP_LINE = java.util.regex.Pattern.compile("^\\d+:\\s+(\\S+?)\\s+inet\\s+(\\d+\\.\\d+\\.\\d+\\.\\d+)");
  private static final java.util.regex.Pattern IFCONFIG_ADDR = java.util.regex.Pattern.compile("inet (?:addr:)?(\\d+\\.\\d+\\.\\d+\\.\\d+)");

  /** Runs "ip addr" and "ifconfig" and adds any address the Java scan missed. Package-visible for tests. */
  static void shellScan(Scan sc, List<String> tethered) {
    String ip = run("ip", "-4", "-o", "addr", "show");
    int before = sc.all.size();
    if (ip != null) parseIpAddr(ip, sc, tethered);
    String ifc = run("ifconfig");
    if (ifc != null) parseIfconfig(ifc, sc, tethered);
    sc.notes.add("System tools: ip " + (ip == null ? "not allowed" : "ok") + ", ifconfig " + (ifc == null ? "not allowed" : "ok")
        + ", found " + (sc.all.size() - before) + " more");
  }

  static void parseIpAddr(String out, Scan sc, List<String> tethered) {
    for (String line : out.split("\n")) {
      java.util.regex.Matcher m = IP_LINE.matcher(line.trim());
      if (m.find()) add(sc, m.group(1).replaceAll("@.*$", ""), m.group(2), tethered, "ip");
    }
  }

  static void parseIfconfig(String out, Scan sc, List<String> tethered) {
    String iface = null;
    for (String line : out.split("\n")) {
      if (line.isEmpty()) continue;
      if (!Character.isWhitespace(line.charAt(0))) iface = line.split("[\\s:]+")[0];
      java.util.regex.Matcher m = IFCONFIG_ADDR.matcher(line);
      if (iface != null && m.find()) add(sc, iface, m.group(1), tethered, "ifconfig");
    }
  }

  private static void add(Scan sc, String iface, String ip, List<String> tethered, String how) {
    String l = iface.toLowerCase(Locale.ROOT);
    if (ip.startsWith("127.") || ip.startsWith("169.254.") || ip.equals("0.0.0.0") || mobileName(l)) return;
    for (Addr a : sc.all) if (a.ip.equals(ip)) return;
    boolean teth = tethered.contains(iface);
    sc.all.add(new Addr(iface, ip, score(l, ip, teth), teth));
    sc.notes.add(iface + " " + ip + " (from " + how + ")");
  }

  /** Output of a system command, or null if it can't run or prints nothing in 2 seconds. */
  private static String run(String... cmd) {
    Process p = null;
    try {
      p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
      java.io.InputStream in = p.getInputStream();
      java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
      long end = System.currentTimeMillis() + 2000;
      byte[] buf = new byte[4096];
      while (System.currentTimeMillis() < end) {
        int avail = in.available();
        if (avail > 0) {
          int n = in.read(buf, 0, Math.min(buf.length, avail));
          if (n < 0) break;
          b.write(buf, 0, n);
        } else {
          try { p.exitValue(); break; } catch (IllegalThreadStateException e) { Thread.sleep(20); }
        }
      }
      while (in.available() > 0) { int n = in.read(buf); if (n <= 0) break; b.write(buf, 0, n); }
      String s = b.toString("UTF-8");
      return s.contains("inet") ? s : null;
    } catch (Throwable t) {
      return null;
    } finally {
      if (p != null) p.destroy();
    }
  }

  /** Interfaces Android says this phone is sharing (hotspot, USB tethering). Hidden API, so it may be refused. */
  @SuppressWarnings({"JavaReflectionMemberAccess", "unchecked"})
  static List<String> tetheredInterfaces(Context c, List<String> notes) {
    List<String> out = new ArrayList<>();
    try {
      ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
      Method m = ConnectivityManager.class.getMethod("getTetheredIfaces");
      Object r = m.invoke(cm);
      if (r instanceof String[]) Collections.addAll(out, (String[]) r);
    } catch (Throwable t) {
      // not allowed on this Android version; the interface scan still works without it
      Throwable why = t.getCause() != null ? t.getCause() : t;
      if (notes != null) notes.add("Shared-interface list not available (" + why.getClass().getSimpleName() + ")");
    }
    if (!out.isEmpty() && notes != null) notes.add("Shared interfaces: " + String.join(", ", out));
    return out;
  }

  /** Addresses friends on this phone's hotspot could use, best first. Excludes the Wi-Fi client address. */
  static List<Addr> hotspotCandidates(Scan sc, String wifiIp) {
    List<Addr> l = new ArrayList<>();
    for (Addr a : sc.all) if (!a.ip.equals(wifiIp)) l.add(a);
    l.sort((x, y) -> Integer.compare(y.score, x.score));
    // one entry per address
    List<Addr> uniq = new ArrayList<>();
    for (Addr a : l) {
      boolean dup = false;
      for (Addr u : uniq) if (u.ip.equals(a.ip)) { dup = true; break; }
      if (!dup) uniq.add(a);
    }
    return uniq;
  }
}
