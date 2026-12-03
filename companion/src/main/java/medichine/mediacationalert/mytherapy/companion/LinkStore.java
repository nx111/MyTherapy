package medichine.mediacationalert.mytherapy.companion;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.io.ByteArrayOutputStream;
import java.io.File;

/** One private database per installation. All protocol transitions run in a transaction. */
final class LinkStore extends SQLiteOpenHelper {
    // Base64 plus JSON framing stays well below MessageClient's 100 KB ceiling.
    static final int CHUNK = 48 * 1024;
    static final int MAX_BYTES = 8 * 1024 * 1024;
    static final int MAX_PARTS = (MAX_BYTES + CHUNK - 1) / CHUNK;

    LinkStore(Context context, String file) {
        super(context, new File(context.getNoBackupFilesDir(), file).getAbsolutePath(), null, 1);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE meta(k TEXT PRIMARY KEY,v TEXT NOT NULL)");
        db.execSQL("CREATE TABLE retired(id TEXT PRIMARY KEY,node TEXT NOT NULL,expires INTEGER,notify INTEGER)");
        db.execSQL("CREATE TABLE codes(code TEXT PRIMARY KEY,expires INTEGER)");
        db.execSQL("CREATE TABLE outbox(seq INTEGER PRIMARY KEY,type TEXT,body BLOB,part INTEGER DEFAULT 0,started INTEGER DEFAULT 0)");
        db.execSQL("CREATE TABLE incoming(part INTEGER PRIMARY KEY,body BLOB)");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int from, int to) {
        throw new IllegalStateException("Unsupported companion database version " + from);
    }

    void sql(String query, Object... args) {
        getWritableDatabase().execSQL(query, args);
    }

    Cursor read(String query, String... args) {
        return getReadableDatabase().rawQuery(query, args);
    }

    String first(String query, String... args) {
        try (Cursor c = read(query, args)) {
            return c.moveToFirst() ? c.getString(0) : "";
        }
    }

    String get(String key) {
        return first("SELECT v FROM meta WHERE k=?", key);
    }

    long number(String key) {
        String value = get(key);
        return value.isEmpty() ? 0 : Long.parseLong(value);
    }

    void set(String key, Object value) {
        if (value == null) sql("DELETE FROM meta WHERE k=?", key);
        else sql("INSERT OR REPLACE INTO meta VALUES(?,?)", key, value.toString());
    }

    int queued() {
        return Integer.parseInt(first("SELECT count(*) FROM outbox"));
    }

    void resetStream() {
        sql("DELETE FROM outbox");
        sql("DELETE FROM incoming");
        sql("DELETE FROM meta WHERE k IN ('sent','received','parts','incomingType','ready','confirmed',"
                + "'drain','prepared','sealed','peerReachability',?)", CompanionLink.SNAPSHOT_PULL_SEQUENCE);
    }

    long enqueue(String type, byte[] body) {
        if (body.length == 0 || body.length > MAX_BYTES)
            throw new IllegalArgumentException("Companion payload must fit in 8 MiB of UTF-8");
        long last = number("sent");
        if (("snapshot".equals(type) || "pull".equals(type)) && type.equals(first(
                "SELECT type FROM outbox WHERE seq=? AND started=0", Long.toString(last)))) {
            sql("UPDATE outbox SET body=? WHERE seq=?", body, last);
            return last;
        }
        sql("INSERT INTO outbox(seq,type,body) VALUES(?,?,?)", last + 1, type, body);
        set("sent", last + 1);
        return last + 1;
    }

    byte[] assemble() {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        try (Cursor c = read("SELECT body FROM incoming ORDER BY part")) {
            while (c.moveToNext()) {
                byte[] bytes = c.getBlob(0);
                data.write(bytes, 0, bytes.length);
            }
        }
        return data.toByteArray();
    }
}
