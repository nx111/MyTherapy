package medichine.mediacationalert.mytherapy.wear;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.media.ToneGenerator;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;

final class WatchAlarmFeedback {
    static final AudioAttributes ALARM_AUDIO = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
    private static final long[] PULSES = {0, 750, 400, 750, 600, 750, 900};
    private static final long SOUND_CHECK_MILLIS = 500;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private Ringtone ringtone;
    private ToneGenerator tone;
    private Vibrator vibrator;
    private PowerManager.WakeLock wakeLock;
    private Runnable soundCheck;

    boolean start(Context context, int duration, boolean sustained) {
        NotificationManager notifications = context.getSystemService(NotificationManager.class);
        if (!allowsAlarms(notifications)) return false;

        wakeLock = context.getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MyTherapy:watchAlarm");
        wakeLock.acquire(duration + 1_000L);
        startVibration(context, sustained);
        startSound(context, notifications, duration, sustained);
        if (ringtone != null || tone != null) watchSoundSettings(context, notifications);
        if (vibrator != null || ringtone != null || tone != null) return true;
        stop();
        return false;
    }

    private void startVibration(Context context, boolean sustained) {
        try {
            Vibrator motor = context.getSystemService(Vibrator.class);
            if (motor == null || !motor.hasVibrator()) return;
            VibrationEffect effect = VibrationEffect.createWaveform(PULSES, sustained ? 0 : -1);
            if (Build.VERSION.SDK_INT >= 33) {
                motor.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM));
            } else {
                motor.vibrate(effect, ALARM_AUDIO);
            }
            vibrator = motor;
        } catch (RuntimeException e) {
            Log.w("WatchAlarm", "Could not vibrate for watch alarm", e);
        }
    }

    private void startSound(Context context, NotificationManager notifications, int duration, boolean sustained) {
        // The local tone also has a native time limit when a background service cannot start.
        try {
            Uri sound = reminderSound(context, notifications);
            if (sound == null) return;
            if (sustained && playRingtone(context, sound)) return;
            tone = new ToneGenerator(AudioManager.STREAM_ALARM, ToneGenerator.MAX_VOLUME);
            if (tone.startTone(ToneGenerator.TONE_CDMA_MED_L, duration)) return;
        } catch (RuntimeException e) {
            Log.w("WatchAlarm", "Could not play watch alarm tone", e);
        }
        releaseTone();
    }

    private static Uri reminderSound(Context context, NotificationManager notifications) {
        AudioManager audio = context.getSystemService(AudioManager.class);
        if (audio == null || audio.getRingerMode() != AudioManager.RINGER_MODE_NORMAL
                || audio.isStreamMute(AudioManager.STREAM_NOTIFICATION)
                || audio.getStreamVolume(AudioManager.STREAM_NOTIFICATION) <= 0
                || audio.getStreamVolume(AudioManager.STREAM_ALARM) <= 0
                || !notifications.areNotificationsEnabled()) return null;

        NotificationChannel channel = notifications.getNotificationChannel(WatchAlarms.CHANNEL);
        if (channel == null || channel.getImportance() < NotificationManager.IMPORTANCE_DEFAULT) return null;
        if (channel.getImportance() >= NotificationManager.IMPORTANCE_HIGH && isPopupMuted(notifications)) return null;

        Uri sound = channel.getSound();
        int defaultType = RingtoneManager.getDefaultType(sound);
        if (defaultType != -1) sound = RingtoneManager.getActualDefaultRingtoneUri(context, defaultType);
        return Uri.EMPTY.equals(sound) ? null : sound;
    }

    private static boolean isPopupMuted(NotificationManager notifications) {
        NotificationChannel channel = notifications.getNotificationChannel(WatchAlarms.POPUP_CHANNEL);
        if (channel == null) return false;
        Uri sound = channel.getSound();
        return channel.getImportance() < NotificationManager.IMPORTANCE_DEFAULT
                || (channel.hasUserSetSound() && (sound == null || Uri.EMPTY.equals(sound)));
    }

    private boolean playRingtone(Context context, Uri sound) {
        try {
            ringtone = RingtoneManager.getRingtone(context, sound);
            if (ringtone == null) return false;
            ringtone.setAudioAttributes(ALARM_AUDIO);
            ringtone.setLooping(true);
            ringtone.play();
            if (ringtone.isPlaying()) return true;
        } catch (RuntimeException e) {
            Log.w("WatchAlarm", "Could not play system alarm ringtone", e);
        }
        stopRingtone();
        return false;
    }

    private void watchSoundSettings(Context context, NotificationManager notifications) {
        soundCheck = new Runnable() {
            @Override public void run() {
                try {
                    if (allowsAlarms(notifications) && reminderSound(context, notifications) != null) {
                        MAIN.postDelayed(this, SOUND_CHECK_MILLIS);
                        return;
                    }
                } catch (RuntimeException e) {
                    Log.w("WatchAlarm", "Could not check watch sound settings", e);
                }
                stopSound();
            }
        };
        MAIN.postDelayed(soundCheck, SOUND_CHECK_MILLIS);
    }

    private static boolean allowsAlarms(NotificationManager manager) {
        int filter = manager.getCurrentInterruptionFilter();
        if (filter == NotificationManager.INTERRUPTION_FILTER_NONE) return false;
        return filter != NotificationManager.INTERRUPTION_FILTER_PRIORITY
                || (manager.getConsolidatedNotificationPolicy().priorityCategories
                        & NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS) != 0;
    }

    private void stopRingtone() {
        if (ringtone == null) return;
        ringtone.stop();
        ringtone = null;
    }

    private void releaseTone() {
        if (tone == null) return;
        tone.release();
        tone = null;
    }

    private void stopSound() {
        if (soundCheck != null) {
            MAIN.removeCallbacks(soundCheck);
            soundCheck = null;
        }
        stopRingtone();
        releaseTone();
    }

    void stop() {
        if (vibrator != null) {
            vibrator.cancel();
            vibrator = null;
        }
        stopSound();
        if (wakeLock != null) {
            if (wakeLock.isHeld()) wakeLock.release();
            wakeLock = null;
        }
    }
}
