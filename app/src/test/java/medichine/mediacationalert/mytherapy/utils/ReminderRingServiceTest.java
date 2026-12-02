package medichine.mediacationalert.mytherapy.utils;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.Intent;
import android.media.AudioManager;
import android.os.Looper;
import android.os.Vibrator;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowVibrator;

import java.util.Calendar;
import java.util.concurrent.TimeUnit;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {31, 35})
public class ReminderRingServiceTest {
    private Application app;
    private AudioManager audioManager;
    private ShadowVibrator vibrator;
    private ServiceController<ReminderRingService> service;

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        vibrator = shadowOf(app.getSystemService(Vibrator.class));
        vibrator.setHasVibrator(true);
        new Prefs(app).setString(AlarmReceiver.PREF_REMINDER_RINGTONE_URI, "");
    }

    @After
    public void tearDown() {
        if (service != null) {
            service.destroy();
        }
    }

    @Test
    public void vibratesOnlyWhileAlarmVolumeIsBelowThreshold() {
        startReminder(50, 5);
        assertFalse(vibrator.isVibrating());

        setAlarmVolume(4);
        shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS);
        assertTrue(vibrator.isVibrating());

        setAlarmVolume(5);
        shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS);
        assertFalse(vibrator.isVibrating());
    }

    @Test
    public void lowVolumeVibrationStartsWithReminderAndStopsOnDestroy() {
        startReminder(50, 4);
        assertTrue(vibrator.isVibrating());

        service.destroy();
        service = null;
        shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS);
        assertFalse(vibrator.isVibrating());
    }

    @Test
    public void disabledThresholdDoesNotVibrate() {
        startReminder(0, 1);
        assertFalse(vibrator.isVibrating());
    }

    private void startReminder(int threshold, int volume) {
        new Prefs(app).setInt(ReminderRingService.PREF_LOW_VOLUME_VIBRATION_THRESHOLD, threshold);
        Calendar now = Calendar.getInstance();
        String time = now.get(Calendar.HOUR_OF_DAY) + ":" + now.get(Calendar.MINUTE);
        Reminder reminder = new Reminder("Medication", ReminderSchedule.formatDate(now),
                time, "false", "1", "Day", "true");
        try (ReminderDatabase database = new ReminderDatabase(app)) {
            database.addReminder(reminder);
        }
        ReminderRingService.start(app, ReminderSchedule.format(now));
        Intent intent = shadowOf(app).getNextStartedService();
        assertNotNull(intent);
        service = Robolectric.buildService(ReminderRingService.class, intent).create();
        audioManager = service.get().getSystemService(AudioManager.class);
        shadowOf(audioManager).setStreamMaxVolume(10);
        setAlarmVolume(volume);
        service.startCommand(0, 1);
    }

    private void setAlarmVolume(int volume) {
        audioManager.setStreamVolume(AudioManager.STREAM_ALARM, volume, 0);
    }
}
