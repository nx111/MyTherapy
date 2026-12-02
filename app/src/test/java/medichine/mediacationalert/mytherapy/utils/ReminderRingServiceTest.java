package medichine.mediacationalert.mytherapy.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.media.AudioManager;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Looper;
import android.os.Vibrator;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowVibrator;
import org.robolectric.util.ReflectionHelpers;

import java.util.Calendar;
import java.util.concurrent.TimeUnit;

import medichine.mediacationalert.mytherapy.activity.MainActivity;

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
    }

    @After
    public void tearDown() {
        if (service != null) {
            service.destroy();
        }
    }

    @Test
    public void vibratesOnlyWhileAlarmVolumeIsBelowThreshold() {
        Prefs prefs = new Prefs(app);
        prefs.setInt(ReminderRingService.PREF_LOW_VOLUME_VIBRATION_THRESHOLD, 100);
        prefs.saveReminderRingtone(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM).toString(), 10);
        startReminder(8);
        assertFalse(vibrator.isVibrating());

        setAlarmVolume(7);
        shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS);
        assertTrue(vibrator.isVibrating());

        setAlarmVolume(8);
        shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS);
        assertFalse(vibrator.isVibrating());
    }

    @Test
    public void lowVolumeVibrationStartsWithReminderAndStopsOnDestroy() {
        new Prefs(app).saveReminderRingtone(
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM).toString(), 7);
        startReminder(5);
        assertTrue(vibrator.isVibrating());

        service.destroy();
        service = null;
        shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS);
        assertFalse(vibrator.isVibrating());
    }

    @Test
    public void missingReferenceAndPreviousThresholdDoNotEnableVibration() {
        startReminder(1);
        assertFalse(vibrator.isVibrating());
    }

    @Test
    public void previousThresholdStillAppliesUntilRingtoneIsSaved() {
        new Prefs(app).setInt(ReminderRingService.PREF_LOW_VOLUME_VIBRATION_THRESHOLD, 50);
        startReminder(4);
        assertTrue(vibrator.isVibrating());
    }

    @Test
    public void savingRingtoneRecordsAlarmVolumeAtPickerConfirmation() {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).create()) {
            MainActivity activity = controller.get();
            AudioManager audio = activity.getSystemService(AudioManager.class);
            ReflectionHelpers.callInstanceMethod(activity, "openRingtonePicker");
            Intent picker = shadowOf(activity).getNextStartedActivityForResult().intent;
            assertEquals(RingtoneManager.TYPE_ALARM, picker.getIntExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, 0));
            audio.setStreamVolume(AudioManager.STREAM_ALARM, 7, 0);
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, 3, 0);
            Uri sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
            shadowOf(activity).receiveResult(picker, Activity.RESULT_OK,
                    new Intent().putExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI, sound));

            assertEquals(7, new Prefs(app).getReminderAlarmVolume());
            assertEquals(sound, AlarmReceiver.getReminderSoundUri(app));
        }
    }

    private void startReminder(int volume) {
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
        audioManager.setRingerMode(AudioManager.RINGER_MODE_VIBRATE);
        shadowOf(audioManager).setStreamMaxVolume(10);
        setAlarmVolume(volume);
        service.startCommand(0, 1);
    }

    private void setAlarmVolume(int volume) {
        audioManager.setStreamVolume(AudioManager.STREAM_ALARM, volume, 0);
    }
}
