package com.example.qrdrop.database;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;

/**
 * DatabaseHelper — records every photo sent and received.
 *
 * Table: transfers
 *   id           INTEGER PK
 *   photo_path   TEXT    — MediaStore URI or file path
 *   type         TEXT    — "sent" or "received"
 *   timestamp    INTEGER — System.currentTimeMillis()
 *   count        INTEGER — how many photos in this batch
 */
public class DatabaseHelper extends SQLiteOpenHelper {

    private static final String DB_NAME    = "QRPhotoDrop.db";
    private static final int    DB_VERSION = 2; // bumped from 1 to 2

    public static final String TABLE   = "transfers";
    public static final String COL_ID        = "id";
    public static final String COL_PATH      = "photo_path";
    public static final String COL_TYPE      = "type";        // "sent" / "received"
    public static final String COL_TIMESTAMP = "timestamp";
    public static final String COL_COUNT     = "count";       // batch size

    public static final String TYPE_SENT     = "sent";
    public static final String TYPE_RECEIVED = "received";

    private static final String CREATE =
            "CREATE TABLE " + TABLE + " ("
                    + COL_ID        + " INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + COL_PATH      + " TEXT NOT NULL,"
                    + COL_TYPE      + " TEXT NOT NULL,"
                    + COL_TIMESTAMP + " INTEGER NOT NULL,"
                    + COL_COUNT     + " INTEGER DEFAULT 1"
                    + ")";

    // Singleton
    private static DatabaseHelper instance;
    public static synchronized DatabaseHelper get(Context ctx) {
        if (instance == null) instance = new DatabaseHelper(ctx.getApplicationContext());
        return instance;
    }

    private DatabaseHelper(Context ctx) {
        super(ctx, DB_NAME, null, DB_VERSION);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL(CREATE);
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
        db.execSQL("DROP TABLE IF EXISTS " + TABLE);
        onCreate(db);
    }

    // ── Write ─────────────────────────────────────────────────────────────────

    /** Record a single photo sent or received */
    public void record(String photoPath, String type) {
        record(photoPath, type, 1);
    }

    /** Record a batch (multiple photos sent/received at once) */
    public void record(String photoPath, String type, int count) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put(COL_PATH,      photoPath);
        cv.put(COL_TYPE,      type);
        cv.put(COL_TIMESTAMP, System.currentTimeMillis());
        cv.put(COL_COUNT,     count);
        db.insert(TABLE, null, cv);
    }

    // ── Read ──────────────────────────────────────────────────────────────────

    /** All transfer records, newest first */
    public List<TransferRecord> getAll() {
        List<TransferRecord> list = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        Cursor c = db.query(TABLE, null, null, null, null, null,
                COL_TIMESTAMP + " DESC");
        while (c.moveToNext()) {
            list.add(new TransferRecord(
                    c.getLong  (c.getColumnIndexOrThrow(COL_ID)),
                    c.getString(c.getColumnIndexOrThrow(COL_PATH)),
                    c.getString(c.getColumnIndexOrThrow(COL_TYPE)),
                    c.getLong  (c.getColumnIndexOrThrow(COL_TIMESTAMP)),
                    c.getInt   (c.getColumnIndexOrThrow(COL_COUNT))
            ));
        }
        c.close();
        return list;
    }

    /** Only "received" records — used by GalleryFragment history tab */
    public List<TransferRecord> getReceived() {
        return getByType(TYPE_RECEIVED);
    }

    /** Only "sent" records */
    public List<TransferRecord> getSent() {
        return getByType(TYPE_SENT);
    }

    private List<TransferRecord> getByType(String type) {
        List<TransferRecord> list = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        Cursor c = db.query(TABLE, null, COL_TYPE + "=?",
                new String[]{type}, null, null, COL_TIMESTAMP + " DESC");
        while (c.moveToNext()) {
            list.add(new TransferRecord(
                    c.getLong  (c.getColumnIndexOrThrow(COL_ID)),
                    c.getString(c.getColumnIndexOrThrow(COL_PATH)),
                    c.getString(c.getColumnIndexOrThrow(COL_TYPE)),
                    c.getLong  (c.getColumnIndexOrThrow(COL_TIMESTAMP)),
                    c.getInt   (c.getColumnIndexOrThrow(COL_COUNT))
            ));
        }
        c.close();
        return list;
    }

    /** Total photos sent (sum of count column) */
    public int totalSent() {
        return sumCount(TYPE_SENT);
    }

    /** Total photos received */
    public int totalReceived() {
        return sumCount(TYPE_RECEIVED);
    }

    /** Most recent N photo paths for ImageSwitcher on home screen */
    public List<String> getRecentPhotoPaths(int limit) {
        List<String> paths = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        Cursor c = db.query(TABLE, new String[]{COL_PATH},
                null, null, null, null,
                COL_TIMESTAMP + " DESC", String.valueOf(limit));
        while (c.moveToNext()) {
            paths.add(c.getString(0));
        }
        c.close();
        return paths;
    }

    private int sumCount(String type) {
        SQLiteDatabase db = getReadableDatabase();
        Cursor c = db.rawQuery(
                "SELECT SUM(" + COL_COUNT + ") FROM " + TABLE
                        + " WHERE " + COL_TYPE + "=?", new String[]{type});
        int total = 0;
        if (c.moveToFirst() && !c.isNull(0)) total = c.getInt(0);
        c.close();
        return total;
    }

    public void deleteRecord(long id) {
        getWritableDatabase().delete(TABLE, COL_ID + "=?",
                new String[]{String.valueOf(id)});
    }

    public void clearAll() {
        getWritableDatabase().delete(TABLE, null, null);
    }

    // ── Model ─────────────────────────────────────────────────────────────────

    public static class TransferRecord {
        public final long   id;
        public final String photoPath;
        public final String type;       // "sent" or "received"
        public final long   timestamp;
        public final int    count;

        public TransferRecord(long id, String photoPath, String type,
                              long timestamp, int count) {
            this.id        = id;
            this.photoPath = photoPath;
            this.type      = type;
            this.timestamp = timestamp;
            this.count     = count;
        }

        public boolean isSent()     { return TYPE_SENT.equals(type); }
        public boolean isReceived() { return TYPE_RECEIVED.equals(type); }
    }
}