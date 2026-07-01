package com.example.qrdrop.util;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * FASTEST possible photo server:
 * - Photo pre-loaded into RAM on start (zero disk I/O during transfer)
 * - 64KB chunks for maximum throughput
 * - Serves multiple clients (scan once, receive on multiple phones)
 */
public class PhotoServer {

    private static final String TAG = "PhotoServer";

    public interface Listener {
        void onReady(int port);
        void onPhotoSent();
        void onError(String msg);
    }

    private final Context ctx;
    private final Listener listener;
    private ServerSocket serverSocket;
    private volatile boolean running = false;
    private byte[] photoBytes; // photo in RAM for instant serving

    public PhotoServer(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
    }

    /** Load photo and start listening. Non-blocking. */
    public void start(String photoUri) {
        stop();
        running = true;
        new Thread(() -> {
            try {
                // 1. Pre-load photo into RAM
                photoBytes = readUri(photoUri);
                if (photoBytes == null || photoBytes.length == 0) {
                    post(() -> listener.onError("Cannot read photo"));
                    return;
                }
                Log.d(TAG, "Photo in RAM: " + photoBytes.length + " bytes");

                // 2. Open server on random free port
                serverSocket = new ServerSocket(0);
                serverSocket.setReuseAddress(true);
                int port = serverSocket.getLocalPort();
                Log.d(TAG, "Listening on port " + port);
                post(() -> listener.onReady(port));

                // 3. Serve clients
                while (running && !serverSocket.isClosed()) {
                    try {
                        Socket client = serverSocket.accept();
                        serveClient(client);
                    } catch (IOException e) {
                        if (running) Log.w(TAG, "accept: " + e.getMessage());
                    }
                }
            } catch (IOException e) {
                if (running) post(() -> listener.onError(e.getMessage()));
            }
        }, "PhotoServer").start();
    }

    private void serveClient(Socket client) {
        new Thread(() -> {
            try {
                client.setSoTimeout(15000);
                // Drain request headers (ignore them)
                InputStream in = client.getInputStream();
                byte[] req = new byte[2048];
                in.read(req);

                // Send HTTP response with photo
                OutputStream out = client.getOutputStream();
                byte[] header = ("HTTP/1.1 200 OK\r\n"
                        + "Content-Type: image/jpeg\r\n"
                        + "Content-Length: " + photoBytes.length + "\r\n"
                        + "Connection: close\r\n\r\n").getBytes("UTF-8");
                out.write(header);
                // Write photo in 64KB chunks for max speed
                int offset = 0;
                while (offset < photoBytes.length) {
                    int chunk = Math.min(65536, photoBytes.length - offset);
                    out.write(photoBytes, offset, chunk);
                    offset += chunk;
                }
                out.flush();
                client.close();
                Log.d(TAG, "Sent " + photoBytes.length + " bytes");
                post(listener::onPhotoSent);
            } catch (Exception e) {
                Log.e(TAG, "serveClient: " + e.getMessage());
            }
        }, "PhotoServer-client").start();
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null && !serverSocket.isClosed())
                serverSocket.close();
        } catch (IOException ignored) {}
        photoBytes = null;
    }

    public boolean isRunning() {
        return running && serverSocket != null && !serverSocket.isClosed();
    }

    private byte[] readUri(String uriStr) {
        try {
            InputStream in = ctx.getContentResolver().openInputStream(Uri.parse(uriStr));
            if (in == null) return null;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[65536]; int len;
            while ((len = in.read(buf)) > 0) bos.write(buf, 0, len);
            in.close();
            return bos.toByteArray();
        } catch (Exception e) { Log.e(TAG, "readUri", e); return null; }
    }

    private void post(Runnable r) {
        new Handler(Looper.getMainLooper()).post(r);
    }
}