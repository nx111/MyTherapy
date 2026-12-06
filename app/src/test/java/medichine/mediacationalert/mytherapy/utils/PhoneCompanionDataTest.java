package medichine.mediacationalert.mytherapy.utils;

import static org.junit.Assert.*;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import medichine.mediacationalert.mytherapy.companion.CompanionLink;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Calendar;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 31, shadows = PhoneCompanionDataTest.TestLink.class)
public class PhoneCompanionDataTest {
    @Implements(value = CompanionLink.class, isInAndroidSdk = false)
    public static class TestLink {
        static volatile String pair;
        static volatile JSONObject lastSnapshot;
        static int sends;

        @Implementation public static String pairId(Context c) { return pair; }
        @Implementation public static int accountId(Context c) { return 1; }
        @Implementation public static void unpair(Context c) { pair = ""; }
        @Implementation public static synchronized boolean sendIfPaired(Context c, String expected,
                                                                      String type, JSONObject payload) {
            if (!expected.equals(pair) || expected.isEmpty()) return false;
            assertEquals("snapshot", type);
            lastSnapshot = payload;
            sends++;
            return true;
        }
    }

    private Context context;
    private ReminderDatabase db;
    private Calendar day;
    private String stamp;
    private int id;
    private long clicked;

    @Before public void setUp() {
        TestLink.pair = "";
        TestLink.lastSnapshot = null;
        TestLink.sends = 0;
        context = RuntimeEnvironment.getApplication();
        db = new ReminderDatabase(context);
        day = Calendar.getInstance();
        stamp = ReminderSchedule.formatDate(day) + " 8:00";
        clicked = ReminderSchedule.parseScheduledAt(stamp).getTimeInMillis() - 599877L;
        id = addPlan(db);
        db.addStockBatch("A", 10);
    }

    @After public void close() {
        db.close();
    }

    private int addPlan(ReminderDatabase database) {
        return database.addReminder(new Reminder("A", ReminderSchedule.formatDate(day),
                "8:00", "true", "1", "Day", "true", 1.5, "pill", "", Reminder.NO_END_DATE, "8:00,12:00"));
    }

    private JSONObject action(String verb, long at, int... ids) throws Exception {
        JSONArray members = new JSONArray(), items = new JSONArray();
        for (int member : ids) {
            members.put(member);
            items.put(new JSONObject().put("id", member).put("title", "A").put("dose", 1.5));
        }
        return new JSONObject().put("ids", members).put("items", items).put("scheduledAt", stamp)
                .put("action", verb).put("at", at).put("until", at + 600000L);
    }

    private JSONObject state() throws Exception {
        return PhoneCompanionData.snapshot(context, db, day).getJSONArray("states").getJSONObject(0);
    }

    @Test public void simultaneousPhoneAndWatchTakeUseEarliestClickAndChargeOnlyOnce() throws Exception {
        clicked = Math.min(clicked, System.currentTimeMillis() - 60001L);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try (ReminderDatabase other = new ReminderDatabase(context, 1)) {
            Future<?> phone = workers.submit(() -> {
                start.await();
                return db.confirmReminderGroup(Arrays.asList(id, id), stamp);
            });
            Future<?> watch = workers.submit(() -> {
                start.await();
                return PhoneCompanionData.apply(other, action("take", clicked, id, id));
            });
            start.countDown();
            phone.get(20, TimeUnit.SECONDS);
            watch.get(20, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }
        PhoneCompanionData.apply(db, action("take", clicked, id));
        PhoneCompanionData.apply(db, action("review", clicked + 600000L, id));
        PhoneCompanionData.apply(db, action("skip", clicked + 600001L, id));
        assertEquals(8.5, db.getTotalStock("A"), 0);
        assertEquals(clicked, db.getReminderTakenAtMillis(id, stamp));
        assertTrue(state().getBoolean("reviewed"));
        assertFalse(state().getBoolean("skipped"));
    }

    @Test public void undoRestoresStockAndRejectsOfflineReplayButAllowsANewTake() throws Exception {
        clicked = System.currentTimeMillis() - 90001;
        PhoneCompanionData.apply(db, action("take", clicked, id));
        PhoneCompanionData.apply(db, action("review", clicked + 1, id));
        db.setReminderTakenStatus(id, stamp, false);
        PhoneCompanionData.apply(db, action("take", clicked, id, id));
        assertEquals(10, db.getTotalStock("A"), 0);
        assertEquals(0, state().getLong("takenAt"));
        long reset = state().getLong("resetAt");
        assertTrue(reset > clicked);
        PhoneCompanionData.apply(db, action("take", reset + 1, id));
        assertFalse(state().getBoolean("reviewed"));
        assertEquals(8.5, db.getTotalStock("A"), 0);
    }

    @Test public void snoozeReplayCannotReplaceNewerSnoozeOrOverrideSkip() throws Exception {
        PhoneCompanionData.apply(db, action("snooze", clicked + 10000L, id));
        PhoneCompanionData.apply(db, action("snooze", clicked, id));
        assertEquals(clicked + 610000L, state().getLong("snoozedUntil"));
        PhoneCompanionData.apply(db, action("skip", clicked + 20000L, id));
        PhoneCompanionData.apply(db, action("take", clicked, id));
        PhoneCompanionData.apply(db, action("snooze", clicked + 30000L, id));
        assertTrue(state().getBoolean("skipped"));
        assertEquals(0, state().getLong("snoozedUntil"));
        assertEquals(10, db.getTotalStock("A"), 0);
    }

    @Test public void offlineTakeAfterEditingOrDeletingPreservesCapturedDoseAndActualTime() throws Exception {
        Reminder plan = db.getReminder(id);
        plan.setDose(3);
        db.updateReminder(plan);
        PhoneCompanionData.apply(db, action("take", clicked, id));
        assertEquals(8.5, db.getTotalStock("A"), 0);
        int removed = addPlan(db);
        db.deleteReminder(db.getReminder(removed));
        long at = System.currentTimeMillis() - 1000;
        PhoneCompanionData.apply(db, action("take", at, removed));
        assertEquals(at, db.getReminderTakenAtMillis(removed, stamp));
        assertEquals(7.0, db.getTotalStock("A"), 0);
    }

    @Test public void boundAccountRemainsIsolatedWhenUiSwitchesEvenForMixedGroupIds() throws Exception {
        int second = db.addAccount("Second");
        assertTrue(db.setCurrentAccountId(second));
        int foreign = addPlan(db);
        db.addStockBatch("A", 100);
        try (ReminderDatabase bound = new ReminderDatabase(context, 1)) {
            PhoneCompanionData.apply(bound, action("take", clicked, foreign, id, foreign, id));
            JSONObject snapshot = PhoneCompanionData.snapshot(context, bound, day);
            assertEquals(1, snapshot.getJSONArray("plans").length());
            assertEquals(id, snapshot.getJSONArray("plans").getJSONObject(0).getInt("id"));
            assertEquals(1, snapshot.getJSONArray("states").length());
            assertEquals(8.5, bound.getTotalStock("A"), 0);
        }
        assertEquals(second, db.getCurrentAccountId());
        assertEquals(100, db.getTotalStock("A"), 0);
        assertFalse(db.isReminderTaken(foreign, stamp));
    }

    @Test public void earlierOfflineTakeMovesFollowUpWithoutReopeningReviewedDose() throws Exception {
        long due = ReminderSchedule.parseScheduledAt(stamp).getTimeInMillis();
        PhoneCompanionData.apply(db, action("take", due + 5001, id));
        PhoneCompanionData.apply(db, action("take", clicked, id));
        AlarmReceiver.scheduleFollowUpConfirmation(context, id, stamp);
        assertEquals(due, ReminderOccurrenceState.getConfirmationDueAt(db, id, stamp));
        PhoneCompanionData.apply(db, action("review", due, id));
        PhoneCompanionData.apply(db, action("take", clicked - 1000, id));
        AlarmReceiver.scheduleFollowUpConfirmation(context, id, stamp);
        assertEquals(0, ReminderOccurrenceState.getConfirmationDueAt(db, id, stamp));
        assertTrue(state().getBoolean("reviewed"));
        assertEquals(8.5, db.getTotalStock("A"), 0);
    }

    @Test public void groupRollsBackStockAndHistoryOnSecondInsertFailure() throws Exception {
        int another = addPlan(db);
        db.getWritableDatabase().execSQL("CREATE TRIGGER fail_intake BEFORE INSERT ON IntakeLogs "
                + "WHEN NEW.reminder_id=" + another + " BEGIN SELECT RAISE(ABORT,'injected'); END");
        try {
            PhoneCompanionData.apply(db, action("take", clicked, id, another));
            fail("Expected insert failure");
        } catch (android.database.sqlite.SQLiteException expected) {
            assertFalse(db.isReminderTaken(id, stamp));
            assertEquals(10, db.getTotalStock("A"), 0);
        }
    }

    @Test public void snapshotExcludesOldHistoryAndCsvRestoreReplacesOccurrenceState() throws Exception {
        db.insertIntakeLog(id, "A", 1.5, "1/1/2000 8:00", "2000-01-01 08:00:01");
        PhoneCompanionData.apply(db, action("snooze", clicked, id));
        String archive = db.exportCompleteCsv();
        PhoneCompanionData.apply(db, action("skip", clicked + 1000L, id));
        db.importCompleteCsv(new ByteArrayInputStream(archive.getBytes(StandardCharsets.UTF_8)));
        assertFalse(state().getBoolean("skipped"));
        assertEquals(clicked + 600000, state().getLong("snoozedUntil"));
        assertEquals(1, PhoneCompanionData.snapshot(context, db, day).getJSONArray("states").length());
        assertTrue(db.isReminderTaken(id, "1/1/2000 8:00"));
    }

    @Test public void upgradeMigratesLegacyFlagsToThePlanOwnersAccount() throws Exception {
        int second = db.addAccount("Second");
        db.setCurrentAccountId(second);
        int foreign = addPlan(db);
        context.getSharedPreferences("reminder_occurrence_state", Context.MODE_PRIVATE).edit()
                .putBoolean("ignored:" + id + "|" + stamp, true)
                .putLong("snoozed_until:" + foreign + "|" + stamp, clicked + 600000)
                .putBoolean("confirm_acknowledged:" + foreign + "|" + stamp, true).commit();
        db.getWritableDatabase().execSQL("DROP TABLE OccurrenceStates");
        db.getWritableDatabase().execSQL("DROP INDEX intake_by_schedule");
        db.getWritableDatabase().setVersion(12);
        db.close();
        db = new ReminderDatabase(context);
        assertEquals(second, db.getCurrentAccountId());
        assertTrue(ReminderOccurrenceState.isConfirmationAcknowledged(db, foreign, stamp));
        assertEquals(clicked + 600000, ReminderOccurrenceState.getSnoozedUntil(db, foreign, stamp));
        assertFalse(ReminderOccurrenceState.isIgnored(db, id, stamp));
        try (ReminderDatabase first = new ReminderDatabase(context, 1)) {
            assertTrue(ReminderOccurrenceState.isIgnored(first, id, stamp));
            assertEquals(0, ReminderOccurrenceState.getSnoozedUntil(first, foreign, stamp));
        }
    }

    @Test public void explicitPullsAndRetriedActionsAlwaysQueueAuthoritativeBoundAccountSnapshot() throws Exception {
        int other = db.addAccount("Other");
        db.setCurrentAccountId(other);
        addPlan(db);
        TestLink.pair = "bound";
        PhoneCompanionData.publish(context);
        PhoneCompanionData.publish(context);
        assertEquals(2, TestLink.sends);
        assertEquals(id, TestLink.lastSnapshot.getJSONArray("plans").getJSONObject(0).getInt("id"));
        JSONObject action = action("take", clicked, id);
        PhoneCompanionData.apply(context, action);
        int afterTake = TestLink.sends;
        PhoneCompanionData.apply(context, action);
        assertTrue(TestLink.sends > afterTake);
        assertEquals(clicked, TestLink.lastSnapshot.getJSONArray("states").getJSONObject(0).getLong("takenAt"));
        TestLink.pair = "";
        int whenUnbound = TestLink.sends;
        PhoneCompanionData.apply(context, action);
        PhoneCompanionData.publish(context);
        assertEquals(whenUnbound, TestLink.sends);
    }

    @Test public void fullBackupExcludesTransportAndRestoreRevokesBeforePublishingReplacement() throws Exception {
        File transport = new File(context.getNoBackupFilesDir(), "companion-v1.db");
        try (FileOutputStream out = new FileOutputStream(transport)) {
            out.write(7);
        }
        db.close();
        MyTherapyBackupManager backups = new MyTherapyBackupManager();
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        backups.exportFullBackup(context, archive);
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive.toByteArray()))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) assertFalse(entry.getName().contains("companion-v1.db"));
        }

        // Older archives can still contain another device's queue.
        ByteArrayOutputStream incoming = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(incoming)) {
            zip.putNextEntry(new ZipEntry("mytherapy-backup.json"));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("databases/"));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("no_backup/companion-v1.db"));
            zip.write(new byte[]{1, 2, 3});
            zip.closeEntry();
        }
        TestLink.pair = "old";
        backups.restoreFullBackup(context, new ByteArrayInputStream(incoming.toByteArray()));
        assertEquals("", TestLink.pair);
        assertEquals(1, transport.length());
        assertEquals(0, TestLink.sends);
    }
}
