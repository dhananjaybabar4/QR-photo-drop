package com.example.qrdrop.fragments;

import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.view.*;
import android.widget.*;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.activity.result.ActivityResultLauncher;
import androidx.annotation.RequiresApi;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import com.example.qrdrop.R;
import com.example.qrdrop.database.DatabaseHelper;
import com.example.qrdrop.util.NetworkHelper;
import com.google.android.material.button.MaterialButton;
import com.journeyapps.barcodescanner.ScanContract;
import com.journeyapps.barcodescanner.ScanOptions;

import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

public class ReceiveFragment extends Fragment {

    public ReceiveFragment() {}
    private static final String TAG       = "ReceiveFragment";
    private static final String PREFIX_V1 = "QDROP:";
    private static final String PREFIX_V2 = "QDROP2:";

    // Views
    private LinearLayout   layoutIdle, layoutConnecting, layoutDownloading, layoutDone;
    private RecyclerView   rvReceivedPhotos;
    private TextView       tvConnectMsg, tvDownloadStatus, tvWifiStatusBar, tvReceivedCount;
    private ProgressBar    progressDownload, progressConnect;
    private MaterialButton btnStartReceive, btnCancelConnect, btnSave,
            btnReceiveAnother, btnConnectWifi, btnEnableWifi;

    // State
    private final List<byte[]> receivedPhotoBytes = new ArrayList<>();
    private final List<Bitmap> receivedBitmaps    = new ArrayList<>();

    private String pendingIp       = null;
    private int    pendingPort     = -1;
    private String pendingSsid     = null;
    private String pendingPassword = null;

    // ── Previous WiFi state — restored after transfer ─────────────────────────
    private String  previousSsid  = null;  // SSID user was on before we switched
    private int     previousNetId = -1;    // network id for legacy reconnect (API < 29)
    private boolean didSwitchWifi = false; // true = we switched, must restore

    private final Handler handler        = new Handler(Looper.getMainLooper());
    private boolean       waitingForWifi = false;
    private Runnable      wifiPollRunnable;

    private ConnectivityManager                 cm;
    private ConnectivityManager.NetworkCallback wifiCallback;
    private boolean callbackRegistered  = false;
    private BroadcastReceiver wifiReceiver;
    private boolean broadcastRegistered = false;

    private ConnectivityManager.NetworkCallback requestedNetworkCallback;
    private Network                             requestedNetwork = null;
    private volatile boolean downloadCancelled = false;

    private static final int REQUEST_WIFI_PANEL = 1001;

    // QR scanner
    private final ActivityResultLauncher<ScanOptions> scanner =
            registerForActivityResult(new ScanContract(), result -> {
                if (result.getContents() != null) handleQR(result.getContents());
                else showIdle();
            });

    @Nullable @Override
    public View onCreateView(@NonNull LayoutInflater inf, ViewGroup cont, Bundle b) {
        View v = inf.inflate(R.layout.fragment_receive, cont, false);

        layoutIdle        = v.findViewById(R.id.layout_idle_recv);
        layoutConnecting  = v.findViewById(R.id.layout_wait_wifi);
        layoutDownloading = v.findViewById(R.id.layout_downloading);
        layoutDone        = v.findViewById(R.id.layout_done);
        rvReceivedPhotos  = v.findViewById(R.id.rv_received_photos);
        tvConnectMsg      = v.findViewById(R.id.tv_wait_wifi_msg);
        tvDownloadStatus  = v.findViewById(R.id.tv_download_status);
        tvWifiStatusBar   = v.findViewById(R.id.tv_wifi_status_bar);
        tvReceivedCount   = v.findViewById(R.id.tv_received_count);
        progressDownload  = v.findViewById(R.id.progress_download);
        progressConnect   = v.findViewById(R.id.progress_wifi);
        btnStartReceive   = v.findViewById(R.id.btn_start_receive);
        btnCancelConnect  = v.findViewById(R.id.btn_cancel_wait_wifi);
        btnSave           = v.findViewById(R.id.btn_save);
        btnReceiveAnother = v.findViewById(R.id.btn_receive_another);
        btnConnectWifi    = v.findViewById(R.id.btn_open_wifi_settings);
        btnEnableWifi     = v.findViewById(R.id.btn_enable_wifi);

        btnStartReceive  .setOnClickListener(x -> onScanClicked());
        btnCancelConnect .setOnClickListener(x -> cancelConnect());
        btnSave          .setOnClickListener(x -> saveAllPhotos());
        btnReceiveAnother.setOnClickListener(x -> showIdle());
        if (btnConnectWifi != null)
            btnConnectWifi.setOnClickListener(x -> oneTapConnectWifi());
        if (btnEnableWifi != null)
            btnEnableWifi.setOnClickListener(x -> enableWifi());

        cm = (ConnectivityManager) requireContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        showIdle();
        return v;
    }

    @Override public void onStart()  { super.onStart();  registerWifiBroadcast(); registerWifiCallback(); }
    @Override public void onResume() {
        super.onResume(); updateStatusBar();
        if (waitingForWifi) handler.postDelayed(this::checkWifiAndProceed, 600);
    }
    @Override public void onStop()        { super.onStop(); unregisterWifiBroadcast(); unregisterWifiCallback(); }
    @Override public void onDestroyView() {
        super.onDestroyView();
        downloadCancelled = true;
        stopAllWifiMonitoring();
        releaseRequestedNetwork();
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_WIFI_PANEL)
            handler.postDelayed(() -> { if (isAdded()) updateStatusBar(); }, 500);
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  SAVE & RESTORE PREVIOUS WIFI
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Remember what WiFi the user was on before we switch to sender's hotspot.
     * Called right before autoConnect().
     */
    private void savePreviousWifi() {
        previousSsid  = null;
        previousNetId = -1;
        try {
            WifiManager wm = (WifiManager) requireContext().getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm == null || !wm.isWifiEnabled()) return;

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                @SuppressWarnings("deprecation")
                WifiInfo info = wm.getConnectionInfo();
                if (info != null && info.getNetworkId() != -1) {
                    previousSsid  = cleanSsid(info.getSSID());
                    previousNetId = info.getNetworkId();
                    Log.d(TAG, "savePreviousWifi: " + previousSsid + " netId=" + previousNetId);
                }
            } else {
                // API 29+: read SSID from TransportInfo
                if (cm != null) {
                    for (Network net : cm.getAllNetworks()) {
                        NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                        if (caps != null
                                && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                            try {
                                WifiInfo wi = (WifiInfo) caps.getTransportInfo();
                                if (wi != null) {
                                    previousSsid = cleanSsid(wi.getSSID());
                                    Log.d(TAG, "savePreviousWifi API29: " + previousSsid);
                                }
                            } catch (Exception ignored) {}
                            break;
                        }
                    }
                }
            }
        } catch (Exception e) { Log.w(TAG, "savePreviousWifi: " + e.getMessage()); }
    }

    /**
     * After transfer, reconnect user to their original WiFi.
     * On API 29+: releasing the requestNetwork callback causes Android to
     * automatically fall back to saved / preferred networks.
     * On API < 29: we re-enable the saved network ID explicitly.
     */
    private void restorePreviousWifi() {
        if (!didSwitchWifi || !isAdded()) return;
        didSwitchWifi = false;

        if (previousSsid == null || previousSsid.isEmpty()) {
            Log.d(TAG, "restorePreviousWifi: nothing saved");
            releaseRequestedNetwork();
            return;
        }

        Log.d(TAG, "restorePreviousWifi: restoring to " + previousSsid);

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && previousNetId != -1) {
            try {
                WifiManager wm = (WifiManager) requireContext().getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    wm.enableNetwork(previousNetId, true);
                    wm.reconnect();
                    toast("Reconnecting to \"" + previousSsid + "\"…");
                }
            } catch (Exception e) { Log.w(TAG, "restorePreviousWifi: " + e.getMessage()); }
        } else {
            // API 29+: just release — Android auto-reconnects to saved networks
            releaseRequestedNetwork();
            toast("Reconnecting to \"" + previousSsid + "\"…");
        }

        previousSsid  = null;
        previousNetId = -1;
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  WiFi ON/OFF
    // ─────────────────────────────────────────────────────────────────────────

    private boolean isWifiOn() {
        try {
            WifiManager wm = (WifiManager) requireContext().getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            return wm != null && wm.isWifiEnabled();
        } catch (Exception e) { return false; }
    }

    private boolean isHotspotOn() { return NetworkHelper.isHotspotOn(requireContext()); }

    private void enableWifi() {
        if (!isAdded()) return;
        WifiManager wm = (WifiManager) requireContext().getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        if (wm == null) { toast("WiFi unavailable"); return; }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            @SuppressWarnings("deprecation")
            boolean ok = wm.setWifiEnabled(true);
            if (ok) { toast("Turning WiFi on…"); pollWifiOn(0); }
            else showWifiSettingsPanel();
        } else {
            try {
                Intent panel = new Intent(android.provider.Settings.Panel.ACTION_WIFI);
                startActivityForResult(panel, REQUEST_WIFI_PANEL);
            } catch (Exception e) { showWifiSettingsPanel(); }
        }
    }

    private void pollWifiOn(int attempt) {
        if (!isAdded() || attempt > 10) return;
        if (isWifiOn()) updateStatusBar();
        else handler.postDelayed(() -> pollWifiOn(attempt + 1), 1000);
    }

    private void showWifiSettingsPanel() {
        try { startActivity(new Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)); }
        catch (Exception e) { toast("Please turn on WiFi in Settings"); }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  STATUS BAR
    // ─────────────────────────────────────────────────────────────────────────

    private void updateStatusBar() {
        if (tvWifiStatusBar == null || !isAdded()) return;
        boolean wifiEnabled   = isWifiOn();
        boolean wifiConnected = wifiEnabled && NetworkHelper.isWifiConnected(requireContext());
        boolean hotspotActive = isHotspotOn();

        if (hotspotActive && !wifiEnabled) {
            tvWifiStatusBar.setText("⚠ Your Hotspot is ON — turn it off to receive photos");
            tvWifiStatusBar.setTextColor(0xFFFF9800);
            tvWifiStatusBar.setOnClickListener(null);
        } else if (wifiConnected) {
            tvWifiStatusBar.setText("● WiFi Connected");
            tvWifiStatusBar.setTextColor(0xFF4CAF50);
            tvWifiStatusBar.setOnClickListener(null);
        } else if (wifiEnabled) {
            tvWifiStatusBar.setText("◌ WiFi On — not connected to a network");
            tvWifiStatusBar.setTextColor(0xFFFF9800);
            tvWifiStatusBar.setOnClickListener(null);
        } else {
            tvWifiStatusBar.setText("⚠ WiFi Off — tap to turn on");
            tvWifiStatusBar.setTextColor(0xFFE53935);
            tvWifiStatusBar.setOnClickListener(vv -> enableWifi());
        }

        if (btnEnableWifi != null)
            btnEnableWifi.setVisibility(wifiEnabled ? View.GONE : View.VISIBLE);
        if (btnStartReceive != null) {
            btnStartReceive.setEnabled(wifiEnabled);
            btnStartReceive.setAlpha(wifiEnabled ? 1f : 0.5f);
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  SCAN
    // ─────────────────────────────────────────────────────────────────────────

    private void onScanClicked() {
        if (!isAdded()) return;
        if (isHotspotOn()) {
            new AlertDialog.Builder(requireContext())
                    .setTitle("Your Hotspot is On")
                    .setMessage("To receive photos, connect to the sender's Hotspot.\n\nPlease turn off your Hotspot first.")
                    .setPositiveButton("OK", (d, w) -> {})
                    .setNegativeButton("Scan Anyway", (d, w) -> openScanner())
                    .show();
        } else {
            openScanner();
        }
    }

    private void openScanner() {
        if (!isAdded()) return;
        ScanOptions opts = new ScanOptions();
        opts.setPrompt("Point at sender's QR Drop code");
        opts.setBeepEnabled(true);
        opts.setOrientationLocked(false);
        scanner.launch(opts);
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  QR HANDLER
    // ─────────────────────────────────────────────────────────────────────────

    private void handleQR(String qr) {
        if      (qr.startsWith(PREFIX_V2)) handleQrV2(qr.substring(PREFIX_V2.length()).trim());
        else if (qr.startsWith(PREFIX_V1)) handleQrV1(qr.substring(PREFIX_V1.length()).trim());
        else { toast("Not a QRDrop code"); showIdle(); }
    }

    private void handleQrV1(String data) {
        int c = data.lastIndexOf(":");
        if (c < 0) { toast("Invalid QR"); showIdle(); return; }
        try {
            pendingIp   = data.substring(0, c).trim();
            pendingPort = Integer.parseInt(data.substring(c + 1).trim());
            pendingSsid = null; pendingPassword = null;
            if (NetworkHelper.isWifiConnected(requireContext()))
                downloadAll(pendingIp, pendingPort);
            else
                showConnectPanel("Connect to the sender's WiFi Hotspot, then tap Retry.", false);
        } catch (Exception e) { toast("Invalid QR"); showIdle(); }
    }

    private void handleQrV2(String data) {
        String[] parts = data.split(":", 4);
        if (parts.length < 2) { toast("Invalid QR"); showIdle(); return; }
        try {
            pendingIp       = parts[0].trim();
            pendingPort     = Integer.parseInt(parts[1].trim());
            pendingSsid     = parts.length > 2 ? parts[2].trim() : "";
            pendingPassword = parts.length > 3 ? parts[3].trim() : "";
        } catch (Exception e) { toast("Invalid QR"); showIdle(); return; }

        if (pendingSsid.isEmpty()) {
            handleQrV1(pendingIp + ":" + pendingPort);
            return;
        }

        String  currentSsid   = cleanSsid(getCurrentSsid());
        boolean alreadyOnWifi = NetworkHelper.isWifiConnected(requireContext());

        if (alreadyOnWifi && pendingSsid.equals(currentSsid)) {
            // Already on sender's hotspot — download immediately
            toast("Already connected — downloading…");
            downloadAll(pendingIp, pendingPort);
        } else {
            // On different WiFi OR not connected — switch to sender's hotspot
            if (alreadyOnWifi) {
                // Save current network so we restore it after transfer
                savePreviousWifi();
                didSwitchWifi = true;
                Log.d(TAG, "Switching from '" + currentSsid + "' → '" + pendingSsid + "'");
            }
            autoConnect(pendingSsid, pendingPassword, pendingIp, pendingPort);
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  AUTO CONNECT
    // ─────────────────────────────────────────────────────────────────────────

    private void autoConnect(String ssid, String password, String ip, int port) {
        if (!isAdded()) return;
        showConnectPanel("Switching to \"" + ssid + "\"…", true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            autoConnectApi29(ssid, password, ip, port);
        } else {
            autoConnectLegacy(ssid, password, ip, port);
        }
    }

    @RequiresApi(api = Build.VERSION_CODES.Q)
    private void autoConnectApi29(String ssid, String password, String ip, int port) {
        releaseRequestedNetwork();

        WifiNetworkSpecifier spec = new WifiNetworkSpecifier.Builder()
                .setSsid(ssid)
                .setWpa2Passphrase(password)
                .build();

        NetworkRequest req = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                .setNetworkSpecifier(spec)
                .build();

        requestedNetworkCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(@NonNull Network network) {
                requestedNetwork = network;
                // Bind this process to sender's network so HTTP uses it not mobile data
                if (cm != null) {
                    try { cm.bindProcessToNetwork(network); }
                    catch (Exception e) { Log.w(TAG, "bind: " + e.getMessage()); }
                }
                handler.post(() -> {
                    if (!isAdded()) return;
                    stopAllWifiMonitoring();
                    updateStatusBar();
                    toast("Connected to \"" + ssid + "\" — downloading…");
                    downloadAll(ip, port);
                });
            }
            @Override public void onUnavailable() {
                handler.post(() -> {
                    if (!isAdded()) return;
                    didSwitchWifi = false; // failed — nothing changed
                    showConnectPanel("Could not connect to \"" + ssid
                            + "\"\nCheck sender's hotspot is on, then tap Retry.", false);
                });
            }
            @Override public void onLost(@NonNull Network network) {
                Log.d(TAG, "Requested network lost");
            }
        };

        try {
            cm.requestNetwork(req, requestedNetworkCallback, handler, 15_000);
        } catch (Exception e) {
            Log.w(TAG, "requestNetwork: " + e.getMessage());
            didSwitchWifi = false;
            showConnectPanel("Connect manually to \"" + ssid + "\" then tap Retry.", false);
        }
    }

    @SuppressWarnings("deprecation")
    private void autoConnectLegacy(String ssid, String password, String ip, int port) {
        try {
            WifiManager wm = (WifiManager) requireContext().getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm == null) throw new Exception("WifiManager null");

            int netId = -1;
            List<WifiConfiguration> configured = wm.getConfiguredNetworks();
            if (configured != null) {
                for (WifiConfiguration wc : configured) {
                    if (wc.SSID != null && wc.SSID.equals("\"" + ssid + "\"")) {
                        netId = wc.networkId; break;
                    }
                }
            }
            if (netId == -1) {
                WifiConfiguration config = new WifiConfiguration();
                config.SSID         = "\"" + ssid + "\"";
                config.preSharedKey = "\"" + password + "\"";
                config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
                netId = wm.addNetwork(config);
            }
            if (netId == -1) throw new Exception("Could not add network");

            wm.disconnect();
            wm.enableNetwork(netId, true);
            wm.reconnect();

            pendingIp = ip; pendingPort = port;
            waitingForWifi = true;
            tvConnectMsg.setText("Switching to \"" + ssid + "\"…\nApp continues automatically.");
            startWifiPolling();
        } catch (Exception e) {
            Log.w(TAG, "autoConnectLegacy: " + e.getMessage());
            didSwitchWifi = false;
            showConnectPanel("Could not auto-connect.\nConnect manually to \"" + ssid
                    + "\" then tap Retry.", false);
        }
    }

    private void releaseRequestedNetwork() {
        if (requestedNetworkCallback != null && cm != null) {
            try { cm.unregisterNetworkCallback(requestedNetworkCallback); }
            catch (Exception ignored) {}
            requestedNetworkCallback = null;
        }
        requestedNetwork = null;
        if (cm != null) {
            try { cm.bindProcessToNetwork(null); }
            catch (Exception ignored) {}
        }
    }

    private void oneTapConnectWifi() {
        if (pendingSsid != null && !pendingSsid.isEmpty()
                && pendingPassword != null && pendingIp != null) {
            if (NetworkHelper.isWifiConnected(requireContext())) {
                savePreviousWifi();
                didSwitchWifi = true;
            }
            autoConnect(pendingSsid, pendingPassword, pendingIp, pendingPort);
        } else {
            toast("Scan the QR code to connect");
            showIdle();
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  CONNECT PANEL
    // ─────────────────────────────────────────────────────────────────────────

    private void showConnectPanel(String message, boolean autoConnecting) {
        if (!isAdded()) return;
        show(layoutConnecting);
        waitingForWifi = true;
        tvConnectMsg.setText(message);
        if (progressConnect != null)
            progressConnect.setVisibility(autoConnecting ? View.VISIBLE : View.GONE);
        if (btnConnectWifi != null) {
            btnConnectWifi.setText(autoConnecting ? "Connecting…" : "Retry Connect");
            btnConnectWifi.setEnabled(!autoConnecting);
        }
        if (!autoConnecting) startWifiPolling();
    }

    private void checkWifiAndProceed() {
        if (!isAdded() || !waitingForWifi) return;
        if (NetworkHelper.isWifiConnected(requireContext())) {
            stopAllWifiMonitoring(); updateStatusBar();
            if (pendingIp != null && pendingPort > 0) {
                String ip = pendingIp; int port = pendingPort;
                pendingIp = null; pendingPort = -1;
                handler.postDelayed(() -> { if (isAdded()) downloadAll(ip, port); }, 400);
            } else {
                handler.postDelayed(() -> { if (isAdded()) openScanner(); }, 400);
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  WiFi BROADCAST + CALLBACK
    // ─────────────────────────────────────────────────────────────────────────

    private void registerWifiCallback() {
        if (callbackRegistered || cm == null) return;
        try {
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build();
            wifiCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(@NonNull Network net) {
                    handler.post(() -> { updateStatusBar(); checkWifiAndProceed(); });
                }
                @Override public void onLost(@NonNull Network net) {
                    handler.post(ReceiveFragment.this::updateStatusBar);
                }
                @Override public void onUnavailable() {
                    handler.post(ReceiveFragment.this::updateStatusBar);
                }
            };
            cm.registerNetworkCallback(req, wifiCallback);
            callbackRegistered = true;
        } catch (Exception e) { Log.e(TAG, "registerCallback: " + e.getMessage()); }
    }

    private void unregisterWifiCallback() {
        if (!callbackRegistered || cm == null || wifiCallback == null) return;
        try { cm.unregisterNetworkCallback(wifiCallback); } catch (Exception ignored) {}
        callbackRegistered = false; wifiCallback = null;
    }

    private void registerWifiBroadcast() {
        if (broadcastRegistered || !isAdded()) return;
        try {
            wifiReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    handler.postDelayed(() -> { updateStatusBar(); checkWifiAndProceed(); }, 500);
                }
            };
            IntentFilter f = new IntentFilter();
            f.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
            f.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
            f.addAction("android.net.wifi.WIFI_AP_STATE_CHANGED");
            requireActivity().registerReceiver(wifiReceiver, f);
            broadcastRegistered = true;
        } catch (Exception e) { Log.e(TAG, "registerBroadcast: " + e.getMessage()); }
    }

    private void unregisterWifiBroadcast() {
        if (!broadcastRegistered) return;
        try { requireActivity().unregisterReceiver(wifiReceiver); } catch (Exception ignored) {}
        broadcastRegistered = false; wifiReceiver = null;
    }

    private void startWifiPolling() {
        if (wifiPollRunnable != null) handler.removeCallbacks(wifiPollRunnable);
        wifiPollRunnable = new Runnable() {
            @Override public void run() {
                if (!isAdded() || !waitingForWifi) return;
                checkWifiAndProceed();
                handler.postDelayed(this, 2000);
            }
        };
        handler.postDelayed(wifiPollRunnable, 2000);
    }

    private void stopAllWifiMonitoring() {
        waitingForWifi = false;
        if (wifiPollRunnable != null) {
            handler.removeCallbacks(wifiPollRunnable); wifiPollRunnable = null;
        }
    }

    private void cancelConnect() {
        releaseRequestedNetwork();
        pendingIp = null; pendingPort = -1; pendingSsid = null; pendingPassword = null;
        didSwitchWifi = false;
        stopAllWifiMonitoring();
        showIdle();
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  DOWNLOAD
    // ─────────────────────────────────────────────────────────────────────────

    private void downloadAll(String ip, int port) {
        show(layoutDownloading);
        tvDownloadStatus.setText("Connecting to " + ip + "…");
        progressDownload.setVisibility(View.VISIBLE);
        downloadCancelled = false;
        receivedPhotoBytes.clear(); receivedBitmaps.clear();

        String baseUrl = "http://" + ip + ":" + port;

        new Thread(() -> {
            // Prefer the specifically requested network (sender's hotspot),
            // fall back to any wifi network
            android.net.Network wifi = requestedNetwork != null
                    ? requestedNetwork
                    : NetworkHelper.getWifiNetwork(requireContext());

            if (wifi != null && cm != null) {
                try { cm.bindProcessToNetwork(wifi); }
                catch (Exception e) { Log.w(TAG, "bindProcessToNetwork: " + e.getMessage()); }
            }

            try {
                post(() -> tvDownloadStatus.setText("Fetching file list…"));

                byte[] manifestData = null;
                Exception lastEx = null;
                for (int att = 0; att < 5 && manifestData == null && !downloadCancelled; att++) {
                    try {
                        manifestData = httpGet(baseUrl + "/", wifi);
                    } catch (Exception e) {
                        lastEx = e;
                        Log.w(TAG, "manifest att=" + att + ": " + e.getMessage());
                        Thread.sleep(500);
                    }
                }
                if (manifestData == null)
                    throw new Exception("Cannot connect to sender: "
                            + (lastEx != null ? lastEx.getMessage() : "unknown"));

                JSONObject manifest = new JSONObject(new String(manifestData, "UTF-8"));
                int count = manifest.getInt("count");
                JSONArray photos = manifest.getJSONArray("photos");

                post(() -> tvDownloadStatus.setText("Downloading " + count
                        + " photo" + (count > 1 ? "s" : "") + "…"));

                for (int i = 0; i < photos.length() && !downloadCancelled; i++) {
                    String path = photos.getString(i);
                    final int idx = i, total = photos.length();
                    post(() -> tvDownloadStatus.setText(
                            "Downloading " + (idx + 1) + " of " + total + "…"));

                    byte[] data = null;
                    for (int att = 0; att < 5 && data == null; att++) {
                        try { data = httpGet(baseUrl + path, wifi); }
                        catch (Exception e) {
                            Log.w(TAG, "photo " + idx + " att=" + att + ": " + e.getMessage());
                            if (att >= 2) {
                                try { data = socketGet(ip, port, path, wifi); }
                                catch (Exception ignored) {}
                            }
                            if (data == null) Thread.sleep(300);
                        }
                    }
                    if (data != null && data.length > 200) {
                        Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length);
                        if (bmp != null) {
                            receivedPhotoBytes.add(data); receivedBitmaps.add(bmp);
                            final int done = receivedBitmaps.size();
                            post(() -> tvDownloadStatus.setText("Got " + done + " of " + total + "…"));
                        }
                    }
                }

                if (receivedBitmaps.isEmpty()) throw new Exception("No photos received");
                post(this::showDone);

            } catch (Exception e) {
                Log.e(TAG, "downloadAll: " + e.getMessage());
                if (!downloadCancelled) post(() -> {
                    progressDownload.setVisibility(View.GONE);
                    tvDownloadStatus.setText("Failed: " + e.getMessage()
                            + "\n\nMake sure you're on sender's WiFi. Tap back & try again.");
                    toast("Transfer failed — check WiFi and try again");
                });
            } finally {
                if (cm != null) {
                    try { cm.bindProcessToNetwork(null); }
                    catch (Exception ignored) {}
                }
            }
        }, "PhotoDownloader").start();
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  DONE
    // ─────────────────────────────────────────────────────────────────────────

    private void showDone() {
        if (!isAdded()) return;
        progressDownload.setVisibility(View.GONE);
        tvReceivedCount.setText(receivedBitmaps.size() + " photo"
                + (receivedBitmaps.size() > 1 ? "s" : "") + " received!");
        rvReceivedPhotos.setLayoutManager(new GridLayoutManager(requireContext(),
                receivedBitmaps.size() == 1 ? 1 : 2));
        rvReceivedPhotos.setAdapter(new BitmapGridAdapter(receivedBitmaps));
        show(layoutDone);
        toast(receivedBitmaps.size() + " photo"
                + (receivedBitmaps.size() > 1 ? "s" : "") + " received! Tap Save.");

        // Restore previous WiFi after 1.5s (let done screen appear first)
        handler.postDelayed(this::restorePreviousWifi, 1500);
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  SAVE TO GALLERY
    // ─────────────────────────────────────────────────────────────────────────

    private void saveAllPhotos() {
        if (receivedBitmaps.isEmpty() || !isAdded()) return;
        btnSave.setEnabled(false);
        btnSave.setText("Saving…");

        new Thread(() -> {
            int saved = 0;
            for (int i = 0; i < receivedBitmaps.size(); i++) {
                try {
                    String name = "QRDrop_" + System.currentTimeMillis() + "_" + i + ".jpg";
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                    cv.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                    cv.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/QRDrop");
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                        cv.put(MediaStore.Images.Media.IS_PENDING, 1);

                    Uri uri = requireContext().getContentResolver()
                            .insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) continue;

                    android.os.ParcelFileDescriptor pfd = requireContext()
                            .getContentResolver().openFileDescriptor(uri, "w");
                    if (pfd == null) continue;

                    FileOutputStream fos = new FileOutputStream(pfd.getFileDescriptor());
                    if (i < receivedPhotoBytes.size()) {
                        fos.write(receivedPhotoBytes.get(i));
                    } else {
                        receivedBitmaps.get(i).compress(Bitmap.CompressFormat.JPEG, 100, fos);
                    }
                    fos.flush(); fos.close(); pfd.close();

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ContentValues update = new ContentValues();
                        update.put(MediaStore.Images.Media.IS_PENDING, 0);
                        requireContext().getContentResolver().update(uri, update, null, null);
                    }
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                        requireContext().sendBroadcast(
                                new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, uri));
                    }
                    saved++;
                } catch (Exception e) { Log.e(TAG, "save[" + i + "]: " + e.getMessage()); }
            }

            final int finalSaved = saved;
            if (finalSaved > 0) {
                DatabaseHelper.get(requireContext()).record(
                        "Pictures/QRDrop/QRDrop_" + System.currentTimeMillis() + ".jpg",
                        DatabaseHelper.TYPE_RECEIVED, finalSaved);
            }
            handler.post(() -> {
                if (!isAdded()) return;
                toast(finalSaved + " photo" + (finalSaved > 1 ? "s" : "") + " saved to Gallery!");
                if (btnSave != null) {
                    btnSave.setEnabled(false);
                    btnSave.setText("✓ Saved to Gallery");
                }
            });
        }, "PhotoSaver").start();
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  HTTP + SOCKET
    // ─────────────────────────────────────────────────────────────────────────

    private byte[] httpGet(String url, android.net.Network wifi) throws Exception {
        HttpURLConnection conn = wifi != null
                ? (HttpURLConnection) wifi.openConnection(new URL(url))
                : (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(6000); conn.setReadTimeout(30000); conn.connect();
        if (conn.getResponseCode() != 200)
            throw new Exception("HTTP " + conn.getResponseCode());
        InputStream in = conn.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[65536]; int len;
        while ((len = in.read(buf)) > 0) bos.write(buf, 0, len);
        in.close(); conn.disconnect();
        return bos.toByteArray();
    }

    private byte[] socketGet(String ip, int port, String path,
                             android.net.Network wifi) throws Exception {
        Socket sock = wifi != null
                ? wifi.getSocketFactory().createSocket() : new Socket();
        sock.connect(new InetSocketAddress(ip, port), 6000);
        sock.setSoTimeout(30000);
        sock.getOutputStream().write(
                ("GET " + path + " HTTP/1.0\r\nHost: " + ip + "\r\n\r\n").getBytes("UTF-8"));
        sock.getOutputStream().flush();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[65536]; int len;
        InputStream in = sock.getInputStream();
        while ((len = in.read(buf)) > 0) bos.write(buf, 0, len);
        in.close(); sock.close();
        return stripHeaders(bos.toByteArray());
    }

    private byte[] stripHeaders(byte[] full) {
        for (int i = 0; i < full.length - 3; i++)
            if (full[i]=='\r'&&full[i+1]=='\n'&&full[i+2]=='\r'&&full[i+3]=='\n') {
                byte[] body = new byte[full.length - (i + 4)];
                System.arraycopy(full, i + 4, body, 0, body.length);
                return body;
            }
        return full;
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  HELPERS
    // ─────────────────────────────────────────────────────────────────────────

    @SuppressWarnings("deprecation")
    private String getCurrentSsid() {
        try {
            WifiManager wm = (WifiManager) requireContext().getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null && wm.getConnectionInfo() != null)
                return wm.getConnectionInfo().getSSID();
        } catch (Exception ignored) {}
        return "";
    }

    private String cleanSsid(String s) {
        if (s == null) return "";
        return s.replace("\"", "").replace("<unknown ssid>", "").trim();
    }

    private void showIdle() {
        downloadCancelled = true;
        pendingIp = null; pendingPort = -1; pendingSsid = null; pendingPassword = null;
        stopAllWifiMonitoring(); releaseRequestedNetwork();
        receivedPhotoBytes.clear(); receivedBitmaps.clear();
        if (btnSave != null) { btnSave.setEnabled(true); btnSave.setText("Save to Gallery"); }
        if (btnConnectWifi != null) {
            btnConnectWifi.setText("Retry Connect"); btnConnectWifi.setEnabled(true);
        }
        show(layoutIdle); updateStatusBar();
    }

    private void show(View target) {
        if (!isAdded()) return;
        layoutIdle       .setVisibility(layoutIdle        == target ? View.VISIBLE : View.GONE);
        layoutConnecting .setVisibility(layoutConnecting  == target ? View.VISIBLE : View.GONE);
        layoutDownloading.setVisibility(layoutDownloading == target ? View.VISIBLE : View.GONE);
        layoutDone       .setVisibility(layoutDone        == target ? View.VISIBLE : View.GONE);
    }

    private void toast(String msg) {
        if (isAdded() && getContext() != null)
            handler.post(() -> Toast.makeText(getContext(), msg, Toast.LENGTH_SHORT).show());
    }

    private void post(Runnable r) { handler.post(r); }

    // ─────────────────────────────────────────────────────────────────────────
    //  BITMAP GRID ADAPTER
    // ─────────────────────────────────────────────────────────────────────────

    static class BitmapGridAdapter extends RecyclerView.Adapter<BitmapGridAdapter.VH> {
        private final List<Bitmap> bitmaps;
        BitmapGridAdapter(List<Bitmap> b) { bitmaps = new ArrayList<>(b); }
        static class VH extends RecyclerView.ViewHolder {
            ImageView img;
            VH(View v) { super(v); img = (ImageView) v; }
        }
        @NonNull @Override
        public VH onCreateViewHolder(@NonNull ViewGroup p, int t) {
            ImageView iv = new ImageView(p.getContext());
            iv.setLayoutParams(new RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT, 400));
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setPadding(4, 4, 4, 4);
            return new VH(iv);
        }
        @Override public void onBindViewHolder(@NonNull VH h, int pos) {
            h.img.setImageBitmap(bitmaps.get(pos));
        }
        @Override public int getItemCount() { return bitmaps.size(); }
    }
}