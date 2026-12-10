package medichine.mediacationalert.mytherapy.wear;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.app.AlarmManager;
import android.os.PowerManager;
import android.util.Log;

import medichine.mediacationalert.mytherapy.companion.CompanionLink;

public final class WatchReceiver extends BroadcastReceiver {
    static final String ACTION = "medichine.mediacationalert.mytherapy.wear.GROUP_ACTION";
    static final String DISMISS = "medichine.mediacationalert.mytherapy.wear.DISMISS_ALARM";

    @Override public void onReceive(Context context, Intent intent) {
        Context app = context.getApplicationContext();
        String action = intent.getAction();
        if (DISMISS.equals(action)) {
            String tag = intent.getStringExtra(WatchAlarms.EXTRA_ALARM_TAG);
            String notification = intent.getStringExtra(WatchAlarms.EXTRA_DISMISSED_NOTIFICATION);
            if (tag != null && (notification == null || WatchAlarms.notificationDismissed(app, tag, notification))) {
                WatchRingService.dismiss(tag);
            }
            return;
        }
        long trigger = intent.getLongExtra(WatchAlarms.EXTRA_TRIGGER, 0);
        PendingResult pending = goAsync();
        if (trigger != 0) {
            // The system's alarm wake lock only covers onReceive. Bridge the handoff to playback.
            PowerManager.WakeLock awake = app.getSystemService(PowerManager.class)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MyTherapy:alarmDelivery");
            awake.setReferenceCounted(false);
            awake.acquire(10_000);
            WatchRuntime.REMINDERS.execute(() -> WatchRuntime.alarm(app, trigger, () -> {
                try { pending.finish(); }
                finally { awake.release(); }
            }));
            return;
        }
        if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || Intent.ACTION_TIME_CHANGED.equals(action) || Intent.ACTION_TIMEZONE_CHANGED.equals(action)
                || AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED.equals(action)) {
            WatchRuntime.restore(app, action, pending::finish);
            return;
        }
        long at = System.currentTimeMillis();
        WatchRuntime.WORK.execute(() -> {
            try {
                if (ACTION.equals(action)) {
                    WatchRuntime.click(app, intent.getStringExtra("pair"), intent.getStringExtra("stamp"),
                            intent.getStringExtra("verb"), intent.getIntExtra("minutes", 0),
                            intent.getIntArrayExtra("ids"), at);
                } else if (!CompanionLink.ACTION_CHANGED.equals(action)) {
                    // A housekeeping timer or a system event may have removed or retimed the alarms.
                    WatchAlarms.forgetSchedule();
                }
                WatchRuntime.reconcile(app);
            } catch (Exception e) {
                Log.e("WatchAlarm", "Could not reconcile reminders", e);
            } finally { pending.finish(); }
        });
    }
}
