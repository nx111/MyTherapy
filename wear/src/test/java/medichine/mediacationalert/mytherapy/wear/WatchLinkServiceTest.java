package medichine.mediacationalert.mytherapy.wear;

import android.content.Context;
import android.content.Intent;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.AlarmManager;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;

import medichine.mediacationalert.mytherapy.companion.CompanionLink;

import org.json.JSONObject;
import org.json.JSONArray;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.util.concurrent.TimeUnit;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, shadows = WatchLinkServiceTest.Link.class,
        instrumentedPackages = {"medichine.mediacationalert.mytherapy.companion"})
public class WatchLinkServiceTest {
    private static String today() {
        return DateTimeFormatter.ofPattern("d/M/uuuu", Locale.US)
                .format(Instant.ofEpochMilli(System.currentTimeMillis()).atZone(ZoneId.systemDefault()));
    }
    @Implements(value = CompanionLink.class, isInAndroidSdk = false)
    public static class Link {
        static String outboundPair, outboundType;
        static int count, drainAttempts, failAt, pulls;
        static long pullSequence;
        static Runnable beforePull;
        static Boolean phoneReachable;
        @Implementation public static void checkPhoneReachable(Context c, String pair,
                java.util.concurrent.Executor executor, java.util.function.Consumer<Boolean> result) {
            assertEquals("paired", pair);
            if (phoneReachable != null) executor.execute(() -> result.accept(phoneReachable));
        }
        @Implementation public static String pairId(Context c) { return "paired"; }
        @Implementation public static String pendingCode(Context c) { return ""; }
        @Implementation public static String pendingId(Context c) { return ""; }
        @Implementation public static String pendingAccountName(Context c) { return ""; }
        @Implementation public static String accountName(Context c) { return "测试"; }
        @Implementation public static String peerId(Context c) { return "phone"; }
        @Implementation public static String peerName(Context c) { return "手机"; }
        @Implementation public static int queued(Context c) { return count; }
        @Implementation public static boolean isDraining(Context c) { return false; }
        @Implementation public static boolean sendIfPaired(Context c, String pair, String type, JSONObject payload) {
            outboundPair = pair;
            outboundType = type;
            count++;
            return true;
        }
        @Implementation public static long requestSnapshot(Context c, String pair) {
            outboundPair = pair;
            outboundType = "pull";
            pulls++;
            if (beforePull != null) beforePull.run();
            return pullSequence;
        }
        @Implementation public static boolean sendBeforeUnpair(Context c, String pair, JSONObject payload) {
            assertEquals("paired", pair);
            return ++drainAttempts != failAt;
        }
    }

    @Test public void drainingFreezesJournalAndRetriesOnlyUnfinishedHandoffs() throws Exception {
        WatchLinkService service = Robolectric.buildService(WatchLinkService.class).get();
        WatchStore store = new WatchStore(service);
        store.clear();
        JSONObject empty = new JSONObject("{\"plans\":[],\"states\":[]}");
        long now = System.currentTimeMillis();
        String stamp = today() + " 0:00";
        store.receive("paired", empty, now);
        JSONObject action = new JSONObject().put("action", "take").put("ids", new JSONArray().put(7))
                .put("scheduledAt", stamp).put("at", now);
        store.record("paired", action);
        store.record("paired", action);
        Link.drainAttempts = 0;
        Link.failAt = 2;
        assertThrows(IllegalStateException.class, service::onPrepareUnpair);
        assertEquals(1, WatchRuntime.unsent(store.edits("paired")));
        store.receive("paired", empty, now);
        WatchStore reopened = new WatchStore(service);
        assertThrows(IllegalStateException.class, () -> reopened.record("paired", action));
        service.onPrepareUnpair();
        service.onPrepareUnpair();
        assertEquals(3, Link.drainAttempts);
        assertEquals(0, WatchRuntime.unsent(reopened.edits("paired")));
        service.onUnbound();
        assertFalse(reopened.closing("paired"));
    }

    private static Button button(View view, String text) {
        if (view instanceof Button && text.contentEquals(((Button) view).getText())) return (Button) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                Button found = button(group.getChildAt(i), text);
                if (found != null) return found;
            }
        }
        return null;
    }
    private static void render() throws Exception {
        // A dose write can schedule reminders and handoff, and their broadcasts can request another render.
        for (int i = 0; i < 4; i++) {
            WatchActivity.LOCAL.submit(() -> {}).get(10, TimeUnit.SECONDS);
            WatchRuntime.REMINDERS.submit(() -> {}).get(10, TimeUnit.SECONDS);
            WatchRuntime.WORK.submit(() -> {}).get(10, TimeUnit.SECONDS);
            shadowOf(android.os.Looper.getMainLooper()).idle();
        }
    }

    @Test public void dueNotificationOpensSnoozePickerAndOnlySelectionCommits() throws Exception {
        WatchLinkService service = Robolectric.buildService(WatchLinkService.class).get();
        WatchStore store = new WatchStore(service);
        store.clear();
        String date = today();
        JSONObject plan = new JSONObject().put("id", 7).put("title", "药").put("dose", 1)
                .put("date", date).put("end", date).put("times", "0:00").put("repeat", "false")
                .put("repeatType", "Day").put("active", "true");
        JSONObject snapshot = new JSONObject().put("plans", new JSONArray().put(plan)).put("states", new JSONArray());
        service.onPayload("snapshot", snapshot);
        finishPull();
        Notification n = service.getSystemService(NotificationManager.class).getActiveNotifications()[0].getNotification();
        Intent skip = shadowOf(n.actions[1].actionIntent).getSavedIntent();
        assertEquals(WatchReceiver.class.getName(), skip.getComponent().getClassName());
        assertEquals("skip", skip.getStringExtra("verb"));
        assertArrayEquals(new int[]{7}, skip.getIntArrayExtra("ids"));
        Intent picker = shadowOf(n.actions[2].actionIntent).getSavedIntent();
        ActivityController<WatchActivity> activity = Robolectric.buildActivity(WatchActivity.class, picker).setup();
        render();
        View root = activity.get().getWindow().getDecorView();
        for (int minutes : new int[]{10,20,30,60}) assertNotNull(button(root, minutes + " 分钟"));
        assertEquals(0, store.edits("paired").length());
        activity.get().onBackPressed();
        render();
        assertEquals(0, store.edits("paired").length());
        assertNull(button(root, "30 分钟"));
        Button snooze = button(root, "延迟");
        assertNotNull(snooze);
        assertTrue(snooze.performClick());
        render();
        Button thirtyMinutes = button(root, "30 分钟");
        assertNotNull(thirtyMinutes);
        assertTrue(thirtyMinutes.performClick());
        render();
        JSONObject saved = store.edits("paired").getJSONObject(0).getJSONObject("payload");
        assertEquals("snooze", saved.getString("action"));
        assertEquals(30 * DoseBook.MINUTE, saved.getLong("until") - saved.getLong("at"));
        DoseBook restored = new WatchStore(service).book("paired", saved.getLong("at"));
        assertEquals(DoseBook.Phase.SNOOZED, restored.groups.get(date + " 0:00").doses.get(0).phase);
        assertEquals(restored.nextWake, shadowOf(service.getSystemService(AlarmManager.class)).peekNextScheduledAlarm().triggerAtTime);
        activity.pause().stop().destroy();

        // Deliver the actual broadcast PendingIntent with no activity open.
        store.clear();
        service.onPayload("snapshot", snapshot);
        finishPull();
        Notification again = service.getSystemService(NotificationManager.class).getActiveNotifications()[0].getNotification();
        again.actions[1].actionIntent.send();
        render();
        JSONObject skipped = store.edits("paired").getJSONObject(0).getJSONObject("payload");
        assertEquals("skip", skipped.getString("action"));
        assertEquals(DoseBook.Phase.SKIPPED, new WatchStore(service).book("paired", skipped.getLong("at"))
                .groups.get(date + " 0:00").doses.get(0).phase);
        assertEquals(0, service.getSystemService(NotificationManager.class).getActiveNotifications().length);
    }

    @Test public void bindingRequestsSnapshotBeforeAnActivityIsOpened() throws Exception {
        WatchLinkService service = Robolectric.buildService(WatchLinkService.class).get();
        new WatchStore(service).clear();
        Link.pulls = 0;
        service.onLinkReady();
        finishPull();
        assertEquals("paired", Link.outboundPair);
        assertEquals("pull", Link.outboundType);
        assertEquals(1, Link.pulls);
        assertEquals(0, new WatchStore(service).received("paired"));
        service.onPayload("snapshot", new JSONObject("{\"plans\":[],\"states\":[]}"));
        assertTrue(new WatchStore(service).received("paired") > 0);
        service.onUnbound();
        assertEquals(0, new WatchStore(service).received("paired"));
    }

    private static void finishPull() throws Exception {
        WatchRuntime.PULLS.submit(() -> {}).get(10, TimeUnit.SECONDS);
        WatchRuntime.REMINDERS.submit(() -> {}).get(10, TimeUnit.SECONDS);
    }
}
