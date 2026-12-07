package medichine.mediacationalert.mytherapy.wear;

import android.app.NotificationManager;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.media.ToneGenerator;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;

final class WatchAlarmFeedback {
    static final AudioAttributes ALARM_AUDIO = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
    private static final long[] PULSES = {0, 750, 400, 750, 600, 750, 900};

    private Ringtone ringtone;
    private ToneGenerator tone;
    private Vibrator vibrator;
    private PowerManager.WakeLock wakeLock;

    boolean start(Context context, int duration, boolean sustained) {
        if (!allowsAlarms(context.getSystemService(NotificationManager.class))) return false;

        wakeLock = context.getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MyTherapy:watchAlarm");
        wakeLock.acquire(duration + 1_000L);
        startVibration(context, sustained);
        startSound(context, duration, sustained);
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

    private void startSound(Context context, int duration, boolean sustained) {
        // The local tone also has a native time limit when a background service cannot start.
        try {
            if (!allowsSound(context)) return;
            if (sustained && playSystemAlarm(context)) return;
            tone = new ToneGenerator(AudioManager.STREAM_ALARM, ToneGenerator.MAX_VOLUME);
            if (tone.startTone(ToneGenerator.TONE_CDMA_MED_L, duration)) return;
        } catch (RuntimeException e) {
            Log.w("WatchAlarm", "Could not play watch alarm tone", e);
        }
        releaseTone();
    }

    static boolean allowsSound(Context context) {
        AudioManager audio = context.getSystemService(AudioManager.class);
        return audio != null && audio.getRingerMode() == AudioManager.RINGER_MODE_NORMAL
                && !audio.isStreamMute(AudioManager.STREAM_NOTIFICATION)
                && audio.getStreamVolume(AudioManager.STREAM_NOTIFICATION) > 0
                && audio.getStreamVolume(AudioManager.STREAM_ALARM) > 0;
    }

    private boolean playSystemAlarm(Context context) {
        try {
            Uri sound = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM);
            if (sound == null) return false;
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

    void stop() {
        if (vibrator != null) {
            vibrator.cancel();
            vibrator = null;
        }
        stopRingtone();
        releaseTone();
        if (wakeLock != null) {
            if (wakeLock.isHeld()) wakeLock.release();
            wakeLock = null;
        }
    }
}
