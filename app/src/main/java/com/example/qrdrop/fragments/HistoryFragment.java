package com.example.qrdrop.fragments;

import android.net.Uri;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.navigation.Navigation;
import androidx.recyclerview.widget.*;
import com.example.qrdrop.R;
import com.example.qrdrop.database.DatabaseHelper;

import java.text.SimpleDateFormat;
import java.util.*;

/**
 * HistoryFragment — standalone screen showing all transfer history.
 * Filter tabs: All | Sent | Received
 */
public class HistoryFragment extends Fragment {

    private RecyclerView rv;
    private TextView tvEmpty;
    private TextView tabAll, tabSent, tabReceived;

    private String currentFilter = "all"; // "all" | "sent" | "received"

    @Nullable @Override
    public View onCreateView(@NonNull LayoutInflater inf, ViewGroup cont, Bundle b) {
        return inf.inflate(R.layout.fragment_history, cont, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle b) {
        super.onViewCreated(v, b);

        rv             = v.findViewById(R.id.rv_history);
        tvEmpty        = v.findViewById(R.id.tv_history_empty);
        tabAll         = v.findViewById(R.id.tab_all);
        tabSent        = v.findViewById(R.id.tab_sent);
        tabReceived    = v.findViewById(R.id.tab_received);

        rv.setLayoutManager(new LinearLayoutManager(requireContext()));

        v.findViewById(R.id.btn_back).setOnClickListener(x ->
                Navigation.findNavController(v).popBackStack());

        tabAll.setOnClickListener(x      -> setFilter("all",      tabAll));
        tabSent.setOnClickListener(x     -> setFilter("sent",     tabSent));
        tabReceived.setOnClickListener(x -> setFilter("received", tabReceived));

        loadHistory();
    }

    @Override public void onResume() {
        super.onResume();
        loadHistory();
    }

    private void setFilter(String filter, TextView selected) {
        currentFilter = filter;

        // Reset all tab styles
        for (TextView t : new TextView[]{tabAll, tabSent, tabReceived}) {
            t.setBackgroundColor(0x33FFFFFF);
            t.setTextColor(0xCCFFFFFF);
        }
        // Highlight selected
        selected.setBackgroundColor(0xFF6C3FC5);
        selected.setTextColor(0xFFFFFFFF);

        loadHistory();
    }

    private void loadHistory() {
        if (!isAdded()) return;
        DatabaseHelper db = DatabaseHelper.get(requireContext());

        List<DatabaseHelper.TransferRecord> records;
        switch (currentFilter) {
            case "sent":     records = db.getSent();     break;
            case "received": records = db.getReceived(); break;
            default:         records = db.getAll();      break;
        }

        if (records.isEmpty()) {
            tvEmpty.setVisibility(View.VISIBLE);
            rv.setVisibility(View.GONE);
        } else {
            tvEmpty.setVisibility(View.GONE);
            rv.setVisibility(View.VISIBLE);
            rv.setAdapter(new HistoryAdapter(records));
        }
    }

    // ── Adapter ───────────────────────────────────────────────────────────────

    class HistoryAdapter extends RecyclerView.Adapter<HistoryAdapter.VH> {
        final List<DatabaseHelper.TransferRecord> records;
        final SimpleDateFormat sdf =
                new SimpleDateFormat("dd MMM yyyy  hh:mm a", Locale.getDefault());

        HistoryAdapter(List<DatabaseHelper.TransferRecord> r) { records = r; }

        class VH extends RecyclerView.ViewHolder {
            ImageView ivThumb;
            TextView  tvType, tvTime, tvCount;
            View      badge;

            VH(View v) {
                super(v);
                ivThumb = v.findViewById(R.id.iv_history_thumb);
                tvType  = v.findViewById(R.id.tv_history_type);
                tvTime  = v.findViewById(R.id.tv_history_time);
                tvCount = v.findViewById(R.id.tv_history_count);
                badge   = v.findViewById(R.id.view_history_badge);
            }
        }

        @NonNull @Override
        public VH onCreateViewHolder(@NonNull ViewGroup p, int t) {
            return new VH(LayoutInflater.from(p.getContext())
                    .inflate(R.layout.item_history, p, false));
        }

        @Override
        public void onBindViewHolder(@NonNull VH h, int pos) {
            DatabaseHelper.TransferRecord r = records.get(pos);

            // Thumbnail
            try { h.ivThumb.setImageURI(Uri.parse(r.photoPath)); }
            catch (Exception ignored) { h.ivThumb.setImageDrawable(null); }

            // Type badge — purple for sent, green for received
            boolean sent = r.isSent();
            h.tvType.setText(sent ? "▲ SENT" : "▼ RECEIVED");
            h.tvType.setTextColor(sent ? 0xFF6C3FC5 : 0xFF4CAF50);
            if (h.badge != null)
                h.badge.setBackgroundColor(sent ? 0x226C3FC5 : 0x224CAF50);

            // Timestamp
            h.tvTime.setText(sdf.format(new Date(r.timestamp)));

            // Count
            if (r.count > 1) {
                h.tvCount.setVisibility(View.VISIBLE);
                h.tvCount.setText(r.count + " photos");
            } else {
                h.tvCount.setVisibility(View.GONE);
            }
        }

        @Override public int getItemCount() { return records.size(); }
    }
}