package com.example.qrdrop.fragments;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.net.Uri;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;
import android.view.*;
import android.widget.*;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import com.example.qrdrop.R;
import com.example.qrdrop.database.DatabaseHelper;
import com.example.qrdrop.util.MultiPhotoServer;
import com.example.qrdrop.util.NetworkHelper;
import com.google.android.material.button.MaterialButton;
import com.google.zxing.BarcodeFormat;
import com.journeyapps.barcodescanner.BarcodeEncoder;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

public class SendFragment extends Fragment {

    public SendFragment() {}
    private static final String TAG       = "SendFragment";
    private static final String QR_PREFIX = "QDROP2:";

    // Views
    private LinearLayout   layoutIdle, layoutWaitHotspot, layoutSharing;
    private RecyclerView   rvSelectedPhotos, rvSharingPhotos;
    private ImageView      ivQr;
    private TextView       tvSharingStatus, tvWaitMsg, tvSelectedCount,
            tvHotspotStatusBar, tvTransferCount, tvHotspotInfo;
    private ProgressBar    progressHotspot;
    private MaterialButton btnStartSend, btnPickGallery, btnCancelWait,
            btnStopShare, btnShareAnother, btnToggleHotspot, btnSendNow;
    private View           layoutQr;

    // State
    private MultiPhotoServer server;
    private final List<Uri>  selectedUris = new ArrayList<>();
    private Uri              cameraOutputUri;
    private int              transferCount = 0;

    // LocalOnlyHotspot (Android 10+)
    private WifiManager.LocalOnlyHotspotReservation hotspotReservation;
    private String localOnlySsid     = null;
    private String localOnlyPassword = null;

    private final Handler handler           = new Handler(Looper.getMainLooper());
    private boolean       waitingForHotspot = false;
    private Runnable      hotspotPollRunnable;
    private boolean       retryingAfterSelect = false;
    private int           retryCount          = 0;
    private static final int MAX_RETRIES = 10;
    private static final int RETRY_MS   = 600;

    private BroadcastReceiver hotspotReceiver;
    private boolean           broadcastRegistered = false;

    // Photo picker
    private final ActivityResultLauncher<String> pickMultiple =
            registerForActivityResult(new ActivityResultContracts.GetMultipleContents(), uris -> {
                if (uris != null && !uris.isEmpty()) {
                    selectedUris.clear(); selectedUris.addAll(uris); onPhotosSelected();
                }
            });

    // Camera
    private final ActivityResultLauncher<Uri> takePicture =
            registerForActivityResult(new ActivityResultContracts.TakePicture(), success -> {
                if (success && cameraOutputUri != null) {
                    selectedUris.clear(); selectedUris.add(cameraOutputUri); onPhotosSelected();
                } else { cleanupCameraUri(); }
            });

    @Nullable @Override
    public View onCreateView(@NonNull LayoutInflater inf, ViewGroup cont, Bundle b) {
        View v = inf.inflate(R.layout.fragment_send, cont, false);
        bindViews(v); bindClicks(); show(layoutIdle); updateStatusBar();
        return v;
    }

    @Override public void onStart()  { super.onStart();  registerHotspotBroadcast(); }
    @Override public void onResume() {
        super.onResume(); updateStatusBar();
        if (waitingForHotspot) handler.postDelayed(this::checkHotspotAndProceed, 700);
    }
    @Override public void onStop() { super.onStop(); unregisterHotspotBroadcast(); }
    @Override public void onDestroyView() {
        super.onDestroyView(); stopAll(); releaseLocalHotspot();
        if (server != null) { server.stop(); server = null; }
    }

    private void bindViews(View v) {
        layoutIdle         = v.findViewById(R.id.layout_idle);
        layoutWaitHotspot  = v.findViewById(R.id.layout_wait_hotspot);
        layoutSharing      = v.findViewById(R.id.layout_sharing);
        rvSelectedPhotos   = v.findViewById(R.id.rv_selected_photos);
        rvSharingPhotos    = v.findViewById(R.id.rv_sharing_photos);
        ivQr               = v.findViewById(R.id.iv_qr);
        tvSharingStatus    = v.findViewById(R.id.tv_sharing_status);
        tvWaitMsg          = v.findViewById(R.id.tv_wait_msg);
        tvSelectedCount    = v.findViewById(R.id.tv_selected_count);
        tvHotspotStatusBar = v.findViewById(R.id.tv_hotspot_status_bar);
        tvTransferCount    = v.findViewById(R.id.tv_transfer_count);
        tvHotspotInfo      = v.findViewById(R.id.tv_hotspot_info);
        progressHotspot    = v.findViewById(R.id.progress_hotspot);
        layoutQr           = v.findViewById(R.id.layout_qr);
        btnStartSend       = v.findViewById(R.id.btn_start_send);
        btnPickGallery     = v.findViewById(R.id.btn_pick_gallery);
        btnCancelWait      = v.findViewById(R.id.btn_cancel_wait);
        btnStopShare       = v.findViewById(R.id.btn_stop_share);
        btnShareAnother    = v.findViewById(R.id.btn_share_another);
        btnToggleHotspot   = v.findViewById(R.id.btn_open_hotspot_settings);
        btnSendNow         = v.findViewById(R.id.btn_send_now);
    }

    private void bindClicks() {
        btnPickGallery .setOnClickListener(x -> pickMultiple.launch("image/*"));
        btnStartSend   .setOnClickListener(x -> launchCamera());
        btnCancelWait  .setOnClickListener(x -> cancelHotspotWait());
        btnStopShare   .setOnClickListener(x -> stopSharing());
        btnShareAnother.setOnClickListener(x -> showIdle());
        btnSendNow     .setOnClickListener(x -> onSendNowClicked());
        if (btnToggleHotspot != null)
            btnToggleHotspot.setOnClickListener(x -> oneTapHotspot());
    }

    // ── Status bar ─────────────────────────────────────────────────────────────

    private void updateStatusBar() {
        if (tvHotspotStatusBar == null || !isAdded()) return;
        boolean hotspotOn = isHotspotActive();
        boolean wifiOn    = isWifiOn();

        if (hotspotOn) {
            tvHotspotStatusBar.setText("● Hotspot ON — ready to share");
            tvHotspotStatusBar.setTextColor(0xFF4CAF50);
        } else if (wifiOn) {
            tvHotspotStatusBar.setText("⚠ WiFi ON — turn off WiFi to use Hotspot");
            tvHotspotStatusBar.setTextColor(0xFFFF9800);
        } else {
            tvHotspotStatusBar.setText("○ Hotspot OFF — tap button to start");
            tvHotspotStatusBar.setTextColor(0xFF888888);
        }
        if (btnToggleHotspot != null && btnToggleHotspot.isEnabled())
            btnToggleHotspot.setText(hotspotOn ? "Turn Off Hotspot" : "Turn On Hotspot");
    }

    private boolean isWifiOn() {
        try {
            WifiManager wm = (WifiManager) requireContext().getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            return wm != null && wm.isWifiEnabled();
        } catch (Exception e) { return false; }
    }

    private boolean isHotspotActive() {
        return hotspotReservation != null || NetworkHelper.isHotspotOn(requireContext());
    }

    // ── Send Now: warn if WiFi on ─────────────────────────────────────────────

    private void onSendNowClicked() {
        if (!isAdded()) return;
        if (isWifiOn() && !isHotspotActive()) {
            new AlertDialog.Builder(requireContext())
                    .setTitle("Turn Off WiFi First")
                    .setMessage("Your phone needs to act as a Hotspot to send photos.\n\n"
                            + "WiFi and Hotspot cannot run at the same time on most phones.\n\n"
                            + "Turn off WiFi, then tap \"Turn On Hotspot\".")
                    .setPositiveButton("Turn Off WiFi", (d, w) -> {
                        turnOffWifi();
                        handler.postDelayed(this::startHotspotRetryLoop, 1500);
                    })
                    .setNegativeButton("Skip", (d, w) -> startHotspotRetryLoop())
                    .show();
        } else {
            startHotspotRetryLoop();
        }
    }

    @SuppressWarnings("deprecation")
    private void turnOffWifi() {
        try {
            WifiManager wm = (WifiManager) requireContext().getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                wm.setWifiEnabled(false);
                toast("WiFi turned off");
            } else {
                toast("Please turn off WiFi manually, then tap Turn On Hotspot");
            }
        } catch (Exception e) { toast("Please turn off WiFi manually"); }
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  ONE-TAP HOTSPOT
    // ═══════════════════════════════════════════════════════════════════════

    private void oneTapHotspot() {
        if (!isAdded()) return;
        if (isHotspotActive()) { disableHotspot(); return; }

        if (isWifiOn()) {
            new AlertDialog.Builder(requireContext())
                    .setTitle("WiFi is On")
                    .setMessage("Hotspot and WiFi can't run together.\n\nTurn off WiFi and start Hotspot?")
                    .setPositiveButton("Turn Off WiFi & Start", (d, w) -> {
                        turnOffWifi();
                        handler.postDelayed(() -> {
                            if (isAdded()) startHotspotInternal();
                        }, 1500);
                    })
                    .setNegativeButton("Try Anyway", (d, w) -> startHotspotInternal())
                    .show();
        } else {
            startHotspotInternal();
        }
    }

    private void startHotspotInternal() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startLocalOnlyHotspot();
        } else {
            startHotspotReflection();
        }
    }

    // ── Android 10+: startLocalOnlyHotspot ──────────────────────────────────
    @RequiresApi(api = Build.VERSION_CODES.Q)
    private void startLocalOnlyHotspot() {
        WifiManager wm = (WifiManager) requireContext().getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        if (wm == null) { toast("WifiManager unavailable"); return; }
        setHotspotBtnLoading(true);

        try {
            wm.startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback() {

                @Override
                public void onStarted(WifiManager.LocalOnlyHotspotReservation reservation) {
                    hotspotReservation = reservation;

                    // Extract SSID + password
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        try {
                            android.net.wifi.SoftApConfiguration sac =
                                    reservation.getSoftApConfiguration();
                            if (sac != null) {
                                localOnlySsid     = sac.getSsid();
                                localOnlyPassword = sac.getPassphrase();
                            }
                        } catch (Exception e) { Log.w(TAG, "SoftApConfig: " + e.getMessage()); }
                    }
                    if (localOnlySsid == null) {
                        try {
                            @SuppressWarnings("deprecation")
                            WifiConfiguration wc = reservation.getWifiConfiguration();
                            if (wc != null) {
                                localOnlySsid     = wc.SSID;
                                localOnlyPassword = wc.preSharedKey;
                            }
                        } catch (Exception e) { Log.w(TAG, "WifiConfig: " + e.getMessage()); }
                    }

                    // Mark hotspot active — IP not on interface yet, poll for it
                    NetworkHelper.setLocalOnlyHotspotActive(true, null);

                    handler.post(() -> {
                        if (!isAdded()) return;
                        setHotspotBtnLoading(false);
                        updateStatusBar();
                        if (tvHotspotInfo != null && localOnlySsid != null) {
                            tvHotspotInfo.setText("Hotspot: " + localOnlySsid);
                            tvHotspotInfo.setVisibility(View.VISIBLE);
                        }
                        toast("Hotspot ON! Getting IP…");
                        // Poll until IP appears on interface (usually < 1s)
                        pollForHotspotIp(0);
                    });
                }

                @Override public void onFailed(int reason) {
                    handler.post(() -> {
                        if (!isAdded()) return;
                        setHotspotBtnLoading(false);
                        String msg;
                        switch (reason) {
                            case ERROR_TETHERING_DISALLOWED:
                                msg = "Hotspot disallowed by carrier"; break;
                            case ERROR_INCOMPATIBLE_MODE:
                                msg = "Turn off WiFi first, then try Hotspot again"; break;
                            case ERROR_NO_CHANNEL:
                                msg = "No WiFi channel available"; break;
                            default:
                                msg = "Hotspot failed (code " + reason + ")";
                        }
                        toast(msg); updateStatusBar();
                    });
                }

                @Override public void onStopped() {
                    NetworkHelper.setLocalOnlyHotspotActive(false, null);
                    handler.post(() -> {
                        hotspotReservation = null;
                        localOnlySsid = null; localOnlyPassword = null;
                        if (isAdded()) {
                            updateStatusBar();
                            if (tvHotspotInfo != null) tvHotspotInfo.setVisibility(View.GONE);
                        }
                    });
                }
            }, handler);
        } catch (Exception e) {
            setHotspotBtnLoading(false);
            Log.e(TAG, "startLocalOnlyHotspot: " + e.getMessage());
            toast("Hotspot error — opening settings");
            openHotspotSettings();
        }
    }

    /**
     * Poll every 200ms until the hotspot IP appears on a network interface.
     * Android assigns the IP asynchronously after onStarted() fires.
     * Falls back to 192.168.49.1 (Android default LocalOnly gateway) after 3s.
     */
    private void pollForHotspotIp(int attempt) {
        if (!isAdded()) return;

        if (attempt > 15) {
            // Use Android's known default LocalOnly gateway as last resort
            String fallback = "192.168.49.1";
            NetworkHelper.setLocalOnlyHotspotActive(true, fallback);
            Log.w(TAG, "pollForHotspotIp: timed out, using fallback=" + fallback);
            onHotspotIpReady();
            return;
        }

        // Method 1: known AP interface scan
        String ip = NetworkHelper.getHotspotIp();

        // Method 2: scan ALL interfaces for 192.168.49.x (LocalOnlyHotspot subnet)
        if (ip == null) {
            try {
                Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
                if (ifaces != null) {
                    outer:
                    while (ifaces.hasMoreElements()) {
                        NetworkInterface iface = ifaces.nextElement();
                        if (!iface.isUp() || iface.isLoopback()) continue;
                        Enumeration<InetAddress> addrs = iface.getInetAddresses();
                        while (addrs.hasMoreElements()) {
                            InetAddress a = addrs.nextElement();
                            if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                                String candidate = a.getHostAddress();
                                if (candidate != null && candidate.startsWith("192.168.49.")) {
                                    ip = candidate;
                                    break outer;
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
        }

        if (ip != null) {
            Log.d(TAG, "pollForHotspotIp: found " + ip + " on attempt " + attempt);
            NetworkHelper.setLocalOnlyHotspotActive(true, ip);
            onHotspotIpReady();
        } else {
            Log.d(TAG, "pollForHotspotIp: attempt " + attempt + " no IP yet");
            handler.postDelayed(() -> pollForHotspotIp(attempt + 1), 200);
        }
    }

    /** Called once hotspot IP is confirmed. Continues waiting flow. */
    private void onHotspotIpReady() {
        if (!isAdded()) return;
        if (waitingForHotspot)        checkHotspotAndProceed();
        else if (retryingAfterSelect) retryHotspotCheck();
        else if (!selectedUris.isEmpty()) startHotspotRetryLoop();
    }

    private void releaseLocalHotspot() {
        if (hotspotReservation != null) {
            try { hotspotReservation.close(); } catch (Exception ignored) {}
            hotspotReservation = null;
        }
        NetworkHelper.setLocalOnlyHotspotActive(false, null);
        localOnlySsid = null; localOnlyPassword = null;
    }

    // ── Android ≤9: reflection ───────────────────────────────────────────────
    @SuppressLint("DiscouragedPrivateApi")
    private void startHotspotReflection() {
        try {
            WifiManager wm = (WifiManager) requireContext().getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm == null) throw new Exception("WifiManager null");
            String ssid = getHotspotSsidReflection(wm);
            String pass = getHotspotPasswordReflection(wm);
            WifiConfiguration config = new WifiConfiguration();
            config.SSID         = (ssid != null && !ssid.isEmpty()) ? ssid : "QRDrop_Share";
            config.preSharedKey = (pass != null && !pass.isEmpty()) ? pass : "qrdrop1234";
            config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
            Method setWifiAp = wm.getClass().getMethod(
                    "setWifiApEnabled", WifiConfiguration.class, boolean.class);
            boolean ok = Boolean.TRUE.equals(setWifiAp.invoke(wm, config, true));
            if (ok) {
                localOnlySsid = config.SSID; localOnlyPassword = config.preSharedKey;
                updateStatusBar();
                if (tvHotspotInfo != null) {
                    tvHotspotInfo.setText("Hotspot: " + localOnlySsid);
                    tvHotspotInfo.setVisibility(View.VISIBLE);
                }
                toast("Hotspot starting…");
            } else throw new Exception("setWifiApEnabled returned false");
        } catch (Exception e) {
            Log.w(TAG, "Reflection hotspot: " + e.getMessage());
            toast("One-tap unavailable — opening Hotspot settings");
            openHotspotSettings();
        }
    }

    private void disableHotspot() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hotspotReservation != null) {
            releaseLocalHotspot();
        } else {
            try {
                WifiManager wm = (WifiManager) requireContext().getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm == null) return;
                @SuppressLint("DiscouragedPrivateApi")
                Method m = wm.getClass().getMethod(
                        "setWifiApEnabled", WifiConfiguration.class, boolean.class);
                m.invoke(wm, null, false);
            } catch (Exception e) { Log.w(TAG, "disableHotspot: " + e.getMessage()); }
        }
        updateStatusBar();
        if (tvHotspotInfo != null) tvHotspotInfo.setVisibility(View.GONE);
        toast("Hotspot stopped");
    }

    private void setHotspotBtnLoading(boolean loading) {
        if (btnToggleHotspot == null || !isAdded()) return;
        if (loading) {
            btnToggleHotspot.setText("Starting Hotspot…");
            btnToggleHotspot.setEnabled(false);
        } else {
            btnToggleHotspot.setText(isHotspotActive() ? "Turn Off Hotspot" : "Turn On Hotspot");
            btnToggleHotspot.setEnabled(true);
        }
    }

    private void openHotspotSettings() {
        try { startActivity(new Intent("android.settings.TETHER_SETTINGS")); }
        catch (Exception e) {
            try { startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS)); }
            catch (Exception ignored) {}
        }
    }

    // ── Camera ────────────────────────────────────────────────────────────────
    private void launchCamera() {
        try {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME,
                    "QRDrop_" + System.currentTimeMillis() + ".jpg");
            cv.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            cv.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/QRDrop");
            cameraOutputUri = requireContext().getContentResolver()
                    .insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            if (cameraOutputUri == null) { toast("Cannot create camera file"); return; }
            takePicture.launch(cameraOutputUri);
        } catch (Exception e) { toast("Camera error: " + e.getMessage()); }
    }

    private void cleanupCameraUri() {
        if (cameraOutputUri != null) {
            try { requireContext().getContentResolver().delete(cameraOutputUri, null, null); }
            catch (Exception ignored) {}
            cameraOutputUri = null;
        }
    }

    // ── Photos selected ───────────────────────────────────────────────────────
    private void onPhotosSelected() {
        if (!isAdded() || selectedUris.isEmpty()) return;
        int count = selectedUris.size();
        tvSelectedCount.setText(count + " photo" + (count > 1 ? "s" : "") + " selected");
        tvSelectedCount.setVisibility(View.VISIBLE);
        btnSendNow.setVisibility(View.VISIBLE);
        rvSelectedPhotos.setVisibility(View.VISIBLE);
        rvSelectedPhotos.setLayoutManager(
                new LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false));
        rvSelectedPhotos.setAdapter(new ThumbAdapter(selectedUris));
        show(layoutIdle);
        updateStatusBar();
    }

    // ── Hotspot retry loop ────────────────────────────────────────────────────
    private void startHotspotRetryLoop() {
        stopRetryLoop();
        show(layoutSharing);
        if (layoutQr != null) layoutQr.setVisibility(View.GONE);
        tvSharingStatus.setText("Checking hotspot…");
        if (rvSharingPhotos != null) {
            rvSharingPhotos.setLayoutManager(
                    new LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false));
            rvSharingPhotos.setAdapter(new ThumbAdapter(selectedUris));
        }
        retryingAfterSelect = true; retryCount = 0;
        handler.post(this::retryHotspotCheck);
    }

    private void retryHotspotCheck() {
        if (!isAdded() || !retryingAfterSelect) return;
        if (isHotspotActive()) {
            retryingAfterSelect = false; startServer(); return;
        }
        retryCount++;
        if (retryCount < MAX_RETRIES) {
            tvSharingStatus.setText("Detecting hotspot… (" + retryCount + "/" + MAX_RETRIES + ")");
            handler.postDelayed(this::retryHotspotCheck, RETRY_MS);
        } else {
            retryingAfterSelect = false; showWaitHotspotUI();
        }
    }

    private void stopRetryLoop() {
        retryingAfterSelect = false; retryCount = 0;
        handler.removeCallbacks(this::retryHotspotCheck);
    }

    // ── Hotspot wait panel ────────────────────────────────────────────────────
    private void showWaitHotspotUI() {
        if (!isAdded()) return;
        show(layoutWaitHotspot);
        waitingForHotspot = true;
        tvWaitMsg.setText("Tap \"Turn On Hotspot\" — app continues automatically.");
        if (btnToggleHotspot != null) {
            btnToggleHotspot.setText("Turn On Hotspot");
            btnToggleHotspot.setEnabled(true);
        }
        startHotspotPolling();
    }

    private void checkHotspotAndProceed() {
        if (!isAdded() || !waitingForHotspot) return;
        if (isHotspotActive()) {
            stopAll();
            handler.postDelayed(() -> { if (isAdded()) startServer(); }, 300);
        }
    }

    // ── Broadcast ─────────────────────────────────────────────────────────────
    private void registerHotspotBroadcast() {
        if (broadcastRegistered || !isAdded()) return;
        try {
            hotspotReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    handler.postDelayed(() -> {
                        updateStatusBar();
                        if (waitingForHotspot) checkHotspotAndProceed();
                        else if (retryingAfterSelect) retryHotspotCheck();
                    }, 600);
                }
            };
            IntentFilter f = new IntentFilter();
            f.addAction("android.net.wifi.WIFI_AP_STATE_CHANGED");
            f.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
            requireActivity().registerReceiver(hotspotReceiver, f);
            broadcastRegistered = true;
        } catch (Exception e) { Log.e(TAG, "registerBroadcast: " + e.getMessage()); }
    }

    private void unregisterHotspotBroadcast() {
        if (!broadcastRegistered) return;
        try { requireActivity().unregisterReceiver(hotspotReceiver); } catch (Exception ignored) {}
        broadcastRegistered = false; hotspotReceiver = null;
    }

    private void startHotspotPolling() {
        if (hotspotPollRunnable != null) handler.removeCallbacks(hotspotPollRunnable);
        final int[] s = {0};
        hotspotPollRunnable = new Runnable() {
            @Override public void run() {
                if (!isAdded() || !waitingForHotspot) return;
                s[0] += 2;
                tvWaitMsg.setText("Waiting… (" + s[0] + "s)  App continues automatically.");
                checkHotspotAndProceed();
                handler.postDelayed(this, 2000);
            }
        };
        handler.postDelayed(hotspotPollRunnable, 2000);
    }

    private void stopAll() {
        waitingForHotspot = false; stopRetryLoop();
        if (hotspotPollRunnable != null) {
            handler.removeCallbacks(hotspotPollRunnable); hotspotPollRunnable = null;
        }
    }

    private void cancelHotspotWait() { stopAll(); showIdle(); }

    // ── Server + QR ───────────────────────────────────────────────────────────
    private void startServer() {
        if (!isAdded() || selectedUris.isEmpty()) return;
        show(layoutSharing);
        if (layoutQr != null) layoutQr.setVisibility(View.GONE);
        tvSharingStatus.setText("Starting server…");
        transferCount = 0;
        if (server != null) server.stop();

        List<String> uriStrings = new ArrayList<>();
        for (Uri u : selectedUris) uriStrings.add(u.toString());

        server = new MultiPhotoServer(requireContext(), new MultiPhotoServer.Listener() {
            @Override public void onReady(int port) {
                if (!isAdded()) return;
                String ip = NetworkHelper.getBestIpAddress();
                if (ip != null) {
                    handler.post(() -> buildQr(ip, port));
                } else {
                    // IP not ready yet — poll up to 3s
                    pollForServerIp(port, 0);
                }
            }
            @Override public void onPhotoSent(int idx) {
                if (!isAdded()) return;
                transferCount++;
                final int count = transferCount;
                handler.post(() -> tvTransferCount.setText(
                        count + " photo" + (count > 1 ? "s" : "") + " transferred"));
                DatabaseHelper.get(requireContext()).record(
                        selectedUris.get(idx < selectedUris.size() ? idx : 0).toString(),
                        DatabaseHelper.TYPE_SENT, 1);
            }
            @Override public void onError(String msg) {
                if (isAdded()) handler.post(() -> {
                    tvSharingStatus.setText("Error: " + msg); toast(msg);
                });
            }
        });
        server.start(uriStrings);
    }

    /** Poll for IP after server is ready — in case hotspot IP arrives late */
    private void pollForServerIp(int port, int attempt) {
        if (!isAdded()) return;
        String ip = NetworkHelper.getBestIpAddress();
        if (ip != null) {
            handler.post(() -> buildQr(ip, port));
        } else if (attempt < 15) {
            handler.postDelayed(() -> pollForServerIp(port, attempt + 1), 200);
        } else {
            handler.post(() -> tvSharingStatus.setText("No IP — is Hotspot ON?"));
        }
    }

    private void buildQr(String ip, int port) {
        if (!isAdded()) return;
        WifiManager wm = (WifiManager) requireContext().getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        String ssid = localOnlySsid     != null ? localOnlySsid     : getHotspotSsidReflection(wm);
        String pass = localOnlyPassword != null ? localOnlyPassword : getHotspotPasswordReflection(wm);
        ssid = ssid != null ? ssid.replace(":", "_") : "";
        pass = pass != null ? pass.replace(":", "_") : "";
        String content = QR_PREFIX + ip + ":" + port + ":" + ssid + ":" + pass;
        String status  = "Ready  •  " + selectedUris.size()
                + " photo" + (selectedUris.size() > 1 ? "s" : "")
                + "\n" + ip + ":" + port;
        if (!ssid.isEmpty()) status += "\nHotspot: " + ssid;
        tvSharingStatus.setText(status);
        try {
            BarcodeEncoder enc = new BarcodeEncoder();
            Bitmap bmp = enc.encodeBitmap(content, BarcodeFormat.QR_CODE, 512, 512);
            ivQr.setImageBitmap(bmp);
            if (layoutQr != null) layoutQr.setVisibility(View.VISIBLE);
            toast(ssid.isEmpty()
                    ? "QR ready — receiver must join hotspot manually"
                    : "QR ready — receiver scans once and gets photos!");
        } catch (Exception e) { toast("QR failed: " + e.getMessage()); }
    }

    // ── Reflection helpers ────────────────────────────────────────────────────
    @SuppressLint("DiscouragedPrivateApi") @SuppressWarnings("deprecation")
    private String getHotspotSsidReflection(WifiManager wm) {
        try {
            if (wm == null) return null;
            Method m = wm.getClass().getMethod("getWifiApConfiguration");
            WifiConfiguration c = (WifiConfiguration) m.invoke(wm);
            return (c != null && c.SSID != null && !c.SSID.isEmpty()) ? c.SSID : null;
        } catch (Exception e) { return null; }
    }

    @SuppressLint("DiscouragedPrivateApi") @SuppressWarnings("deprecation")
    private String getHotspotPasswordReflection(WifiManager wm) {
        try {
            if (wm == null) return null;
            Method m = wm.getClass().getMethod("getWifiApConfiguration");
            WifiConfiguration c = (WifiConfiguration) m.invoke(wm);
            return (c != null && c.preSharedKey != null
                    && !c.preSharedKey.isEmpty()) ? c.preSharedKey : null;
        } catch (Exception e) { return null; }
    }

    private void stopSharing() {
        if (server != null) { server.stop(); server = null; }
        showIdle();
    }

    private void showIdle() {
        stopAll();
        if (server != null) { server.stop(); server = null; }
        selectedUris.clear(); cameraOutputUri = null;
        if (tvSelectedCount  != null) tvSelectedCount .setVisibility(View.GONE);
        if (btnSendNow       != null) btnSendNow      .setVisibility(View.GONE);
        if (rvSelectedPhotos != null) rvSelectedPhotos.setVisibility(View.GONE);
        show(layoutIdle); updateStatusBar();
    }

    private void show(View target) {
        if (!isAdded()) return;
        layoutIdle       .setVisibility(layoutIdle        == target ? View.VISIBLE : View.GONE);
        layoutWaitHotspot.setVisibility(layoutWaitHotspot == target ? View.VISIBLE : View.GONE);
        layoutSharing    .setVisibility(layoutSharing     == target ? View.VISIBLE : View.GONE);
    }

    private void toast(String msg) {
        if (isAdded() && getContext() != null)
            handler.post(() -> Toast.makeText(getContext(), msg, Toast.LENGTH_SHORT).show());
    }

    // ── Thumbnail adapter ─────────────────────────────────────────────────────
    static class ThumbAdapter extends RecyclerView.Adapter<ThumbAdapter.VH> {
        private final List<Uri> uris;
        ThumbAdapter(List<Uri> u) { uris = new ArrayList<>(u); }
        static class VH extends RecyclerView.ViewHolder {
            ImageView img;
            VH(FrameLayout fl) {
                super(fl);
                ImageView iv = new ImageView(fl.getContext());
                iv.setLayoutParams(new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iv.setPadding(4, 0, 4, 0);
                fl.addView(iv);
                img = iv;
            }
        }
        @NonNull @Override
        public VH onCreateViewHolder(@NonNull ViewGroup p, int t) {
            FrameLayout fl = new FrameLayout(p.getContext());
            fl.setLayoutParams(new RecyclerView.LayoutParams(270, RecyclerView.LayoutParams.MATCH_PARENT));
            return new VH(fl);
        }
        @Override public void onBindViewHolder(@NonNull VH h, int pos) {
            h.img.setImageURI(uris.get(pos));
        }
        @Override public int getItemCount() { return uris.size(); }
    }
}