package medichine.mediacationalert.mytherapy.wear;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

final class WatchAlarms {
    static final String CHANNEL = "doses";
    static final String POPUP_CHANNEL = "doses_vibration_only";
    static final String ALARM_ENTRY = "medichine.mediacationalert.mytherapy.wear.WatchAlarm";
    static final String EXTRA_TRIGGER = "trigger";
    static final String EXTRA_ALARM_TAG = "alarmTag";
    static final String EXTRA_DISMISSED_NOTIFICATION = "dismissedNotification";
    private static final String ALERTED = "alerted";
    private static final String DISMISSED = "dismissed";
    // A sync or app launch can reconcile a just-due dose before its timer is delivered.
    private static final long RECENT = 2 * DoseBook.MINUTE;
    private static final int DOSE = 11;
    private static final int PAIR = 12;
    private static final int REMINDER = 1, FALLBACK = 2, CLEANUP = 3, HANDOFF = 4;
    private static final int IMMUTABLE = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
    private static long armedReminder = -1;
    private static boolean armedExactly;

    static boolean exact(Context c) {
        return Build.VERSION.SDK_INT < 31 || c.getSystemService(AlarmManager.class).canScheduleExactAlarms();
    }

    private static PendingIntent timer(Context c, int id) {
        return PendingIntent.getBroadcast(c, id, new Intent(c, WatchReceiver.class), IMMUTABLE);
    }

    private static PendingIntent reminderTimer(Context c, int id, long trigger) {
        return PendingIntent.getBroadcast(c, id,
                new Intent(c, WatchReceiver.class).putExtra(EXTRA_TRIGGER, trigger), IMMUTABLE);
    }

    static synchronized void forgetSchedule() { armedReminder = -1; }

    static boolean isSystemNext(Context c, long next) {
        AlarmManager.AlarmClockInfo alarm = c.getSystemService(AlarmManager.class).getNextAlarmClock();
        return alarm != null && alarm.getTriggerTime() == next && open(c, "", "", false).equals(alarm.getShowIntent());
    }

    static synchronized void schedule(Context c, long next) {
        boolean canUseExact = next != 0 && exact(c);
        AlarmManager alarms = c.getSystemService(AlarmManager.class);
        // If another alarm hides ours, replacing the same PendingIntent is safe.
        if (next == armedReminder && canUseExact == armedExactly && (!canUseExact || isSystemNext(c, next))) return;
        armedReminder = -1;
        PendingIntent reminder = reminderTimer(c, REMINDER, next), fallback = reminderTimer(c, FALLBACK, next);
        if (next == 0) {
            alarms.cancel(reminder);
            alarms.cancel(fallback);
            armedReminder = 0;
            armedExactly = false;
            return;
        }
        // On Android 12+ revocation kills the process and removes its exact alarms.
        // Give the exact delivery time to replace this backup before it wakes the watch.
        if (canUseExact) {
            if (Build.VERSION.SDK_INT >= 31) {
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next + DoseBook.MINUTE, fallback);
            } else {
                alarms.cancel(fallback);
            }
            try {
                // Closely spaced audible reminders must also fire during Doze's allow-while-idle quota.
                alarms.setAlarmClock(new AlarmManager.AlarmClockInfo(next, open(c, "", "", false)), reminder);
                armedReminder = next;
                armedExactly = true;
                return;
            } catch (SecurityException ignored) {
                // Permission can be revoked between the check and the call.
            }
        }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, fallback);
        armedReminder = next;
        armedExactly = false;
    }

    static void cleanupAt(Context c, long midnight) {
        AlarmManager alarms = c.getSystemService(AlarmManager.class);
        PendingIntent cleanup = timer(c, CLEANUP);
        if (midnight == 0) alarms.cancel(cleanup);
        else alarms.set(AlarmManager.RTC, midnight, cleanup);
    }

    static void retryHandoff(Context c, boolean pending) {
        AlarmManager alarms = c.getSystemService(AlarmManager.class);
        PendingIntent retry = timer(c, HANDOFF);
        if (pending) {
            alarms.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 15 * DoseBook.MINUTE, retry);
        } else {
            alarms.cancel(retry);
        }
    }

    static void cancelTimers(Context c) {
        schedule(c, 0);
        cleanupAt(c, 0);
        retryHandoff(c, false);
    }

    static NotificationChannel channel(Context c) {
        NotificationManager manager = c.getSystemService(NotificationManager.class);
        NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
        if (channel != null) return channel;
        channel = new NotificationChannel(CHANNEL, "服药提醒", NotificationManager.IMPORTANCE_HIGH);
        channel.enableVibration(true);
        channel.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM), WatchAlarmFeedback.ALARM_AUDIO);
        manager.createNotificationChannel(channel);
        return manager.getNotificationChannel(CHANNEL);
    }

    private static NotificationChannel popupChannel(NotificationManager manager) {
        String name = "服药提醒弹窗";
        NotificationChannel channel = manager.getNotificationChannel(POPUP_CHANNEL);
        if (channel != null && name.contentEquals(channel.getName())) return channel;
        if (channel == null) {
            channel = new NotificationChannel(POPUP_CHANNEL, name, NotificationManager.IMPORTANCE_HIGH);
            channel.setSound(null, null);
        } else {
            channel.setName(name);
        }
        manager.createNotificationChannel(channel);
        return manager.getNotificationChannel(POPUP_CHANNEL);
    }

    static PendingIntent dismiss(Context c, String tag) {
        return dismiss(c, tag, null);
    }

    private static PendingIntent dismiss(Context c, String tag, String notification) {
        String identity = notification == null ? tag : notification;
        Intent intent = new Intent(c, WatchReceiver.class).setAction(WatchReceiver.DISMISS)
                .setData(Uri.fromParts("mytherapy-alarm", identity, null)).putExtra(EXTRA_ALARM_TAG, tag)
                .putExtra(EXTRA_DISMISSED_NOTIFICATION, notification);
        return PendingIntent.getBroadcast(c, 0, intent, IMMUTABLE);
    }

    static boolean notificationDismissed(Context c, String tag, String notification) {
        synchronized (WatchStore.class) {
            SharedPreferences shown = notificationPreferences(c);
            Set<String> dismissed = new HashSet<>(shown.getStringSet(DISMISSED, Collections.emptySet()));
            if (dismissed.add(notification)) shown.edit().putStringSet(DISMISSED, dismissed).apply();

            // Cancel a quiet update of this occurrence if it crossed the user's dismissal.
            PendingIntent deleted = dismiss(c, tag, notification);
            NotificationManager manager = c.getSystemService(NotificationManager.class);
            for (StatusBarNotification entry : manager.getActiveNotifications()) {
                if (entry.getId() != DOSE || !tag.equals(entry.getTag())) continue;
                if (!deleted.equals(entry.getNotification().deleteIntent)) return false;
                manager.cancel(tag, DOSE);
            }
            return true;
        }
    }

    private static PendingIntent open(Context c, String pair, String stamp, boolean snooze) {
        return open(c, pair, stamp, snooze, "");
    }

    private static PendingIntent open(Context c, String pair, String stamp, boolean snooze, String alarmTag) {
        Intent open = new Intent().setClassName(c, alarmTag.isEmpty() ? WatchActivity.class.getName() : ALARM_ENTRY)
                .setData(new Uri.Builder().scheme("mytherapy").authority("watch").appendPath(pair).appendPath(stamp)
                        .appendPath(snooze ? "delay" : "detail").appendPath(alarmTag).build())
                .putExtra("pair", pair).putExtra("stamp", stamp).putExtra("delay", snooze)
                .putExtra(EXTRA_ALARM_TAG, alarmTag);
        return PendingIntent.getActivity(c, 0, open, IMMUTABLE);
    }

    private static PendingIntent operation(Context c, String pair, DoseBook.Group group, DoseBook.Phase phase, String verb) {
        int[] ids = group.doses.stream().filter(d -> d.phase == phase).mapToInt(d -> d.id).toArray();
        Intent intent = new Intent(c, WatchReceiver.class).setAction(WatchReceiver.ACTION)
                .setData(new Uri.Builder().scheme("mytherapy").authority("action").appendPath(pair)
                        .appendPath(group.stamp).appendPath(verb).appendPath(java.util.Arrays.toString(ids)).build())
                .putExtra("pair", pair).putExtra("stamp", group.stamp).putExtra("verb", verb).putExtra("ids", ids);
        return PendingIntent.getBroadcast(c, 0, intent, IMMUTABLE);
    }

    private static String notificationTag(String pair, DoseBook.Group group, DoseBook.Phase phase) {
        return pair + "|" + group.stamp + "|" + phase.name();
    }

    private static String occurrence(String tag, DoseBook.Dose dose) {
        return tag + "|" + dose.id + "/" + dose.trigger;
    }

    private static boolean timely(DoseBook.Dose dose, long now, long trigger) {
        return dose.trigger == trigger || now - dose.trigger <= RECENT;
    }

    static long unalertedTrigger(Context c, String pair, DoseBook book, long now, long trigger, boolean catchUp) {
        SharedPreferences shown = notificationPreferences(c);
        Set<String> alerted = shown.getStringSet(ALERTED, Collections.emptySet());
        for (DoseBook.Group group : book.groups.values()) {
            for (DoseBook.Dose dose : group.doses) {
                if (dose.phase != DoseBook.Phase.DUE && dose.phase != DoseBook.Phase.REVIEW_DUE) continue;
                String tag = notificationTag(pair, group, dose.phase);
                if ((timely(dose, now, trigger) || (catchUp && !shown.contains(tag)))
                        && !alerted.contains(occurrence(tag, dose))) {
                    return dose.trigger;
                }
            }
        }
        return 0;
    }

    static void display(Context c, String pair, DoseBook book, long now, long trigger, boolean allowRinging) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        SharedPreferences shown = notificationPreferences(c);
        Map<String, String> active = new HashMap<>();
        Map<String, Notification> posted = new HashMap<>();
        for (StatusBarNotification entry : nm.getActiveNotifications()) {
            if (entry.getId() == DOSE) posted.put(entry.getTag(), entry.getNotification());
        }
        Set<String> due = new HashSet<>();
        Set<String> previouslyAlerted = shown.getStringSet(ALERTED, Collections.emptySet());
        Set<String> previouslyDismissed = shown.getStringSet(DISMISSED, Collections.emptySet());
        Set<String> alerted = new HashSet<>();
        Set<String> dismissed = new HashSet<>();
        boolean alarmRequested = false;
        NotificationChannel channel = channel(c);
        boolean notify = nm.areNotificationsEnabled() && channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
        for (DoseBook.Group group : book.groups.values()) {
            for (DoseBook.Phase phase : new DoseBook.Phase[]{DoseBook.Phase.DUE, DoseBook.Phase.REVIEW_DUE}) {
                String tag = notificationTag(pair, group, phase);
                StringBuilder body = new StringBuilder();
                StringBuilder membership = new StringBuilder();
                boolean newAlarm = false;
                for (DoseBook.Dose dose : group.doses) {
                    if (dose.phase != phase) continue;
                    if (body.length() > 0) body.append("\n");
                    body.append(dose.label());
                    membership.append(dose.id).append('/').append(dose.trigger).append(',');
                    String occurrence = occurrence(tag, dose);
                    if (previouslyAlerted.contains(occurrence)) alerted.add(occurrence);
                    else if (timely(dose, now, trigger)) {
                        alerted.add(occurrence);
                        newAlarm = true;
                    }
                }
                if (body.length() == 0) continue;
                due.add(tag);
                String notification = tag + "|" + membership;
                boolean hidden = previouslyDismissed.contains(notification);
                if (hidden) dismissed.add(notification);
                boolean ring = allowRinging && newAlarm && !alarmRequested && !hidden;
                if (ring) {
                    alarmRequested = true;
                    WatchRingService.start(c, tag);
                }
                if (!notify) continue;
                String fingerprint = membership + body.toString();
                active.put(tag, fingerprint);
                if (hidden) continue;
                boolean ringing = ring || tag.equals(WatchRingService.ringingTag());
                Notification previous = posted.get(tag);
                boolean finished = previous != null && Notification.CATEGORY_ALARM.equals(previous.category) && !ringing;
                if (!newAlarm && previous != null && !finished && fingerprint.equals(shown.getString(tag, ""))) {
                    continue;
                }
                String title = group.stamp.substring(group.stamp.indexOf(' ') + 1)
                        + (phase == DoseBook.Phase.DUE ? "  待服药" : "  待复核服药");
                PendingIntent openDose = open(c, pair, group.stamp, false, ringing ? tag : "");
                // The playback service owns the sound. Full-screen intents need a high, ungrouped channel.
                NotificationChannel deliveryChannel = channel;
                if (ringing && channel.getImportance() >= NotificationManager.IMPORTANCE_HIGH) {
                    NotificationChannel popup = popupChannel(nm);
                    Uri sound = popup.getSound();
                    if (popup.getImportance() >= NotificationManager.IMPORTANCE_HIGH
                            && (sound == null || Uri.EMPTY.equals(sound))) deliveryChannel = popup;
                }
                Notification.Builder note = new Notification.Builder(c, deliveryChannel.getId())
                        .setSmallIcon(R.drawable.ic_dose).setContentTitle(title).setContentText(body)
                        .setStyle(new Notification.BigTextStyle().bigText(body)).setLocalOnly(true)
                        .setCategory(ringing ? Notification.CATEGORY_ALARM : Notification.CATEGORY_REMINDER)
                        .setVisibility(Notification.VISIBILITY_PRIVATE)
                        .setOnlyAlertOnce(!ring).setContentIntent(openDose)
                        .setDeleteIntent(dismiss(c, tag, notification));
                if (deliveryChannel != channel) {
                    note.setFullScreenIntent(openDose, true);
                } else {
                    note.setGroup("quiet_doses").setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY);
                }
                if (phase == DoseBook.Phase.DUE) {
                    note.addAction(R.drawable.ic_dose, "已服药", operation(c, pair, group, phase, "take"))
                            .addAction(R.drawable.ic_dose, "跳过", operation(c, pair, group, phase, "skip"))
                            .addAction(R.drawable.ic_dose, "延后", open(c, pair, group.stamp, true));
                } else {
                    note.addAction(R.drawable.ic_dose, "已复核", operation(c, pair, group, phase, "review"));
                }
                nm.notify(tag, DOSE, note.build());
            }
        }
        for (String tag : posted.keySet()) {
            if (!active.containsKey(tag)) nm.cancel(tag, DOSE);
        }
        WatchRingService.retain(due);
        Map<String, ?> previous = shown.getAll();
        int storedKeys = active.size() + (alerted.isEmpty() ? 0 : 1) + (dismissed.isEmpty() ? 0 : 1);
        if (previous.size() != storedKeys || !previous.entrySet().containsAll(active.entrySet())
                || !previouslyAlerted.equals(alerted) || !previouslyDismissed.equals(dismissed)) {
            SharedPreferences.Editor edit = shown.edit().clear();
            for (Map.Entry<String, String> entry : active.entrySet()) edit.putString(entry.getKey(), entry.getValue());
            if (!alerted.isEmpty()) edit.putStringSet(ALERTED, alerted);
            if (!dismissed.isEmpty()) edit.putStringSet(DISMISSED, dismissed);
            edit.apply();
        }
    }

    static void pairing(Context c, String code) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (code.isEmpty()) {
            nm.cancel(PAIR);
            return;
        }
        if (!nm.areNotificationsEnabled()) return;
        nm.createNotificationChannel(new NotificationChannel("pairing", "配对请求", NotificationManager.IMPORTANCE_DEFAULT));
        nm.notify(PAIR, new Notification.Builder(c, "pairing").setSmallIcon(R.drawable.ic_dose)
                .setContentTitle("手机请求配对").setContentText("打开核对配对码")
                .setContentIntent(open(c, "", "", false)).setLocalOnly(true).setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE).build());
    }

    static void clear(Context c) {
        cancelTimers(c);
        WatchRingService.retain(Collections.emptySet());
        c.getSystemService(NotificationManager.class).cancelAll();
        forgetDisplayed(c);
    }

    static void forgetDisplayed(Context c) {
        notificationPreferences(c).edit().clear().apply();
    }

    private static SharedPreferences notificationPreferences(Context c) {
        return c.getSharedPreferences("watch_notifications", Context.MODE_PRIVATE);
    }
}
