package medichine.mediacationalert.mytherapy.wear;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.util.Set;

public final class WatchRingService extends Service {
    private static final String CHANNEL = "ringing";
    private static final String REQUEST = "request";
    private static final int NOTIFICATION = 13;
    private static final int RING_MILLIS = 30_000;
    private static final int SHORT_RING_MILLIS = 6_000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static WatchRingService running;
    private static String requestedTag;
    private static String deferredTag;
    private static String shortRingTag;
    private static WatchAlarmFeedback shortRing;
    private static long deferredUntil;
    private static int request;

    private Runnable timeout;
    private int currentRequest;
    private final WatchAlarmFeedback feedback = new WatchAlarmFeedback();

    static synchronized void start(Context context, String tag) {
        deferredTag = null;
        Intent intent = new Intent(context, WatchRingService.class).putExtra(WatchAlarms.EXTRA_ALARM_TAG, tag)
                .putExtra(REQUEST, request + 1);
        try {
            context.startForegroundService(intent);
            requestedTag = tag;
            request++;
        } catch (IllegalStateException | SecurityException e) {
            // Inexact delivery may not be allowed to start a foreground service on Android 12+.
            deferredTag = tag;
            deferredUntil = SystemClock.elapsedRealtime() + RING_MILLIS;
            Context app = context.getApplicationContext();
            MAIN.post(() -> startShortRing(app, tag));
            Log.w("WatchAlarm", "Could not start alarm playback", e);
        }
    }

    private static synchronized void startShortRing(Context app, String tag) {
        if (!tag.equals(deferredTag) || SystemClock.elapsedRealtime() >= deferredUntil) return;
        stopShortRing();
        WatchAlarmFeedback playback = new WatchAlarmFeedback();
        try {
            if (!playback.start(app, SHORT_RING_MILLIS, false)) return;
            shortRing = playback;
            shortRingTag = tag;
            WatchRuntime.changed(app);
            MAIN.postDelayed(() -> {
                synchronized (WatchRingService.class) {
                    if (shortRing != playback) return;
                    if (tag.equals(deferredTag)) deferredTag = null;
                    try { WatchRuntime.restoreAfterPlayback(app); }
                    finally { stopShortRing(); }
                }
                WatchRuntime.changed(app);
            }, SHORT_RING_MILLIS);
        } catch (RuntimeException e) {
            playback.stop();
            Log.w("WatchAlarm", "Could not play short watch alarm", e);
        }
    }

    private static void stopShortRing() {
        if (shortRing == null) return;
        shortRing.stop();
        shortRing = null;
        shortRingTag = null;
    }

    static synchronized void retryWhenVisible(Context context, String tag) {
        if (!tag.equals(deferredTag)) return;
        if (SystemClock.elapsedRealtime() < deferredUntil) start(context, tag);
        deferredTag = null;
    }

    static synchronized void retain(Set<String> activeTags) {
        if (deferredTag != null && !activeTags.contains(deferredTag)) dismiss(deferredTag);
        if (shortRingTag != null && !activeTags.contains(shortRingTag)) dismiss(shortRingTag);
        if (requestedTag != null && !activeTags.contains(requestedTag)) dismiss(requestedTag);
    }

    static synchronized String ringingTag() { return requestedTag == null ? shortRingTag : requestedTag; }

    static synchronized void dismiss(String tag) {
        if (tag == null) return;
        if (tag.equals(deferredTag)) deferredTag = null;
        if (tag.equals(shortRingTag)) MAIN.post(() -> {
            synchronized (WatchRingService.class) {
                if (tag.equals(shortRingTag)) stopShortRing();
            }
        });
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
                .setContentTitle("用药提醒进行中").setOngoing(true).setLocalOnly(true)
                .setGroup(CHANNEL).setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
                .addAction(R.drawable.ic_dose, "停止提醒", WatchAlarms.dismiss(this, tag)).build());

        synchronized (WatchRingService.class) {
            running = this;
            if (requestedTag == null || incoming != request) {
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            currentRequest = incoming;
            stopShortRing();
        }
        stopPlayback();
        try {
            if (feedback.start(this, RING_MILLIS, true)) {
                timeout = () -> {
                    synchronized (WatchRingService.class) {
                        if (incoming == request) requestedTag = null;
                    }
                    try { WatchRuntime.restoreAfterPlayback(this); }
                    finally {
                        stopPlayback();
                        stopSelf(startId);
                    }
                };
                MAIN.postDelayed(timeout, RING_MILLIS);
            } else stopSelf(startId);
        } catch (RuntimeException e) {
            Log.w("WatchAlarm", "Could not play watch alarm", e);
            stopPlayback();
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    private void stopPlayback() {
        if (timeout != null) {
            MAIN.removeCallbacks(timeout);
            timeout = null;
        }
        feedback.stop();
    }

    @Override public void onDestroy() {
        stopPlayback();
        stopForeground(STOP_FOREGROUND_REMOVE);
        synchronized (WatchRingService.class) {
            if (running == this) running = null;
            if (currentRequest == request) requestedTag = null;
        }
        WatchRuntime.changed(this);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
