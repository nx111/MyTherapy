package medichine.mediacationalert.mytherapy.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.AlarmManager;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowAlarmManager;
import org.robolectric.shadows.ShadowPendingIntent;

import java.util.Calendar;

import medichine.mediacationalert.mytherapy.activity.MainActivity;
import medichine.mediacationalert.mytherapy.activity.ReminderEditActivity;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {31, 35}, shadows = AlarmReceiverTest.PermissionCheckingAlarmManager.class)
public class AlarmReceiverTest {
    private Context context;
    private PermissionCheckingAlarmManager alarms;
    private Calendar nextDose;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        alarms = Shadow.extract(context.getSystemService(AlarmManager.class));
        ShadowAlarmManager.setCanScheduleExactAlarms(false);
        nextDose = Calendar.getInstance();
        nextDose.add(Calendar.HOUR_OF_DAY, 1);
        nextDose.set(Calendar.SECOND, 0);
        nextDose.set(Calendar.MILLISECOND, 0);
    }

    @Test
    public void restoredReminderWithoutPermissionUsesInexactWakeup() {
        Reminder reminder = restoreReminder();

        assertTrue(new AlarmReceiver().scheduleReminderAfter(context, reminder, System.currentTimeMillis()));

        ShadowAlarmManager.ScheduledAlarm alarm = onlyAlarm();
        assertNull(alarm.getAlarmClockInfo());
        assertEquals(ShadowAlarmManager.WINDOW_HEURISTIC, alarm.getWindowLengthMs());
        assertReminderPayload(alarm, reminder);
    }

    @Test
    public void grantedPermissionUsesAlarmClock() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true);
        Reminder reminder = restoreReminder();

        assertTrue(new AlarmReceiver().scheduleReminderAfter(context, reminder, System.currentTimeMillis()));

        ShadowAlarmManager.ScheduledAlarm alarm = onlyAlarm();
        assertNotNull(alarm.getAlarmClockInfo());
        assertEquals(ShadowAlarmManager.WINDOW_EXACT, alarm.getWindowLengthMs());
        assertReminderPayload(alarm, reminder);
    }

    @Test
    public void permissionRevokedAfterCheckStillSchedulesReminder() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true);
        alarms.rejectExactAlarm = true;
        Reminder reminder = restoreReminder();

        assertTrue(new AlarmReceiver().scheduleReminderAfter(context, reminder, System.currentTimeMillis()));

        ShadowAlarmManager.ScheduledAlarm alarm = onlyAlarm();
        assertNull(alarm.getAlarmClockInfo());
        assertReminderPayload(alarm, reminder);
    }

    @Test
    public void permissionGrantReplacesFallbackWithExactAlarm() {
        Reminder reminder = restoreReminder();
        new AlarmReceiver().scheduleReminderAfter(context, reminder, System.currentTimeMillis());
        ShadowAlarmManager.setCanScheduleExactAlarms(true);

        new BootReceiver().onReceive(context,
                new Intent(AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED));

        ShadowAlarmManager.ScheduledAlarm alarm = onlyAlarm();
        assertNotNull(alarm.getAlarmClockInfo());
        assertReminderPayload(alarm, reminder);
    }

    @Test
    @Config(instrumentedPackages = "medichine.mediacationalert.mytherapy.utils")
    public void bootRestoresSnoozedDoseWithoutLaunchingTheApp() {
        nextDose = Calendar.getInstance();
        nextDose.set(Calendar.HOUR_OF_DAY, 8);
        nextDose.set(Calendar.MINUTE, 0);
        nextDose.set(Calendar.SECOND, 0);
        nextDose.set(Calendar.MILLISECOND, 0);
        long dose = nextDose.getTimeInMillis();
        assertTrue(SystemClock.setCurrentTimeMillis(dose + 60_000));
        Reminder reminder = restoreReminder();
        String stamp = ReminderSchedule.format(nextDose);
        long snoozedUntil = dose + 600_000;
        try (ReminderDatabase db = new ReminderDatabase(context)) {
            ReminderOccurrenceState.set(db, reminder.getID(), stamp, ReminderOccurrenceState.SNOOZE, snoozedUntil);
        }
        new BootReceiver().onReceive(context, new Intent(Intent.ACTION_BOOT_COMPLETED));

        ShadowAlarmManager.ScheduledAlarm alarm = onlyAlarm();
        assertEquals(snoozedUntil, alarm.getTriggerAtMs());
        ShadowPendingIntent operation = Shadow.extract(alarm.operation);
        assertEquals(stamp, operation.getSavedIntent().getStringExtra(AlarmReceiver.EXTRA_SCHEDULED_AT));
        assertNull(shadowOf((Application) context).getNextStartedActivity());

        assertTrue(SystemClock.setCurrentTimeMillis(snoozedUntil));
        alarms.fireAlarm(alarm);
        shadowOf(Looper.getMainLooper()).idle();
        Intent ring = shadowOf((Application) context).getNextStartedService();
        assertNotNull(ring);
        assertEquals(ReminderRingService.class.getName(), ring.getComponent().getClassName());
        assertNull(shadowOf((Application) context).getNextStartedActivity());
    }

    @Test
    public void permissionBroadcastChecksGrantBeforeRestoringAlarms() {
        restoreReminder();

        new BootReceiver().onReceive(context,
                new Intent(AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED));

        assertTrue(alarms.getScheduledAlarms().isEmpty());
    }

    @Test
    public void mainActivityStartsWithRestoredReminderAndDeniedPermission() {
        Reminder reminder = restoreReminder();

        try (ActivityController<MainActivity> activity = Robolectric.buildActivity(MainActivity.class).setup()) {
            assertNotNull(activity.get().findViewById(medichine.mediacationalert.mytherapy.R.id.reminder_list));
            assertNull(onlyAlarm().getAlarmClockInfo());
            assertReminderPayload(onlyAlarm(), reminder);
        }
    }

    @Test
    @Config(sdk = 30)
    public void beforeAndroid12UsesAlarmClockWithoutSpecialPermission() {
        Reminder reminder = restoreReminder();

        assertTrue(new AlarmReceiver().scheduleReminderAfter(context, reminder, System.currentTimeMillis()));

        assertNotNull(onlyAlarm().getAlarmClockInfo());
        assertReminderPayload(onlyAlarm(), reminder);
    }

    private Reminder restoreReminder() {
        String time = nextDose.get(Calendar.HOUR_OF_DAY) + ":" + nextDose.get(Calendar.MINUTE);
        Reminder reminder = new Reminder("Migrated medication", ReminderSchedule.formatDate(nextDose),
                time, "false", "1", "Day", "true");
        try (ReminderDatabase database = new ReminderDatabase(context)) {
            reminder.setID(database.addReminder(reminder));
        }
        return reminder;
    }

    private ShadowAlarmManager.ScheduledAlarm onlyAlarm() {
        assertEquals(1, alarms.getScheduledAlarms().size());
        return alarms.getScheduledAlarms().get(0);
    }

    private void assertReminderPayload(ShadowAlarmManager.ScheduledAlarm alarm, Reminder reminder) {
        assertEquals(AlarmManager.RTC_WAKEUP, alarm.getType());
        assertEquals(nextDose.getTimeInMillis(), alarm.getTriggerAtMs());
        assertTrue(alarm.isAllowWhileIdle());
        ShadowPendingIntent operation = Shadow.extract(alarm.operation);
        Intent intent = operation.getSavedIntent();
        assertEquals(String.valueOf(reminder.getID()), intent.getStringExtra(ReminderEditActivity.EXTRA_REMINDER_ID));
        assertEquals(ReminderSchedule.format(nextDose), intent.getStringExtra(AlarmReceiver.EXTRA_SCHEDULED_AT));
        try (ReminderDatabase database = new ReminderDatabase(context)) {
            assertEquals(reminder.getTitle(), database.getReminder(reminder.getID()).getTitle());
        }
    }

    // Robolectric's default shadow reports permission state without enforcing it.
    @Implements(AlarmManager.class)
    public static class PermissionCheckingAlarmManager extends ShadowAlarmManager {
        boolean rejectExactAlarm;

        @Override
        @Implementation
        protected void setAlarmClock(AlarmManager.AlarmClockInfo info, PendingIntent operation) {
            if (rejectExactAlarm || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !canScheduleExactAlarms())) {
                throw new SecurityException("Exact alarms are not allowed");
            }
            super.setAlarmClock(info, operation);
        }
    }
}
