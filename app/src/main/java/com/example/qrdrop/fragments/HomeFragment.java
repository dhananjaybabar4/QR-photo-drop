package com.example.qrdrop.fragments;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.*;
import android.widget.*;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.navigation.Navigation;
import com.example.qrdrop.R;
import com.example.qrdrop.database.DatabaseHelper;
import com.example.qrdrop.util.NetworkHelper;
import com.google.android.material.button.MaterialButton;

import java.util.ArrayList;
import java.util.List;

public class HomeFragment extends Fragment {

    private static final String TAG               = "HomeFragment";
    private static final int    SWITCH_INTERVAL_MS = 5000; // ← 3s → 5s

    private static final int[] DRAWABLE_BG_IDS = {
            R.drawable.bg1,
            R.drawable.bg2,
            R.drawable.bg3
    };

    private ImageSwitcher  imageSwitcher;
    private ImageView      ivStaticBg;
    private TextView       tvStatus, tvStatSent, tvStatReceived;
    private MaterialButton btnSend, btnReceive, btnGallery, btnHistory;

    private final List<String> photoPaths        = new ArrayList<>();
    private int                currentPhotoIndex = 0;
    private boolean            usingDrawableFallback = false;
    private final Handler      switchHandler     = new Handler(Looper.getMainLooper());
    private Runnable           switchRunnable;

    private ConnectivityManager                 cm;
    private ConnectivityManager.NetworkCallback netCallback;
    private boolean                             callbackReg = false;
    private BroadcastReceiver                   wifiReceiver;
    private boolean                             receiverReg = false;
    private final Handler                       pollHandler = new Handler(Looper.getMainLooper());
    private Runnable                            pollRunnable;

    @Nullable @Override
    public View onCreateView(@NonNull LayoutInflater inf, ViewGroup cont, Bundle b) {
        return inf.inflate(R.layout.fragment_home, cont, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle b) {
        super.onViewCreated(v, b);

        tvStatus       = v.findViewById(R.id.tv_status);
        tvStatSent     = v.findViewById(R.id.tv_stat_sent);
        tvStatReceived = v.findViewById(R.id.tv_stat_received);
        btnSend        = v.findViewById(R.id.btn_send);
        btnReceive     = v.findViewById(R.id.btn_receive);
        btnGallery     = v.findViewById(R.id.btn_gallery);
        btnHistory     = v.findViewById(R.id.btn_history);
        imageSwitcher  = v.findViewById(R.id.image_switcher);
        ivStaticBg     = v.findViewById(R.id.iv_static_bg);

        btnSend   .setOnClickListener(x -> Navigation.findNavController(v).navigate(R.id.action_home_to_send));
        btnReceive.setOnClickListener(x -> Navigation.findNavController(v).navigate(R.id.action_home_to_receive));
        btnGallery.setOnClickListener(x -> Navigation.findNavController(v).navigate(R.id.action_home_to_gallery));
        btnHistory.setOnClickListener(x -> Navigation.findNavController(v).navigate(R.id.action_home_to_history));

        v.setOnClickListener(x -> switchToNext());

        setupImageSwitcher();
        cm = (ConnectivityManager) requireContext().getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    @Override public void onResume() {
        super.onResume();
        loadPhotosFromDb();
        refreshStats();
        refreshStatus();
        registerBroadcast();
        registerCallback();
        startNetworkPoll();
        startAutoSwitch();
    }

    @Override public void onPause() {
        super.onPause();
        stopAutoSwitch();
        unregisterBroadcast();
        unregisterCallback();
        stopNetworkPoll();
    }

    // ── ImageSwitcher ─────────────────────────────────────────────────────────

    private void setupImageSwitcher() {
        imageSwitcher.setFactory(() -> {
            ImageView iv = new ImageView(requireContext());
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setLayoutParams(new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));
            return iv;
        });
        android.view.animation.AlphaAnimation fadeIn  = new android.view.animation.AlphaAnimation(0f, 1f);
        android.view.animation.AlphaAnimation fadeOut = new android.view.animation.AlphaAnimation(1f, 0f);
        fadeIn .setDuration(800);
        fadeOut.setDuration(800);
        imageSwitcher.setInAnimation(fadeIn);
        imageSwitcher.setOutAnimation(fadeOut);
    }

    private void loadPhotosFromDb() {
        // ALWAYS use the 3 bundled drawable backgrounds only — never gallery photos
        photoPaths.clear();
        usingDrawableFallback = true;
        if (ivStaticBg != null) ivStaticBg.setVisibility(View.GONE);
        currentPhotoIndex = 0;
        showCurrentDrawable();
    }

    private void showCurrentDrawable() {
        if (!isAdded()) return;
        imageSwitcher.setImageResource(DRAWABLE_BG_IDS[currentPhotoIndex % DRAWABLE_BG_IDS.length]);
    }

    // showCurrentPhoto removed — background uses drawables only

    private void switchToNext() {
        if (usingDrawableFallback) {
            currentPhotoIndex = (currentPhotoIndex + 1) % DRAWABLE_BG_IDS.length;
            showCurrentDrawable();
        } else {
            currentPhotoIndex = (currentPhotoIndex + 1) % DRAWABLE_BG_IDS.length;
            showCurrentDrawable();
        }
        stopAutoSwitch();
        startAutoSwitch();
    }

    private void startAutoSwitch() {
        stopAutoSwitch();
        int count = DRAWABLE_BG_IDS.length; // always drawables
        if (count <= 1) return;
        switchRunnable = new Runnable() {
            @Override public void run() {
                if (!isAdded()) return;
                if (usingDrawableFallback) {
                    currentPhotoIndex = (currentPhotoIndex + 1) % DRAWABLE_BG_IDS.length;
                    showCurrentDrawable();
                } else {
                    currentPhotoIndex = (currentPhotoIndex + 1) % DRAWABLE_BG_IDS.length;
                    showCurrentDrawable();
                }
                switchHandler.postDelayed(this, SWITCH_INTERVAL_MS);
            }
        };
        switchHandler.postDelayed(switchRunnable, SWITCH_INTERVAL_MS);
    }

    private void stopAutoSwitch() {
        if (switchRunnable != null) {
            switchHandler.removeCallbacks(switchRunnable);
            switchRunnable = null;
        }
    }


    // ── Stats ─────────────────────────────────────────────────────────────────

    private void refreshStats() {
        if (!isAdded()) return;
        DatabaseHelper db = DatabaseHelper.get(requireContext());
        if (tvStatSent     != null) tvStatSent    .setText(String.valueOf(db.totalSent()));
        if (tvStatReceived != null) tvStatReceived.setText(String.valueOf(db.totalReceived()));
    }

    // ── Network status ────────────────────────────────────────────────────────

    private void refreshStatus() {
        if (tvStatus == null || !isAdded()) return;
        String  ip      = NetworkHelper.getBestIpAddress();
        boolean hotspot = NetworkHelper.isHotspotOn(requireContext());
        boolean wifi    = NetworkHelper.isWifiConnected(requireContext());
        if (ip != null) {
            String mode = hotspot ? "Hotspot" : wifi ? "WiFi" : "LAN";
            tvStatus.setText("● Online  " + mode + "  " + ip);
        } else {
            tvStatus.setText("○ Offline — enable Hotspot or WiFi");
        }
    }

    private void registerBroadcast() {
        if (receiverReg || !isAdded()) return;
        try {
            wifiReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    pollHandler.postDelayed(() -> refreshStatus(), 500);
                }
            };
            IntentFilter f = new IntentFilter();
            f.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
            f.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
            f.addAction("android.net.wifi.WIFI_AP_STATE_CHANGED");
            requireActivity().registerReceiver(wifiReceiver, f);
            receiverReg = true;
        } catch (Exception e) { Log.e(TAG, "registerBroadcast", e); }
    }

    private void unregisterBroadcast() {
        if (!receiverReg) return;
        try { requireActivity().unregisterReceiver(wifiReceiver); } catch (Exception ignored) {}
        receiverReg = false; wifiReceiver = null;
    }

    private void registerCallback() {
        if (callbackReg || cm == null) return;
        try {
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build();
            netCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(@NonNull Network n) { pollHandler.post(() -> refreshStatus()); }
                @Override public void onLost(@NonNull Network n)      { pollHandler.post(() -> refreshStatus()); }
            };
            cm.registerNetworkCallback(req, netCallback);
            callbackReg = true;
        } catch (Exception e) { Log.e(TAG, "registerCallback", e); }
    }

    private void unregisterCallback() {
        if (!callbackReg || cm == null || netCallback == null) return;
        try { cm.unregisterNetworkCallback(netCallback); } catch (Exception ignored) {}
        callbackReg = false; netCallback = null;
    }

    private void startNetworkPoll() {
        stopNetworkPoll();
        pollRunnable = new Runnable() {
            @Override public void run() {
                if (isAdded()) { refreshStatus(); pollHandler.postDelayed(this, 2000); }
            }
        };
        pollHandler.postDelayed(pollRunnable, 2000);
    }

    private void stopNetworkPoll() {
        if (pollRunnable != null) { pollHandler.removeCallbacks(pollRunnable); pollRunnable = null; }
    }
}