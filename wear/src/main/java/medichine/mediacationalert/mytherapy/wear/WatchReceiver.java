package medichine.mediacationalert.mytherapy.wear;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import medichine.mediacationalert.mytherapy.companion.CompanionLink;

public final class WatchReceiver extends BroadcastReceiver {
    static final String ACTION = "medichine.mediacationalert.mytherapy.wear.GROUP_ACTION";

    @Override public void onReceive(Context context, Intent intent) {
        Context app = context.getApplicationContext();
        PendingResult pending = goAsync();
        long at = System.currentTimeMillis();
        WatchRuntime.WORK.execute(() -> {
            try {
                if (ACTION.equals(intent.getAction())) {
                    WatchRuntime.click(app, intent.getStringExtra("pair"), intent.getStringExtra("stamp"),
                            intent.getStringExtra("verb"), intent.getIntExtra("minutes", 0),
                            intent.getIntArrayExtra("ids"), at);
                }
                if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction()) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) {
                    WatchAlarms.forgetDisplayed(app);
                    CompanionLink.refresh(app);
                }
                WatchRuntime.reconcile(app);
            } catch (Exception e) {
                Log.e("WatchAlarm", "Could not reconcile reminders", e);
            } finally { pending.finish(); }
        });
    }
}
