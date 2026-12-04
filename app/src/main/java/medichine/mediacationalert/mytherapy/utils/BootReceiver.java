package medichine.mediacationalert.mytherapy.utils;

import android.app.AlarmManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                && !Intent.ACTION_TIME_CHANGED.equals(action)
                && !Intent.ACTION_TIMEZONE_CHANGED.equals(action)
                && !AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED.equals(action)) {
            return;
        }

        if (AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED.equals(action)
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AlarmManager alarmManager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (alarmManager == null || !alarmManager.canScheduleExactAlarms()) {
                return;
            }
        }

        AlarmReceiver alarmReceiver = new AlarmReceiver();
        try (ReminderDatabase rb = new ReminderDatabase(context)) {
            for (Reminder reminder : rb.getAllReminders()) {
                if ("true".equals(reminder.getActive())) {
                    alarmReceiver.scheduleReminderAfter(context, reminder, System.currentTimeMillis());
                }
            }
        }
        alarmReceiver.showDueReminderIfNeeded(context);
        alarmReceiver.reschedulePendingConfirmations(context);
    }
}
