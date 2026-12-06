package medichine.mediacationalert.mytherapy.utils;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import medichine.mediacationalert.mytherapy.companion.CompanionLink;

public final class PhoneCompanionData {
    private static final ScheduledExecutorService WRITER = Executors.newSingleThreadScheduledExecutor();
    private static final AtomicBoolean scheduled = new AtomicBoolean();
    private static final Object publishLock = new Object();

    private PhoneCompanionData() {}

    public static void setSimultaneousReminders(Context context, boolean enabled) {
        Prefs prefs = new Prefs(context);
        if (prefs.getSimultaneousReminders() == enabled) return;
        prefs.setSimultaneousReminders(enabled);
        changed(context, CompanionLink.accountId(context));
    }

    static void changed(Context context, int account) {
        if (CompanionLink.pairId(context).isEmpty() || account != CompanionLink.accountId(context)
                || !scheduled.compareAndSet(false, true)) return;
        Context app = context.getApplicationContext();
        WRITER.schedule(() -> {
            if (scheduled.getAndSet(false)) publish(app);
        }, 100, TimeUnit.MILLISECONDS);
    }

    static void beforeDatabaseReplacement(Context context) {
        // unpair waits for an in-flight delivery and durably queues revocation for an offline peer.
        // Release the transport's session lock before waiting for an existing snapshot reader.
        CompanionLink.unpair(context);
        synchronized (publishLock) {
            // A publisher which captured the old pair has now closed its medical database handle.
        }
    }

    public static void publish(Context context) {
        publish(context, null);
    }

    public static void publishForPull(Context context, String deliveryId) {
        if (deliveryId == null) throw new IllegalArgumentException("Missing pull delivery ID");
        publish(context, deliveryId);
    }

    private static void publish(Context context, String deliveryId) {
        synchronized (publishLock) {
            scheduled.set(false);
            String pair = CompanionLink.pairId(context);
            if (pair.isEmpty()) return;
            int account = CompanionLink.accountId(context);
            try (ReminderDatabase rb = new ReminderDatabase(context, account)) {
                JSONObject snapshot = snapshot(context, rb, Calendar.getInstance());
                if (deliveryId == null) {
                    CompanionLink.sendIfPaired(context, pair, "snapshot", snapshot);
                } else if (!CompanionLink.sendSnapshotForPull(context, pair, deliveryId, snapshot)) {
                    throw new IllegalStateException("Pull delivery does not match the active binding");
                }
            } catch (JSONException e) {
                throw new IllegalStateException("Invalid medication snapshot", e);
            }
        }
    }

    static JSONObject snapshot(Context context, ReminderDatabase rb, Calendar today) throws JSONException {
        Calendar first = (Calendar) today.clone();
        first.add(Calendar.DATE, -1);
        Calendar day = (Calendar) first.clone();
        Calendar firstDay = ReminderSchedule.parseDate(ReminderSchedule.formatDate(first));
        JSONArray plans = new JSONArray();
        Map<String, JSONObject> states = new LinkedHashMap<>();
        SQLiteDatabase db = rb.getReadableDatabase();
        db.beginTransactionNonExclusive();
        try {
            for (Reminder plan : rb.getAllReminders()) {
                // Finished courses from an imported archive do not need a watch alarm.
                String lastDate = "true".equals(plan.getRepeat()) ? plan.getEndDate() : plan.getDate();
                if (!Reminder.isNoEndDate(lastDate) && lastDate != null && !lastDate.isEmpty()
                        && ReminderSchedule.parseDate(lastDate).before(firstDay)) {
                    continue;
                }
                plans.put(new JSONObject().put("id", plan.getID()).put("title", plan.getTitle())
                        .put("dose", plan.getDose()).put("date", plan.getDate()).put("end", plan.getEndDate())
                        .put("times", plan.getDoseTimes()).put("repeat", plan.getRepeat())
                        .put("repeatType", plan.getRepeatType()).put("active", plan.getActive()));
            }
            // Range scans use (account_id, scheduled_at); never enumerate an account's entire intake history.
            for (int i = 0; i < 8; i++, day.add(Calendar.DATE, 1)) {
                String prefix = ReminderSchedule.formatDate(day);
                String[] args = {String.valueOf(rb.getCurrentAccountId()), prefix + " ", prefix + "!"};
                String range = "account_id=? AND scheduled_at>=? AND scheduled_at<? AND reminder_id>0";
                try (Cursor c = db.query("IntakeLogs", new String[]{"reminder_id", "scheduled_at", "taken_at",
                        ReminderDatabase.LOG_TAKEN_MS}, range, args, null, null, null)) {
                    while (c.moveToNext()) {
                        long at = c.isNull(3) ? ReminderDatabase.parseTakenAt(c.getString(2)) : c.getLong(3);
                        state(states, c.getInt(0), c.getString(1)).put("takenAt", at);
                    }
                }
                try (Cursor c = db.query(ReminderOccurrenceState.TABLE, new String[]{"reminder_id", "scheduled_at",
                        "reviewed_at", "skipped_at", "snoozed_until", "reset_at", "snoozed_at"},
                        range, args, null, null, null)) {
                    while (c.moveToNext()) {
                        JSONObject state = state(states, c.getInt(0), c.getString(1));
                        state.put("reviewed", state.getLong("takenAt") > 0 && c.getLong(2) > 0)
                                .put("skipped", c.getLong(3) > 0).put("snoozedUntil", c.getLong(4))
                                .put("resetAt", c.getLong(5)).put("snoozedAt", c.getLong(6));
                    }
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return new JSONObject().put("plans", plans).put("states", new JSONArray(states.values()))
                .put(CompanionLink.SIMULTANEOUS_REMINDERS, new Prefs(context).getSimultaneousReminders());
    }

    private static JSONObject state(Map<String, JSONObject> states, int id, String schedule) throws JSONException {
        String key = id + "|" + schedule;
        JSONObject value = states.get(key);
        if (value == null) {
            value = new JSONObject().put("id", id).put("scheduledAt", schedule).put("takenAt", 0L)
                    .put("reviewed", false).put("skipped", false).put("snoozedUntil", 0L)
                    .put("resetAt", 0L).put("snoozedAt", 0L);
            states.put(key, value);
        }
        return value;
    }

    public static void apply(Context context, JSONObject action) throws Exception {
        if (CompanionLink.pairId(context).isEmpty()) return;
        try (ReminderDatabase rb = new ReminderDatabase(context, CompanionLink.accountId(context))) {
            apply(rb, action);
            String stamp = action.getString("scheduledAt");
            String verb = action.getString("action");
            LinkedHashSet<Integer> effective = new LinkedHashSet<>();
            JSONArray ids = action.getJSONArray("ids");
            for (int i = 0; i < ids.length(); i++) {
                int id = ids.getInt(i);
                if (rb.getReminder(id) == null) continue;
                boolean resolved;
                switch (verb) {
                    case "take": resolved = rb.isReminderTaken(id, stamp); break;
                    case "review": resolved = ReminderOccurrenceState.isConfirmationAcknowledged(rb, id, stamp); break;
                    case "skip": resolved = ReminderOccurrenceState.isIgnored(rb, id, stamp); break;
                    case "snooze": resolved = ReminderOccurrenceState.getSnoozedUntil(rb, id, stamp)
                            == action.getLong("until"); break;
                    default: throw new JSONException("Invalid occurrence action");
                }
                if (resolved) effective.add(id);
            }
            // A retry after process death between the DB commit and alarm scheduling repairs the alarm too.
            AlarmReceiver.reconcileWatchAction(context, rb, new ArrayList<>(effective), stamp, verb);
        }
        // Also correct the watch's optimistic state when a phone action won the transaction.
        publish(context);
    }

    static List<Integer> apply(ReminderDatabase rb, JSONObject payload) throws JSONException {
        String action = payload.getString("action");
        String schedule = payload.getString("scheduledAt");
        long at = payload.getLong("at");
        long until = payload.optLong("until", 0L);
        if (at <= 0 || !schedule.equals(ReminderSchedule.format(ReminderSchedule.parseScheduledAt(schedule)))
                || ("snooze".equals(action) && until <= at)) {
            throw new JSONException("Invalid occurrence action time");
        }
        List<Integer> ids = new ArrayList<>();
        JSONArray raw = payload.getJSONArray("ids");
        for (int i = 0; i < raw.length(); i++) {
            int id = raw.getInt(i);
            if (id <= 0) throw new JSONException("Invalid plan ID");
            ids.add(id);
        }
        Map<Integer, ReminderDatabase.DoseItem> captured = new HashMap<>();
        JSONArray items = payload.optJSONArray("items");
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.getJSONObject(i);
                String title = item.getString("title").trim();
                double dose = item.getDouble("dose");
                if (title.isEmpty() || Double.isInfinite(dose) || Double.isNaN(dose) || dose <= 0) {
                    throw new JSONException("Invalid dose item");
                }
                captured.put(item.getInt("id"), new ReminderDatabase.DoseItem(title, dose));
            }
        }
        return rb.applyOccurrenceAction(ids, schedule, action, at, until, captured);
    }
}
