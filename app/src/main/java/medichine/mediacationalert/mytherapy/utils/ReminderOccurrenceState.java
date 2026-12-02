package medichine.mediacationalert.mytherapy.utils;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class ReminderOccurrenceState {
    static final String TABLE = "OccurrenceStates";
    static final String SKIP = "skipped_at";
    static final String REVIEW = "reviewed_at";
    static final String SNOOZE = "snoozed_until";
    static final String SNOOZE_AT = "snoozed_at";
    static final String RESET = "reset_at";
    static final String DUE = "confirm_due_at";
    private static final String KEY = "account_id=? AND reminder_id=? AND scheduled_at=?";

    private ReminderOccurrenceState() {}

    static void create(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE " + TABLE + " (account_id INTEGER NOT NULL, reminder_id INTEGER NOT NULL,"
                + " scheduled_at TEXT NOT NULL, skipped_at INTEGER DEFAULT 0, reviewed_at INTEGER DEFAULT 0,"
                + " snoozed_until INTEGER DEFAULT 0, snoozed_at INTEGER DEFAULT 0, reset_at INTEGER DEFAULT 0,"
                + " confirm_due_at INTEGER DEFAULT 0, PRIMARY KEY(account_id, reminder_id, scheduled_at))");
        db.execSQL("CREATE INDEX occurrence_by_schedule ON " + TABLE + "(account_id, scheduled_at)");
        db.execSQL("CREATE INDEX intake_by_schedule ON IntakeLogs(account_id, scheduled_at)");
    }

    static void migrate(Context context, SQLiteDatabase db) {
        for (Map.Entry<String, ?> entry : context.getSharedPreferences("reminder_occurrence_state",
                Context.MODE_PRIVATE).getAll().entrySet()) {
            String key = entry.getKey();
            int colon = key.indexOf(':');
            int bar = key.indexOf('|', colon + 1);
            if (colon < 0 || bar <= colon + 1) continue;
            String column;
            switch (key.substring(0, colon)) {
                case "ignored": column = SKIP; break;
                case "confirm_acknowledged": column = REVIEW; break;
                case "confirm_due_at": column = DUE; break;
                case "snoozed_until": column = SNOOZE; break;
                default: continue;
            }
            Object value = entry.getValue();
            long millis = value instanceof Long ? (Long) value : Boolean.TRUE.equals(value) ? 1L : 0L;
            String id = key.substring(colon + 1, bar);
            String schedule = key.substring(bar + 1);
            db.execSQL("INSERT OR IGNORE INTO " + TABLE + "(account_id, reminder_id, scheduled_at)"
                    + " SELECT account_id,id,? FROM TableMedRe WHERE id=?", new Object[]{schedule, id});
            db.execSQL("UPDATE " + TABLE + " SET " + column + "=? WHERE reminder_id=? AND scheduled_at=?",
                    new Object[]{millis, id, schedule});
        }
    }

    static class ConfirmationState {
        final int reminderId;
        final String scheduledAt;
        final long dueAt;

        ConfirmationState(int id, String scheduledAt, long dueAt) {
            this.reminderId = id;
            this.scheduledAt = scheduledAt;
            this.dueAt = dueAt;
        }
    }

    private static String[] args(ReminderDatabase db, int id, String scheduledAt) {
        return new String[]{String.valueOf(db.getCurrentAccountId()), String.valueOf(id), scheduledAt};
    }

    static long get(ReminderDatabase rb, int id, String scheduledAt, String column) {
        try (Cursor c = rb.getReadableDatabase().query(TABLE, new String[]{column}, KEY,
                args(rb, id, scheduledAt), null, null, null)) {
            return c.moveToFirst() ? c.getLong(0) : 0L;
        }
    }

    // Called inside the same SQLite transaction as the associated intake and stock changes.
    static void set(ReminderDatabase rb, int id, String scheduledAt, String column, long value) {
        SQLiteDatabase db = rb.getWritableDatabase();
        String[] key = args(rb, id, scheduledAt);
        if (value != 0) {
            db.execSQL("INSERT OR IGNORE INTO " + TABLE + "(account_id,reminder_id,scheduled_at) VALUES(?,?,?)", key);
        }
        ContentValues values = new ContentValues();
        values.put(column, value);
        db.update(TABLE, values, KEY, key);
    }

    static boolean isPendingNow(Context context, ReminderDatabase db, Reminder reminder, String scheduledAt) {
        int id = reminder.getID();
        long now = System.currentTimeMillis();
        return !db.isReminderTaken(id, scheduledAt) && !isIgnored(db, id, scheduledAt)
                && ReminderSchedule.parseScheduledAt(scheduledAt).getTimeInMillis() <= now
                && getSnoozedUntil(db, id, scheduledAt) <= now;
    }

    static boolean isIgnored(ReminderDatabase rb, int id, String scheduledAt) {
        return get(rb, id, scheduledAt, SKIP) != 0;
    }

    static long getSnoozedUntil(ReminderDatabase rb, int id, String scheduledAt) {
        return get(rb, id, scheduledAt, SNOOZE);
    }

    static boolean isConfirmationAcknowledged(ReminderDatabase rb, int id, String scheduledAt) {
        return get(rb, id, scheduledAt, REVIEW) != 0;
    }

    static long getConfirmationDueAt(ReminderDatabase rb, int id, String scheduledAt) {
        return get(rb, id, scheduledAt, DUE);
    }

    static void markConfirmationPending(ReminderDatabase rb, int id, String scheduledAt, long due) {
        if (!isConfirmationAcknowledged(rb, id, scheduledAt)) set(rb, id, scheduledAt, DUE, due);
    }

    static void clearConfirmationPending(ReminderDatabase rb, int id, String scheduledAt) {
        set(rb, id, scheduledAt, DUE, 0L);
    }

    static List<ConfirmationState> getPendingConfirmations(ReminderDatabase rb) {
        ArrayList<ConfirmationState> states = new ArrayList<>();
        try (Cursor c = rb.getReadableDatabase().query(TABLE, new String[]{"reminder_id", "scheduled_at", DUE},
                "account_id=? AND confirm_due_at>0 AND reviewed_at=0",
                new String[]{String.valueOf(rb.getCurrentAccountId())}, null, null, null)) {
            while (c.moveToNext()) states.add(new ConfirmationState(c.getInt(0), c.getString(1), c.getLong(2)));
        }
        return states;
    }
}
