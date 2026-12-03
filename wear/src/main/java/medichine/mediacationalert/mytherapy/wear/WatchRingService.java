package medichine.mediacationalert.mytherapy.wear;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.media.ToneGenerator;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.util.Set;

public final class WatchRingService extends Service {
    private static final String CHANNEL = "ringing";
    private static final String REQUEST = "request";
    private static final int NOTIFICATION = 13;
    private static final int RING_MILLIS = 30_000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static WatchRingService running;
    private static String requestedTag;
    private static String deferredTag;
    private static long deferredUntil;
    private static int request;

    private Runnable timeout;
    private int currentRequest;
    private Ringtone ringtone;
    private ToneGenerator tone;
    private PowerManager.WakeLock wakeLock;

    static synchronized void start(Context context, String tag) {
        deferredTag = null;
        Intent intent = new Intent(context, WatchRingService.class).putExtra(WatchAlarms.EXTRA_ALARM_TAG, tag)
                .putExtra(REQUEST, request + 1);
        try {
            context.startForegroundService(intent);
            requestedTag = tag;
            request++;
        } catch (IllegalStateException | SecurityException e) {
            // An inexact alarm can still post a notification, but may need a visible activity to ring.
            deferredTag = tag;
            deferredUntil = SystemClock.elapsedRealtime() + RING_MILLIS;
            Log.w("WatchAlarm", "Could not start alarm playback", e);
        }
    }

    static synchronized void retryWhenVisible(Context context, String tag) {
        if (!tag.equals(deferredTag)) return;
        if (SystemClock.elapsedRealtime() < deferredUntil) start(context, tag);
        deferredTag = null;
    }

    static synchronized void retain(Set<String> activeTags) {
        if (deferredTag != null && !activeTags.contains(deferredTag)) deferredTag = null;
        if (requestedTag != null && !activeTags.contains(requestedTag)) dismiss(requestedTag);
    }

    static synchronized void dismiss(String tag) {
        if (tag == null) return;
        if (tag.equals(deferredTag)) deferredTag = null;
        if (!tag.equals(requestedTag)) return;
        requestedTag = null;
        MAIN.post(() -> {
            synchronized (WatchRingService.class) {
                if (requestedTag == null && running != null) {
                    running.stopPlayback();
                    running.stopSelf();
                }
            }
        });
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String tag = intent == null ? null : intent.getStringExtra(WatchAlarms.EXTRA_ALARM_TAG);
        if (tag == null) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        int incoming = intent.getIntExtra(REQUEST, 0);
        NotificationManager notifications = getSystemService(NotificationManager.class);
        NotificationChannel status = new NotificationChannel(CHANNEL, "提醒响铃状态", NotificationManager.IMPORTANCE_LOW);
        status.setSound(null, null);
        notifications.createNotificationChannel(status);
        startForeground(NOTIFICATION, new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_dose)
                .setContentTitle("用药提醒正在响铃").setOngoing(true).setLocalOnly(true)
                .addAction(R.drawable.ic_dose, "停止响铃", WatchAlarms.dismiss(this, tag)).build());

        synchronized (WatchRingService.class) {
            running = this;
            if (requestedTag == null || incoming != request) {
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            currentRequest = incoming;
        }
        stopPlayback();
        try {
            if (play(notifications)) {
                timeout = () -> {
                    stopPlayback();
                    stopSelf(startId);
                };
                MAIN.postDelayed(timeout, RING_MILLIS);
            } else stopSelf(startId);
        } catch (RuntimeException e) {
            Log.w("WatchAlarm", "Could not play watch alarm", e);
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    private boolean play(NotificationManager notifications) {
        NotificationChannel doses = notifications.getNotificationChannel(WatchAlarms.CHANNEL);
        AudioManager audio = getSystemService(AudioManager.class);
        if (!notifications.areNotificationsEnabled() || doses == null
                || doses.getImportance() < NotificationManager.IMPORTANCE_DEFAULT || doses.getSound() == null
                || audio.getStreamVolume(AudioManager.STREAM_ALARM) == 0 || !allowsAlarms(notifications, doses)) {
            return false;
        }

        wakeLock = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MyTherapy:watchAlarm");
        wakeLock.acquire(RING_MILLIS + 1_000L);
        Uri sound = doses.getSound();
        int type = RingtoneManager.getDefaultType(sound);
        if (type < 0 || RingtoneManager.getActualDefaultRingtoneUri(this, type) != null) {
            ringtone = RingtoneManager.getRingtone(this, sound);
        }
        if (ringtone != null) {
            ringtone.setAudioAttributes(WatchAlarms.AUDIO);
            ringtone.setLooping(true);
            ringtone.play();
            return true;
        }

        // Some watches have a speaker but no default alarm ringtone installed.
        tone = new ToneGenerator(AudioManager.STREAM_ALARM, ToneGenerator.MAX_VOLUME);
        return tone.startTone(ToneGenerator.TONE_CDMA_MED_L, RING_MILLIS);
    }

    private static boolean allowsAlarms(NotificationManager manager, NotificationChannel channel) {
        int filter = manager.getCurrentInterruptionFilter();
        if (filter == NotificationManager.INTERRUPTION_FILTER_NONE) return false;
        return filter != NotificationManager.INTERRUPTION_FILTER_PRIORITY || channel.canBypassDnd()
                || (manager.getConsolidatedNotificationPolicy().priorityCategories
                        & NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS) != 0;
    }

    private void stopPlayback() {
        if (timeout != null) {
            MAIN.removeCallbacks(timeout);
            timeout = null;
        }
        if (ringtone != null) {
            ringtone.stop();
            ringtone = null;
        }
        if (tone != null) {
            tone.release();
            tone = null;
        }
        if (wakeLock != null) {
            if (wakeLock.isHeld()) wakeLock.release();
            wakeLock = null;
        }
    }

    @Override public void onDestroy() {
        stopPlayback();
        stopForeground(STOP_FOREGROUND_REMOVE);
        synchronized (WatchRingService.class) {
            if (running == this) running = null;
            if (currentRequest == request) requestedTag = null;
        }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
