package medichine.mediacationalert.mytherapy.wear;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import medichine.mediacationalert.mytherapy.companion.CompanionLink;

public final class WatchReceiver extends BroadcastReceiver {
    static final String ACTION = "medichine.mediacationalert.mytherapy.wear.GROUP_ACTION";
    static final String DISMISS = "medichine.mediacationalert.mytherapy.wear.DISMISS_ALARM";

    @Override public void onReceive(Context context, Intent intent) {
        Context app = context.getApplicationContext();
        String action = intent.getAction();
        if (DISMISS.equals(action)) {
            WatchRingService.dismiss(intent.getStringExtra(WatchAlarms.EXTRA_ALARM_TAG));
            return;
        }
        long trigger = intent.getLongExtra(WatchAlarms.EXTRA_TRIGGER, 0);
        PendingResult pending = goAsync();
        long at = System.currentTimeMillis();
        // Alarm delivery must complete during the system's wake and foreground-service exemption.
        (trigger == 0 ? WatchRuntime.WORK : WatchRuntime.REMINDERS).execute(() -> {
            try {
                if (ACTION.equals(action)) {
                    WatchRuntime.click(app, intent.getStringExtra("pair"), intent.getStringExtra("stamp"),
                            intent.getStringExtra("verb"), intent.getIntExtra("minutes", 0),
                            intent.getIntArrayExtra("ids"), at);
                } else if (trigger == 0 && !CompanionLink.ACTION_CHANGED.equals(action)) {
                    // A housekeeping timer or a system event may have removed or retimed the alarms.
                    WatchAlarms.forgetSchedule();
                }
                if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
                    WatchAlarms.forgetDisplayed(app);
                    CompanionLink.refresh(app);
                }
                WatchRuntime.reconcile(app, trigger);
            } catch (Exception e) {
                Log.e("WatchAlarm", "Could not reconcile reminders", e);
            } finally { pending.finish(); }
        });
    }
}
