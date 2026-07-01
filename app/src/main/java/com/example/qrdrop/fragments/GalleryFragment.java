package com.example.qrdrop.fragments;

import android.app.AlertDialog;
import android.content.ContentUris;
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
import com.google.android.material.button.MaterialButton;

import java.util.*;

/**
 * GalleryFragment — grid of all QRDrop photos.
 * Long-press to enter selection mode; select multiple; tap Delete to remove.
 */
public class GalleryFragment extends Fragment {

    private RecyclerView     rvPhotos;
    private TextView         tvEmpty, tvSelectionCount;
    private MaterialButton   btnDelete, btnSelectAll, btnCancel;
    private View             toolbar;

    private PhotoGridAdapter adapter;
    private final List<Uri>  allUris    = new ArrayList<>();
    private final Set<Uri>   selectedSet = new LinkedHashSet<>();
    private boolean          selectMode  = false;

    @Nullable @Override
    public View onCreateView(@NonNull LayoutInflater inf, ViewGroup cont, Bundle b) {
        View v = inf.inflate(R.layout.fragment_gallery, cont, false);

        rvPhotos         = v.findViewById(R.id.rv_gallery);
        tvEmpty          = v.findViewById(R.id.tv_empty);
        tvSelectionCount = v.findViewById(R.id.tv_selection_count);
        btnDelete        = v.findViewById(R.id.btn_delete_selected);
        btnSelectAll     = v.findViewById(R.id.btn_select_all);
        btnCancel        = v.findViewById(R.id.btn_cancel_select);
        toolbar          = v.findViewById(R.id.selection_toolbar);

        // Back button
        View btnBack = v.findViewById(R.id.btn_back_gallery);
        if (btnBack != null)
            btnBack.setOnClickListener(x ->
                    Navigation.findNavController(v).popBackStack());

        rvPhotos.setLayoutManager(new GridLayoutManager(requireContext(), 3));

        btnDelete.setOnClickListener(x -> confirmDelete());
        btnSelectAll.setOnClickListener(x -> toggleSelectAll());
        btnCancel.setOnClickListener(x -> exitSelectMode());

        loadPhotos();
        return v;
    }

    @Override public void onResume() {
        super.onResume();
        loadPhotos();
    }

    // ── Load photos from MediaStore ───────────────────────────────────────────

    private void loadPhotos() {
        if (!isAdded()) return;
        allUris.clear();
        selectedSet.clear();
        try {
            android.database.Cursor c = requireContext().getContentResolver().query(
                    android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    new String[]{
                            android.provider.MediaStore.Images.Media._ID,
                            android.provider.MediaStore.Images.Media.RELATIVE_PATH
                    },
                    android.provider.MediaStore.Images.Media.RELATIVE_PATH + " LIKE ?",
                    new String[]{"Pictures/QRDrop%"},
                    android.provider.MediaStore.Images.Media.DATE_ADDED + " DESC");
            if (c != null) {
                while (c.moveToNext()) {
                    long id = c.getLong(0);
                    allUris.add(ContentUris.withAppendedId(
                            android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id));
                }
                c.close();
            }
        } catch (Exception e) { e.printStackTrace(); }

        if (allUris.isEmpty()) {
            tvEmpty.setVisibility(View.VISIBLE);
            rvPhotos.setVisibility(View.GONE);
            if (toolbar != null) toolbar.setVisibility(View.GONE);
        } else {
            tvEmpty.setVisibility(View.GONE);
            rvPhotos.setVisibility(View.VISIBLE);
            adapter = new PhotoGridAdapter(new ArrayList<>(allUris));
            rvPhotos.setAdapter(adapter);
        }
        exitSelectMode();
    }

    // ── Selection mode ────────────────────────────────────────────────────────

    private void enterSelectMode(Uri firstUri) {
        selectMode = true;
        selectedSet.clear();
        selectedSet.add(firstUri);
        updateSelectionUi();
        adapter.notifyDataSetChanged();
    }

    private void exitSelectMode() {
        selectMode = false;
        selectedSet.clear();
        if (toolbar != null) toolbar.setVisibility(View.GONE);
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    private void toggleSelect(Uri uri) {
        if (selectedSet.contains(uri)) selectedSet.remove(uri);
        else selectedSet.add(uri);
        updateSelectionUi();
        adapter.notifyDataSetChanged();
    }

    private void toggleSelectAll() {
        if (selectedSet.size() == allUris.size()) {
            selectedSet.clear();
        } else {
            selectedSet.clear();
            selectedSet.addAll(allUris);
        }
        updateSelectionUi();
        adapter.notifyDataSetChanged();
    }

    private void updateSelectionUi() {
        if (toolbar != null) toolbar.setVisibility(View.VISIBLE);
        int count = selectedSet.size();
        tvSelectionCount.setText(count == 0
                ? "Select photos"
                : count + " selected");
        btnDelete.setEnabled(count > 0);
        btnSelectAll.setText(selectedSet.size() == allUris.size() ? "Deselect All" : "Select All");
    }

    // ── Delete ────────────────────────────────────────────────────────────────

    private void confirmDelete() {
        if (selectedSet.isEmpty()) return;
        int count = selectedSet.size();
        new AlertDialog.Builder(requireContext())
                .setTitle("Delete " + count + " photo" + (count > 1 ? "s" : "") + "?")
                .setMessage("This will permanently delete the selected photo"
                        + (count > 1 ? "s" : "") + " from your device.")
                .setPositiveButton("Delete", (d, w) -> deleteSelected())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void deleteSelected() {
        if (!isAdded()) return;
        int deleted = 0;
        for (Uri uri : new ArrayList<>(selectedSet)) {
            try {
                int rows = requireContext().getContentResolver().delete(uri, null, null);
                if (rows > 0) deleted++;
            } catch (Exception e) {
                e.printStackTrace();
            }
        }
        Toast.makeText(requireContext(),
                deleted + " photo" + (deleted > 1 ? "s" : "") + " deleted",
                Toast.LENGTH_SHORT).show();
        loadPhotos(); // Refresh
    }

    // ── Adapter ───────────────────────────────────────────────────────────────

    class PhotoGridAdapter extends RecyclerView.Adapter<PhotoGridAdapter.VH> {
        final List<Uri> list;

        PhotoGridAdapter(List<Uri> l) { list = l; }

        class VH extends RecyclerView.ViewHolder {
            ImageView img;
            View      checkOverlay;
            ImageView ivCheck;

            VH(View v) {
                super(v);
                img          = v.findViewById(R.id.iv_gallery_item);
                checkOverlay = v.findViewById(R.id.check_overlay);
                ivCheck      = v.findViewById(R.id.iv_check);
            }
        }

        @NonNull @Override
        public VH onCreateViewHolder(@NonNull ViewGroup p, int t) {
            return new VH(LayoutInflater.from(p.getContext())
                    .inflate(R.layout.item_gallery, p, false));
        }

        @Override
        public void onBindViewHolder(@NonNull VH h, int pos) {
            Uri uri = list.get(pos);
            h.img.setImageURI(uri);

            boolean selected = selectedSet.contains(uri);

            // Dim + show check when selected
            h.img.setAlpha(selected ? 0.65f : 1.0f);
            if (h.checkOverlay != null)
                h.checkOverlay.setVisibility(selected ? View.VISIBLE : View.GONE);
            if (h.ivCheck != null)
                h.ivCheck.setVisibility(selected ? View.VISIBLE : View.GONE);

            h.itemView.setOnClickListener(x -> {
                if (selectMode) {
                    toggleSelect(uri);
                }
            });

            h.itemView.setOnLongClickListener(x -> {
                if (!selectMode) enterSelectMode(uri);
                else toggleSelect(uri);
                return true;
            });
        }

        @Override public int getItemCount() { return list.size(); }
    }
}