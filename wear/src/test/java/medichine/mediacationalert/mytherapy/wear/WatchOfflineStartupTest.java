package medichine.mediacationalert.mytherapy.wear;

import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;

import medichine.mediacationalert.mytherapy.companion.CompanionLink;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, shadows = WatchOfflineStartupTest.Link.class,
        instrumentedPackages = {"medichine.mediacationalert.mytherapy.wear",
                "medichine.mediacationalert.mytherapy.companion"})
public class WatchOfflineStartupTest {
    @Implements(value = CompanionLink.class, isInAndroidSdk = false)
    public static class Link {
        @Implementation public static String pairId(Context c) { return "paired"; }
        @Implementation public static String pendingId(Context c) { return ""; }
        @Implementation public static String pendingCode(Context c) { return ""; }
        @Implementation public static String pendingAccountName(Context c) { return ""; }
        @Implementation public static String peerId(Context c) { return "phone"; }
        @Implementation public static String peerName(Context c) { return "手机"; }
        @Implementation public static String accountName(Context c) { return "测试"; }
        @Implementation public static boolean isDraining(Context c) { return false; }
        @Implementation public static int queued(Context c) { return 0; }
        @Implementation public static long requestSnapshot(Context c, String pair) { return 0; }
        @Implementation public static boolean sendIfPaired(Context c, String pair, String type, JSONObject payload) {
            return true;
        }
    }

    @Test public void cachedDoseCanBeOpenedAndSnoozedWhileSyncQueueIsBlocked() throws Exception {
        long now = LocalDateTime.of(2026, 1, 15, 8, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        assertTrue(SystemClock.setCurrentTimeMillis(now));
        JSONObject plan = new JSONObject().put("id", 7).put("title", "缓存药品").put("dose", 1)
                .put("date", "15/1/2026").put("end", "15/1/2026").put("times", "7:55").put("repeat", "false")
                .put("repeatType", "Day").put("active", "true");
        WatchStore store = new WatchStore(RuntimeEnvironment.getApplication());
        store.receive("paired", new JSONObject().put("plans", new JSONArray().put(plan))
                .put("states", new JSONArray()), now);

        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<?> sync = WatchRuntime.WORK.submit(() -> {
            blocked.countDown();
            release.await();
            return null;
        });
        ActivityController<WatchActivity> activity = null;
        try {
            assertTrue(blocked.await(10, TimeUnit.SECONDS));
            activity = Robolectric.buildActivity(WatchActivity.class).setup();
            render();
            View root = activity.get().getWindow().getDecorView();
            click(root, "缓存药品");
            click(root, "延后");
            click(root, "30 分钟");

            JSONObject saved = store.edits("paired").getJSONObject(0);
            assertFalse(saved.optBoolean("sent"));
            JSONObject action = saved.getJSONObject("payload");
            assertEquals("snooze", action.getString("action"));
            long clickedAt = action.getLong("at");
            assertEquals(now, Math.floorDiv(clickedAt, DoseBook.MINUTE) * DoseBook.MINUTE);
            assertEquals(clickedAt + 30 * DoseBook.MINUTE, action.getLong("until"));
            assertEquals(DoseBook.Phase.SNOOZED,
                    store.book("paired", now).groups.get("15/1/2026 7:55").doses.get(0).phase);

            click(root, "返回剂次");
            assertNotNull(button(root, "延后至 08:30"));
        } finally {
            if (activity != null) activity.pause().stop().destroy();
            release.countDown();
            sync.get(10, TimeUnit.SECONDS);
            WatchRuntime.WORK.submit(() -> {}).get(10, TimeUnit.SECONDS);
        }
    }

    @Test public void homeSettingsLinksToReminderNotificationsEvenWhenDisabled() throws Exception {
        ActivityController<WatchActivity> activity = Robolectric.buildActivity(WatchActivity.class).setup();
        try {
            WatchActivity watch = activity.get();
            View root = watch.getWindow().getDecorView();
            render();
            click(root, "设置\n测试 · 待同步 0");
            click(root, "设置提醒通知");
            Intent channelSettings = shadowOf(watch).getNextStartedActivity();
            assertNotNull(channelSettings);
            assertEquals(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, channelSettings.getAction());
            assertEquals(watch.getPackageName(), channelSettings.getStringExtra(Settings.EXTRA_APP_PACKAGE));
            assertEquals(WatchAlarms.CHANNEL, channelSettings.getStringExtra(Settings.EXTRA_CHANNEL_ID));

            click(root, "返回剂次");
            shadowOf(watch.getSystemService(NotificationManager.class)).setNotificationsEnabled(false);
            click(root, "设置\n测试 · 待同步 0");
            click(root, "设置提醒通知");
            Intent appSettings = shadowOf(watch).getNextStartedActivity();
            assertNotNull(appSettings);
            assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, appSettings.getAction());
            assertEquals(watch.getPackageName(), appSettings.getStringExtra(Settings.EXTRA_APP_PACKAGE));
        } finally { activity.pause().stop().destroy(); }
    }

    private static void click(View root, String text) throws Exception {
        Button target = button(root, text);
        assertNotNull("Missing button " + text, target);
        assertTrue(target.performClick());
        render();
    }

    private static void render() throws Exception {
        for (int i = 0; i < 3; i++) {
            WatchActivity.LOCAL.submit(() -> {}).get(10, TimeUnit.SECONDS);
            shadowOf(Looper.getMainLooper()).idle();
        }
    }

    private static Button button(View view, String text) {
        if (view instanceof Button && ((Button) view).getText().toString().contains(text)) return (Button) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                Button found = button(group.getChildAt(i), text);
                if (found != null) return found;
            }
        }
        return null;
    }
}
