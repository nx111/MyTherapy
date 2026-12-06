package medichine.mediacationalert.mytherapy.companion;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Dialog;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.database.Cursor;
import android.os.Looper;
import android.util.Base64;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.google.android.gms.wearable.CapabilityInfo;
import com.google.android.gms.wearable.MessageEvent;
import com.google.android.gms.wearable.Node;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBuild;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.util.ReflectionHelpers;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import medichine.mediacationalert.mytherapy.R;
import medichine.mediacationalert.mytherapy.activity.MainActivity;
import medichine.mediacationalert.mytherapy.activity.WatchPairingActivity;
import medichine.mediacationalert.mytherapy.utils.PhoneCompanionData;
import medichine.mediacationalert.mytherapy.utils.Reminder;
import medichine.mediacationalert.mytherapy.utils.ReminderDatabase;
import medichine.mediacationalert.mytherapy.utils.ReminderSchedule;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 31)
public class PhonePairingTest {
    @After public void closePhoneRuntime() throws InterruptedException {
        // Each Robolectric test has a new application and database directory.
        LinkRuntime runtime = ReflectionHelpers.getStaticField(LinkRuntime.class, "instance");
        if (runtime == null) return;
        ScheduledThreadPoolExecutor worker = ReflectionHelpers.getField(runtime, "worker");
        worker.shutdownNow();
        assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        runtime.protocol.db.close();
        ReflectionHelpers.setStaticField(LinkRuntime.class, "instance", null);
    }

    @Test public void legacyPeriodicRetryBecomesOneBackedOffJobUntilTheQueueDrains() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        try (LinkStore store = new LinkStore(app, "companion-v1.db")) {
            new LinkProtocol(store, false, "phone").request("watch", "Watch", 1, "Account", System.currentTimeMillis());
        }
        JobScheduler jobs = app.getSystemService(JobScheduler.class);
        jobs.schedule(new JobInfo.Builder(LinkRuntime.JOB, new ComponentName(app, CompanionRetryService.class))
                .setPeriodic(15 * 60_000L).setPersisted(true).build());
        PhoneCompanionService service = Robolectric.buildService(PhoneCompanionService.class).create().get();
        try {
            LinkRuntime runtime = LinkRuntime.get(app);
            CompletableFuture<Boolean> pending = new CompletableFuture<>();
            runtime.job(pending::complete);
            assertTrue(pending.get(5, TimeUnit.SECONDS));
            JobInfo retry = jobs.getPendingJob(LinkRuntime.JOB);
            assertFalse(retry.isPeriodic());
            assertTrue(retry.isPersisted());
            assertEquals(15 * 60_000L, retry.getMinLatencyMillis());
            assertEquals(JobInfo.BACKOFF_POLICY_EXPONENTIAL, retry.getBackoffPolicy());

            String pair = CompanionLink.pendingId(app);
            CompanionLink.cancelPair(app, pair);
            deliver(service, "watch", LinkProtocol.object("op", "revoked", "id", pair));
            assertNull(jobs.getPendingJob(LinkRuntime.JOB));
            CompletableFuture<Boolean> drained = new CompletableFuture<>();
            runtime.job(drained::complete);
            assertFalse(drained.get(5, TimeUnit.SECONDS));
        } finally {
            service.onDestroy();
        }
    }

    @Test public void watchPullAfterPairingGetsOnlyTheBoundAccountsPlans() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        int boundAccount;
        try (ReminderDatabase db = new ReminderDatabase(app)) {
            boundAccount = db.getCurrentAccountId();
            String today = ReminderSchedule.formatDate(Calendar.getInstance());
            db.addReminder(new Reminder("Bound plan", today, "8:00", "false", "1", "Day", "true"));
            db.setCurrentAccountId(db.addAccount("Another profile"));
            db.addReminder(new Reminder("Other plan", today, "9:00", "false", "1", "Day", "true"));
        }
        PhoneCompanionService service = Robolectric.buildService(PhoneCompanionService.class).create().get();
        CompanionLink.requestPair(app, "watch-7", "Galaxy Watch7", boundAccount, "Bound account");
        String pair = CompanionLink.pendingId(app);
        String code = CompanionLink.pendingCode(app);
        assertTrue(code.matches("[0-9]{6}"));
        deliver(service, "watch-7", new JSONObject().put("op", "accept").put("id", pair).put("code", code));
        deliver(service, "watch-7", new JSONObject().put("op", "bound").put("id", pair));
        assertEquals(pair, CompanionLink.pairId(app));
        LinkRuntime runtime = LinkRuntime.get(app);
        runtime.edit(protocol -> protocol.reachability(false, false));
        PhoneCompanionData.setSimultaneousReminders(app, false);

        JSONObject pull = new JSONObject().put("op", "data").put("id", pair).put("seq", 1)
                .put("type", "pull").put("part", 0).put("count", 1)
                .put("body", Base64.encodeToString("{}".getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
        try (LinkStore store = new LinkStore(app, "companion-v1.db")) {
            deliver(service, "another-watch", pull);
            assertEquals(0, store.number("received"));
            assertEquals(0, store.number(CompanionLink.SNAPSHOT_PULL_SEQUENCE));
            runtime.edit(protocol -> protocol.reachability(true, true));
            deliver(service, "watch-7", pull);
            assertEquals(1, store.number("received"));
            try (Cursor c = store.read("SELECT body FROM outbox WHERE type='snapshot' ORDER BY seq DESC LIMIT 1")) {
                assertTrue(c.moveToFirst());
                JSONObject snapshot = new JSONObject(new String(c.getBlob(0), StandardCharsets.UTF_8));
                assertEquals(1, snapshot.getLong(CompanionLink.SNAPSHOT_PULL_SEQUENCE));
                assertFalse(snapshot.getBoolean(CompanionLink.SIMULTANEOUS_REMINDERS));
                JSONArray plans = snapshot.getJSONArray("plans");
                assertEquals(1, plans.length());
                assertEquals("Bound plan", plans.getJSONObject(0).getString("title"));
            }
        } finally {
            service.onDestroy();
        }
    }

    @Test @Config(qualifiers = "zh-rCN")
    public void settingsShowsPhoneModelOnlyAfterTheWatchConfirmsAndClearsItOnUnpair() throws Exception {
        ShadowBuild.setModel("SM-TestPhone");
        PhoneCompanionService service = Robolectric.buildService(PhoneCompanionService.class).create().get();
        try (ActivityController<MainActivity> page = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = page.get();
            ReflectionHelpers.callInstanceMethod(activity, "showAppSettingsDialog");
            Dialog settings = ShadowDialog.getLatestDialog();
            CompoundButton simultaneousReminders = (CompoundButton) findText(
                    settings.getWindow().getDecorView(), activity.getString(R.string.simultaneous_reminders));
            assertEquals(activity.getString(R.string.simultaneous_reminders), simultaneousReminders.getText());
            assertNotNull(simultaneousReminders.getCompoundDrawablesRelative()[0]);
            TextView reminderSummary = findText(settings.getWindow().getDecorView(),
                    activity.getString(R.string.simultaneous_reminders_summary));
            assertEquals(simultaneousReminders.getCompoundPaddingStart(), reminderSummary.getPaddingStart());
            assertTrue(simultaneousReminders.isChecked());
            assertFalse(simultaneousReminders.isEnabled());
            TextView row = findText(settings.getWindow().getDecorView(), "配对手表");
            String summary = "\n" + activity.getString(R.string.watch_settings_summary);
            assertEquals("配对手表" + summary, row.getText().toString());

            String pair = acceptOnWatch(service);
            shadowOf(Looper.getMainLooper()).idle();
            assertFalse(simultaneousReminders.isEnabled());
            assertEquals("配对手表" + summary, row.getText().toString());
            deliver(service, "old-watch", LinkProtocol.object("op", "bound", "id", pair));
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals("配对手表（已绑定 SM-TestPhone）" + summary, row.getText().toString());
            assertTrue(simultaneousReminders.isEnabled());

            CompanionLink.unpair(activity);
            shadowOf(Looper.getMainLooper()).idle();
            assertFalse(simultaneousReminders.isEnabled());
            assertEquals("配对手表" + summary, row.getText().toString());
            settings.dismiss();
        } finally {
            service.onDestroy();
        }
    }

    @Test public void repeatPairingRequiresConsentBeforeSelectingANewWatch() {
        PhoneCompanionService service = Robolectric.buildService(PhoneCompanionService.class).create().get();
        String pair = acceptOnWatch(service);
        deliver(service, "old-watch", LinkProtocol.object("op", "bound", "id", pair));
        String boundAccount;
        try (ReminderDatabase db = new ReminderDatabase(service)) {
            boundAccount = db.getCurrentAccountName();
            db.setCurrentAccountId(db.addAccount("Other account"));
        }
        try (ActivityController<WatchPairingActivity> page = Robolectric.buildActivity(WatchPairingActivity.class).setup()) {
            WatchPairingActivity activity = page.get();
            View root = activity.getWindow().getDecorView();
            AlertDialog prompt = (AlertDialog) ShadowDialog.getLatestDialog();
            assertTrue(prompt.isShowing());
            assertTrue(((TextView) prompt.findViewById(android.R.id.message)).getText().toString().contains("Old watch"));
            prompt.getButton(DialogInterface.BUTTON_NEGATIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(pair, CompanionLink.pairId(activity));
            assertEquals("", CompanionLink.pendingId(activity));

            findText(root, activity.getString(R.string.watch_pair_new)).performClick();
            prompt = (AlertDialog) ShadowDialog.getLatestDialog();
            prompt.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();
            Node next = new Node() {
                @Override public String getId() { return "new-watch"; }
                @Override public String getDisplayName() { return "New wearable"; }
                @Override public boolean isNearby() { return true; }
            };
            CapabilityInfo devices = new CapabilityInfo() {
                @Override public String getName() { return CompanionLink.WATCH_CAPABILITY; }
                @Override public Set<Node> getNodes() { return Collections.singleton(next); }
            };
            ReflectionHelpers.callInstanceMethod(activity, "showDevices",
                    ReflectionHelpers.ClassParameter.from(CapabilityInfo.class, devices));
            findText(root, next.getDisplayName()).performClick();
            assertTrue(CompanionLink.pendingCode(activity).matches("[0-9]{6}"));
            assertEquals(boundAccount, CompanionLink.pendingAccountName(activity));
            assertEquals(pair, CompanionLink.pairId(activity));
            findText(root, activity.getString(R.string.cancel)).performClick();
            assertEquals("", CompanionLink.pendingId(activity));
            assertEquals(pair, CompanionLink.pairId(activity));
        } finally {
            service.onDestroy();
        }
    }

    private static TextView findText(View root, String text) {
        ArrayList<View> matches = new ArrayList<>();
        root.findViewsWithText(matches, text, View.FIND_VIEWS_WITH_TEXT);
        assertEquals(text, 1, matches.size());
        return (TextView) matches.get(0);
    }

    private static String acceptOnWatch(PhoneCompanionService service) {
        int account;
        try (ReminderDatabase db = new ReminderDatabase(service)) {
            account = db.getCurrentAccountId();
        }
        CompanionLink.requestPair(service, "old-watch", "Old watch", account, "Account");
        String pair = CompanionLink.pendingId(service);
        deliver(service, "old-watch", LinkProtocol.object("op", "accept", "id", pair,
                "code", CompanionLink.pendingCode(service)));
        return pair;
    }

    private static void deliver(PhoneCompanionService service, String node, JSONObject frame) {
        service.onMessageReceived(new MessageEvent() {
            @Override public int getRequestId() { return 1; }
            @Override public String getSourceNodeId() { return node; }
            @Override public String getPath() { return CompanionLink.MESSAGE_PATH; }
            @Override public byte[] getData() { return frame.toString().getBytes(StandardCharsets.UTF_8); }
        });
    }
}
