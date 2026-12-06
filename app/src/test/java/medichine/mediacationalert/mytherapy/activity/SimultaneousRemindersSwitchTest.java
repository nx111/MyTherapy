package medichine.mediacationalert.mytherapy.activity;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.os.Looper;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.TaskCompletionSource;
import com.google.android.gms.tasks.Tasks;
import com.google.android.gms.wearable.CapabilityClient.OnCapabilityChangedListener;
import com.google.android.gms.wearable.CapabilityInfo;
import com.google.android.gms.wearable.Node;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import medichine.mediacationalert.mytherapy.companion.CompanionLink;
import medichine.mediacationalert.mytherapy.utils.PhoneCompanionData;
import medichine.mediacationalert.mytherapy.utils.Prefs;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 31, shadows = SimultaneousRemindersSwitchTest.TestLink.class)
public class SimultaneousRemindersSwitchTest {
    @Implements(value = CompanionLink.class, isInAndroidSdk = false)
    public static class TestLink {
        static String pair;
        static String peer;
        static final LinkedBlockingQueue<JSONObject> snapshots = new LinkedBlockingQueue<>();

        @Implementation public static boolean isConfirmed(Context context) { return !pair.isEmpty(); }
        @Implementation public static String pairId(Context context) { return pair; }
        @Implementation public static String peerId(Context context) { return peer; }
        @Implementation public static int accountId(Context context) { return 1; }
        @Implementation public static boolean sendIfPaired(Context context, String pair, String type,
                                                           JSONObject snapshot) {
            snapshots.add(snapshot);
            return true;
        }
    }

    private static class TestCapabilities implements SimultaneousRemindersSwitch.WatchCapabilities {
        OnCapabilityChangedListener listener;
        TaskCompletionSource<CapabilityInfo> query;

        @Override public Task<Void> addListener(OnCapabilityChangedListener listener) {
            this.listener = listener;
            return Tasks.forResult(null);
        }

        @Override public void removeListener(OnCapabilityChangedListener listener) {
            this.listener = null;
        }

        @Override public Task<CapabilityInfo> getReachableWatches() {
            query = new TaskCompletionSource<>();
            return query.getTask();
        }

        void answerWith(String nodeId) {
            query.setResult(capability(nodeId));
            idle();
        }

        void reachabilityChanged() {
            listener.onCapabilityChanged(capability(null));
        }
    }

    private Context context;
    private TestCapabilities capabilities;
    private SimultaneousRemindersSwitch setting;

    @Before public void setUp() {
        TestLink.pair = "";
        TestLink.peer = "";
        TestLink.snapshots.clear();
        context = RuntimeEnvironment.getApplication();
        capabilities = new TestCapabilities();
        setting = new SimultaneousRemindersSwitch(context, capabilities);
    }

    @After public void stopWatching() {
        setting.stopWatching();
    }

    @Test public void startsCheckedButRequiresTheConfirmedBoundWatchToBeReachable() throws Exception {
        setting.startWatching();
        idle();
        assertTrue(setting.isChecked());
        assertFalse(setting.isEnabled());
        assertNull(capabilities.query);

        TestLink.pair = "binding";
        TestLink.peer = "bound-watch";
        setting.bindingChanged();
        assertFalse(setting.isEnabled());
        capabilities.answerWith("different-watch");
        assertFalse(setting.isEnabled());
        setting.performClick();
        assertTrue(setting.isChecked());
        assertTrue(new Prefs(context).getSimultaneousReminders());

        capabilities.reachabilityChanged();
        capabilities.answerWith("bound-watch");
        assertTrue(setting.isEnabled());
        PhoneCompanionData.publish(context);
        assertPublishedValue(true);

        setting.performClick();
        assertFalse(setting.isChecked());
        assertFalse(new Prefs(context).getSimultaneousReminders());
        assertPublishedValue(false);

        setting.performClick();
        assertTrue(setting.isChecked());
        assertTrue(new Prefs(context).getSimultaneousReminders());
        assertPublishedValue(true);

        setting.performClick();
        assertPublishedValue(false);

        TestLink.pair = "";
        setting.bindingChanged();
        assertFalse(setting.isEnabled());
        assertFalse(setting.isChecked());
    }

    @Test public void disconnectAndReconnectPreserveOffAndIgnoreOutdatedResults() {
        PhoneCompanionData.setSimultaneousReminders(context, false);
        TestLink.pair = "binding";
        TestLink.peer = "bound-watch";
        setting.startWatching();
        idle();
        capabilities.answerWith("bound-watch");
        assertTrue(setting.isEnabled());
        assertFalse(setting.isChecked());

        capabilities.reachabilityChanged();
        TaskCompletionSource<CapabilityInfo> oldQuery = capabilities.query;
        capabilities.reachabilityChanged();
        capabilities.answerWith(null);
        oldQuery.setResult(capability("bound-watch"));
        idle();
        assertFalse(setting.isEnabled());
        assertFalse(setting.isChecked());

        capabilities.reachabilityChanged();
        capabilities.answerWith("bound-watch");
        assertTrue(setting.isEnabled());
        assertFalse(setting.isChecked());

        capabilities.reachabilityChanged();
        setting.stopWatching();
        capabilities.answerWith("bound-watch");
        assertNull(capabilities.listener);
        assertFalse(setting.isEnabled());
        assertFalse(setting.isChecked());
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static void assertPublishedValue(boolean enabled) throws Exception {
        JSONObject snapshot = TestLink.snapshots.poll(5, TimeUnit.SECONDS);
        assertNotNull(snapshot);
        assertEquals(Boolean.valueOf(enabled), snapshot.get(CompanionLink.SIMULTANEOUS_REMINDERS));
    }

    private static CapabilityInfo capability(String nodeId) {
        return new CapabilityInfo() {
            @Override public String getName() { return CompanionLink.WATCH_CAPABILITY; }

            @Override public Set<Node> getNodes() {
                if (nodeId == null) return Collections.emptySet();
                return Collections.singleton(new Node() {
                    @Override public String getId() { return nodeId; }
                    @Override public String getDisplayName() { return nodeId; }
                    @Override public boolean isNearby() { return true; }
                });
            }
        };
    }
}
