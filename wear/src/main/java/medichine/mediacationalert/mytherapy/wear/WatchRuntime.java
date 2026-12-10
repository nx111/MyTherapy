package medichine.mediacationalert.mytherapy.wear;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import medichine.mediacationalert.mytherapy.companion.CompanionLink;
import medichine.mediacationalert.mytherapy.utils.ReminderSchedule;

final class WatchRuntime {
    static final String CHANGED = "medichine.mediacationalert.mytherapy.wear.DOSES_CHANGED";
    static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    static final ExecutorService REMINDERS = Executors.newSingleThreadExecutor();
    static final ExecutorService PULLS = Executors.newSingleThreadExecutor();
    static final long REFRESH_WAIT_MILLIS = 3_000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    // Guarded by WatchStore.class with the snapshot and the reminder state it protects.
    private static RefreshWindow refresh;

    private static final class RefreshWindow {
        final String pair;
        final PowerManager.WakeLock awake;
        final Runnable timeout;
        final List<Runnable> broadcasts = new ArrayList<>();
        long trigger, requestedSequence = -1, receivedSequence;
        boolean checkingPhone;
        Boolean phoneReachable;

        RefreshWindow(Context app, String pair, long trigger) {
            this.pair = pair;
            this.trigger = trigger;
            awake = app.getSystemService(PowerManager.class)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MyTherapy:reminderSync");
            awake.acquire(REFRESH_WAIT_MILLIS + 1_000);
            timeout = () -> REMINDERS.execute(() -> {
                synchronized (WatchStore.class) { completeRefresh(app, this); }
            });
        }

        boolean answered() { return requestedSequence > 0 && receivedSequence >= requestedSequence; }
        boolean ready() { return answered() || (requestedSequence == 0 && (!checkingPhone || phoneReachable != null)); }
    }

    static void changed(Context c) { c.sendBroadcast(new Intent(CHANGED).setPackage(c.getPackageName())); }

    // No call into the transport while holding this lock. A transport callback can hold its own transaction.
    static void snapshot(Context c, JSONObject payload) throws JSONException {
        String pair = CompanionLink.pairId(c);
        long now = System.currentTimeMillis();
        synchronized (WatchStore.class) {
            WatchStore store = new WatchStore(c);
            DoseBook book = store.receive(pair, payload, now);
            if (store.closing(pair)) WatchAlarms.clear(c);
            else if (refreshing(pair)) {
                refresh.phoneReachable = true;
                refresh.receivedSequence = Math.max(refresh.receivedSequence,
                        payload.optLong(CompanionLink.SNAPSHOT_PULL_SEQUENCE));
                if (refresh.ready()) completeRefresh(c, refresh);
            } else if (!book.simultaneous) {
                // This snapshot just arrived from the bound phone.
                updateAlarms(c, pair, book, now, 0, false);
            } else reconcileAlerts(c, pair, book, now);
        }
        changed(c);
    }

    static void clear(Context c) {
        synchronized (WatchStore.class) {
            cancelRefresh();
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

    static void alarm(Context app, long trigger, Runnable finished) {
        boolean waiting = false;
        try {
            synchronized (WatchStore.class) {
                WatchAlarms.forgetSchedule();
                WatchStore store = new WatchStore(app);
                String pair = store.owner();
                if (pair.isEmpty() || store.closing(pair)) return;
                long now = System.currentTimeMillis();
                DoseBook book = store.book(pair, now);
                long due = WatchAlarms.unalertedTrigger(app, pair, book, now, trigger, false);
                PowerManager power = app.getSystemService(PowerManager.class);
                if (due != 0 && book.simultaneous && (!power.isInteractive() || power.isDeviceIdleMode())) {
                    updateAlarms(app, pair, book, now, trigger, true);
                    changed(app);
                } else if (due != 0) {
                    startRefresh(app, pair, trigger, finished, !book.simultaneous);
                    waiting = true;
                } else if (!refreshing(pair)) updateAlarms(app, pair, book, now, trigger, book.simultaneous);
            }
        } catch (Exception e) {
            Log.e("WatchAlarm", "Could not read the scheduled reminder", e);
        } finally { if (!waiting) finished.run(); }
    }

    static void refresh(Context c, String pair) {
        synchronized (WatchStore.class) {
            WatchStore store = new WatchStore(c);
            if (!pair.isEmpty() && !store.closing(pair)) {
                boolean simultaneous = true;
                try {
                    simultaneous = store.snapshot(pair).optBoolean(CompanionLink.SIMULTANEOUS_REMINDERS, true);
                } catch (JSONException e) { Log.w("WatchSync", "Replacing unreadable cached plan", e); }
                startRefresh(c.getApplicationContext(), pair, 0, null, !simultaneous);
            }
        }
        wake(c);
    }

    private static boolean refreshing(String pair) { return refresh != null && refresh.pair.equals(pair); }

    private static void startRefresh(Context app, String pair, long trigger, Runnable finished, boolean checkPhone) {
        boolean newWindow = !refreshing(pair);
        if (newWindow) {
            cancelRefresh();
            RefreshWindow window = new RefreshWindow(app, pair, trigger);
            refresh = window;
            MAIN.postDelayed(window.timeout, REFRESH_WAIT_MILLIS);
        } else if (refresh.trigger == 0) refresh.trigger = trigger;
        if (checkPhone && !refresh.checkingPhone) {
            RefreshWindow window = refresh;
            window.checkingPhone = true;
            PULLS.execute(() -> {
                try {
                    CompanionLink.checkPhoneReachable(app, pair, REMINDERS, reachable -> {
                        synchronized (WatchStore.class) {
                            if (refresh != window) return;
                            window.phoneReachable = reachable;
                            if (window.ready()) completeRefresh(app, window);
                        }
                    });
                } catch (RuntimeException e) { Log.w("WatchSync", "Could not check phone connection", e); }
            });
        }
        if (newWindow) {
            RefreshWindow window = refresh;
            PULLS.execute(() -> requestSnapshot(app, window));
        }
        if (finished != null) refresh.broadcasts.add(finished);
    }

    private static void requestSnapshot(Context app, RefreshWindow window) {
        synchronized (WatchStore.class) { if (refresh != window) return; }
        long sequence;
        try { sequence = CompanionLink.requestSnapshot(app, window.pair); }
        catch (RuntimeException e) {
            Log.w("WatchSync", "Could not request a reminder snapshot", e);
            sequence = 0;
        }
        long sent = sequence;
        REMINDERS.execute(() -> {
            synchronized (WatchStore.class) {
                if (refresh != window) return;
                window.requestedSequence = sent;
                if (window.ready()) completeRefresh(app, window);
            }
        });
    }

    private static void completeRefresh(Context c, RefreshWindow window) {
        if (refresh != window) return;
        try {
            WatchStore store = new WatchStore(c);
            if (!window.pair.equals(store.owner()) || store.closing(window.pair)) return;
            long now = System.currentTimeMillis();
            DoseBook book = store.book(window.pair, now);
            long trigger = window.trigger != 0 ? window.trigger
                    : WatchAlarms.unalertedTrigger(c, window.pair, book, now, 0, true);
            boolean phoneReached = window.answered() || Boolean.TRUE.equals(window.phoneReachable);
            updateAlarms(c, window.pair, book, now, trigger, book.simultaneous || !phoneReached);
            changed(c);
        } catch (Exception e) {
            Log.e("WatchAlarm", "Could not deliver the saved reminder", e);
        } finally { cancelRefresh(); }
    }

    static void cancelRefresh() {
        RefreshWindow window = refresh;
        if (window == null) return;
        refresh = null;
        MAIN.removeCallbacks(window.timeout);
        if (window.awake.isHeld()) window.awake.release();
        for (Runnable finished : window.broadcasts) finished.run();
    }

    static void reconcile(Context c) throws JSONException {
        reconcile(c, true);
    }

    private static void reconcile(Context c, boolean includeAlerts) throws JSONException {
        String pair = CompanionLink.pairId(c);
        WatchAlarms.pairing(c, CompanionLink.pendingCode(c));
        WatchStore store = new WatchStore(c);
        JSONArray edits;
        boolean pending;
        synchronized (WatchStore.class) {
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
            if (includeAlerts && !refreshing(pair)) {
                long now = System.currentTimeMillis();
                reconcileAlerts(c, pair, store.book(pair, edits, now), now);
            }
            pending = unsent(edits) > 0;
            WatchAlarms.retryHandoff(c, pending);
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

    private static void reconcileAlerts(Context c, String pair, DoseBook book, long now) {
        long due = WatchAlarms.unalertedTrigger(c, pair, book, now, 0, false);
        if (due != 0) startRefresh(c.getApplicationContext(), pair, due, null, !book.simultaneous);
        else updateAlarms(c, pair, book, now, 0, book.simultaneous);
    }

    private static void updateAlarms(Context c, String pair, DoseBook book, long now, long trigger, boolean allowRinging) {
        WatchAlarms.schedule(c, book.nextWake);
        WatchAlarms.cleanupAt(c, book.cleanupAt);
        WatchAlarms.display(c, pair, book, now, trigger, allowRinging);
    }

    static void wake(Context c) {
        restore(c, null, null);
    }

    static void restoreAfterPlayback(Context c) {
        PowerManager.WakeLock awake = c.getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MyTherapy:pendingReminder");
        awake.setReferenceCounted(false);
        awake.acquire(5_000);
        restore(c, null, () -> { if (awake.isHeld()) awake.release(); });
    }

    static void restore(Context c, String systemAction, Runnable finished) {
        Context app = c.getApplicationContext();
        REMINDERS.execute(() -> {
            try {
                synchronized (WatchStore.class) {
                    if (systemAction != null) WatchAlarms.forgetSchedule();
                    if (Intent.ACTION_BOOT_COMPLETED.equals(systemAction) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(systemAction)) {
                        WatchAlarms.forgetDisplayed(app);
                    }
                    WatchStore store = new WatchStore(app);
                    String pair = store.owner();
                    if (!pair.isEmpty() && !store.closing(pair)) {
                        long now = System.currentTimeMillis();
                        JSONArray edits = store.edits(pair);
                        DoseBook book = store.book(pair, edits, now);
                        if (systemAction != null && book.simultaneous) updateAlarms(app, pair, book, now, 0, true);
                        else if (refreshing(pair)) WatchAlarms.schedule(app, book.nextWake);
                        else reconcileAlerts(app, pair, book, now);
                        if (unsent(edits) > 0) WatchAlarms.retryHandoff(app, true);
                    }
                }
            } catch (Exception e) { Log.e("WatchAlarm", "Could not restore local reminders", e); }
            finally {
                WORK.execute(() -> {
                    try { reconcile(app, false); }
                    catch (Exception e) { Log.e("WatchSync", "Could not reconcile watch sync", e); }
                });
                if (finished != null) finished.run();
            }
        });
    }
}
