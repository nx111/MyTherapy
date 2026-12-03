package medichine.mediacationalert.mytherapy.wear;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import medichine.mediacationalert.mytherapy.companion.CompanionLink;
import medichine.mediacationalert.mytherapy.utils.ReminderSchedule;

final class WatchRuntime {
    static final String CHANGED = "medichine.mediacationalert.mytherapy.wear.DOSES_CHANGED";
    static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    static final ExecutorService REMINDERS = Executors.newSingleThreadExecutor();

    static void changed(Context c) { c.sendBroadcast(new Intent(CHANGED).setPackage(c.getPackageName())); }

    // No call into the transport while holding this lock. A transport callback can hold its own transaction.
    static void snapshot(Context c, JSONObject payload) throws JSONException {
        String pair = CompanionLink.pairId(c);
        long now = System.currentTimeMillis();
        synchronized (WatchStore.class) {
            WatchStore store = new WatchStore(c);
            DoseBook book = store.receive(pair, payload, now);
            if (store.closing(pair)) WatchAlarms.clear(c);
            else updateAlarms(c, pair, book, now, 0);
        }
        changed(c);
    }

    static void clear(Context c) {
        synchronized (WatchStore.class) {
            new WatchStore(c).clear();
            WatchAlarms.clear(c);
        }
        changed(c);
    }

    static void click(Context c, String expectedPair, String stamp, String verb, int minutes,
                      int[] displayed, long at) throws JSONException {
        if (displayed == null || expectedPair == null || !expectedPair.equals(CompanionLink.pairId(c))
                || expectedPair.isEmpty() || CompanionLink.isDraining(c)) return;
        Set<Integer> ids = new HashSet<>();
        for (int id : displayed) ids.add(id);
        synchronized (WatchStore.class) {
            WatchStore store = new WatchStore(c);
            if (store.closing(expectedPair)) return;
            DoseBook book = store.book(expectedPair, at);
            DoseBook.Group group = book.groups.get(stamp);
            if (group == null) return;
            JSONObject action = group.action(verb, at, minutes, ids);
            if (action == null) return;
            // Cover both sides of the journal commit: an existing earlier dose keeps its alarm,
            // and a newly created snooze or review can fire even if the process dies after the write.
            long followUp = action.getLong("until");
            if ("take".equals(verb) && group.today) {
                long review = ReminderSchedule.reviewDueAtMillis(group.doses.get(0).scheduled, at);
                if (review < book.nextDay) followUp = review;
            }
            if (followUp > at && (book.nextWake == 0 || followUp < book.nextWake)) {
                WatchAlarms.schedule(c, followUp);
            }
            WatchAlarms.retryHandoff(c, true);
            store.record(expectedPair, action);
        }
    }

    static int unsent(JSONArray edits) throws JSONException {
        int count = 0;
        for (int i = 0; i < edits.length(); i++) if (!edits.getJSONObject(i).optBoolean("sent")) count++;
        return count;
    }

    static void reconcile(Context c) throws JSONException {
        reconcile(c, 0);
    }

    static void reconcile(Context c, long trigger) throws JSONException {
        String pair = CompanionLink.pairId(c);
        if (trigger == 0) WatchAlarms.pairing(c, CompanionLink.pendingCode(c));
        WatchStore store = new WatchStore(c);
        JSONArray edits;
        boolean pending;
        synchronized (WatchStore.class) {
            if (trigger != 0) WatchAlarms.forgetSchedule();
            String owner = store.owner();
            if (!owner.isEmpty() && !owner.equals(pair)) {
                // A snapshot for another binding owns its timers. Its lifecycle handles cleanup.
                changed(c);
                return;
            }
            if (pair.isEmpty() || store.closing(pair)) {
                if (pair.isEmpty()) WatchAlarms.cancelTimers(c);
                else WatchAlarms.clear(c);
                changed(c);
                return;
            }
            edits = store.edits(pair);
            long now = System.currentTimeMillis();
            updateAlarms(c, pair, store.book(pair, edits, now), now, trigger);
            pending = trigger == 0 && unsent(edits) > 0;
            if (trigger == 0) WatchAlarms.retryHandoff(c, pending);
        }
        if (pending && !CompanionLink.isDraining(c)) {
            for (int i = 0; i < edits.length(); i++) {
                JSONObject entry = edits.getJSONObject(i);
                if (entry.optBoolean("sent")) continue;
                try {
                    if (!CompanionLink.sendIfPaired(c, pair, "action", entry.getJSONObject("payload"))) break;
                    synchronized (WatchStore.class) { store.handedOff(pair, entry.getString("token")); }
                } catch (RuntimeException e) {
                    Log.w("WatchSync", "Queued action will be retried", e);
                    break;
                }
            }
            synchronized (WatchStore.class) {
                if (pair.equals(store.owner()) && unsent(store.edits(pair)) == 0) WatchAlarms.retryHandoff(c, false);
            }
        }
        changed(c);
    }

    private static void updateAlarms(Context c, String pair, DoseBook book, long now, long trigger) {
        WatchAlarms.schedule(c, book.nextWake);
        WatchAlarms.cleanupAt(c, book.cleanupAt);
        WatchAlarms.display(c, pair, book, now, trigger);
    }

    static void wake(Context c) {
        Context app = c.getApplicationContext();
        WORK.execute(() -> {
            try { reconcile(app); }
            catch (Exception e) { Log.e("WatchSync", "Could not restore watch reminders", e); }
        });
    }
}
