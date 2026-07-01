package com.example.qrdrop.util;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;

public class NetworkHelper {

    private static final String TAG = "NetworkHelper";

    private static volatile boolean sLocalOnlyHotspotActive = false;
    private static volatile String  sLocalOnlyIp            = null;

    public static void setLocalOnlyHotspotActive(boolean active, String ip) {
        sLocalOnlyHotspotActive = active;
        sLocalOnlyIp            = active ? ip : null;
        Log.d(TAG, "LocalOnlyHotspot active=" + active + " ip=" + ip);
    }

    // ── Best IP ───────────────────────────────────────────────────────────────

    public static String getBestIpAddress() {
        if (sLocalOnlyHotspotActive && sLocalOnlyIp != null) {
            Log.d(TAG, "getBestIpAddress: LocalOnly=" + sLocalOnlyIp);
            return sLocalOnlyIp;
        }
        String h = getHotspotIp();
        if (h != null) return h;
        return getWifiClientIp();
    }

    // ── Hotspot detection ─────────────────────────────────────────────────────

    public static boolean isHotspotOn(Context ctx) {
        if (sLocalOnlyHotspotActive) return true;

        try {
            WifiManager wm = (WifiManager)
                    ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                java.lang.reflect.Method m = wm.getClass().getDeclaredMethod("isWifiApEnabled");
                m.setAccessible(true);
                if (Boolean.TRUE.equals(m.invoke(wm))) return true;
            }
        } catch (Exception ignored) {}

        return getHotspotIp() != null;
    }

    // ── WiFi client detection ─────────────────────────────────────────────────

    public static boolean isWifiConnected(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                for (Network net : cm.getAllNetworks()) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                    if (caps == null) continue;
                    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
                    // Must have internet — excludes LocalOnlyHotspot
                    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                        Log.d(TAG, "isWifiConnected: true (validated)");
                        return true;
                    }
                }
            }
        } catch (Exception e) { Log.w(TAG, "isWifiConnected CM: " + e.getMessage()); }

        // Fallback: IP check — but exclude LocalOnlyHotspot subnet 192.168.49.x
        String ip = getWifiClientIp();
        if (ip != null && !ip.startsWith("192.168.49.")) {
            Log.d(TAG, "isWifiConnected fallback ip=" + ip);
            return true;
        }
        Log.d(TAG, "isWifiConnected: false");
        return false;
    }

    public static Network getWifiNetwork(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                // First: validated internet wifi (real AP or sender's hotspot)
                for (Network net : cm.getAllNetworks()) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                    if (caps != null
                            && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                            && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        return net;
                    }
                }
                // Second: any wifi (covers hotspot with no internet)
                for (Network net : cm.getAllNetworks()) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                    if (caps != null
                            && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        return net;
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ── IP helpers ────────────────────────────────────────────────────────────

    public static String getHotspotIp() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces == null) return null;
            while (ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) continue;
                String n = iface.getName().toLowerCase();

                boolean isAP = n.startsWith("ap")
                        || n.startsWith("swlan")
                        || n.startsWith("softap")
                        || n.startsWith("wl_softap")
                        || n.startsWith("p2p-wlan")
                        || n.startsWith("p2p-p2p")
                        || n.equals("wlan1");

                if (!isAP) continue;
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    String ip = a.getHostAddress();
                    if (ip != null && isPrivateLan(ip)) {
                        Log.d(TAG, "getHotspotIp: " + ip + " on " + n);
                        return ip;
                    }
                }
            }

            // Extra pass: wlan0 with 192.168.49.x = LocalOnlyHotspot default gateway
            ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces != null) {
                while (ifaces.hasMoreElements()) {
                    NetworkInterface iface = ifaces.nextElement();
                    if (!iface.isUp() || iface.isLoopback()) continue;
                    if (!iface.getName().equalsIgnoreCase("wlan0")) continue;
                    Enumeration<InetAddress> addrs = iface.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        InetAddress a = addrs.nextElement();
                        if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                        String ip = a.getHostAddress();
                        if (ip != null && ip.startsWith("192.168.49.")) {
                            Log.d(TAG, "getHotspotIp (LocalOnly wlan0): " + ip);
                            return ip;
                        }
                    }
                }
            }
        } catch (Exception e) { Log.e(TAG, "getHotspotIp", e); }
        return null;
    }

    public static String getWifiClientIp() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces == null) return null;
            while (ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) continue;
                String n = iface.getName().toLowerCase();
                if (isMobileData(n)) continue;
                if (!n.equals("wlan0") && !n.startsWith("eth")) continue;
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    String ip = a.getHostAddress();
                    if (ip != null && isPrivateLan(ip)
                            && !ip.startsWith("192.168.49.")) {
                        Log.d(TAG, "getWifiClientIp: " + ip + " on " + n);
                        return ip;
                    }
                }
            }
        } catch (Exception e) { Log.e(TAG, "getWifiClientIp", e); }
        return null;
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    private static boolean isMobileData(String n) {
        return n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("pdp")
                || n.startsWith("v4-rmnet") || n.startsWith("seth") || n.startsWith("clat");
    }

    private static boolean isPrivateLan(String ip) {
        return (ip.startsWith("192.168.")
                || ip.startsWith("10.")
                || ip.startsWith("172.16.") || ip.startsWith("172.17.")
                || ip.startsWith("172.18.") || ip.startsWith("172.19.")
                || ip.startsWith("172.20."))
                && !ip.startsWith("169.254.")
                && !ip.startsWith("192.0.0.");
    }
}