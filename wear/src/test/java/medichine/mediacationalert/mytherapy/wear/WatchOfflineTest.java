package medichine.mediacationalert.mytherapy.wear;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlarmManager;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30)
public class WatchOfflineTest {
    private static final String STAMP = "2/12/2026 8:00";
    private TimeZone previous;
    private long eight;
    private Context app;
    private WatchStore store;

    @Before public void setUp() throws Exception {
        previous = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
        eight = LocalDateTime.parse("2026-12-02T08:00").atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        app = RuntimeEnvironment.getApplication();
        store = new WatchStore(app);
        store.clear();
        store.receive("watch", snapshot(), eight);
    }
    @After public void tearDown() { TimeZone.setDefault(previous); }

    private JSONObject snapshot(JSONObject... rows) throws Exception {
        JSONArray plans = new JSONArray();
        for (int id : new int[]{1, 2}) {
            plans.put(new JSONObject().put("id", id).put("title", "药" + id).put("dose", id * 0.5)
                    .put("date", "1/12/2026").put("end", "NO_END_DATE").put("times", "8:00,12:00")
                    .put("repeat", "true").put("repeatType", "Day").put("active", "true"));
        }
        return new JSONObject().put("plans", plans).put("states", new JSONArray(Arrays.asList(rows)));
    }
    private JSONObject row(int id) throws Exception {
        return new JSONObject().put("id", id).put("scheduledAt", STAMP);
    }
    private DoseBook.Group group(long now) throws Exception { return store.book("watch", now).groups.get(STAMP); }
    private JSONObject click(String verb, long at, int minutes, Integer... ids) throws Exception {
        JSONObject action = group(at).action(verb, at, minutes, new HashSet<>(Arrays.asList(ids)));
        store.record("watch", action);
        return action;
    }
    private void sent(int index) throws Exception {
        store.handedOff("watch", store.edits("watch").getJSONObject(index).getString("token"));
    }

    private JSONObject onePlan(String date, String times) throws Exception {
        JSONObject plan = snapshot().getJSONArray("plans").getJSONObject(0);
        plan.put("date", date).put("times", times).put("repeat", "false");
        return new JSONObject().put("plans", new JSONArray().put(plan)).put("states", new JSONArray());
    }

    private WatchStore restartFromDisk() throws Exception {
        // A new preferences name has no in-process SharedPreferences cache. Only committed XML survives.
        File dir = new File(app.getApplicationInfo().dataDir, "shared_prefs");
        String fresh = "restarted_" + java.util.UUID.randomUUID();
        Files.copy(new File(dir, "watch_doses.xml").toPath(), new File(dir, fresh + ".xml").toPath());
        return new WatchStore(new ContextWrapper(app) {
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return app.getSharedPreferences(fresh, mode);
            }
        });
    }

    @Test public void offlineGroupSurvivesStoreRecreationAndStalePartialSnapshots() throws Exception {
        JSONObject take = click("take", eight - 1000, 0, 1, 2);
        store = restartFromDisk();
        assertEquals(1, WatchRuntime.unsent(store.edits("watch")));
        assertEquals(take.toString(), store.edits("watch").getJSONObject(0).getJSONObject("payload").toString());
        assertEquals(0.5, take.getJSONArray("items").getJSONObject(0).getDouble("dose"), 0);
        assertEquals(eight, store.book("watch", eight - 500).nextWake);
        sent(0);
        store.receive("watch", snapshot(row(1).put("skipped", true)), eight);
        assertEquals(DoseBook.Phase.REVIEW_DUE, group(eight).doses.get(0).phase);
        click("review", eight, 0, 1, 2);
        sent(1);
        store.receive("watch", snapshot(row(1).put("takenAt", eight - 1000).put("reviewed", true)), eight);
        assertEquals(2, store.edits("watch").length());
        assertEquals(DoseBook.Phase.REVIEWED, group(eight).doses.get(1).phase);
        store.receive("watch", snapshot(row(1).put("takenAt", eight - 1000).put("reviewed", true),
                row(2).put("takenAt", eight - 1000).put("reviewed", true)), eight);
        assertEquals(0, store.edits("watch").length());
    }

    @Test public void lateTakeRechecksTwentyMinutesLaterButNeverOnNextDay() throws Exception {
        long at = eight + 5 * DoseBook.MINUTE;
        click("take", at, 0, 1, 2);
        long review = at + 20 * DoseBook.MINUTE;
        assertEquals(review, new WatchStore(app).book("watch", at).nextWake);
        assertEquals(DoseBook.Phase.TAKEN, group(review - 1).doses.get(0).phase);
        assertEquals(DoseBook.Phase.REVIEW_DUE, group(review).doses.get(0).phase);
        assertNull(group(eight + 24 * 60 * DoseBook.MINUTE));
    }

    @Test public void snoozesUseClickedDurationAndTakenSnapshotWinsOverLocalSkip() throws Exception {
        for (int minutes : new int[]{10,20,30,60}) {
            store.clear();
            store.receive("watch", snapshot(), eight);
            long until = eight + minutes * DoseBook.MINUTE;
            assertEquals(until, click("snooze", eight, minutes, 1, 2).getLong("until"));
            assertEquals(until, new WatchStore(app).book("watch", eight).nextWake);
            assertEquals(DoseBook.Phase.SNOOZED, group(until - 1).doses.get(0).phase);
            assertEquals(DoseBook.Phase.DUE, group(until).doses.get(1).phase);
        }
        sent(0);
        click("skip", eight + 60 * DoseBook.MINUTE, 0, 1);
        sent(1);
        store.receive("watch", snapshot(row(1).put("takenAt", eight)), eight + 60 * DoseBook.MINUTE);
        assertEquals(DoseBook.Phase.REVIEW_DUE, group(eight + 60 * DoseBook.MINUTE).doses.get(0).phase);
    }

    @Test public void changedBindingCannotReadOrResendOldActions() throws Exception {
        click("take", eight, 0, 1);
        assertEquals(0, store.received("new"));
        assertTrue(store.book("new", eight).groups.isEmpty());
        assertEquals(0, store.edits("new").length());
        store.receive("new", snapshot(), eight);
        store.handedOff("watch", "old-click");
        assertEquals(0, store.edits("new").length());
        assertNull(group(eight));
        store.clear();
        assertTrue(new WatchStore(app).book("new", eight).groups.isEmpty());
    }

    @Test public void takingTheRemainingGroupDoesNotChargeAnAlreadySkippedDose() throws Exception {
        store.receive("watch", snapshot(row(1).put("skipped", true)), eight);
        JSONObject take = click("take", eight, 0, 1, 2);
        assertEquals(1, take.getJSONArray("ids").length());
        assertEquals(2, take.getJSONArray("ids").getInt(0));
        assertEquals(DoseBook.Phase.SKIPPED, group(eight).doses.get(0).phase);
    }

    @Test public void newerPhoneResetAndShorterSnoozeOverrideOnlyTheirOwnOccurrence() throws Exception {
        click("snooze", eight, 60, 1);
        click("take", eight, 0, 2);
        sent(0);
        sent(1);
        store.receive("watch", snapshot(row(1).put("snoozedAt", eight + 1)
                .put("snoozedUntil", eight + 10 * DoseBook.MINUTE), row(2).put("takenAt", eight + 1)), eight + 2);
        assertEquals(eight + 10 * DoseBook.MINUTE, group(eight + 2).doses.get(0).trigger);
        assertEquals(eight, group(eight + 2).doses.get(1).state.getLong("takenAt"));
        assertEquals(1, store.edits("watch").length());
        store.receive("watch", snapshot(row(2).put("resetAt", eight + 3)), eight + 4);
        assertEquals(DoseBook.Phase.DUE, group(eight + 4).doses.get(1).phase);
        assertEquals(0, store.edits("watch").length());
    }

    @Test public void timezoneChangeKeepsPhoneWallKeyAndMovesAlarm() throws Exception {
        long original = group(eight).doses.get(0).scheduled;
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"));
        assertEquals(original - 60 * DoseBook.MINUTE, group(eight).doses.get(0).scheduled);
    }

    @Test public void emptyInactiveAndFinishedCoursesLeaveNoTimer() throws Exception {
        JSONObject empty = new JSONObject().put("plans", new JSONArray()).put("states", new JSONArray());
        assertEquals(0, store.receive("watch", empty, eight).nextWake);
        JSONObject plan = onePlan("2/12/2026", "8:00");
        plan.getJSONArray("plans").getJSONObject(0).put("active", "false");
        assertEquals(0, store.receive("watch", plan, eight - 1).nextWake);
        assertEquals(0, store.receive("watch", onePlan("1/12/2026", "8:00"), eight).nextWake);
        DoseBook due = store.receive("watch", onePlan("2/12/2026", "8:00"), eight);
        assertEquals(0, due.nextWake);
        assertEquals(eight + 16 * 60 * DoseBook.MINUTE, due.cleanupAt);
        click("skip", eight, 0, 1);
        assertEquals(0, store.book("watch", eight).cleanupAt);
    }

    @Test public void sparseAndDistantCoursesArmTheirActualDoseOutsideTheList() throws Exception {
        JSONObject monthly = onePlan("1/12/2026", "9:00,8:00");
        monthly.getJSONArray("plans").getJSONObject(0).put("repeat", "true").put("repeatType", "Month");
        DoseBook book = store.receive("watch", monthly, eight);
        assertTrue(book.groups.isEmpty());
        assertEquals(eight + 30L * 24 * 60 * DoseBook.MINUTE, book.nextWake);
        JSONObject future = onePlan("2/12/2028", "8:00");
        book = store.receive("watch", future, eight);
        assertEquals(eight + 731L * 24 * 60 * DoseBook.MINUTE, book.nextWake);
        assertEquals(book.nextWake, restartFromDisk().book("watch", eight).nextWake);
        DoseBook midnight = store.receive("watch", onePlan("3/12/2026", "0:00"), eight);
        assertEquals(midnight.nextDay, midnight.nextWake);
    }

    @Test public void overnightSnoozeSurvivesRolloverAndAStalePhoneSnapshot() throws Exception {
        String stamp = "2/12/2026 23:55";
        long at = eight + (15 * 60 + 55) * DoseBook.MINUTE;
        long until = at + 20 * DoseBook.MINUTE;
        JSONObject plan = onePlan("2/12/2026", "23:55");
        DoseBook book = store.receive("watch", plan, at);
        store.record("watch", book.groups.get(stamp).action("snooze", at, 20, Collections.singleton(1)));
        assertEquals(until, store.book("watch", at).nextWake);
        sent(0);
        book = store.receive("watch", plan, until - 1);
        assertEquals(DoseBook.Phase.SNOOZED, book.groups.get(stamp).doses.get(0).phase);
        assertEquals(until, book.nextWake);
        DoseBook.Group due = restartFromDisk().book("watch", until).groups.get(stamp);
        assertEquals(DoseBook.Phase.DUE, due.doses.get(0).phase);
        assertNotNull(due.action("take", until, 0, Collections.singleton(1)));
    }

    @Test @Config(sdk = 31) public void exactReminderHasAnIndependentBackupAndHousekeepingCannotMoveIt() {
        AlarmManager manager = app.getSystemService(AlarmManager.class);
        ShadowAlarmManager alarms = shadowOf(manager);
        ShadowAlarmManager.setCanScheduleExactAlarms(true);
        WatchAlarms.schedule(app, eight);
        assertEquals(eight, manager.getNextAlarmClock().getTriggerTime());
        assertEquals(2, alarms.getScheduledAlarms().size());
        assertTrue(alarms.getScheduledAlarms().stream().anyMatch(a -> a.getAlarmClockInfo() == null
                && a.getType() == AlarmManager.RTC_WAKEUP && a.isAllowWhileIdle() && a.getTriggerAtMs() > eight));
        WatchAlarms.retryHandoff(app, true);
        WatchAlarms.cleanupAt(app, eight + DoseBook.MINUTE);
        assertEquals(eight, manager.getNextAlarmClock().getTriggerTime());
        assertEquals(2, alarms.getScheduledAlarms().stream().filter(a -> a.getType() == AlarmManager.RTC
                || a.getType() == AlarmManager.ELAPSED_REALTIME).count());
        WatchAlarms.clear(app);
        ShadowAlarmManager.setCanScheduleExactAlarms(false);
        WatchAlarms.schedule(app, eight);
        assertNull(manager.getNextAlarmClock());
        assertEquals(1, alarms.getScheduledAlarms().size());
        assertTrue(alarms.peekNextScheduledAlarm().isAllowWhileIdle());
        assertEquals(eight, alarms.peekNextScheduledAlarm().getTriggerAtMs());
        ShadowAlarmManager.setCanScheduleExactAlarms(true);
        WatchAlarms.schedule(app, eight);
        assertEquals(eight, manager.getNextAlarmClock().getTriggerTime());
    }

    @Test @Config(sdk = 31, shadows = WatchLinkServiceTest.Link.class,
            instrumentedPackages = {"medichine.mediacationalert.mytherapy.companion", "medichine.mediacationalert.mytherapy.wear"})
    public void restoredTimersDeliverAdjacentDosesAndSurviveLosingExactAccess() throws Exception {
        assertTrue(SystemClock.setCurrentTimeMillis(eight - DoseBook.MINUTE));
        ShadowAlarmManager.setCanScheduleExactAlarms(true);
        WatchRuntime.snapshot(app, onePlan("2/12/2026", "8:00,8:02,8:04"));
        AlarmManager manager = app.getSystemService(AlarmManager.class);
        ShadowAlarmManager alarms = shadowOf(manager);
        NotificationManager notifications = app.getSystemService(NotificationManager.class);
        assertNotNull("The snapshot must arm the first dose", manager.getNextAlarmClock());
        for (ShadowAlarmManager.ScheduledAlarm alarm : alarms.getScheduledAlarms()) manager.cancel(alarm.operation);
        app.sendBroadcast(new Intent(app, WatchReceiver.class).setAction(Intent.ACTION_TIME_CHANGED));
        finishBroadcast();

        for (int i = 0; i < 2; i++) {
            long at = eight + i * 2 * DoseBook.MINUTE;
            assertEquals(at, manager.getNextAlarmClock().getTriggerTime());
            SystemClock.setCurrentTimeMillis(at);
            alarms.fireAlarm(alarms.peekNextScheduledAlarm());
            finishBroadcast();
            assertEquals(i + 1, notifications.getActiveNotifications().length);
        }
        // Revocation removes exact alarms without sending the app a permission-change broadcast.
        ShadowAlarmManager.setCanScheduleExactAlarms(false);
        manager.cancel(alarms.peekNextScheduledAlarm().operation);
        ShadowAlarmManager.ScheduledAlarm backup = alarms.peekNextScheduledAlarm();
        assertTrue(backup.isAllowWhileIdle());
        SystemClock.setCurrentTimeMillis(backup.getTriggerAtMs());
        alarms.fireAlarm(backup);
        finishBroadcast();
        assertEquals(3, notifications.getActiveNotifications().length);
        assertNull(manager.getNextAlarmClock());
        assertEquals(AlarmManager.RTC, alarms.peekNextScheduledAlarm().getType());
    }

    private void finishBroadcast() throws Exception {
        shadowOf(Looper.getMainLooper()).idle();
        WatchRuntime.WORK.submit(() -> {}).get(10, TimeUnit.SECONDS);
    }

    @Test public void groupedNotificationActionsAndRestoredAlarmReflectPersistedState() throws Exception {
        assertEquals("NO_BRIDGING", app.getPackageManager()
                .getApplicationInfo(app.getPackageName(), PackageManager.GET_META_DATA).metaData
                .getString("com.google.android.wearable.notificationBridgeMode"));
        WatchAlarms.display(app, "watch", store.book("watch", eight));
        NotificationManager manager = app.getSystemService(NotificationManager.class);
        assertEquals(1, manager.getActiveNotifications().length);
        Notification notification = manager.getActiveNotifications()[0].getNotification();
        assertEquals(3, notification.actions.length);
        assertTrue(notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString().contains("药2"));
        click("take", eight, 0, 1, 2);
        DoseBook restored = new WatchStore(app).book("watch", eight);
        WatchAlarms.display(app, "watch", restored);
        assertEquals(0, manager.getActiveNotifications().length);
        WatchAlarms.schedule(app, restored.nextWake);
        AlarmManager alarms = app.getSystemService(AlarmManager.class);
        assertEquals(eight + 20 * DoseBook.MINUTE, shadowOf(alarms).getNextScheduledAlarm().triggerAtTime);
        WatchAlarms.clear(app);
        assertTrue(shadowOf(alarms).getScheduledAlarms().isEmpty());
    }
}
