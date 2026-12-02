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

final class WatchRuntime {
    static final String CHANGED = "medichine.mediacationalert.mytherapy.wear.DOSES_CHANGED";
    static final ExecutorService WORK = Executors.newSingleThreadExecutor();

    static void changed(Context c) { c.sendBroadcast(new Intent(CHANGED).setPackage(c.getPackageName())); }

    // No call into the transport while holding this lock. A transport callback can hold its own transaction.
    static void snapshot(Context c, JSONObject payload) throws JSONException {
        String pair = CompanionLink.pairId(c);
        long now = System.currentTimeMillis();
        synchronized (WatchStore.class) {
            WatchStore store = new WatchStore(c);
            store.receive(pair, payload, now);
            updateAlarms(c, store, pair, now);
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
            DoseBook.Group group = store.book(expectedPair, at).groups.get(stamp);
            if (group == null) return;
            JSONObject action = group.action(verb, at, minutes, ids);
            if (action == null) return;
            // Arm recovery first so death immediately following the journal commit cannot strand the edit.
            WatchAlarms.schedule(c, System.currentTimeMillis() + DoseBook.MINUTE);
            store.record(expectedPair, action);
        }
    }

    static int unsent(JSONArray edits) throws JSONException {
        int count = 0;
        for (int i = 0; i < edits.length(); i++) if (!edits.getJSONObject(i).optBoolean("sent")) count++;
        return count;
    }

    static void reconcile(Context c) throws JSONException {
        String pair = CompanionLink.pairId(c);
        WatchAlarms.pairing(c, CompanionLink.pendingCode(c));
        if (pair.isEmpty()) {
            WatchAlarms.schedule(c, 0);
            changed(c);
            return;
        }
        WatchStore store = new WatchStore(c);
        JSONArray edits;
        synchronized (WatchStore.class) { edits = store.edits(pair); }
        if (!CompanionLink.isDraining(c)) {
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
        }
        if (!pair.equals(CompanionLink.pairId(c))) return;
        synchronized (WatchStore.class) { updateAlarms(c, store, pair, System.currentTimeMillis()); }
        changed(c);
    }

    private static void updateAlarms(Context c, WatchStore store, String pair, long now) throws JSONException {
        if (store.closing(pair)) {
            WatchAlarms.clear(c);
            return;
        }
        DoseBook book = store.book(pair, now);
        long next = store.received(pair) == 0 ? 0 : book.nextWake;
        if (unsent(store.edits(pair)) > 0) next = Math.min(book.nextWake, now + DoseBook.MINUTE);
        WatchAlarms.schedule(c, next);
        WatchAlarms.display(c, pair, book);
    }

    static void wake(Context c) {
        Context app = c.getApplicationContext();
        WORK.execute(() -> {
            try { reconcile(app); }
            catch (Exception e) { Log.e("WatchSync", "Could not restore watch reminders", e); }
        });
    }
}
