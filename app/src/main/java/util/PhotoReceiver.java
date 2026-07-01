package com.example.qrdrop.util;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;

/**
 * Downloads photo from PhotoServer.
 * Binds to WiFi to prevent Android routing through mobile data.
 * Raw socket fallback if HTTP fails.
 */
public class PhotoReceiver {

    private static final String TAG = "PhotoReceiver";

    public interface Listener {
        void onProgress(String msg);
        void onSuccess(Bitmap bmp, byte[] bytes);
        void onError(String msg);
    }

    private final Context ctx;
    private final Listener listener;
    private volatile boolean cancelled = false;

    public PhotoReceiver(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
    }

    public void download(String ip, int port) {
        cancelled = false;
        String url = "http://" + ip + ":" + port + "/";
        Network wifi = NetworkHelper.getWifiNetwork(ctx);

        new Thread(() -> {
            for (int attempt = 1; attempt <= 7 && !cancelled; attempt++) {
                final int att = attempt;
                post(() -> listener.onProgress("Connecting… attempt " + att + "/7"));

                // Method A: HTTP via WiFi network binding
                try {
                    byte[] data = httpDownload(url, wifi);
                    if (data != null && data.length > 200) {
                        deliverSuccess(data); return;
                    }
                } catch (Exception e) {
                    Log.w(TAG, "HTTP #" + attempt + ": " + e.getMessage());
                }

                // Method B: raw socket (attempt 3+) — bypasses Android routing
                if (attempt >= 3) {
                    try {
                        byte[] data = socketDownload(ip, port, wifi);
                        if (data != null && data.length > 200) {
                            deliverSuccess(data); return;
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "Socket #" + attempt + ": " + e.getMessage());
                    }
                }

                sleep(1200);
            }
            if (!cancelled)
                post(() -> listener.onError(
                        "Cannot connect to sender.\n\n" +
                                "Make sure:\n" +
                                "• You are on SENDER'S Hotspot\n" +
                                "• Sender's QR is still showing\n" +
                                "• Turn OFF mobile data on this phone"));
        }, "PhotoReceiver").start();
    }

    public void cancel() { cancelled = true; }

    // ── HTTP download ─────────────────────────────────────────────────────────
    private byte[] httpDownload(String url, Network wifi) throws Exception {
        HttpURLConnection conn = wifi != null
                ? (HttpURLConnection) wifi.openConnection(new URL(url))
                : (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(20000);
        conn.connect();
        if (conn.getResponseCode() != 200) {
            conn.disconnect();
            throw new Exception("HTTP " + conn.getResponseCode());
        }
        InputStream in = conn.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[65536]; int len;
        while ((len = in.read(buf)) > 0) bos.write(buf, 0, len);
        in.close(); conn.disconnect();
        return bos.toByteArray();
    }

    // ── Raw socket download (strips HTTP headers) ─────────────────────────────
    private byte[] socketDownload(String ip, int port, Network wifi) throws Exception {
        Socket sock = wifi != null
                ? wifi.getSocketFactory().createSocket()
                : new Socket();
        sock.connect(new InetSocketAddress(ip, port), 6000);
        sock.setSoTimeout(20000);
        sock.getOutputStream().write(
                ("GET / HTTP/1.0\r\nHost:" + ip + "\r\n\r\n").getBytes("UTF-8"));
        sock.getOutputStream().flush();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[65536]; int len;
        InputStream in = sock.getInputStream();
        while ((len = in.read(buf)) > 0) bos.write(buf, 0, len);
        in.close(); sock.close();
        return stripHttpHeaders(bos.toByteArray());
    }

    private byte[] stripHttpHeaders(byte[] full) {
        for (int i = 0; i < full.length - 3; i++) {
            if (full[i]=='\r'&&full[i+1]=='\n'&&full[i+2]=='\r'&&full[i+3]=='\n') {
                byte[] body = new byte[full.length - (i + 4)];
                System.arraycopy(full, i + 4, body, 0, body.length);
                return body;
            }
        }
        return full;
    }

    private void deliverSuccess(byte[] data) {
        Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length);
        final byte[] d = data;
        post(() -> {
            if (bmp != null) listener.onSuccess(bmp, d);
            else listener.onError("Received data but could not decode as image");
        });
    }

    private void post(Runnable r) { new Handler(Looper.getMainLooper()).post(r); }
    private void sleep(long ms) { try { Thread.sleep(ms); } catch (Exception ignored) {} }
}