package medichine.mediacationalert.mytherapy.wear;

import android.Manifest;
import android.app.AlarmManager;
import android.app.Application;
import android.app.ForegroundServiceStartNotAllowedException;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.RingtoneManager;
import android.media.ToneGenerator;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationAttributes;
import android.os.Vibrator;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlarmManager;
import org.robolectric.shadows.ShadowPowerManager;
import org.robolectric.shadows.ShadowToneGenerator;
import org.robolectric.shadows.ShadowVibrator;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import medichine.mediacationalert.mytherapy.companion.CompanionLink;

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
        manager.cancel(alarms.peekNextScheduledAlarm().operation);
        assertNull(manager.getNextAlarmClock());
        WatchAlarms.schedule(app, eight);
        assertEquals(eight, manager.getNextAlarmClock().getTriggerTime());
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

    @Test @Config(sdk = 35, shadows = WatchLinkServiceTest.Link.class,
            instrumentedPackages = {"medichine.mediacationalert.mytherapy.companion", "medichine.mediacationalert.mytherapy.wear"})
    public void restoredTimersDeliverAdjacentDosesAndSurviveLosingExactAccess() throws Exception {
        Application application = (Application) app;
        shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS);
        assertEquals(PackageManager.PERMISSION_GRANTED, app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS));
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
            // An alarm wake must reach the watch even while the sync worker is occupied.
            CountDownLatch releaseSync = new CountDownLatch(1);
            WatchRuntime.WORK.submit(() -> releaseSync.await(10, TimeUnit.SECONDS));
            try {
                alarms.fireAlarm(alarms.peekNextScheduledAlarm());
                finishReminder();
                assertEquals(i + 1, notifications.getActiveNotifications().length);
                assertAlarm(notifications, "8:0" + (i * 2));
            } finally { releaseSync.countDown(); }
            WatchRuntime.reconcile(app);
            assertNull(shadowOf(application).getNextStartedService());
            assertEquals(i + 1, notifications.getActiveNotifications().length);
        }
        // Revocation removes exact alarms without sending the app a permission-change broadcast.
        ShadowAlarmManager.setCanScheduleExactAlarms(false);
        manager.cancel(alarms.peekNextScheduledAlarm().operation);
        ShadowAlarmManager.ScheduledAlarm backup = alarms.peekNextScheduledAlarm();
        assertTrue(backup.isAllowWhileIdle());
        SystemClock.setCurrentTimeMillis(backup.getTriggerAtMs() + 10 * DoseBook.MINUTE);
        alarms.fireAlarm(backup);
        finishReminder();
        assertEquals(3, notifications.getActiveNotifications().length);
        assertAlarm(notifications, "8:04");
        assertNull(manager.getNextAlarmClock());
        assertEquals(AlarmManager.RTC, alarms.peekNextScheduledAlarm().getType());
    }

    private void finishBroadcast() throws Exception {
        shadowOf(Looper.getMainLooper()).idle();
        WatchRuntime.REMINDERS.submit(() -> {}).get(10, TimeUnit.SECONDS);
        WatchRuntime.WORK.submit(() -> {}).get(10, TimeUnit.SECONDS);
    }

    @Test @Config(sdk = 31, shadows = WatchLinkServiceTest.Link.class,
            instrumentedPackages = {"medichine.mediacationalert.mytherapy.companion", "medichine.mediacationalert.mytherapy.wear"})
    public void sleepingWatchRestoresAndRingsWithoutPhoneWorker() throws Exception {
        SystemClock.setCurrentTimeMillis(eight - DoseBook.MINUTE);
        ShadowAlarmManager.setCanScheduleExactAlarms(true);
        WatchRuntime.snapshot(app, onePlan("2/12/2026", "8:00,8:05"));
        AlarmManager manager = app.getSystemService(AlarmManager.class);
        for (ShadowAlarmManager.ScheduledAlarm alarm : shadowOf(manager).getScheduledAlarms()) manager.cancel(alarm.operation);
        CountDownLatch release = new CountDownLatch(1);
        WatchRuntime.WORK.submit(() -> release.await(10, TimeUnit.SECONDS));
        try {
            app.sendBroadcast(new Intent(app, WatchReceiver.class).setAction(Intent.ACTION_BOOT_COMPLETED));
            shadowOf(Looper.getMainLooper()).idle();
            WatchRuntime.REMINDERS.submit(() -> {}).get(10, TimeUnit.SECONDS);
            assertEquals(eight, manager.getNextAlarmClock().getTriggerTime());
            int pulls = WatchLinkServiceTest.Link.pulls;
            shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(false);
            shadowOf(app.getSystemService(PowerManager.class)).setIsDeviceIdleMode(true);
            SystemClock.setCurrentTimeMillis(eight);
            shadowOf(manager).fireAlarm(shadowOf(manager).peekNextScheduledAlarm());
            finishReminder();
            assertAlarm(app.getSystemService(NotificationManager.class), "8:00");
            assertEquals(pulls, WatchLinkServiceTest.Link.pulls);
            assertEquals(eight + 5 * DoseBook.MINUTE, manager.getNextAlarmClock().getTriggerTime());
        } finally {
            release.countDown();
            WatchRuntime.WORK.submit(() -> {}).get(10, TimeUnit.SECONDS);
        }
    }

    private void finishReminder() throws Exception {
        shadowOf(Looper.getMainLooper()).idle();
        WatchRuntime.REMINDERS.submit(() -> {}).get(10, TimeUnit.SECONDS);
        WatchRuntime.PULLS.submit(() -> {}).get(10, TimeUnit.SECONDS);
        WatchRuntime.REMINDERS.submit(() -> {}).get(10, TimeUnit.SECONDS);
    }

    @Test @Config(sdk = 31, shadows = WatchLinkServiceTest.Link.class,
            instrumentedPackages = {"medichine.mediacationalert.mytherapy.companion", "medichine.mediacationalert.mytherapy.wear"})
    public void simultaneousSettingControlsConnectedAlertsAndKeepsTheOfflineAlarm() throws Exception {
        SystemClock.setCurrentTimeMillis(eight - DoseBook.MINUTE);
        shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(false);
        JSONObject plan = onePlan("2/12/2026", "8:00,8:02,8:04");
        plan.put(CompanionLink.SIMULTANEOUS_REMINDERS, false);
        WatchRuntime.snapshot(app, plan);
        assertFalse(new WatchStore(app).book("paired", eight).simultaneous);
        NotificationManager notifications = app.getSystemService(NotificationManager.class);
        try {
            WatchLinkServiceTest.Link.phoneReachable = true;
            SystemClock.setCurrentTimeMillis(eight);
            WatchRuntime.alarm(app, eight, () -> {});
            finishReminder();
            Notification quiet = notifications.getActiveNotifications()[0].getNotification();
            assertNull(quiet.fullScreenIntent);
            assertEquals(Notification.GROUP_ALERT_SUMMARY, quiet.getGroupAlertBehavior());
            assertNull(shadowOf((Application) app).getNextStartedService());

            WatchLinkServiceTest.Link.phoneReachable = false;
            WatchRuntime.reconcile(app);
            assertNull(shadowOf((Application) app).getNextStartedService());
            long second = eight + 2 * DoseBook.MINUTE;
            SystemClock.setCurrentTimeMillis(second);
            WatchRuntime.alarm(app, second, () -> {});
            finishReminder();
            assertAlarm(notifications, "8:02");

            WatchLinkServiceTest.Link.phoneReachable = true;
            WatchRuntime.snapshot(app, plan.put(CompanionLink.SIMULTANEOUS_REMINDERS, true));
            shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(true);
            WatchLinkServiceTest.Link.pullSequence = 7;
            long third = eight + 4 * DoseBook.MINUTE;
            SystemClock.setCurrentTimeMillis(third);
            WatchRuntime.alarm(app, third, () -> {});
            finishReminder();
            WatchRuntime.snapshot(app, plan.put(CompanionLink.SNAPSHOT_PULL_SEQUENCE, 7));
            assertAlarm(notifications, "8:04");
        } finally {
            WatchLinkServiceTest.Link.phoneReachable = null;
            WatchLinkServiceTest.Link.pullSequence = 0;
            WatchRuntime.clear(app);
        }
    }

    @Test @Config(sdk = 31, shadows = WatchLinkServiceTest.Link.class,
            instrumentedPackages = {"medichine.mediacationalert.mytherapy.companion", "medichine.mediacationalert.mytherapy.wear"})
    public void scheduledDoseWaitsForTheRequestedSnapshotAndUsesItsNewTime() throws Exception {
        ShadowAlarmManager.setCanScheduleExactAlarms(true);
        WatchLinkServiceTest.Link.pullSequence = 7;
        try {
            SystemClock.setCurrentTimeMillis(eight - DoseBook.MINUTE);
            JSONObject old = onePlan("2/12/2026", "8:00");
            WatchRuntime.snapshot(app, old);
            SystemClock.setCurrentTimeMillis(eight);
            AtomicInteger finished = new AtomicInteger();
            WatchRuntime.alarm(app, eight, finished::incrementAndGet);
            finishReminder();
            WatchRuntime.snapshot(app, old.put(CompanionLink.SNAPSHOT_PULL_SEQUENCE, 6));
            WatchRuntime.reconcile(app);
            NotificationManager notifications = app.getSystemService(NotificationManager.class);
            assertEquals(0, finished.get());
            assertEquals(0, notifications.getActiveNotifications().length);

            WatchRuntime.snapshot(app, onePlan("2/12/2026", "8:30")
                    .put(CompanionLink.SNAPSHOT_PULL_SEQUENCE, 7));
            assertEquals(eight + 30 * DoseBook.MINUTE,
                    app.getSystemService(AlarmManager.class).getNextAlarmClock().getTriggerTime());
            assertEquals(1, finished.get());
            assertEquals(0, notifications.getActiveNotifications().length);
        } finally {
            WatchLinkServiceTest.Link.pullSequence = 0;
            WatchRuntime.clear(app);
        }
    }

    @Test @Config(sdk = 31, shadows = WatchLinkServiceTest.Link.class,
            instrumentedPackages = {"medichine.mediacationalert.mytherapy.companion", "medichine.mediacationalert.mytherapy.wear"})
    public void blockedPhoneRequestCannotDelayLocalAlarmPastTheDeadline() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), unblock = new CountDownLatch(1);
        WatchLinkServiceTest.Link.beforePull = () -> {
            entered.countDown();
            try { unblock.await(10, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        };
        WatchLinkServiceTest.Link.pullSequence = 8;
        try {
            SystemClock.setCurrentTimeMillis(eight - DoseBook.MINUTE);
            JSONObject plan = onePlan("2/12/2026", "8:00");
            WatchRuntime.snapshot(app, plan);
            SystemClock.setCurrentTimeMillis(eight);
            AtomicInteger finished = new AtomicInteger();
            WatchRuntime.alarm(app, eight, finished::incrementAndGet);
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            NotificationManager notifications = app.getSystemService(NotificationManager.class);
            assertEquals(0, notifications.getActiveNotifications().length);

            shadowOf(Looper.getMainLooper()).idleFor(WatchRuntime.REFRESH_WAIT_MILLIS, TimeUnit.MILLISECONDS);
            WatchRuntime.REMINDERS.submit(() -> {}).get(10, TimeUnit.SECONDS);
            assertEquals(1, finished.get());
            assertAlarm(notifications, "8:00");

            unblock.countDown();
            finishReminder();
            WatchRuntime.snapshot(app, plan.put(CompanionLink.SNAPSHOT_PULL_SEQUENCE, 8));
            assertEquals(1, notifications.getActiveNotifications().length);
            assertNull(shadowOf((Application) app).getNextStartedService());
        } finally {
            unblock.countDown();
            WatchLinkServiceTest.Link.beforePull = null;
            WatchLinkServiceTest.Link.pullSequence = 0;
            WatchRuntime.clear(app);
        }
    }

    @Test @Config(sdk = 31, shadows = WatchLinkServiceTest.Link.class,
            instrumentedPackages = {"medichine.mediacationalert.mytherapy.companion", "medichine.mediacationalert.mytherapy.wear"})
    public void reconnectMergesWithAnAlarmAndRoutineReconcileDoesNotPullFutureDoses() throws Exception {
        WatchLinkServiceTest.Link.pulls = 0;
        WatchLinkServiceTest.Link.pullSequence = 9;
        try {
            SystemClock.setCurrentTimeMillis(eight - 1_000);
            JSONObject plan = onePlan("2/12/2026", "8:00");
            WatchRuntime.snapshot(app, plan);
            WatchRuntime.reconcile(app);
            finishReminder();
            assertEquals(0, WatchLinkServiceTest.Link.pulls);

            WatchRuntime.refresh(app, "paired");
            finishReminder();
            SystemClock.setCurrentTimeMillis(eight);
            WatchRuntime.alarm(app, eight, () -> {});
            finishReminder();
            NotificationManager notifications = app.getSystemService(NotificationManager.class);
            assertEquals(1, WatchLinkServiceTest.Link.pulls);
            assertEquals(0, notifications.getActiveNotifications().length);

            WatchRuntime.snapshot(app, plan.put(CompanionLink.SNAPSHOT_PULL_SEQUENCE, 9));
            assertAlarm(notifications, "8:00");
        } finally {
            WatchLinkServiceTest.Link.pullSequence = 0;
            WatchRuntime.clear(app);
        }
    }

    private void assertAlarm(NotificationManager notifications, String time) {
        Notification notification = Arrays.stream(notifications.getActiveNotifications())
                .map(entry -> entry.getNotification())
                .filter(note -> note.extras.getCharSequence(Notification.EXTRA_TITLE).toString().startsWith(time))
                .findFirst().orElseThrow(AssertionError::new);
        assertEquals(Notification.CATEGORY_ALARM, notification.category);
        assertNotNull(notification.fullScreenIntent);
        Intent popup = shadowOf(notification.fullScreenIntent).getSavedIntent();
        assertEquals(WatchAlarms.ALARM_ENTRY, popup.getComponent().getClassName());
        Intent ringing = shadowOf((Application) app).getNextStartedService();
        assertNotNull(ringing);
        assertEquals(WatchRingService.class.getName(), ringing.getComponent().getClassName());
        assertEquals(popup.getStringExtra(WatchAlarms.EXTRA_ALARM_TAG), ringing.getStringExtra(WatchAlarms.EXTRA_ALARM_TAG));
    }

    @Test public void groupedNotificationActionsAndRestoredAlarmReflectPersistedState() throws Exception {
        assertEquals("NO_BRIDGING", app.getPackageManager()
                .getApplicationInfo(app.getPackageName(), PackageManager.GET_META_DATA).metaData
                .getString("com.google.android.wearable.notificationBridgeMode"));
        long overdue = eight + 3 * DoseBook.MINUTE;
        WatchAlarms.display(app, "watch", store.book("watch", overdue), overdue, 0, true);
        NotificationManager manager = app.getSystemService(NotificationManager.class);
        assertEquals(1, manager.getActiveNotifications().length);
        Notification notification = manager.getActiveNotifications()[0].getNotification();
        assertNull(notification.fullScreenIntent);
        assertEquals(3, notification.actions.length);
        assertTrue(notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString().contains("药2"));
        click("take", eight, 0, 1, 2);
        DoseBook restored = new WatchStore(app).book("watch", eight);
        WatchAlarms.display(app, "watch", restored, eight, 0, true);
        assertEquals(0, manager.getActiveNotifications().length);
        WatchAlarms.schedule(app, restored.nextWake);
        AlarmManager alarms = app.getSystemService(AlarmManager.class);
        assertEquals(eight + 20 * DoseBook.MINUTE, shadowOf(alarms).getNextScheduledAlarm().triggerAtTime);
        WatchAlarms.clear(app);
        assertTrue(shadowOf(alarms).getScheduledAlarms().isEmpty());
    }

    @Test public void blockedDoseChannelKeepsAlarmVibratingWithoutToneUntilDismissed() throws Exception {
        NotificationManager notifications = app.getSystemService(NotificationManager.class);
        NotificationChannel muted = new NotificationChannel(WatchAlarms.CHANNEL, "Doses",
                NotificationManager.IMPORTANCE_NONE);
        muted.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM), WatchAlarmFeedback.ALARM_AUDIO);
        muted.enableVibration(false);
        notifications.createNotificationChannel(muted);
        enableAlarmSound(app);
        Intent playback = requestDosePlayback();
        assertEquals(0, notifications.getActiveNotifications().length);
        ServiceController<WatchRingService> controller = Robolectric.buildService(WatchRingService.class, playback).create();
        try {
            ShadowVibrator motor = enableVibrator(controller.get());
            controller.startCommand(0, 1);
            assertNotNull(shadowOf(controller.get()).getLastForegroundNotification());
            assertTrue(motor.isVibrating());
            assertEquals(AudioAttributes.USAGE_ALARM, motor.getAudioAttributesFromLastVibration().getUsage());
            assertNoAlarmSound(controller.get());
            PowerManager.WakeLock wakeLock = ShadowPowerManager.getLatestWakeLock();
            assertTrue(wakeLock.isHeld());

            WatchRingService.dismiss(playback.getStringExtra(WatchAlarms.EXTRA_ALARM_TAG));
            shadowOf(Looper.getMainLooper()).idle();
            assertNull(WatchRingService.ringingTag());
            assertTrue(shadowOf(controller.get()).isStoppedBySelf());
            assertTrue(motor.isCancelled());
            assertFalse(motor.isVibrating());
            assertFalse(wakeLock.isHeld());
        } finally { controller.destroy(); }
    }

    @Test @Config(sdk = 35) public void vibrateModeKeepsTheAlarmPopupAndVibrationWithoutSound() throws Exception {
        AudioManager audio = enableAlarmSound(app);
        audio.setRingerMode(AudioManager.RINGER_MODE_VIBRATE);

        NotificationManager notifications = app.getSystemService(NotificationManager.class);
        assertNotNull(WatchAlarms.channel(app).getSound());
        Intent playback = requestDosePlayback();
        ServiceController<WatchRingService> controller = Robolectric.buildService(WatchRingService.class, playback).create();
        try {
            Notification note = notifications.getActiveNotifications()[0].getNotification();
            assertNotNull(note.fullScreenIntent);
            assertEquals(Notification.GROUP_ALERT_ALL, note.getGroupAlertBehavior());
            NotificationChannel delivered = notifications.getNotificationChannel(note.getChannelId());
            assertEquals(NotificationManager.IMPORTANCE_HIGH, delivered.getImportance());
            assertNull(delivered.getSound());
            assertNotNull(notifications.getNotificationChannel(WatchAlarms.CHANNEL).getSound());

            ShadowVibrator motor = enableVibrator(controller.get());
            controller.startCommand(0, 1);
            assertTrue(motor.isVibrating());
            assertNoAlarmSound(controller.get());
        } finally { controller.destroy(); }
    }

    @Test @Config(sdk = 35) public void normalModeUsesASoundlessPopupAndStopsFeedbackAfterThirtySeconds()
            throws Exception {
        enableAlarmSound(app);
        NotificationManager notifications = app.getSystemService(NotificationManager.class);
        Intent playback = requestDosePlayback();
        ServiceController<WatchRingService> controller = Robolectric.buildService(WatchRingService.class, playback).create();
        try {
            Notification note = notifications.getActiveNotifications()[0].getNotification();
            assertNotNull(note.fullScreenIntent);
            NotificationChannel delivered = notifications.getNotificationChannel(note.getChannelId());
            assertEquals(NotificationManager.IMPORTANCE_HIGH, delivered.getImportance());
            assertNull(delivered.getSound());

            ShadowVibrator motor = enableVibrator(controller.get());
            controller.startCommand(0, 1);
            WatchAlarmFeedback feedback = ReflectionHelpers.getField(controller.get(), "feedback");
            assertTrue(ReflectionHelpers.getField(feedback, "ringtone") != null
                    || ReflectionHelpers.getField(feedback, "tone") != null);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(29));
            assertTrue(motor.isVibrating());
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
            assertTrue(shadowOf(controller.get()).isStoppedBySelf());
            assertFalse(motor.isVibrating());
        } finally {
            controller.destroy();
            WatchRingService.dismiss(playback.getStringExtra(WatchAlarms.EXTRA_ALARM_TAG));
            shadowOf(Looper.getMainLooper()).idle();
        }
    }

    @Test public void shortAlarmVibratesWhenSilentOrWhenNotificationsAreMuted() {
        AudioManager audio = enableAlarmSound(app);
        audio.setRingerMode(AudioManager.RINGER_MODE_SILENT);
        assertShortVibrationOnly();

        audio.setRingerMode(AudioManager.RINGER_MODE_NORMAL);
        shadowOf(audio).setIsStreamMute(AudioManager.STREAM_NOTIFICATION, true);
        assertShortVibrationOnly();

        shadowOf(audio).setIsStreamMute(AudioManager.STREAM_NOTIFICATION, false);
        audio.setStreamVolume(AudioManager.STREAM_NOTIFICATION, 0, 0);
        assertShortVibrationOnly();

        audio.setStreamVolume(AudioManager.STREAM_NOTIFICATION, 3, 0);
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 0, 0);
        assertShortVibrationOnly();
    }

    @Test public void shortAlarmVibratesWhenDoseChannelHasNoSound() {
        NotificationManager notifications = app.getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(WatchAlarms.CHANNEL, "Doses",
                NotificationManager.IMPORTANCE_DEFAULT);
        channel.setSound(null, null);
        notifications.createNotificationChannel(channel);
        enableAlarmSound(app);
        assertShortVibrationOnly();
    }

    @Test public void shortAlarmVibratesWhenDefaultChannelSoundIsUnset() {
        enableAlarmSound(app);
        Settings.System.putString(app.getContentResolver(), Settings.System.ALARM_ALERT, null);
        assertNull(RingtoneManager.getActualDefaultRingtoneUri(app, RingtoneManager.TYPE_ALARM));
        assertShortVibrationOnly();
    }

    @Test public void shortAlarmVibratesWhenPopupChannelIsMuted() {
        enableAlarmSound(app);
        NotificationManager notifications = app.getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(WatchAlarms.POPUP_CHANNEL,
                "Doses popup", NotificationManager.IMPORTANCE_LOW));
        assertShortVibrationOnly();
    }

    @Test public void mutingNotificationsDuringShortAlarmStopsToneAndKeepsVibration() {
        AudioManager audio = enableAlarmSound(app);
        ShadowVibrator motor = enableVibrator(app);
        WatchAlarmFeedback feedback = new WatchAlarmFeedback();
        try {
            assertTrue(feedback.start(app, 6_000, false));
            assertAlarmTone(Duration.ofSeconds(6));
            assertNotNull(ReflectionHelpers.getField(feedback, "tone"));
            assertTrue(motor.isVibrating());

            shadowOf(audio).setIsStreamMute(AudioManager.STREAM_NOTIFICATION, true);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
            assertNull(ReflectionHelpers.getField(feedback, "tone"));
            assertTrue(motor.isVibrating());
        } finally { feedback.stop(); }
    }

    private void assertShortVibrationOnly() {
        ShadowVibrator motor = enableVibrator(app);
        WatchAlarmFeedback feedback = new WatchAlarmFeedback();
        try {
            assertTrue(feedback.start(app, 6_000, false));
            assertTrue(motor.isVibrating());
            assertTrue(ShadowToneGenerator.getPlayedTones().isEmpty());
        } finally { feedback.stop(); }
    }

    @Test @Config(sdk = 35) public void disabledNotificationsStillAllowAlarmVibration()
            throws Exception {
        NotificationManager notifications = app.getSystemService(NotificationManager.class);
        enableAlarmSound(app);
        shadowOf(notifications).setNotificationsEnabled(false);
        Intent playback = requestDosePlayback();
        assertEquals(0, notifications.getActiveNotifications().length);
        ServiceController<WatchRingService> controller = Robolectric.buildService(WatchRingService.class, playback).create();
        try {
            ShadowVibrator motor = enableVibrator(controller.get());
            controller.startCommand(0, 1);
            assertTrue(motor.isVibrating());
            VibrationAttributes attributes = (VibrationAttributes) motor.getVibrationAttributesFromLastVibration();
            assertEquals(VibrationAttributes.USAGE_ALARM, attributes.getUsage());
            assertNoAlarmSound(controller.get());
        } finally { controller.destroy(); }
    }

    @Test @Config(sdk = 31) public void rejectedForegroundStartPlaysAndCleansUpFiniteAlarmFeedback() {
        String tag = "rejected-dose";
        Context rejecting = new ContextWrapper(app) {
            @Override public ComponentName startForegroundService(Intent service) {
                throw new ForegroundServiceStartNotAllowedException("Background start rejected");
            }
        };
        enableAlarmSound(app);
        ShadowVibrator motor = enableVibrator(app);
        try {
            WatchRingService.start(rejecting, tag);
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(tag, WatchRingService.ringingTag());
            assertTrue(motor.isVibrating());
            assertAlarmTone(Duration.ofSeconds(6));
            PowerManager.WakeLock wakeLock = ShadowPowerManager.getLatestWakeLock();
            assertTrue(wakeLock.isHeld());

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6));
            assertNull(WatchRingService.ringingTag());
            assertFalse(motor.isVibrating());
            assertFalse(wakeLock.isHeld());
        } finally {
            WatchRingService.dismiss(tag);
            shadowOf(Looper.getMainLooper()).idle();
        }
    }

    @Test @Config(sdk = 31, instrumentedPackages = "medichine.mediacationalert.mytherapy.wear")
    public void naturalRingTimeoutReplacesPopupWithActionableReminder()
            throws Exception {
        assertTrue(SystemClock.setCurrentTimeMillis(eight));
        enableAlarmSound(app);
        NotificationManager notifications = app.getSystemService(NotificationManager.class);
        Intent playback = requestDosePlayback();
        StatusBarNotification original = doseNotice(notifications);
        assertEquals(Notification.CATEGORY_ALARM, original.getNotification().category);
        assertNotNull(original.getNotification().fullScreenIntent);

        try {
            ServiceController<WatchRingService> controller = Robolectric.buildService(WatchRingService.class, playback)
                    .create();
            try {
                controller.startCommand(0, 1);
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30));
                assertTrue(shadowOf(controller.get()).isStoppedBySelf());
            } finally {
                controller.destroy();
            }
            assertRestoredReminderAndClearOnResolution(notifications, original);
        } finally {
            WatchAlarms.clear(app);
        }
    }

    @Test @Config(sdk = 31, instrumentedPackages = "medichine.mediacationalert.mytherapy.wear")
    public void rejectedServiceTimeoutRestoresDoseNoticeRemovedBySystem()
            throws Exception {
        assertTrue(SystemClock.setCurrentTimeMillis(eight));
        enableAlarmSound(app);
        enableVibrator(app);
        NotificationManager notifications = app.getSystemService(NotificationManager.class);
        AtomicInteger startAttempts = new AtomicInteger();
        Context rejecting = new ContextWrapper(app) {
            @Override public ComponentName startForegroundService(Intent service) {
                startAttempts.incrementAndGet();
                throw new ForegroundServiceStartNotAllowedException("Background start rejected");
            }
        };
        try {
            WatchAlarms.display(rejecting, "watch", store.book("watch", eight), eight, eight, true);
            StatusBarNotification original = doseNotice(notifications);
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(original.getTag(), WatchRingService.ringingTag());

            notifications.cancel(original.getTag(), original.getId());
            assertEquals(0, notifications.getActiveNotifications().length);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6));

            assertRestoredReminderAndClearOnResolution(notifications, original);
            assertEquals(1, startAttempts.get());
        } finally {
            WatchAlarms.clear(app);
            shadowOf(Looper.getMainLooper()).idle();
        }
    }

    @Test public void explicitlyClearedDoseNoticeStaysHiddenUntilItsMembershipChanges() throws Exception {
        long now = eight + 3 * DoseBook.MINUTE;
        NotificationManager notifications = app.getSystemService(NotificationManager.class);
        WatchAlarms.display(app, "watch", store.book("watch", now), now, 0, false);
        StatusBarNotification original = doseNotice(notifications);
        Intent dismiss = shadowOf(original.getNotification().deleteIntent).getSavedIntent();
        notifications.cancel(original.getTag(), original.getId());
        new WatchReceiver().onReceive(app, dismiss);

        WatchAlarms.display(app, "watch", store.book("watch", now), now, 0, true);
        assertEquals(0, notifications.getActiveNotifications().length);
        assertEquals(DoseBook.Phase.DUE, group(now).doses.get(0).phase);

        store.receive("watch", snapshot(row(1).put("skipped", true)), now);
        WatchAlarms.display(app, "watch", store.book("watch", now), now, 0, true);
        Notification reminder = doseNotice(notifications).getNotification();
        String text = reminder.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString();
        assertTrue(text.contains("药2"));
        assertFalse(text.contains("药1"));
    }

    private StatusBarNotification doseNotice(NotificationManager notifications) {
        int doseId = ReflectionHelpers.getStaticField(WatchAlarms.class, "DOSE");
        return Arrays.stream(notifications.getActiveNotifications())
                .filter(entry -> entry.getId() == doseId)
                .findFirst().orElseThrow(() -> new AssertionError("Missing dose notification"));
    }

    private void assertRestoredReminderAndClearOnResolution(NotificationManager notifications,
                                                           StatusBarNotification original) throws Exception {
        shadowOf(Looper.getMainLooper()).idle();
        WatchRuntime.REMINDERS.submit(() -> {}).get(10, TimeUnit.SECONDS);
        StatusBarNotification restored = doseNotice(notifications);
        assertEquals(original.getTag(), restored.getTag());
        assertEquals(original.getId(), restored.getId());
        Notification reminder = restored.getNotification();
        assertEquals(Notification.CATEGORY_REMINDER, reminder.category);
        assertNull(reminder.fullScreenIntent);
        assertNotNull(reminder.getGroup());
        assertEquals(Notification.GROUP_ALERT_SUMMARY, reminder.getGroupAlertBehavior());
        Notification.Action[] actions = original.getNotification().actions;
        assertEquals(3, actions.length);
        assertEquals(actions.length, reminder.actions.length);
        for (int i = 0; i < actions.length; i++) {
            assertEquals(actions[i].title, reminder.actions[i].title);
            assertEquals(actions[i].actionIntent, reminder.actions[i].actionIntent);
        }
        assertNull(shadowOf((Application) app).getNextStartedService());
        assertEquals(0, store.edits("watch").length());

        long now = System.currentTimeMillis();
        store.receive("watch", snapshot(row(1).put("skipped", true), row(2).put("skipped", true)), now);
        WatchAlarms.display(app, "watch", store.book("watch", now), now, 0, true);
        assertFalse(Arrays.stream(notifications.getActiveNotifications()).anyMatch(
                entry -> entry.getId() == original.getId() && original.getTag().equals(entry.getTag())));
    }

    private Intent requestDosePlayback() throws Exception {
        WatchAlarms.display(app, "watch", store.book("watch", eight), eight, eight, true);
        Intent playback = shadowOf((Application) app).getNextStartedService();
        assertNotNull(playback);
        assertEquals(WatchRingService.class.getName(), playback.getComponent().getClassName());
        String tag = playback.getStringExtra(WatchAlarms.EXTRA_ALARM_TAG);
        assertNotNull(tag);
        assertEquals(tag, WatchRingService.ringingTag());
        return playback;
    }

    private static ShadowVibrator enableVibrator(Context context) {
        ShadowVibrator motor = shadowOf(context.getSystemService(Vibrator.class));
        motor.setHasVibrator(true);
        return motor;
    }

    private static AudioManager enableAlarmSound(Context context) {
        AudioManager audio = context.getSystemService(AudioManager.class);
        audio.setRingerMode(AudioManager.RINGER_MODE_NORMAL);
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 3, 0);
        audio.setStreamVolume(AudioManager.STREAM_NOTIFICATION, 3, 0);
        Settings.System.putString(context.getContentResolver(), Settings.System.ALARM_ALERT,
                "content://media/internal/audio/media/1");
        WatchAlarms.channel(context);
        return audio;
    }

    private static void assertNoAlarmSound(WatchRingService service) {
        WatchAlarmFeedback feedback = ReflectionHelpers.getField(service, "feedback");
        assertNull(ReflectionHelpers.getField(feedback, "ringtone"));
        assertTrue(ShadowToneGenerator.getPlayedTones().isEmpty());
    }

    private static void assertAlarmTone(Duration duration) {
        assertEquals(1, ShadowToneGenerator.getPlayedTones().size());
        assertEquals(ToneGenerator.TONE_CDMA_MED_L, ShadowToneGenerator.getPlayedTones().get(0).type());
        assertEquals(duration, ShadowToneGenerator.getPlayedTones().get(0).duration());
    }
}
