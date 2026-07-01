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
import java.util.ArrayList;
import java.util.List;

public class MultiPhotoServer {

    private static final String TAG = "MultiPhotoServer";

    public interface Listener {
        void onReady(int port);
        void onPhotoSent(int photoIndex);
        void onError(String msg);
    }

    private final Context ctx;
    private final Listener listener;
    private ServerSocket serverSocket;
    private volatile boolean running = false;
    private final List<byte[]> photoBytes = new ArrayList<>();

    public MultiPhotoServer(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
    }

    public void start(List<String> uriStrings) {
        stop();
        running = true;
        new Thread(() -> {
            try {
                photoBytes.clear();
                for (String uriStr : uriStrings) {
                    byte[] data = readUri(uriStr);
                    if (data != null && data.length > 0) {
                        photoBytes.add(data);
                        Log.d(TAG, "Loaded photo " + (photoBytes.size() - 1) + ": " + data.length + " bytes");
                    }
                }
                if (photoBytes.isEmpty()) {
                    post(() -> listener.onError("Cannot read any photos"));
                    return;
                }

                serverSocket = new ServerSocket(0);
                serverSocket.setReuseAddress(true);
                int port = serverSocket.getLocalPort();
                Log.d(TAG, "Listening on port " + port + " (" + photoBytes.size() + " photos)");
                post(() -> listener.onReady(port));

                while (running && !serverSocket.isClosed()) {
                    try {
                        Socket client = serverSocket.accept();
                        handleClient(client);
                    } catch (IOException e) {
                        if (running) Log.w(TAG, "accept: " + e.getMessage());
                    }
                }
            } catch (IOException e) {
                if (running) post(() -> listener.onError(e.getMessage()));
            }
        }, "MultiPhotoServer").start();
    }

    private void handleClient(Socket client) {
        new Thread(() -> {
            try {
                client.setSoTimeout(15000);
                InputStream in = client.getInputStream();

                StringBuilder req = new StringBuilder();
                int c;
                while ((c = in.read()) != -1) {
                    req.append((char) c);
                    if (req.toString().contains("\r\n\r\n")) break;
                    if (req.length() > 4096) break;
                }

                String request = req.toString();
                String path = "/";
                if (request.startsWith("GET ")) {
                    int sp = request.indexOf(' ', 4);
                    if (sp > 4) path = request.substring(4, sp);
                }

                OutputStream out = client.getOutputStream();

                if (path.equals("/") || path.equals("")) {
                    StringBuilder json = new StringBuilder("{\"count\":");
                    json.append(photoBytes.size());
                    json.append(",\"photos\":[");
                    for (int i = 0; i < photoBytes.size(); i++) {
                        if (i > 0) json.append(",");
                        json.append("\"/").append(i).append("\"");
                    }
                    json.append("]}");
                    byte[] body = json.toString().getBytes("UTF-8");
                    byte[] header = ("HTTP/1.1 200 OK\r\n"
                            + "Content-Type: application/json\r\n"
                            + "Content-Length: " + body.length + "\r\n"
                            + "Connection: close\r\n\r\n").getBytes("UTF-8");
                    out.write(header);
                    out.write(body);
                    out.flush();
                } else {
                    try {
                        String indexStr = path.replaceAll("[^0-9]", "");
                        int idx = Integer.parseInt(indexStr);
                        if (idx >= 0 && idx < photoBytes.size()) {
                            byte[] data = photoBytes.get(idx);
                            byte[] header = ("HTTP/1.1 200 OK\r\n"
                                    + "Content-Type: image/jpeg\r\n"
                                    + "Content-Length: " + data.length + "\r\n"
                                    + "Connection: close\r\n\r\n").getBytes("UTF-8");
                            out.write(header);
                            int offset = 0;
                            while (offset < data.length) {
                                int chunk = Math.min(65536, data.length - offset);
                                out.write(data, offset, chunk);
                                offset += chunk;
                            }
                            out.flush();
                            final int finalIdx = idx;
                            post(() -> listener.onPhotoSent(finalIdx));
                        } else {
                            send404(out);
                        }
                    } catch (NumberFormatException e) {
                        send404(out);
                    }
                }
                client.close();
            } catch (Exception e) {
                Log.e(TAG, "handleClient: " + e.getMessage());
            }
        }, "MultiPhotoServer-client").start();
    }

    private void send404(OutputStream out) throws IOException {
        byte[] body = "Not Found".getBytes("UTF-8");
        byte[] header = ("HTTP/1.1 404 Not Found\r\nContent-Length: " + body.length
                + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8");
        out.write(header);
        out.write(body);
        out.flush();
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null && !serverSocket.isClosed()) serverSocket.close();
        } catch (IOException ignored) {}
        photoBytes.clear();
    }

    private byte[] readUri(String uriStr) {
        try {
            InputStream in = ctx.getContentResolver().openInputStream(Uri.parse(uriStr));
            if (in == null) return null;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int len;
            while ((len = in.read(buf)) > 0) bos.write(buf, 0, len);
            in.close();
            return bos.toByteArray();
        } catch (Exception e) {
            Log.e(TAG, "readUri: " + e.getMessage());
            return null;
        }
    }

    private void post(Runnable r) {
        new Handler(Looper.getMainLooper()).post(r);
    }
}